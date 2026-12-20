// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * stream.cpp -- the usbdevfs isochronous OUT stream: open, worker, drain, close.
 *
 * The only file that includes <linux/usbdevice_fs.h>. Every operating-system call goes through uac_sys_ops
 * (ioctl, dup, close, sleep, thread id, priority), returning 0 or a negative errno. Time comes from std::chrono.
 *
 * Locking. One mutex guards the stream state. The worker holds it for one iteration at a time, and pause, stop,
 * close and get_counters take it. The log hook is called with it held, except during open, before the stream
 * is shared.
 *
 * Memory the kernel may still hold. A submitted URB is referenced by the kernel until it completes, and the
 * completion writes into the URB the caller passed. So a slot is freed only after its URB was reaped. At close,
 * a slot whose URB was never reaped is abandoned: left allocated and never freed.
 */

#include "uac_sys.h"

#if __has_include(<linux/ioctl.h>)
#include <linux/ioctl.h>  // the _IO macros that usbdevice_fs.h uses but does not include
#endif
#include <linux/usbdevice_fs.h>

#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <new>
#include <system_error>
#include <thread>
#include <vector>

#include "config.h"
#include "dop.h"
#include "feedback.h"
#include "packet_sizer.h"
#include "set_interface_retry.h"

#ifndef ESHUTDOWN
#define ESHUTDOWN 108
#endif

namespace {

using namespace libuac;

constexpr int kSubmitRetryMax = 5;          // attempts per URB when the kernel answers EBUSY
constexpr int kSubmitRetryDelayUs = 2000;
constexpr int kReapWaitStepUs = 1000;
constexpr int kBlockingReapMs = 100;        // wait (counted 1 ms sleeps) for one completion while draining
constexpr int kDrainDiscardReapMs = 50;     // wait (counted 1 ms sleeps) after discarding
constexpr int kCancelReapMs = 200;          // wait (counted 1 ms sleeps) for discarded URBs at close
constexpr int kIdleSleepUs = 125;           // one high-speed microframe
constexpr int kGatePollUs = 1000;           // startup-gate poll interval
constexpr int kWorkerPriority = -19;        // requested nice value of the worker (the result is not checked)

thread_local int g_last_open_errno = 0;
thread_local int g_last_open_attempts = 0;
thread_local int g_last_open_timeout_seen = 0;

struct IsoSlot {
    usbdevfs_urb* urb = nullptr;
    unsigned char* buffer = nullptr;
    int expected_length = 0;
    int idle_frames = 0;  // frames of idle fill the URB carries; 0 for audio
    bool in_flight = false;
};

struct FeedbackSlot {
    usbdevfs_urb* urb = nullptr;
    unsigned char* buffer = nullptr;  // kFeedbackBufferBytes
    bool submitted = false;
};

enum class State { kOpen, kRunning, kStopped, kClosed };
enum class ReapMode { kService, kQuiesce, kQuiesceUncounted };
// Why an idle URB is sent, in the order the worker decides: a seek, the tail at stop, a pause, an empty source.
enum class IdleKind { kSeek, kGraceful, kPause, kUnderrun };

}  // namespace

struct uac_stream {
    uac_stream_config cfg;
    uac_sys_ops sys;
    Derived derived;
    int fd = -1;
    State state = State::kOpen;

    mutable std::mutex mu;
    std::thread worker;
    std::atomic<std::thread::id> worker_id{std::thread::id()};
    std::atomic<bool> stop_requested{false};
    std::atomic<int> worker_tid{-1};
    std::atomic<bool> paused{false};
    std::atomic<bool> seek_active{false};      // a flush ran and the source has not refilled past the low water
    std::atomic<bool> graceful_active{false};  // stop asked for the idle tail
    long long graceful_reaped_frames = 0;      // idle frames reaped since the tail was asked for

    // URB slots.
    std::vector<IsoSlot> slots;
    int in_flight = 0;
    long long inflight_bytes = 0;
    FeedbackSlot fslots[kFeedbackSlots];
    bool fb_active = false;

    PacketSizer sizer;
    FeedbackTracker fb;

    // DoP.
    bool marker_even = true;                 // phase of the next audio frame's marker
    std::vector<uint8_t> idle_pattern;       // two frames; empty outside the DoP domains
    int idle_offset = 0;                     // where in idle_pattern the next idle byte comes from
    std::vector<uint8_t> raw_scratch;

    // Counters.
    long long bytes_written = 0;
    long long frames_written = 0;
    long long write_count = 0;
    long long fb_submitted = 0;
    long long fb_reaped = 0;
    int fb_last_errno = 0;
    long long underrun_events = 0;
    long long underrun_silence_frames = 0;
    long long pause_silence_frames = 0;
    long long seek_silence_frames = 0;
    long long graceful_drain_silence_frames = 0;
    long long max_reap_ns = 0;
    long long max_submit_ns = 0;
    long long total_reap_ns = 0;
    long long backpressure = 0;
    long long drain_timeouts = 0;
    long long iso_frame_errors = 0;
    long long submit_failures = 0;
    int last_submit_errno = 0;
    bool device_lost = false;
    bool frame_error_burst_logged = false;
    bool clamp_logged = false;
};

