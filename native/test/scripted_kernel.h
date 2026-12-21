// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// A scripted stand-in for the kernel side of usbfs, plugged into the stream through uac_sys_ops. It models the
// four ioctls the stream makes (SETINTERFACE, SUBMITURB, DISCARDURB, REAPURBNDELAY), descriptor duplication and
// closing, and the stream's sleeps. Completion is under test control, so every step of a run is deterministic:
// OUT URBs complete only when the test says so (CompleteOut), feedback URBs complete with the bytes the test
// supplies (CompleteFeedback), and a "wedged" kernel never completes anything.
#pragma once

#include <linux/usbdevice_fs.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>
#include <functional>
#include <map>
#include <utility>
#include <thread>
#include <vector>

#include "uac_sys.h"

namespace uactest {

#ifdef ESHUTDOWN
constexpr int kErrShutdown = ESHUTDOWN;
#else
constexpr int kErrShutdown = 108;
#endif

struct SetIfCall {
    int interface_number;
    int alt;
    int result_errno;  // 0 on success
};

// One step seen by the kernel, in order: 'S' set-interface (a=interface, b=alt, c=errno), 'Z' sleep on the control
// thread (a=microseconds), 'D' dup (a=new fd), 'C' close (a=fd), 'U' an accepted IN submit (a=endpoint, b=packets).
struct Event {
    char kind;
    int a;
    int b;
    int c;
};

struct OutUrbRecord {
    int endpoint = 0;
    unsigned flags = 0;
    int type = 0;
    std::vector<int> packet_lengths;
    std::vector<uint8_t> data;  // buffer_length bytes as submitted
};

struct FeedbackUrbRecord {
    int endpoint = 0;
    unsigned flags = 0;
    int type = 0;
    int buffer_length = 0;
    int packets = 0;
    int first_packet_length = 0;
    std::vector<int> packet_lengths;  // every packet's requested length
};

// One packet of a multi-packet IN completion: its status and the bytes it carried.
struct InPacket {
    int status = 0;
    int actual_length = 0;
};

class ScriptedKernel {
public:
    // ---- configuration (set before open) ----
    std::deque<int> setinterface_script;  // positive errno per SETINTERFACE call; 0 = success; empty = success
    int dup_fail_errno = 0;               // nonzero: dup fails with -errno
    int submit_fail_errno = 0;            // nonzero: every OUT submit fails with -errno
    std::deque<int> submit_script;        // positive errno per OUT submit attempt, consumed first; 0 = accepted
    int feedback_submit_fail_errno = 0;   // nonzero: every IN submit fails with -errno
    std::deque<int> feedback_submit_script;  // positive errno per IN submit attempt, consumed first; 0 = accepted
    // Which interface an endpoint belongs to. Empty (the default): an alternate-0 request completes every pending
    // URB. Non-empty: it completes only the pending URBs whose endpoint is mapped to that interface.
    std::map<int, int> endpoint_interface;
    bool wedged = false;                  // never completes URBs; DISCARDURB does not complete them either
    // When true (the default), a reap made on the control thread (stop and close playing out the queue) finds the
    // oldest pending OUT URB completed, as a device that plays its queue out would. Set false to make stop wait
    // out its blocking reap and then discard.
    bool play_out = true;
    // Each counted control-thread step under 2 ms plays out every pending OUT URB, then gives the worker a moment.
    bool play_on_control_sleep = false;
    // When true, a sleep on the worker thread really sleeps; otherwise it only yields (completions are under test
    // control and worker waits are not real time). Needed to observe pacing and parking.
    bool real_worker_sleeps = false;
    // Nonzero: every REAPURBNDELAY fails with -errno.
    int reap_fail_errno = 0;
    // >= 0: after this many OUT submits have been accepted, the device is gone: every later submit, reap, discard
    // and set-interface fails with -ENODEV.
    int unplug_after_out_submits = -1;
    // != 999: the first DISCARDURB completes one pending feedback URB with this packet status (0 = a clean
    // sample, -ENOENT = a killed URB), so that it sits in the completion queue when the stream reaps after the
    // discard.
    int complete_feedback_on_discard = 999;
    // When true, REAPURBNDELAY answers success with a null URB pointer (a kernel that hands back nothing).
    bool reap_returns_null = false;
    // The packet status a discarded or killed URB is left with (usb_kill_urb leaves -ENOENT).
    int kill_status = -ENOENT;
    bool out_ep_is_feedback(int ep) const { return (ep & 0x80) != 0; }
    // Allocation seam. Every URB and buffer the stream allocates comes through it. 0: allocations succeed. N > 0:
    // the Nth allocation from now (counting from 1) returns nothing, once.
    int fail_alloc_nth = 0;
    // Thread-start seam. Nonzero: the next worker start is refused with -errno.
    int thread_start_fail_errno = 0;