namespace {

long long NowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch()).count();
}

void Log(const uac_stream* s, int level, const char* fmt, ...) {
    if (s->cfg.log == nullptr) return;
    char message[256];
    va_list args;
    va_start(args, fmt);
    std::vsnprintf(message, sizeof(message), fmt, args);
    va_end(args);
    s->cfg.log(s->cfg.log_user, level, message);
}

void SleepUs(const uac_stream* s, int us) {
    if (s->sys.sleep_us != nullptr) {
        s->sys.sleep_us(s->sys.user, us);
    } else {
        std::this_thread::sleep_for(std::chrono::microseconds(us));
    }
}

bool OnWorkerThread(const uac_stream* s) { return s->worker_id.load() == std::this_thread::get_id(); }

int Ioctl(const uac_stream* s, unsigned long request, void* arg) {
    return s->sys.ioctl(s->sys.user, s->fd, request, arg);
}

// Selects (iface, alt). Returns 0 or a positive errno.
int SetAlt(const uac_stream* s, int iface, int alt) {
    usbdevfs_setinterface si;
    std::memset(&si, 0, sizeof(si));
    const unsigned int iface_u = static_cast<unsigned int>(iface);
    std::memcpy(&si, &iface_u, sizeof(iface_u));  // the first member is the interface number
    si.altsetting = static_cast<unsigned int>(alt);
    const int r = Ioctl(s, USBDEVFS_SETINTERFACE, &si);
    return r < 0 ? -r : 0;
}

// ---------------------------------------------------------------------------------------------------------
// Slots
// ---------------------------------------------------------------------------------------------------------

usbdevfs_urb* NewUrb(int packets, int endpoint, unsigned char* buffer) {
    const size_t size = sizeof(usbdevfs_urb) + static_cast<size_t>(packets) * sizeof(usbdevfs_iso_packet_desc);
    auto* urb = static_cast<usbdevfs_urb*>(std::calloc(1, size));
    if (urb == nullptr) return nullptr;
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<unsigned char>(endpoint);
    // Without ISO_ASAP the kernel wants a valid start_frame; a zero start_frame is long past and the
    // controller drops the URB silently.
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->buffer = buffer;
    return urb;
}

bool AllocateSlots(uac_stream* s) {
    const size_t data_buffer_bytes =
        static_cast<size_t>(kPacketsPerUrb) * static_cast<size_t>(s->cfg.bytes_per_interval);
    s->slots.resize(static_cast<size_t>(s->derived.queue_depth));
    for (IsoSlot& slot : s->slots) {
        slot.buffer = new (std::nothrow) unsigned char[data_buffer_bytes]();
        if (slot.buffer == nullptr) return false;
        slot.urb = NewUrb(kPacketsPerUrb, s->cfg.endpoint_address, slot.buffer);
        if (slot.urb == nullptr) return false;
    }
    if (s->derived.feedback_active) {
        for (FeedbackSlot& f : s->fslots) {
            f.buffer = new (std::nothrow) unsigned char[kFeedbackBufferBytes]();
            if (f.buffer == nullptr) return false;
            f.urb = NewUrb(1, s->cfg.feedback_endpoint_address, f.buffer);
            if (f.urb == nullptr) return false;
            f.urb->buffer_length = s->derived.feedback_packet_bytes;
            f.urb->number_of_packets = 1;
            f.urb->iso_frame_desc[0].length = static_cast<unsigned int>(s->derived.feedback_packet_bytes);
        }
        s->fb_active = true;
    }
    return true;
}

// Frees every slot whose URB is not held by the kernel; abandons the rest. Returns the number abandoned.
int ReleaseSlots(uac_stream* s) {
    int abandoned = 0;
    for (IsoSlot& slot : s->slots) {
        if (slot.in_flight) {
            ++abandoned;
            continue;
        }
        std::free(slot.urb);
        delete[] slot.buffer;
        slot.urb = nullptr;
        slot.buffer = nullptr;
    }
    s->slots.clear();
    for (FeedbackSlot& f : s->fslots) {
        if (f.submitted) {
            ++abandoned;
            continue;
        }
        std::free(f.urb);
        delete[] f.buffer;
        f.urb = nullptr;
        f.buffer = nullptr;
    }
    return abandoned;
}

IsoSlot* FreeSlot(uac_stream* s) {
    for (IsoSlot& slot : s->slots) {
        if (!slot.in_flight) return &slot;
    }
    return nullptr;
}

void PrepareSlot(IsoSlot* slot, int packets, const int* lengths, int total) {
    usbdevfs_urb* u = slot->urb;
    u->buffer_length = total;
    u->number_of_packets = packets;
    u->status = 0;
    u->actual_length = 0;
    u->error_count = 0;
    u->start_frame = 0;
    for (int i = 0; i < packets; ++i) {
        u->iso_frame_desc[i].length = static_cast<unsigned int>(lengths[i]);
        u->iso_frame_desc[i].actual_length = 0;
        u->iso_frame_desc[i].status = 0;
    }
    slot->expected_length = total;
}

// ---------------------------------------------------------------------------------------------------------
// Submit and reap
// ---------------------------------------------------------------------------------------------------------

// Submits a prepared data or idle slot. The kernel answering EBUSY is retried (five attempts in all). A refusal
// is counted and remembered, and the first one is logged; a vanished device (ENODEV, ESHUTDOWN, ENOENT) latches
// device_lost. The slot is marked in flight only when the kernel accepted it.
bool SubmitIso(uac_stream* s, IsoSlot* slot) {
    int err = 0;
    for (int attempt = 0; attempt < kSubmitRetryMax; ++attempt) {
        const int r = Ioctl(s, USBDEVFS_SUBMITURB, slot->urb);
        if (r == 0) {
            slot->in_flight = true;
            ++s->in_flight;
            s->inflight_bytes += slot->expected_length;
            return true;
        }
        err = r < 0 ? -r : EINVAL;  // a failure that carries no errno reads as EINVAL
        if (err == EBUSY && attempt < kSubmitRetryMax - 1) {
            SleepUs(s, kSubmitRetryDelayUs);
            continue;
        }
        break;
    }
    ++s->submit_failures;
    s->last_submit_errno = err;
    if (err == ENODEV || err == ENOENT || err == ESHUTDOWN) s->device_lost = true;
    if (s->submit_failures == 1) {
        Log(s, 1, "first URB submit refused: errno=%d%s", err, s->device_lost ? " (device lost)" : "");
    }
    return false;
}

// Submits every feedback URB that is not in flight. A refusal is remembered and logged, and the next worker
// iteration tries again.
void SubmitPendingFeedback(uac_stream* s) {
    if (!s->fb_active) return;
    for (int i = 0; i < kFeedbackSlots; ++i) {
        FeedbackSlot& f = s->fslots[i];
        if (f.submitted) continue;
        const int r = Ioctl(s, USBDEVFS_SUBMITURB, f.urb);
        if (r == 0) {
            f.submitted = true;
            ++s->fb_submitted;
        } else {
            const int err = r < 0 ? -r : EINVAL;
            s->fb_last_errno = err;
            Log(s, 1, "feedback URB[%d] submit refused: errno=%d", i, err);
        }
    }
}

void ProcessReapedOut(uac_stream* s, IsoSlot* slot) {
    const usbdevfs_urb* reaped = slot->urb;
    s->inflight_bytes -= slot->expected_length;
    --s->in_flight;
    // The first failed packet marks the URB once, however many packets failed. A packet cancelled on purpose
    // (-ENOENT) is not a failure.
    int last_status = 0;
    for (int i = 0; i < reaped->number_of_packets; ++i) {
        const int status = reaped->iso_frame_desc[i].status;
        if (status != 0 && status != -ENOENT) {
            ++s->iso_frame_errors;
            last_status = status;
            break;
        }
    }
    if (!s->frame_error_burst_logged && s->iso_frame_errors >= 64) {
        Log(s, 1, "isochronous frame errors reached %lld, last status %d", s->iso_frame_errors, last_status);
        s->frame_error_burst_logged = true;
    }
    if (s->graceful_active.load() && slot->idle_frames > 0) s->graceful_reaped_frames += slot->idle_frames;
    slot->in_flight = false;
}

void ProcessReapedFeedback(uac_stream* s, FeedbackSlot* f) {
    f->submitted = false;
    ++s->fb_reaped;
    const FeedbackOutcome outcome =
        s->fb.Sample(f->urb->iso_frame_desc[0].status, static_cast<int>(f->urb->iso_frame_desc[0].actual_length),
                     f->buffer, static_cast<double>(s->cfg.sample_rate_hz));
    if (outcome.shift_locked) {
        Log(s, 0, "feedback interpretation locked: shift=%d", s->fb.shift);
    }
    if (outcome.trust_established) {
        s->sizer.SeedAccumulatorFromRemainder();
        Log(s, 0, "feedback trusted at %.2f Hz (nominal %d Hz)", s->fb.smoothed_hz, s->cfg.sample_rate_hz);
    }
    if (Ioctl(s, USBDEVFS_SUBMITURB, f->urb) == 0) {
        f->submitted = true;
        ++s->fb_submitted;
    }
}

enum class Owner { kFeedback, kOut, kUnknown };

Owner Classify(const uac_stream* s, const usbdevfs_urb* reaped) {
    if (s->fb_active) {
        for (const FeedbackSlot& f : s->fslots) {
            if (f.urb == reaped) return Owner::kFeedback;
        }
    }
    for (const IsoSlot& slot : s->slots) {
        if (slot.in_flight && slot.urb == reaped) return Owner::kOut;
    }
    return Owner::kUnknown;
}