    static int ThreadIdOfCaller() { return ThreadIdThunk(nullptr); }

    ScriptedKernel() : control_thread_(std::this_thread::get_id()) {}

    uac_sys_ops Ops() {
        uac_sys_ops o{};
        o.ioctl = &ScriptedKernel::IoctlThunk;
        o.dup = &ScriptedKernel::DupThunk;
        o.close = &ScriptedKernel::CloseThunk;
        o.sleep_us = &ScriptedKernel::SleepThunk;
        o.thread_id = &ScriptedKernel::ThreadIdThunk;
        o.set_priority = &ScriptedKernel::SetPriorityThunk;
        o.alloc = &ScriptedKernel::AllocThunk;
        o.thread_start = &ScriptedKernel::ThreadStartThunk;
        o.user = this;
        return o;
    }

    // Changes the persistent OUT-submit refusal while the stream runs (0 = accept).
    void SetSubmitFailErrno(int e) { std::lock_guard<std::mutex> l(m_); submit_fail_errno = e; cv_.notify_all(); }

    // The device is gone from this moment.
    void Unplug() { std::lock_guard<std::mutex> l(m_); unplugged_ = true; cv_.notify_all(); }
    // The device is back (a test ending a loss so that a later stream can reap what the lost one left).
    void Replug() { std::lock_guard<std::mutex> l(m_); unplugged_ = false; unplug_after_out_submits = -1; cv_.notify_all(); }
    bool Unplugged() const { std::lock_guard<std::mutex> l(m_); return unplugged_; }

    // ---- observation ----
    // How many times the worker asked to sleep for exactly `us` microseconds.
    // How many times the control thread asked to sleep for exactly `us` microseconds (all of them, short or long).
    int ControlSleepsOf(int us) const {
        std::lock_guard<std::mutex> l(m_);
        auto it = control_sleeps_.find(us);
        return it == control_sleeps_.end() ? 0 : it->second;
    }
    int FeedbackSubmitAttemptCount() const { std::lock_guard<std::mutex> l(m_); return fb_submit_attempts_; }
    // Allocations requested through the seam (refused ones included), and the sizes asked for, in order.
    int AllocCount() const { std::lock_guard<std::mutex> l(m_); return static_cast<int>(alloc_sizes_.size()); }
    std::vector<size_t> AllocSizes() const { std::lock_guard<std::mutex> l(m_); return alloc_sizes_; }
    int ThreadStartCount() const { std::lock_guard<std::mutex> l(m_); return thread_starts_; }
    // DISCARDURB requests that named this endpoint, whether or not the URB was still pending.
    int DiscardsOfEndpoint(int endpoint) const {
        std::lock_guard<std::mutex> l(m_);
        auto it = discards_by_ep_.find(endpoint);
        return it == discards_by_ep_.end() ? 0 : it->second;
    }
    // The packet count of the oldest pending IN URB (0 when none is pending).
    int FrontFeedbackPackets() const {
        std::lock_guard<std::mutex> l(m_);
        return pending_fb_.empty() ? 0 : pending_fb_.front()->number_of_packets;
    }
    // How many accepted IN submits named this endpoint (the recorded ones).
    int InSubmitsOnEndpoint(int endpoint) const {
        std::lock_guard<std::mutex> l(m_);
        int n = 0;
        for (const auto& r : fb_records_) n += (r.endpoint == endpoint) ? 1 : 0;
        return n;
    }
    // The (tid, nice) pairs the stream asked to apply to the worker, in order.
    std::vector<std::pair<int, int>> PriorityCalls() const { std::lock_guard<std::mutex> l(m_); return priority_calls_; }
    int WorkerSleepsOf(int us) const {
        std::lock_guard<std::mutex> l(m_);
        auto it = worker_sleeps_.find(us);
        return it == worker_sleeps_.end() ? 0 : it->second;
    }
    std::vector<Event> Events() const { std::lock_guard<std::mutex> l(m_); return events_; }
    std::vector<SetIfCall> SetIfCalls() const { std::lock_guard<std::mutex> l(m_); return setifs_; }
    std::vector<int> ControlThreadSleepsUs() const { std::lock_guard<std::mutex> l(m_); return sleeps_us_; }
    std::vector<int> Dups() const { std::lock_guard<std::mutex> l(m_); return dups_; }
    std::vector<int> Closes() const { std::lock_guard<std::mutex> l(m_); return closes_; }
    int OutSubmitCount() const { std::lock_guard<std::mutex> l(m_); return out_submits_; }
    int FeedbackSubmitCount() const { std::lock_guard<std::mutex> l(m_); return fb_submits_; }
    int OutSubmitAttemptCount() const { std::lock_guard<std::mutex> l(m_); return out_submit_attempts_; }
    int DiscardCount() const { std::lock_guard<std::mutex> l(m_); return discards_; }
    int ReapCount() const { std::lock_guard<std::mutex> l(m_); return reaps_; }
    int ReapAttemptCount() const { std::lock_guard<std::mutex> l(m_); return reap_attempts_; }
    int PendingOut() const { std::lock_guard<std::mutex> l(m_); return static_cast<int>(pending_out_.size()); }
    int PendingFeedback() const { std::lock_guard<std::mutex> l(m_); return static_cast<int>(pending_fb_.size()); }
    int UnreapedCompleted() const { std::lock_guard<std::mutex> l(m_); return static_cast<int>(completed_.size()); }
    int UnknownIoctls() const { std::lock_guard<std::mutex> l(m_); return unknown_ioctls_; }
    std::vector<usbdevfs_urb*> PendingOutPtrs() const { std::lock_guard<std::mutex> l(m_); return std::vector<usbdevfs_urb*>(pending_out_.begin(), pending_out_.end()); }
    std::vector<usbdevfs_urb*> PendingFeedbackPtrs() const { std::lock_guard<std::mutex> l(m_); return std::vector<usbdevfs_urb*>(pending_fb_.begin(), pending_fb_.end()); }
    // Puts a URB the stream never submitted on the completion queue (an unknown completion).
    void InjectCompleted(usbdevfs_urb* u) { std::lock_guard<std::mutex> l(m_); completed_.push_back(u); }
    std::vector<OutUrbRecord> OutUrbs() const { std::lock_guard<std::mutex> l(m_); return out_records_; }
    std::vector<FeedbackUrbRecord> FeedbackUrbs() const { std::lock_guard<std::mutex> l(m_); return fb_records_; }

    // ---- control ----

    // Completes up to n pending OUT URBs, oldest first, as fully transferred. Returns how many were completed.
    int CompleteOut(int n) {
        std::lock_guard<std::mutex> l(m_);
        int done = 0;
        while (done < n && !pending_out_.empty()) {
            usbdevfs_urb* u = pending_out_.front();
            pending_out_.pop_front();
            for (int p = 0; p < u->number_of_packets; p++) {
                u->iso_frame_desc[p].actual_length = u->iso_frame_desc[p].length;
                u->iso_frame_desc[p].status = 0;
            }
            u->status = 0;
            u->actual_length = u->buffer_length;
            completed_.push_back(u);
            done++;
        }
        return done;
    }