// Routes one reaped URB to its owner. A feedback URB is resubmitted only in service mode.
void Dispatch(uac_stream* s, usbdevfs_urb* reaped, ReapMode mode) {
    if (s->fb_active) {
        for (FeedbackSlot& f : s->fslots) {
            if (f.urb != reaped) continue;
            if (mode == ReapMode::kService) {
                ProcessReapedFeedback(s, &f);
            } else {
                f.submitted = false;
                if (mode == ReapMode::kQuiesce) ++s->fb_reaped;
            }
            return;
        }
    }
    for (IsoSlot& slot : s->slots) {
        if (slot.in_flight && slot.urb == reaped) {
            ProcessReapedOut(s, &slot);
            return;
        }
    }
    ++s->fb.anomalies;
    Log(s, 1, "reaped a URB this stream does not own");
}

// Reaps until the kernel has nothing completed (or hands back a null pointer).
void ReapAll(uac_stream* s) {
    for (;;) {
        usbdevfs_urb* reaped = nullptr;
        if (Ioctl(s, USBDEVFS_REAPURBNDELAY, &reaped) < 0 || reaped == nullptr) break;
        Dispatch(s, reaped, ReapMode::kService);
    }
}

enum class ReapResult { kSuccess, kNoneAvailable, kError };

// Waits for one OUT URB to complete: up to timeout_ms of 1 ms sleeps, counted, not measured. A feedback completion
// meanwhile is serviced.
ReapResult ReapOneOutBlocking(uac_stream* s, int timeout_ms) {
    int elapsed_ms = 0;
    while (elapsed_ms < timeout_ms) {
        usbdevfs_urb* reaped = nullptr;
        const int r = Ioctl(s, USBDEVFS_REAPURBNDELAY, &reaped);
        if (r == 0 && reaped != nullptr) {
            const Owner owner = Classify(s, reaped);
            Dispatch(s, reaped, ReapMode::kService);
            if (owner == Owner::kOut) return ReapResult::kSuccess;
        } else if (r < 0 && r != -EAGAIN) {
            return ReapResult::kError;
        } else {
            SleepUs(s, kReapWaitStepUs);
            ++elapsed_ms;
        }
    }
    return ReapResult::kNoneAvailable;
}

// Reaps after a discard, until nothing is in flight or wait_ms of counted 1 ms sleeps have passed. Quiesce
// mode: feedback is not resubmitted.
void ReapAfterDiscard(uac_stream* s, int wait_ms) {
    int elapsed_ms = 0;
    while (s->in_flight > 0 && elapsed_ms < wait_ms) {
        usbdevfs_urb* reaped = nullptr;
        const int r = Ioctl(s, USBDEVFS_REAPURBNDELAY, &reaped);
        if (r == 0 && reaped != nullptr) {
            Dispatch(s, reaped, ReapMode::kQuiesce);
        } else {
            SleepUs(s, kReapWaitStepUs);
            ++elapsed_ms;
        }
    }
}

// Plays out the queue: waits for each in-flight URB to complete, then cancels and reaps whatever the device
// did not return. Returns true when none is left. The lock is held.
bool DrainInFlight(uac_stream* s) {
    while (s->in_flight > 0) {
        if (ReapOneOutBlocking(s, kBlockingReapMs) != ReapResult::kSuccess) break;
    }
    if (s->in_flight == 0) return true;

    bool device_lost = false;
    for (IsoSlot& slot : s->slots) {
        if (!slot.in_flight) continue;
        const int r = Ioctl(s, USBDEVFS_DISCARDURB, slot.urb);
        if (r < 0 && r != -EINVAL) {
            Log(s, 1, "discard failed: errno=%d", -r);
            if (-r == ENODEV || -r == ESHUTDOWN) device_lost = true;
        }
    }
    ReapAfterDiscard(s, kDrainDiscardReapMs);

    // URBs still held after the discard and the bounded wait mean the kernel did not return them. They are
    // not freed: a late completion would write into freed memory.
    if (s->in_flight > 0) {
        ++s->drain_timeouts;
        Log(s, 1, "drain left %d URBs un-reaped (%s)", s->in_flight, device_lost ? "device lost" : "kernel did not return them");
        return false;
    }
    return true;
}

// Discards every in-flight URB, then reaps until none is left or 200 counted milliseconds pass.
void CancelInFlight(uac_stream* s) {
    for (IsoSlot& slot : s->slots) {
        if (slot.in_flight) Ioctl(s, USBDEVFS_DISCARDURB, slot.urb);
    }
    ReapAfterDiscard(s, kCancelReapMs);
    if (s->in_flight > 0) Log(s, 1, "retaining %d un-reaped URB slots after close", s->in_flight);
}

// Discards submitted feedback URBs that were not reaped; they stay held (abandoned at release).
void DiscardUnreapedFeedback(uac_stream* s) {
    for (FeedbackSlot& f : s->fslots) {
        if (f.submitted) Ioctl(s, USBDEVFS_DISCARDURB, f.urb);
    }
}

// ---------------------------------------------------------------------------------------------------------
// Worker
// ---------------------------------------------------------------------------------------------------------

long long AvailableBytes(const uac_stream* s) {
    return static_cast<long long>(s->cfg.available(s->cfg.source_user)) * s->cfg.frame_bytes;
}

// Pulls one data URB from the source and submits it. The bytes are counted after the attempt, accepted or not:
// they have left the source either way.
void SubmitData(uac_stream* s, int num_packets, const int* lengths, int chunk_bytes) {
    const int bpf = s->cfg.frame_bytes;
    IsoSlot* slot = FreeSlot(s);  // in_flight < queue_depth was checked by the caller, so one is free
    PrepareSlot(slot, num_packets, lengths, chunk_bytes);
    const int frames = chunk_bytes / bpf;
    if (s->derived.dop) {
        s->cfg.pull(s->cfg.source_user, s->raw_scratch.data(), frames);
        PackDop(s->raw_scratch.data(), frames, s->cfg.channels, s->derived.dsd_lsb, &s->marker_even, slot->buffer);
    } else {
        s->cfg.pull(s->cfg.source_user, slot->buffer, frames);
    }

    const long long t0 = NowNs();
    SubmitIso(s, slot);
    const long long dt = NowNs() - t0;
    if (dt > s->max_submit_ns) s->max_submit_ns = dt;

    slot->idle_frames = 0;
    s->bytes_written += chunk_bytes;
    s->frames_written += frames;
    ++s->write_count;
}

// Sends one idle packet. In the DoP domains the fill is the two-frame pattern, read from a persistent offset that
// advances by every byte sent; the audio's marker phase is not touched. Idle bytes count only when accepted.
void SubmitIdle(uac_stream* s, IdleKind kind) {
    const int bpf = s->cfg.frame_bytes;
    const int length = s->sizer.Next(s->fb.trusted, s->fb.smoothed_hz);
    const int frames = length / bpf;

    switch (kind) {
        case IdleKind::kSeek:
            s->seek_silence_frames += frames;
            break;
        case IdleKind::kGraceful:
            s->graceful_drain_silence_frames += frames;
            break;
        case IdleKind::kPause:
            s->pause_silence_frames += frames;
            break;
        case IdleKind::kUnderrun:
            ++s->underrun_events;
            s->underrun_silence_frames += frames;
            break;
    }

    IsoSlot* slot = FreeSlot(s);
    const int lengths[1] = {length};
    PrepareSlot(slot, 1, lengths, length);
    slot->idle_frames = frames;
    if (!s->idle_pattern.empty()) {
        const int pattern_len = static_cast<int>(s->idle_pattern.size());
        for (int i = 0; i < length; ++i) {
            slot->buffer[i] = s->idle_pattern[static_cast<size_t>(s->idle_offset)];
            s->idle_offset = (s->idle_offset + 1) % pattern_len;
        }
    } else {
        std::memset(slot->buffer, s->derived.idle_byte, static_cast<size_t>(length));
    }

    const long long t0 = NowNs();
    const bool accepted = SubmitIso(s, slot);
    const long long dt = NowNs() - t0;
    if (dt > s->max_submit_ns) s->max_submit_ns = dt;
    if (accepted) {
        s->bytes_written += length;
        s->frames_written += frames;
        ++s->write_count;
    }
}

// Holds the worker back until the source has 50 ms of audio at the nominal rate; stop ends the wait.
void WaitForStartupFill(uac_stream* s) {
    const long long per_ms = (static_cast<long long>(s->cfg.sample_rate_hz) * s->cfg.frame_bytes + 999) / 1000;
    const long long gate_bytes = kStartupGateMs * per_ms;
    while (!s->stop_requested.load()) {
        if (AvailableBytes(s) >= gate_bytes) return;
        SleepUs(s, kGatePollUs);
    }
}