    // Completes the oldest pending OUT URB with one failed packet.
    bool CompleteOutWithFrameError() {
        std::lock_guard<std::mutex> l(m_);
        if (pending_out_.empty()) return false;
        usbdevfs_urb* u = pending_out_.front();
        pending_out_.pop_front();
        for (int p = 0; p < u->number_of_packets; p++) {
            u->iso_frame_desc[p].actual_length = u->iso_frame_desc[p].length;
            u->iso_frame_desc[p].status = 0;
        }
        u->iso_frame_desc[0].status = static_cast<unsigned>(-EPROTO);
        u->error_count = 1;
        u->status = 0;
        completed_.push_back(u);
        return true;
    }

    // Completes the oldest pending feedback URB carrying `len` bytes (0 = an empty completion).
    bool CompleteFeedback(const uint8_t* bytes, int len, int packet_status = 0) {
        std::lock_guard<std::mutex> l(m_);
        if (pending_fb_.empty()) return false;
        usbdevfs_urb* u = pending_fb_.front();
        pending_fb_.pop_front();
        if (len > 0) std::memcpy(u->buffer, bytes, static_cast<size_t>(len));
        u->iso_frame_desc[0].actual_length = static_cast<unsigned>(len);
        u->iso_frame_desc[0].status = static_cast<unsigned>(packet_status);
        u->status = 0;
        u->actual_length = len;
        completed_.push_back(u);
        return true;
    }

    // Completes the oldest pending IN URB with one result per packet (a shorter list repeats its last entry, so a
    // window of equal packets is one entry). Every packet's bytes read as zero: only the lengths are meaningful.
    bool CompleteCapture(const std::vector<InPacket>& packets) {
        std::lock_guard<std::mutex> l(m_);
        if (pending_fb_.empty() || packets.empty()) return false;
        usbdevfs_urb* u = pending_fb_.front();
        pending_fb_.pop_front();
        int total = 0;
        for (int p = 0; p < u->number_of_packets; p++) {
            const InPacket& r = packets[std::min(static_cast<size_t>(p), packets.size() - 1)];
            u->iso_frame_desc[p].actual_length = static_cast<unsigned>(r.actual_length);
            u->iso_frame_desc[p].status = static_cast<unsigned>(r.status);
            total += r.actual_length;
        }
        u->status = 0;
        u->actual_length = total;
        completed_.push_back(u);
        return true;
    }
    // The same for a window whose packet p carries frames[p] whole frames of bytes_per_frame bytes, all with status 0.
    bool CompleteCaptureFrames(const std::vector<int>& frames, int bytes_per_frame) {
        std::vector<InPacket> packets;
        for (int f : frames) packets.push_back({0, f * bytes_per_frame});
        return CompleteCapture(packets);
    }

    // Completes every pending URB (OUT and feedback) as the kernel does when the alternate setting is reset or an
    // URB is discarded. Used by "late completion" tests on a wedged kernel.
    void ReleaseWedge() {
        std::lock_guard<std::mutex> l(m_);
        wedged = false;
        KillAllLocked();
    }