void WorkerMain(uac_stream* s) {
    const int bpf = s->cfg.frame_bytes;
    s->worker_id.store(std::this_thread::get_id());
    if (s->sys.thread_id != nullptr) {
        const int tid = s->sys.thread_id(s->sys.user);
        if (s->sys.set_priority != nullptr) s->sys.set_priority(s->sys.user, tid, kWorkerPriority);
        s->worker_tid.store(tid);
    }

    WaitForStartupFill(s);
    const long long low_water_bytes =
        kLowWaterMs * ((static_cast<long long>(s->cfg.sample_rate_hz) * s->cfg.frame_bytes + 999) / 1000);

    while (!s->stop_requested.load()) {
        std::unique_lock<std::mutex> lock(s->mu);

        const long long reap_start = NowNs();
        ReapAll(s);
        SubmitPendingFeedback(s);
        const long long reap_ns = NowNs() - reap_start;
        s->total_reap_ns += reap_ns;
        if (reap_ns > s->max_reap_ns) s->max_reap_ns = reap_ns;

        if (s->in_flight >= s->derived.queue_depth || s->inflight_bytes >= s->derived.max_inflight_bytes) {
            ++s->backpressure;
            lock.unlock();
            SleepUs(s, kIdleSleepUs);
            continue;
        }

        const long long fill = AvailableBytes(s);
        const bool paused = s->paused.load(std::memory_order_acquire);
        const bool graceful = s->graceful_active.load();
        // After a flush the worker sends silence until the source holds more than the low water again.
        bool seeking = s->seek_active.load(std::memory_order_acquire);
        if (seeking && fill > low_water_bytes) {
            s->seek_active.store(false, std::memory_order_release);
            seeking = false;
        }
        if (fill >= bpf && !paused && !seeking) {
            int lengths[kPacketsPerUrb];
            int num_packets = 0;
            int chunk_bytes = 0;
            while (num_packets < kPacketsPerUrb) {
                int length = s->sizer.Next(s->fb.trusted, s->fb.smoothed_hz);
                if (s->sizer.last_was_clamped && !s->clamp_logged) {
                    s->clamp_logged = true;
                    Log(s, 1, "packet cut to the endpoint maximum of %d bytes", s->cfg.bytes_per_interval);
                }
                const long long avail = AvailableBytes(s) - chunk_bytes;
                if (length > avail) length = static_cast<int>((avail / bpf) * bpf);
                if (length <= 0) break;
                lengths[num_packets++] = length;
                chunk_bytes += length;
            }
            if (num_packets > 0 && chunk_bytes > 0) SubmitData(s, num_packets, lengths, chunk_bytes);
        } else {
            SubmitIdle(s, seeking ? IdleKind::kSeek
                          : graceful ? IdleKind::kGraceful
                          : paused   ? IdleKind::kPause
                                     : IdleKind::kUnderrun);
        }

        lock.unlock();
        if (fill < bpf) SleepUs(s, kIdleSleepUs);  // an empty source waits one microframe
    }
}

// ---------------------------------------------------------------------------------------------------------
// Close
// ---------------------------------------------------------------------------------------------------------

void StopWorker(uac_stream* s) {
    if (!s->worker.joinable()) return;
    s->stop_requested.store(true);
    s->worker.join();
    s->worker_id.store(std::thread::id());
    s->worker_tid.store(-1);
}

// Asks the worker for an idle tail and waits, in counted 1 ms parks, until 10 ms of idle frames have been reaped or
// 50 ms have passed. Called without the lock. Audio the source still holds keeps flowing; the tail follows it. A
// worker still held at the startup gate sends nothing, so the wait runs to its cap.
void RunGracefulDrain(uac_stream* s) {
    const long long target_frames = static_cast<long long>(s->cfg.sample_rate_hz / 1000) * kGracefulDrainMs;
    {
        std::lock_guard<std::mutex> lock(s->mu);
        s->graceful_reaped_frames = 0;
        s->graceful_active.store(true);
    }
    for (int waited_ms = 0; waited_ms < kGracefulWaitMs; ++waited_ms) {
        {
            std::lock_guard<std::mutex> lock(s->mu);
            if (s->graceful_reaped_frames >= target_frames) return;
        }
        SleepUs(s, kReapWaitStepUs);
    }
}

// The next idle byte carries the marker that follows the last audio frame (DoP only).
void RealignIdleOffset(uac_stream* s) {
    s->idle_offset = (!s->marker_even && !s->idle_pattern.empty()) ? s->cfg.frame_bytes : 0;
}

// The lock is held and the worker is joined.
void TearDownDevice(uac_stream* s) {
    if (s->fd >= 0) {
        // Alternate 0 first: on a conforming kernel it kills every in-flight URB on the interface and returns
        // them to the completion queue, so the reaps below can free them.
        SetAlt(s, s->cfg.interface_number, 0);
        CancelInFlight(s);

        // Dequeue whatever else completed (feedback, late data) so the kernel holds no completion
        // that names a feedback slot before it is released.
        usbdevfs_urb* reaped = nullptr;
        while (Ioctl(s, USBDEVFS_REAPURBNDELAY, &reaped) == 0 && reaped != nullptr) {
            Dispatch(s, reaped, ReapMode::kQuiesceUncounted);
            reaped = nullptr;
        }
        DiscardUnreapedFeedback(s);
        SleepUs(s, kAltSettleMs * 1000);
        s->sys.close(s->sys.user, s->fd);
        s->fd = -1;
    }
    const int abandoned = ReleaseSlots(s);
    if (abandoned > 0) Log(s, 1, "abandoned %d URB slots the kernel did not return", abandoned);
    // A feedback slot the kernel still holds keeps the feedback reported active.
    bool retained = false;
    for (const FeedbackSlot& f : s->fslots) retained = retained || f.submitted;
    s->fb_active = retained;
}

}  // namespace

// ---------------------------------------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------------------------------------

extern "C" {

int uac_last_open_errno(void) { return g_last_open_errno; }
int uac_last_open_attempts(void) { return g_last_open_attempts; }
int uac_last_open_timeout_seen(void) { return g_last_open_timeout_seen; }

uac_status uac_stream_open_sys(const uac_stream_config* config, int usbfs_fd, const uac_sys_ops* sys,
                               uac_stream** out) {
    if (out == nullptr) return UAC_ERR_CONFIG;
    *out = nullptr;
    if (sys == nullptr || sys->ioctl == nullptr || sys->dup == nullptr || sys->close == nullptr) {
        return UAC_ERR_CONFIG;
    }
    if (config == nullptr || usbfs_fd < 0 || ValidateConfig(*config) != nullptr) return UAC_ERR_CONFIG;

    auto* s = new (std::nothrow) uac_stream();
    if (s == nullptr) return UAC_ERR_ALLOC;
    s->cfg = *config;
    Normalize(&s->cfg);
    s->sys = *sys;
    s->derived = Derive(s->cfg);

    s->fd = s->sys.dup(s->sys.user, usbfs_fd);
    if (s->fd < 0) {
        delete s;
        return UAC_ERR_DUP;
    }

    // Alternate 0 first. This is a real wire SET_INTERFACE(alt 0): the kernel does not short-circuit a repeat
    // of the current setting. A refusal is logged and the select goes on.
    bool bounce_timed_out = false;
    {
        const int err = SetAlt(s, s->cfg.interface_number, 0);
        if (err != 0) {
            Log(s, 1, "alternate-0 request refused: errno=%d; selecting the alternate anyway", err);
            if (err == ETIMEDOUT) bounce_timed_out = true;
        }
        SleepUs(s, kAltSettleMs * 1000);
    }

    const SetInterfaceRetryResult selected = RunSetInterfaceWithRetry(
        kSetInterfaceAttempts,
        [&]() -> int { return SetAlt(s, s->cfg.interface_number, s->cfg.alt_setting); },
        [&](int us) { SleepUs(s, us); }, bounce_timed_out);
    if (!selected.ok) {
        g_last_open_errno = selected.last_errno;
        g_last_open_attempts = selected.attempts;
        g_last_open_timeout_seen = selected.timeout_seen ? 1 : 0;
        Log(s, 2, "alternate select failed: errno=%d attempts=%d%s", selected.last_errno, selected.attempts,
            selected.timeout_seen ? " (a timeout was seen)" : "");
        s->sys.close(s->sys.user, s->fd);
        delete s;
        return UAC_ERR_SET_INTERFACE;
    }

    SleepUs(s, kPostSelectDelayMs * 1000);

    s->sizer.sample_rate_hz = s->cfg.sample_rate_hz;
    s->sizer.packet_rate_hz = s->cfg.packet_rate_hz;
    s->sizer.bytes_per_frame = s->cfg.frame_bytes;
    s->sizer.max_packet_bytes = s->cfg.bytes_per_interval;
    s->fb.Reset();
    if (s->derived.feedback_active && s->derived.feedback_discovery) s->fb.Arm();

    bool allocated = true;
    try {
        if (s->derived.dop) {
            s->idle_pattern.resize(static_cast<size_t>(2 * s->cfg.frame_bytes));
            BuildDopIdlePattern(s->cfg.channels, s->derived.idle_byte, s->idle_pattern.data());
            const size_t max_frames = static_cast<size_t>(kPacketsPerUrb) *
                                      static_cast<size_t>(s->cfg.bytes_per_interval) /
                                      static_cast<size_t>(s->cfg.frame_bytes);
            s->raw_scratch.resize(max_frames * 2 * static_cast<size_t>(s->cfg.channels));
        }
        allocated = AllocateSlots(s);
    } catch (const std::bad_alloc&) {
        allocated = false;
    }

    if (!allocated) {
        SetAlt(s, s->cfg.interface_number, 0);
        s->sys.close(s->sys.user, s->fd);
        s->fd = -1;
        ReleaseSlots(s);
        delete s;
        return UAC_ERR_ALLOC;
    }

    *out = s;
    return UAC_OK;
}

uac_status uac_stream_start(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s) || s->state != State::kOpen) return UAC_ERR_STATE;
    {
        std::lock_guard<std::mutex> lock(s->mu);
        SubmitPendingFeedback(s);
    }
    try {
        s->worker = std::thread(WorkerMain, s);
    } catch (...) {
        return UAC_ERR_THREAD;
    }
    // Give the worker a moment to publish its thread id, so the caller can elevate it right after start.
    if (s->sys.thread_id != nullptr) {
        for (int i = 0; i < 500 && s->worker_tid.load() < 0; ++i) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
    }
    s->state = State::kRunning;
    return UAC_OK;
}