    // ---- waiting ----
    template <typename Pred>
    bool WaitFor(Pred pred, int timeout_ms = 5000) {
        std::unique_lock<std::mutex> l(m_);
        return cv_.wait_for(l, std::chrono::milliseconds(timeout_ms), [&] { return pred(*this); });
    }
    bool WaitOutSubmits(int n, int timeout_ms = 5000) {
        return WaitFor([&](ScriptedKernel& k) { return k.out_submits_ >= n; }, timeout_ms);
    }
    bool WaitFeedbackSubmits(int n, int timeout_ms = 5000) {
        return WaitFor([&](ScriptedKernel& k) { return k.fb_submits_ >= n; }, timeout_ms);
    }
    // True when the OUT submit-attempt count stops changing for quiet_ms (the worker is parked or idle).
    int WaitQuiescentOutAttempts(int quiet_ms = 60, int max_ms = 3000) {
        int last = OutSubmitAttemptCount();
        auto t0 = std::chrono::steady_clock::now();
        auto lastChange = t0;
        while (std::chrono::steady_clock::now() - t0 < std::chrono::milliseconds(max_ms)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
            int now = OutSubmitAttemptCount();
            if (now != last) { last = now; lastChange = std::chrono::steady_clock::now(); }
            else if (std::chrono::steady_clock::now() - lastChange >= std::chrono::milliseconds(quiet_ms)) break;
        }
        return last;
    }

private:
    static int IoctlThunk(void* u, int fd, unsigned long req, void* arg) {
        return static_cast<ScriptedKernel*>(u)->Ioctl(fd, req, arg);
    }
    static void* AllocThunk(void* u, size_t bytes) { return static_cast<ScriptedKernel*>(u)->Alloc(bytes); }
    static int ThreadStartThunk(void* u) { return static_cast<ScriptedKernel*>(u)->ThreadStart(); }
    void* Alloc(size_t bytes) {
        {
            std::lock_guard<std::mutex> l(m_);
            alloc_sizes_.push_back(bytes);
            if (fail_alloc_nth > 0 && --fail_alloc_nth == 0) return nullptr;
        }
        return std::calloc(1, bytes);
    }
    int ThreadStart() {
        std::lock_guard<std::mutex> l(m_);
        ++thread_starts_;
        return thread_start_fail_errno != 0 ? -thread_start_fail_errno : 0;
    }
    static int ThreadIdThunk(void*) {
        return 1000 + static_cast<int>(std::hash<std::thread::id>()(std::this_thread::get_id()) % 100000);
    }
    static int SetPriorityThunk(void* u, int tid, int nice) {
        auto* k = static_cast<ScriptedKernel*>(u);
        std::lock_guard<std::mutex> l(k->m_);
        k->priority_calls_.push_back({tid, nice});
        return 0;
    }
    static int DupThunk(void* u, int fd) { return static_cast<ScriptedKernel*>(u)->Dup(fd); }
    static int CloseThunk(void* u, int fd) { return static_cast<ScriptedKernel*>(u)->Close(fd); }
    static void SleepThunk(void* u, int us) { static_cast<ScriptedKernel*>(u)->Sleep(us); }

    int Dup(int fd) {
        std::lock_guard<std::mutex> l(m_);
        if (dup_fail_errno != 0) return -dup_fail_errno;
        (void)fd;
        int nfd = next_fd_++;
        dups_.push_back(nfd);
        events_.push_back({'D', nfd, 0, 0});
        return nfd;
    }
    int Close(int fd) {
        std::lock_guard<std::mutex> l(m_);
        closes_.push_back(fd);
        events_.push_back({'C', fd, 0, 0});
        return 0;
    }
    void Sleep(int us) {
        if (std::this_thread::get_id() == control_thread_) {
            bool play = false;
            {
                std::lock_guard<std::mutex> l(m_);
                ++control_sleeps_[us];
                play = play_on_control_sleep && us < 2000;
                if (us >= 2000) {
                    sleeps_us_.push_back(us);
                    events_.push_back({'Z', us, 0, 0});
                }
            }
            if (play) {  // a counted millisecond passes: the device plays out what it holds, and the worker runs
                CompleteOut(1000);
                std::this_thread::sleep_for(std::chrono::microseconds(1000));
            }
            return;  // counted polling steps (< 2 ms) are not real time and not part of the open/close story
        } else {
            {
                std::lock_guard<std::mutex> l(m_);
                ++worker_sleeps_[us];
            }
            if (real_worker_sleeps) {
                std::this_thread::sleep_for(std::chrono::microseconds(us));
            } else {
                std::this_thread::yield();  // worker waits are not real time here; completions are under test control
            }
        }
    }

    void KillAllLocked() {
        for (auto* u : pending_out_) KillOneLocked(u);
        pending_out_.clear();
        for (auto* u : pending_fb_) KillOneLocked(u);
        pending_fb_.clear();
        cv_.notify_all();
    }
    // Completes (killed) the pending URBs of one interface only; endpoints that are not mapped are left pending.
    void KillInterfaceLocked(int iface) {
        auto belongs = [&](usbdevfs_urb* u) {
            auto it = endpoint_interface.find(u->endpoint);
            return it != endpoint_interface.end() && it->second == iface;
        };
        for (auto* q : {&pending_out_, &pending_fb_}) {
            for (auto it = q->begin(); it != q->end();) {
                if (belongs(*it)) {
                    KillOneLocked(*it);
                    it = q->erase(it);
                } else {
                    ++it;
                }
            }
        }
        cv_.notify_all();
    }
    void KillOneLocked(usbdevfs_urb* u) {
        for (int p = 0; p < u->number_of_packets; p++) {
            u->iso_frame_desc[p].actual_length = 0;
            u->iso_frame_desc[p].status = static_cast<unsigned>(kill_status);
        }
        u->status = kill_status;
        completed_.push_back(u);
    }
    static void EraseFrom(std::deque<usbdevfs_urb*>& q, usbdevfs_urb* u, bool* found) {
        for (auto it = q.begin(); it != q.end(); ++it) {
            if (*it == u) { q.erase(it); *found = true; return; }
        }
    }