int uac_stream_worker_tid(const uac_stream* s) { return s == nullptr ? -1 : s->worker_tid.load(); }

uac_status uac_stream_pause(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    s->paused.store(true, std::memory_order_release);  // before the lock: the worker stops pulling at once
    std::lock_guard<std::mutex> lock(s->mu);
    const bool drained = DrainInFlight(s);
    RealignIdleOffset(s);
    return drained ? UAC_OK : UAC_ERR_DRAIN;
}

uac_status uac_stream_flush(uac_stream* s, uac_flush_fn flush, void* user) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    s->seek_active.store(true, std::memory_order_release);  // before the lock: the worker sends silence at once
    std::lock_guard<std::mutex> lock(s->mu);
    if (flush != nullptr) flush(user);
    s->sizer.SeedAccumulatorFromRemainder();
    const bool drained = DrainInFlight(s);
    RealignIdleOffset(s);  // with the marker of the last audio frame, before the caller sets the new one
    return drained ? UAC_OK : UAC_ERR_DRAIN;
}

uac_status uac_stream_set_dop_marker(uac_stream* s, int even) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    std::lock_guard<std::mutex> lock(s->mu);
    s->marker_even = (even != 0);
    return UAC_OK;
}

uac_status uac_stream_resume(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    s->paused.store(false, std::memory_order_release);
    return UAC_OK;
}

uac_status uac_stream_stop(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s)) return UAC_ERR_STATE;
    if (s->state == State::kClosed || s->state == State::kStopped) return UAC_OK;
    if (s->state == State::kOpen) {  // never started: stopping still ends streaming
        s->state = State::kStopped;
        return UAC_OK;
    }
    RunGracefulDrain(s);
    StopWorker(s);
    std::lock_guard<std::mutex> lock(s->mu);
    const bool drained = DrainInFlight(s);
    s->state = State::kStopped;
    return drained ? UAC_OK : UAC_ERR_DRAIN;
}

void uac_stream_close(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return;
    StopWorker(s);
    std::lock_guard<std::mutex> lock(s->mu);
    TearDownDevice(s);
    s->state = State::kClosed;
}

void uac_stream_free(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s)) return;
    uac_stream_close(s);
    delete s;
}

uac_status uac_stream_get_counters(const uac_stream* s, struct uac_stream_counters* out) {
    if (s == nullptr || out == nullptr || out->struct_size != sizeof(*out)) return UAC_ERR_CONFIG;
    if (OnWorkerThread(s)) return UAC_ERR_STATE;
    std::memset(out, 0, sizeof(*out));
    out->struct_size = sizeof(*out);
    std::lock_guard<std::mutex> lock(s->mu);
    out->last_packet_bytes = s->sizer.last_packet_bytes;
    out->bytes_written = s->bytes_written;
    out->frames_written = s->frames_written;
    out->write_count = s->write_count;
    out->feedback_submitted = s->fb_submitted;
    out->feedback_reaped = s->fb_reaped;
    out->feedback_anomalies = s->fb.anomalies;
    out->feedback_active = s->fb_active ? 1 : 0;
    out->feedback_last_errno = s->fb_last_errno;
    out->feedback_rate_q16 = s->fb.rate_q16;
    out->feedback_empty_reaps = s->fb.empty_reaps;
    out->underrun_events = s->underrun_events;
    out->underrun_silence_frames = s->underrun_silence_frames;
    out->pause_silence_frames = s->pause_silence_frames;
    out->seek_silence_frames = s->seek_silence_frames;
    out->graceful_drain_silence_frames = s->graceful_drain_silence_frames;
    out->max_reap_ns = s->max_reap_ns;
    out->max_submit_ns = s->max_submit_ns;
    out->total_reap_ns = s->total_reap_ns;
    out->backpressure_events = s->backpressure;
    out->feedback_trusted = s->fb.trusted ? 1 : 0;
    out->feedback_convergence = s->fb.convergence_count;
    if (s->cfg.sample_rate_hz > 0 && s->fb.trusted) {
        out->feedback_deviation_ppm = static_cast<int64_t>((s->fb.smoothed_hz - s->cfg.sample_rate_hz) /
                                                           static_cast<double>(s->cfg.sample_rate_hz) * 1e6);
    }
    out->drain_timeouts = s->drain_timeouts;
    out->iso_frame_errors = s->iso_frame_errors;
    out->feedback_width_arrived = s->fb.width_arrived;
    out->feedback_shift = s->fb.shift;
    out->feedback_discovery = static_cast<int>(s->fb.discovery);
    out->packet_clamps = s->sizer.clamp_count;
    out->submit_failures = s->submit_failures;
    out->device_lost = s->device_lost ? 1 : 0;
    out->last_submit_errno = s->last_submit_errno;
    return UAC_OK;
}

}  // extern "C"