    int Ioctl(int fd, unsigned long req, void* arg) {
        (void)fd;
        std::unique_lock<std::mutex> l(m_);
        if (req == USBDEVFS_SETINTERFACE) {
            auto* si = static_cast<usbdevfs_setinterface*>(arg);
            int err = 0;
            if (!setinterface_script.empty()) {
                err = setinterface_script.front();
                setinterface_script.pop_front();
            }
            setifs_.push_back({static_cast<int>(si->interface), static_cast<int>(si->altsetting), err});
            events_.push_back({'S', static_cast<int>(si->interface), static_cast<int>(si->altsetting), err});
            if (unplugged_) err = ENODEV;
            if (err == 0 && si->altsetting == 0 && !wedged) {  // usb_kill_urb on the old alternate
                if (endpoint_interface.empty()) KillAllLocked();
                else KillInterfaceLocked(static_cast<int>(si->interface));
            }
            cv_.notify_all();
            return err == 0 ? 0 : -err;
        }
        if (req == USBDEVFS_SUBMITURB) {
            auto* u = static_cast<usbdevfs_urb*>(arg);
            const bool is_in = (u->endpoint & 0x80) != 0;
            if (is_in) fb_submit_attempts_++;
            if (unplugged_) { if (!is_in) out_submit_attempts_++; cv_.notify_all(); return -ENODEV; }
            if (!is_in) {
                out_submit_attempts_++;
                if (!submit_script.empty()) {
                    const int e = submit_script.front();
                    submit_script.pop_front();
                    if (e != 0) { cv_.notify_all(); return -e; }
                } else
                if (submit_fail_errno != 0) { cv_.notify_all(); return -submit_fail_errno; }
                out_submits_++;
                if (out_records_.size() < kMaxRecords) {
                    OutUrbRecord r;
                    r.endpoint = u->endpoint;
                    r.flags = u->flags;
                    r.type = u->type;
                    for (int p = 0; p < u->number_of_packets; p++) r.packet_lengths.push_back(static_cast<int>(u->iso_frame_desc[p].length));
                    const auto* b = static_cast<const uint8_t*>(u->buffer);
                    r.data.assign(b, b + u->buffer_length);
                    out_records_.push_back(std::move(r));
                }
                pending_out_.push_back(u);
                if (unplug_after_out_submits >= 0 && out_submits_ >= unplug_after_out_submits) unplugged_ = true;
            } else {
                if (!feedback_submit_script.empty()) {
                    const int e = feedback_submit_script.front();
                    feedback_submit_script.pop_front();
                    if (e != 0) { cv_.notify_all(); return -e; }
                } else if (feedback_submit_fail_errno != 0) {
                    return -feedback_submit_fail_errno;
                }
                fb_submits_++;
                events_.push_back({'U', u->endpoint, u->number_of_packets, 0});
                FeedbackUrbRecord r;
                r.endpoint = u->endpoint;
                r.flags = u->flags;
                r.type = u->type;
                r.buffer_length = u->buffer_length;
                r.packets = u->number_of_packets;
                r.first_packet_length = u->number_of_packets > 0 ? static_cast<int>(u->iso_frame_desc[0].length) : 0;
                for (int p = 0; p < u->number_of_packets; p++) r.packet_lengths.push_back(static_cast<int>(u->iso_frame_desc[p].length));
                if (fb_records_.size() < kMaxRecords) fb_records_.push_back(r);
                pending_fb_.push_back(u);
            }
            cv_.notify_all();
            return 0;
        }
        if (req == USBDEVFS_DISCARDURB) {
            auto* u = static_cast<usbdevfs_urb*>(arg);
            discards_++;
            discards_by_ep_[u->endpoint]++;
            if (unplugged_) return -ENODEV;
            if (complete_feedback_on_discard != 999 && !fb_discard_hook_done_ && !pending_fb_.empty()) {
                fb_discard_hook_done_ = true;
                usbdevfs_urb* f = pending_fb_.front();
                pending_fb_.pop_front();
                if (complete_feedback_on_discard == 0) {
                    const uint8_t clean[4] = {0x00, 0x00, 0x06, 0x00};
                    std::memcpy(f->buffer, clean, 4);
                    f->iso_frame_desc[0].actual_length = 4;
                    f->iso_frame_desc[0].status = 0;
                    f->actual_length = 4;
                    f->status = 0;
                } else {
                    f->iso_frame_desc[0].actual_length = 0;
                    f->iso_frame_desc[0].status = static_cast<unsigned>(complete_feedback_on_discard);
                    f->status = complete_feedback_on_discard;
                }
                completed_.push_back(f);
            }
            if (wedged) return 0;  // accepted, never completes
            bool found = false;
            EraseFrom(pending_out_, u, &found);
            if (!found) EraseFrom(pending_fb_, u, &found);
            if (!found) return -EINVAL;  // already completed
            KillOneLocked(u);
            cv_.notify_all();
            return 0;
        }
        if (req == USBDEVFS_REAPURBNDELAY) {
            auto** out = static_cast<usbdevfs_urb**>(arg);
            reap_attempts_++;
            if (unplugged_) return -ENODEV;
            if (reap_returns_null) { *out = nullptr; return 0; }
            if (reap_fail_errno != 0) return -reap_fail_errno;
            if (completed_.empty()) {
                if (play_out && !wedged && std::this_thread::get_id() == control_thread_ && !pending_out_.empty()) {
                    usbdevfs_urb* u = pending_out_.front();
                    pending_out_.pop_front();
                    for (int p = 0; p < u->number_of_packets; p++) {
                        u->iso_frame_desc[p].actual_length = u->iso_frame_desc[p].length;
                        u->iso_frame_desc[p].status = 0;
                    }
                    u->status = 0;
                    u->actual_length = u->buffer_length;
                    completed_.push_back(u);
                } else {
                    return -EAGAIN;
                }
            }
            *out = completed_.front();
            completed_.pop_front();
            reaps_++;
            cv_.notify_all();
            return 0;
        }
        unknown_ioctls_++;
        return -ENOTTY;
    }

    static constexpr size_t kMaxRecords = 20000;

    mutable std::mutex m_;
    std::condition_variable cv_;
    std::thread::id control_thread_;
    int next_fd_ = 100;
    bool unplugged_ = false;
    bool fb_discard_hook_done_ = false;
    std::map<int, int> worker_sleeps_, control_sleeps_;
    int fb_submit_attempts_ = 0;
    std::vector<size_t> alloc_sizes_;
    int thread_starts_ = 0;
    std::map<int, int> discards_by_ep_;
    std::vector<std::pair<int, int>> priority_calls_;
    std::vector<int> dups_, closes_, sleeps_us_;
    std::vector<SetIfCall> setifs_;
    std::vector<Event> events_;
    int reap_attempts_ = 0;
    int out_submits_ = 0, out_submit_attempts_ = 0, fb_submits_ = 0, discards_ = 0, reaps_ = 0, unknown_ioctls_ = 0;
    std::deque<usbdevfs_urb*> pending_out_, pending_fb_, completed_;
    std::vector<OutUrbRecord> out_records_;
    std::vector<FeedbackUrbRecord> fb_records_;
};

// A source whose content and size are under test control. available() reports the whole frames in the FIFO;
// pull() removes exactly the requested number. It never blocks and never calls into the stream.
class FifoSource {
public:
    explicit FifoSource(int frame_bytes) : frame_bytes_(frame_bytes) {}

    // Appends `frames` frames; byte i of the whole run (counted from the first byte ever fed) is (i * 7 + 3) & 0xFF
    // unless `fill` is given, so a test can tell every frame apart.
    void Feed(int frames) {
        std::lock_guard<std::mutex> l(m_);
        for (int i = 0; i < frames * frame_bytes_; i++) {
            fifo_.push_back(static_cast<uint8_t>((fed_ * 7 + 3) & 0xFF));
            fed_++;
        }
    }
    void FeedBytes(const std::vector<uint8_t>& b) {
        std::lock_guard<std::mutex> l(m_);
        for (uint8_t x : b) fifo_.push_back(x);
        fed_ += b.size();
    }
    int Frames() const { std::lock_guard<std::mutex> l(m_); return static_cast<int>(fifo_.size()) / frame_bytes_; }
    // Frames the stream has consumed (pulled).
    long long Pulled() const { std::lock_guard<std::mutex> l(m_); return pulled_; }
    long long AvailableCalls() const { return available_calls_.load(); }
    long long PullCalls() const { return pull_calls_.load(); }

    static int Available(void* u) {
        auto* s = static_cast<FifoSource*>(u);
        s->available_calls_++;
        std::lock_guard<std::mutex> l(s->m_);
        return static_cast<int>(s->fifo_.size()) / s->frame_bytes_;
    }
    static void Pull(void* u, uint8_t* dst, int frames) {
        auto* s = static_cast<FifoSource*>(u);
        s->pull_calls_++;
        std::lock_guard<std::mutex> l(s->m_);
        const size_t n = static_cast<size_t>(frames) * static_cast<size_t>(s->frame_bytes_);
        for (size_t i = 0; i < n; i++) {
            if (s->fifo_.empty()) { s->overpulled_ = true; dst[i] = 0xEE; continue; }
            dst[i] = s->fifo_.front();
            s->fifo_.pop_front();
        }
        s->pulled_ += frames;
    }
    bool Overpulled() const { std::lock_guard<std::mutex> l(m_); return overpulled_; }
    // Drops every frame not yet pulled (the source's own flush; the fed-byte pattern index carries on).
    void Clear() { std::lock_guard<std::mutex> l(m_); fifo_.clear(); }
    static void FlushCallback(void* u) { static_cast<FifoSource*>(u)->Clear(); }

    // The byte the Feed pattern puts at absolute byte index i.
    static uint8_t PatternByte(size_t i) { return static_cast<uint8_t>((i * 7 + 3) & 0xFF); }

private:
    int frame_bytes_;
    mutable std::mutex m_;
    std::deque<uint8_t> fifo_;
    size_t fed_ = 0;
    long long pulled_ = 0;
    bool overpulled_ = false;
    std::atomic<long long> available_calls_{0}, pull_calls_{0};
};

}  // namespace uactest
