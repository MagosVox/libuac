// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * stream.cpp -- the usbdevfs isochronous OUT stream: open, worker, drain, close.
 *
 * The only file that includes <linux/usbdevice_fs.h>. Every operating-system call goes through uac_sys_ops
 * (ioctl, dup, close, sleep, thread id, priority, allocation, thread start), returning 0 or a negative errno.
 * Time comes from std::chrono.
 *
 * Locking. One mutex guards the stream state. The worker holds it for one iteration at a time, and pause, stop,
 * close, flush and get_counters take it. The log hook is called with it held, except during open, before the
 * stream is shared. The pause state, the write-side DoP marker, the tail request and the four readouts are
 * atomics, read and written without the lock. The process-wide list of retained URBs has its own mutex, taken
 * only inside the stream lock or before the stream is shared.
 *
 * Memory the kernel may still hold. A submitted URB is referenced by the kernel until it completes, and the
 * completion writes into the URB the caller passed. So a slot is freed only after its URB was reaped. At close,
 * an OUT slot whose URB was never reaped moves, with its buffer, to a process-wide list. It is freed only when a
 * stream reaps it on the same open file description, and never once that connection has closed (only a new process
 * clears it). Until then it counts toward every stream's queue depth in the process and is waited on by the drains,
 * and a stream that reaps one has its readouts and counters skewed by that URB. A feedback or capture slot never
 * reaped is left allocated and never freed.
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

bool TailComplete(const uac_stream* s);

constexpr int kSubmitRetryMax = 5;          // attempts per URB when the kernel answers EBUSY
constexpr int kSubmitRetryDelayUs = 2000;
constexpr int kReapWaitStepUs = 1000;
constexpr int kBlockingReapMs = 100;        // wait (counted 1 ms sleeps) for one completion while draining
constexpr int kDrainDiscardReapMs = 50;     // wait (counted 1 ms sleeps) after discarding
constexpr int kCancelReapMs = 200;          // wait (counted 1 ms sleeps) for discarded URBs at close
constexpr int kIdleSleepUs = 125;           // one high-speed microframe
constexpr int kGatePollUs = 1000;           // startup-gate poll interval
constexpr int kWorkerPriority = -19;        // requested nice value of the worker (the result is not checked)

// The cause reported in answering_cause.
constexpr int kAnsweringOff = 0;            // not asked for, or not armed
constexpr int kAnsweringArmed = 1;          // following the capture stream
constexpr int kAnsweringAltRefused = 2;     // capture description incomplete, or the alternate select was refused
constexpr int kAnsweringAllocFailed = 3;    // the capture slots could not be allocated
constexpr int kAnsweringSubmitRefused = 4;  // a capture submit was refused: the following ended for this open

thread_local int g_last_open_errno = 0;
thread_local int g_last_open_attempts = 0;
thread_local int g_last_open_timeout_seen = 0;

struct IsoSlot {
    usbdevfs_urb* urb = nullptr;
    unsigned char* buffer = nullptr;
    int expected_length = 0;
    int idle_frames = 0;    // frames of idle fill the URB carries; 0 for audio
    int source_bytes = 0;   // bytes of source audio the URB carries; 0 for idle fill
    bool in_flight = false;
};

// An explicit feedback slot (one packet, kFeedbackBufferBytes) or a capture slot (a window of packets).
struct FeedbackSlot {
    usbdevfs_urb* urb = nullptr;
    unsigned char* buffer = nullptr;
    int packets = 1;
    bool capture = false;
    bool submitted = false;
};

// An OUT slot the kernel had not returned when its stream closed. Self-contained: no pointer into the stream.
struct RetainedOut {
    usbdevfs_urb* urb;
    unsigned char* buffer;
    int expected_length;
    int source_bytes;
    int idle_frames;
};

// The library's only process-wide state, held here by ruling: OUT URBs the kernel had not returned when their stream
// closed. Entries are reachable only through a reap on the same connection (open file description) and are never
// freed once that connection has closed, so a wedge is cleared only by a new process. While entries remain they
// count toward every stream's queue depth, in the whole process, and a stream whose own slots plus the retained
// ones reach the depth sends nothing. A stream that reaps one has its readouts and counters skewed by that URB
// (they may read negative).
std::mutex g_retained_mu;
std::vector<RetainedOut> g_retained;
std::atomic<int> g_retained_count{0};

static_assert(std::atomic<long long>::is_always_lock_free, "the readouts are read without a lock");
static_assert(std::atomic<int>::is_always_lock_free, "the readouts are read without a lock");

enum class State { kOpen, kRunning, kStopped, kClosed };
enum class ReapMode { kService, kQuiesce, kQuiesceUncounted };
// Why an idle URB is sent, in the order the worker decides: a seek, a tail, the pause state, else an underrun.
enum class IdleKind { kSeek, kGraceful, kPause, kUnderrun };

}  // namespace

struct uac_stream {
    uac_stream_config cfg;
    uac_sys_ops sys;
    Derived derived;
    int fd = -1;
    std::atomic<State> state{State::kOpen};

    mutable std::mutex mu;
    std::thread worker;
    std::atomic<std::thread::id> worker_id{std::thread::id()};
    std::atomic<bool> stop_requested{false};
    std::atomic<int> worker_tid{-1};
    std::atomic<bool> paused{false};           // the drain is paused: no audio is pulled
    std::atomic<bool> pause_state{false};      // idle fill is counted as pause silence rather than underrun
    std::atomic<bool> seek_active{false};      // a flush ran and the source has not refilled past the low water
    std::atomic<bool> graceful_active{false};  // an idle tail was asked for
    std::atomic<long long> graceful_reaped_frames{0};  // idle frames reaped since the tail was asked for

    // URB slots. The counts are atomics so the readouts need no lock.
    std::vector<IsoSlot> slots;
    int own_in_flight = 0;                  // this stream's slots the kernel holds: what the loops and the queue depth test
    std::atomic<int> in_flight{0};          // the readout of URBs queued; a retained URB reaped here skews it by one
    std::atomic<long long> inflight_bytes{0};
    std::atomic<long long> inflight_source_bytes{0};
    std::atomic<long long> completed_source_bytes{0};
    FeedbackSlot fslots[kFeedbackSlots];
    bool fb_active = false;

    // Answering.
    bool answering_mode = false;      // following the capture stream
    bool answering_started = false;   // a full capture window has been seen; samples are taken from then on
    int capture_interface = -1;       // >= 0 while the capture alternate is held (alternate 0 is owed at close)
    int answering_cause = kAnsweringOff;

    PacketSizer sizer;
    FeedbackTracker fb;

    // DoP.
    std::atomic<bool> dop_marker_even{true};  // the write-side marker: phase of the next frame to be packed
    std::vector<uint8_t> idle_pattern;        // idle fill tiled in order; two frames in the DoP domains, else empty
    int idle_offset = 0;                      // where in idle_pattern the next idle byte comes from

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

void* Alloc(const uac_stream* s, size_t bytes) {
    return s->sys.alloc != nullptr ? s->sys.alloc(s->sys.user, bytes) : std::calloc(1, bytes);
}

usbdevfs_urb* NewUrb(const uac_stream* s, int packets, int endpoint, unsigned char* buffer) {
    const size_t size = sizeof(usbdevfs_urb) + static_cast<size_t>(packets) * sizeof(usbdevfs_iso_packet_desc);
    auto* urb = static_cast<usbdevfs_urb*>(Alloc(s, size));
    if (urb == nullptr) return nullptr;
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<unsigned char>(endpoint);
    // Without ISO_ASAP the kernel wants a valid start_frame; a zero start_frame is long past and the
    // controller drops the URB silently.
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->buffer = buffer;
    return urb;
}

// Allocates the OUT slots and, when the endpoint has an explicit feedback endpoint, the feedback slots.
bool AllocateSlots(uac_stream* s) {
    const size_t data_buffer_bytes =
        static_cast<size_t>(kPacketsPerUrb) * static_cast<size_t>(s->cfg.bytes_per_interval);
    s->slots.resize(static_cast<size_t>(s->derived.queue_depth));
    for (IsoSlot& slot : s->slots) {
        slot.buffer = static_cast<unsigned char*>(Alloc(s, data_buffer_bytes));
        if (slot.buffer == nullptr) return false;
        slot.urb = NewUrb(s, kPacketsPerUrb, s->cfg.endpoint_address, slot.buffer);
        if (slot.urb == nullptr) return false;
    }
    if (s->derived.feedback_active) {
        for (FeedbackSlot& f : s->fslots) {
            f.buffer = static_cast<unsigned char*>(Alloc(s, kFeedbackBufferBytes));
            if (f.buffer == nullptr) return false;
            f.urb = NewUrb(s, 1, s->cfg.feedback_endpoint_address, f.buffer);
            if (f.urb == nullptr) return false;
            f.urb->buffer_length = s->derived.feedback_packet_bytes;
            f.urb->number_of_packets = 1;
            f.urb->iso_frame_desc[0].length = static_cast<unsigned int>(s->derived.feedback_packet_bytes);
        }
        s->fb_active = true;
    }
    return true;
}

// Frees the feedback or capture slots before any of them was submitted.
void FreeFeedbackSlots(uac_stream* s) {
    for (FeedbackSlot& f : s->fslots) {
        std::free(f.urb);
        std::free(f.buffer);
        f.urb = nullptr;
        f.buffer = nullptr;
        f.capture = false;
        f.packets = 1;
    }
}

// Allocates the capture slots: one URB of kCaptureWindowMs of packets each, a buffer of the capture alternate's
// packet size per packet, one descriptor per packet. A failure frees what was allocated and touches nothing else.
bool AllocateCaptureSlots(uac_stream* s) {
    const int packets = CapturePacketsPerUrb(s->cfg.packet_rate_hz);
    const size_t buffer_bytes =
        static_cast<size_t>(packets) * static_cast<size_t>(s->cfg.capture_max_packet_size);
    for (FeedbackSlot& f : s->fslots) {
        f.buffer = static_cast<unsigned char*>(Alloc(s, buffer_bytes));
        f.urb = f.buffer == nullptr ? nullptr : NewUrb(s, packets, s->cfg.capture_endpoint_address, f.buffer);
        if (f.urb == nullptr) {
            FreeFeedbackSlots(s);
            return false;
        }
        f.capture = true;
        f.packets = packets;
        f.urb->buffer_length = static_cast<int>(buffer_bytes);
        f.urb->number_of_packets = packets;
        for (int p = 0; p < packets; ++p) {
            f.urb->iso_frame_desc[p].length = static_cast<unsigned int>(s->cfg.capture_max_packet_size);
        }
    }
    return true;
}

// Moves an OUT slot the kernel still holds to the process-wide list.
void RetainOut(const IsoSlot& slot) {
    std::lock_guard<std::mutex> lock(g_retained_mu);
    g_retained.push_back({slot.urb, slot.buffer, slot.expected_length, slot.source_bytes, slot.idle_frames});
    g_retained_count.store(static_cast<int>(g_retained.size()));
}

bool IsRetained(const usbdevfs_urb* urb) {
    std::lock_guard<std::mutex> lock(g_retained_mu);
    for (const RetainedOut& r : g_retained) {
        if (r.urb == urb) return true;
    }
    return false;
}

bool TakeRetained(const usbdevfs_urb* urb, RetainedOut* out) {
    std::lock_guard<std::mutex> lock(g_retained_mu);
    for (size_t i = 0; i < g_retained.size(); ++i) {
        if (g_retained[i].urb != urb) continue;
        *out = g_retained[i];
        g_retained.erase(g_retained.begin() + static_cast<std::ptrdiff_t>(i));
        g_retained_count.store(static_cast<int>(g_retained.size()));
        return true;
    }
    return false;
}

// Frees every slot whose URB is not held by the kernel. An OUT slot the kernel still holds is retained, and a
// feedback or capture slot it still holds is left allocated. Returns the number not freed.
int ReleaseSlots(uac_stream* s) {
    int held = 0;
    for (IsoSlot& slot : s->slots) {
        if (slot.in_flight) {
            ++held;
            RetainOut(slot);
            continue;
        }
        std::free(slot.urb);
        std::free(slot.buffer);
        slot.urb = nullptr;
        slot.buffer = nullptr;
    }
    s->slots.clear();
    for (FeedbackSlot& f : s->fslots) {
        if (f.submitted) {
            ++held;
            continue;
        }
        std::free(f.urb);
        std::free(f.buffer);
        f.urb = nullptr;
        f.buffer = nullptr;
    }
    return held;
}

IsoSlot* FreeSlot(uac_stream* s) {
    for (IsoSlot& slot : s->slots) {
        if (!slot.in_flight) return &slot;
    }
    return nullptr;
}

// Stamps everything the URB's accounting reads before it is submitted, so a pooled slot never carries a stale
// value into the counters.
void PrepareSlot(IsoSlot* slot, int packets, const int* lengths, int total, int source_bytes, int idle_frames) {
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
    slot->source_bytes = source_bytes;
    slot->idle_frames = idle_frames;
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
            ++s->own_in_flight;
            ++s->in_flight;
            s->inflight_bytes += slot->expected_length;
            s->inflight_source_bytes += slot->source_bytes;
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

// Ends the following of the capture stream for the rest of this open: nothing is resubmitted or sampled
// afterwards, trust and smoothing are cleared (the counters kept) and the sizer reads the nominal rate again.
// The capture alternate stays selected until close.
void DisarmAnswering(uac_stream* s, int cause) {
    if (!s->answering_mode) return;
    s->answering_mode = false;
    s->answering_cause = cause;
    s->fb.ResetTrust();
    s->sizer.accumulator = 0.0;
    Log(s, 1, "capture following ended (cause %d); sizing returns to the nominal rate", cause);
}

// Submits every feedback or capture URB that is not in flight. A refusal is remembered and logged, and the next
// worker iteration tries again; a refused capture submit instead ends the following and the sweep with it. A
// capture slot is not submitted once the following has ended.
void SubmitPendingFeedback(uac_stream* s) {
    if (!s->fb_active) return;
    for (int i = 0; i < kFeedbackSlots; ++i) {
        FeedbackSlot& f = s->fslots[i];
        if (f.submitted) continue;
        if (f.capture && !s->answering_mode) continue;
        const int r = Ioctl(s, USBDEVFS_SUBMITURB, f.urb);
        if (r == 0) {
            f.submitted = true;
            ++s->fb_submitted;
        } else {
            const int err = r < 0 ? -r : EINVAL;
            s->fb_last_errno = err;
            Log(s, 1, "feedback URB[%d] submit refused: errno=%d", i, err);
            if (f.capture) {
                DisarmAnswering(s, kAnsweringSubmitRefused);
                return;
            }
        }
    }
}

// The readout accounting of one reaped OUT URB. A retained slot reaped by a later stream runs it against that
// stream, as a slot of its own would: a wedge skews that stream's readouts and its byte cap by one URB. The
// stream's own slot count, which gates the worker and the drains, is not touched here.
void AccountReapedOut(uac_stream* s, const usbdevfs_urb* reaped, int expected_length, int source_bytes,
                      int idle_frames) {
    s->inflight_bytes -= expected_length;
    s->inflight_source_bytes -= source_bytes;
    s->completed_source_bytes += source_bytes;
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
    if (s->graceful_active.load() && !TailComplete(s) && idle_frames > 0) s->graceful_reaped_frames += idle_frames;
}

void ProcessReapedOut(uac_stream* s, IsoSlot* slot) {
    AccountReapedOut(s, slot->urb, slot->expected_length, slot->source_bytes, slot->idle_frames);
    slot->in_flight = false;
    --s->own_in_flight;
}

// One completed capture URB: judges the window and, from a sample, feeds the rate to the tracker. Trust
// established here reseeds the sizer's accumulator as an explicit sample's does.
void ProcessCaptureWindow(uac_stream* s, const FeedbackSlot* f) {
    CapturePacket packets[kCaptureMaxPacketsPerUrb];
    const int count = f->packets < kCaptureMaxPacketsPerUrb ? f->packets : kCaptureMaxPacketsPerUrb;
    for (int p = 0; p < count; ++p) {
        packets[p].status = f->urb->iso_frame_desc[p].status;
        packets[p].actual = static_cast<int>(f->urb->iso_frame_desc[p].actual_length);
    }
    const CaptureWindowResult w = EvaluateCaptureWindow(packets, count, s->cfg.capture_bytes_per_frame,
                                                        s->cfg.sample_rate_hz, s->cfg.packet_rate_hz,
                                                        s->answering_started);
    const bool was_started = s->answering_started;
    const FeedbackOutcome outcome =
        s->fb.ApplyWindow(w, static_cast<double>(s->cfg.sample_rate_hz), &s->answering_started);
    if (!was_started && s->answering_started) {
        Log(s, 0, "first full capture window (%d packets) %.2f Hz (nominal %d Hz)", count, w.rate_hz,
            s->cfg.sample_rate_hz);
    }
    if (outcome.trust_established) {
        s->sizer.SeedAccumulatorFromRemainder();
        Log(s, 0, "capture rate trusted at %.2f Hz (nominal %d Hz)", s->fb.smoothed_hz, s->cfg.sample_rate_hz);
    }
}

// One reaped capture slot: its sample, then the resubmit. After the following has ended the slot is only reaped.
// The first refused resubmit ends the following.
void ProcessReapedCapture(uac_stream* s, FeedbackSlot* f) {
    if (!s->answering_mode) return;
    ProcessCaptureWindow(s, f);
    const int r = Ioctl(s, USBDEVFS_SUBMITURB, f->urb);
    if (r == 0) {
        f->submitted = true;
        ++s->fb_submitted;
    } else {
        s->fb_last_errno = r < 0 ? -r : EINVAL;
        DisarmAnswering(s, kAnsweringSubmitRefused);
    }
}

void ProcessReapedFeedback(uac_stream* s, FeedbackSlot* f) {
    f->submitted = false;
    ++s->fb_reaped;
    if (f->capture) {
        ProcessReapedCapture(s, f);
        return;
    }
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
    return IsRetained(reaped) ? Owner::kOut : Owner::kUnknown;
}

// Routes one reaped URB to its owner. A feedback URB is resubmitted only in service mode. A URB retained by a
// closed stream is freed here, whichever stream reaps it.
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
    RetainedOut retained;
    if (TakeRetained(reaped, &retained)) {
        AccountReapedOut(s, retained.urb, retained.expected_length, retained.source_bytes, retained.idle_frames);
        std::free(retained.urb);
        std::free(retained.buffer);
        return;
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

// OUT URBs the kernel holds that the drains and the cancel wait on: this stream's own and every retained one.
int OutstandingOut(const uac_stream* s) { return s->own_in_flight + g_retained_count.load(); }

// Discards every retained URB (the discard of an already completed one is refused, and ignored).
void DiscardRetained(uac_stream* s) {
    std::vector<usbdevfs_urb*> urbs;
    {
        std::lock_guard<std::mutex> lock(g_retained_mu);
        for (const RetainedOut& r : g_retained) urbs.push_back(r.urb);
    }
    for (usbdevfs_urb* u : urbs) Ioctl(s, USBDEVFS_DISCARDURB, u);
}

// Reaps after a discard, until nothing is in flight or wait_ms of counted 1 ms sleeps have passed. Quiesce
// mode: feedback is not resubmitted. Retained URBs are waited on with the stream's own.
void ReapAfterDiscard(uac_stream* s, int wait_ms) {
    int elapsed_ms = 0;
    while (OutstandingOut(s) > 0 && elapsed_ms < wait_ms) {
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

// Plays out the queue: waits for each in-flight URB, retained ones included, to complete, then cancels and reaps
// whatever the device did not return. Returns true when none is left, so a retained URB still unreaped makes the
// drain fail. The lock is held.
bool DrainInFlight(uac_stream* s) {
    while (OutstandingOut(s) > 0) {
        if (ReapOneOutBlocking(s, kBlockingReapMs) != ReapResult::kSuccess) break;
    }
    if (OutstandingOut(s) == 0) return true;

    bool device_lost = false;
    for (IsoSlot& slot : s->slots) {
        if (!slot.in_flight) continue;
        const int r = Ioctl(s, USBDEVFS_DISCARDURB, slot.urb);
        if (r < 0 && r != -EINVAL) {
            Log(s, 1, "discard failed: errno=%d", -r);
            if (-r == ENODEV || -r == ESHUTDOWN) device_lost = true;
        }
    }
    DiscardRetained(s);
    ReapAfterDiscard(s, kDrainDiscardReapMs);

    // URBs still held after the discard and the bounded wait mean the kernel did not return them. They are
    // not freed: a late completion would write into freed memory.
    if (OutstandingOut(s) > 0) {
        ++s->drain_timeouts;
        Log(s, 1, "drain left %d URBs un-reaped (%s)", OutstandingOut(s), device_lost ? "device lost" : "kernel did not return them");
        return false;
    }
    return true;
}

// Discards every in-flight URB, then reaps until none is left or 200 counted milliseconds pass.
void CancelInFlight(uac_stream* s) {
    for (IsoSlot& slot : s->slots) {
        if (slot.in_flight) Ioctl(s, USBDEVFS_DISCARDURB, slot.urb);
    }
    DiscardRetained(s);
    ReapAfterDiscard(s, kCancelReapMs);
    if (OutstandingOut(s) > 0) Log(s, 1, "retaining %d un-reaped URB slots after close", OutstandingOut(s));
}

// Discards submitted feedback and capture URBs that were not reaped; they stay held (left allocated at release).
void DiscardUnreapedFeedback(uac_stream* s) {
    for (FeedbackSlot& f : s->fslots) {
        if (f.submitted) Ioctl(s, USBDEVFS_DISCARDURB, f.urb);
    }
}

// Quiesces the capture interface while its alternate is held: discards the submitted capture URBs, then selects
// the capture interface's alternate 0 (the kernel completes the discarded URBs onto the reapable list). Nothing is
// reaped here: the capture slots ride the reaps and the release that follow.
void QuiesceCapture(uac_stream* s) {
    if (s->capture_interface < 0) return;
    for (FeedbackSlot& f : s->fslots) {
        if (f.capture && f.submitted) Ioctl(s, USBDEVFS_DISCARDURB, f.urb);
    }
    SetAlt(s, s->capture_interface, 0);
    s->capture_interface = -1;
}

// ---------------------------------------------------------------------------------------------------------
// Worker
// ---------------------------------------------------------------------------------------------------------

long long AvailableBytes(const uac_stream* s) {
    return static_cast<long long>(s->cfg.available(s->cfg.source_user)) * s->cfg.frame_bytes;
}

// Pulls one data URB from the source and submits it. The bytes are counted after the attempt, accepted or not:
// they have left the source either way. The source holds wire frames in every domain.
void SubmitData(uac_stream* s, int num_packets, const int* lengths, int chunk_bytes) {
    const int bpf = s->cfg.frame_bytes;
    IsoSlot* slot = FreeSlot(s);  // the queue depth was checked by the caller, so one is free
    PrepareSlot(slot, num_packets, lengths, chunk_bytes, chunk_bytes, 0);
    const int frames = chunk_bytes / bpf;
    s->cfg.pull(s->cfg.source_user, slot->buffer, frames);

    const long long t0 = NowNs();
    SubmitIso(s, slot);
    const long long dt = NowNs() - t0;
    if (dt > s->max_submit_ns) s->max_submit_ns = dt;

    s->bytes_written += chunk_bytes;
    s->frames_written += frames;
    ++s->write_count;
}

// Sends one idle packet. Where an idle pattern is set (the DoP domains have one from open) the fill is the
// pattern, tiled from a persistent offset that advances by every byte sent; the write-side marker is not touched.
// Idle bytes count only when accepted.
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
    PrepareSlot(slot, 1, lengths, length, 0, frames);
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

        // URBs retained by closed streams count toward the queue depth, as in-flight ones do.
        if (s->own_in_flight + g_retained_count.load() >= s->derived.queue_depth ||
            s->inflight_bytes >= s->derived.max_inflight_bytes) {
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
                          : s->pause_state.load() ? IdleKind::kPause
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

// Asks the worker for an idle tail: the idle frames reaped from now are counted toward the target.
void RequestTail(uac_stream* s) {
    s->graceful_reaped_frames.store(0);
    s->graceful_active.store(true);
}

bool TailComplete(const uac_stream* s) {
    const long long target_frames = static_cast<long long>(s->cfg.sample_rate_hz / 1000) * kGracefulDrainMs;
    return s->graceful_active.load() && s->graceful_reaped_frames.load() >= target_frames;
}

// Requests the tail and waits, in counted 1 ms parks, until 10 ms of idle frames have been reaped or 50 ms have
// passed. Audio the source still holds keeps flowing; the tail follows it. A worker still held at the startup gate
// sends nothing, so the wait runs to its cap.
void RunGracefulDrain(uac_stream* s) {
    RequestTail(s);
    for (int waited_ms = 0; waited_ms < kGracefulWaitMs; ++waited_ms) {
        if (TailComplete(s)) return;
        SleepUs(s, kReapWaitStepUs);
    }
}

// The next idle byte carries the marker that follows the last frame written to the source (DoP only): the
// write-side marker, so frames written and since flushed or not yet sent count.
void RealignIdleOffset(uac_stream* s) {
    const int bpf = s->cfg.frame_bytes;
    const bool odd_next = !s->dop_marker_even.load();
    s->idle_offset = (odd_next && static_cast<int>(s->idle_pattern.size()) >= 2 * bpf) ? bpf : 0;
}

// Disarms the following and clears its cause, at close and at a failed open's cleanup.
void ResetAnswering(uac_stream* s) {
    s->answering_mode = false;
    s->answering_started = false;
    s->capture_interface = -1;
    s->answering_cause = kAnsweringOff;
}

// Undoes a failed open: the capture interface to alternate 0 first, the feedback URBs discarded, the
// playback interface to alternate 0, the descriptor closed, the slots released. Nothing is reaped and nothing
// settles, so a feedback or capture URB the kernel has not returned stays allocated (the kernel reclaims it when
// the last descriptor closes). The lock is held, or the stream is not yet shared.
void AbortOpen(uac_stream* s) {
    if (s->fd >= 0) {
        QuiesceCapture(s);
        DiscardUnreapedFeedback(s);
        SetAlt(s, s->cfg.interface_number, 0);
        s->sys.close(s->sys.user, s->fd);
        s->fd = -1;
    }
    ReleaseSlots(s);
    bool retained = false;
    for (const FeedbackSlot& f : s->fslots) retained = retained || f.submitted;
    s->fb_active = retained;
    ResetAnswering(s);
}

// The lock is held and the worker is joined.
void TearDownDevice(uac_stream* s) {
    if (s->fd >= 0) {
        // Alternate 0 first: on a conforming kernel it kills every in-flight URB on the interface and returns
        // them to the completion queue, so the reaps below can free them.
        SetAlt(s, s->cfg.interface_number, 0);
        // The capture interface has its own alternate 0, and its URBs are returned the same way.
        QuiesceCapture(s);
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
    const int held = ReleaseSlots(s);
    if (held > 0) Log(s, 1, "%d URB slots the kernel did not return were left allocated or retained", held);
    // A feedback slot the kernel still holds keeps the feedback reported active.
    bool retained = false;
    for (const FeedbackSlot& f : s->fslots) retained = retained || f.submitted;
    s->fb_active = retained;
    ResetAnswering(s);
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

    // Alternate 0 first, when asked for. This is a real wire SET_INTERFACE(alt 0): the kernel does not
    // short-circuit a repeat of the current setting. A refusal is logged and the select goes on.
    bool bounce_timed_out = false;
    if (s->cfg.force_alt0_bounce != 0) {
        const int err = SetAlt(s, s->cfg.interface_number, 0);
        if (err != 0) {
            Log(s, 1, "alternate-0 request refused: errno=%d; selecting the alternate anyway", err);
            if (err == ETIMEDOUT) bounce_timed_out = true;
        }
        SleepUs(s, kAltSettleMs * 1000);
    }

    const SetInterfaceRetryResult selected = RunSetInterfaceWithRetry(
        s->cfg.set_interface_attempts,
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

    // Answering: the capture slots are allocated before the capture alternate is selected, so an allocation
    // failure touches nothing on the device. The select is one attempt, with no retry and no write of the open
    // errno; a refusal only leaves the following off, and answering_cause says why.
    if (s->cfg.answering_permitted == 1) {
        if (!AnsweringGeometryComplete(s->cfg)) {
            s->answering_cause = kAnsweringAltRefused;
            Log(s, 1, "capture description incomplete or out of range; not following the capture stream");
        } else if (!AllocateCaptureSlots(s)) {
            s->answering_cause = kAnsweringAllocFailed;
            Log(s, 1, "capture slot allocation failed; not following the capture stream");
        } else {
            const int err = SetAlt(s, s->cfg.capture_interface_number, s->cfg.capture_alt_setting);
            if (err == 0) {
                s->capture_interface = s->cfg.capture_interface_number;
                s->answering_mode = true;
                s->answering_cause = kAnsweringArmed;
                s->fb_active = true;
            } else {
                FreeFeedbackSlots(s);
                s->answering_cause = kAnsweringAltRefused;
                Log(s, 1, "capture alternate select refused: errno=%d; not following the capture stream", err);
                if (err != EINVAL) {
                    // The device may have half-applied the select (a timeout): one best-effort alternate 0,
                    // its result ignored.
                    SetAlt(s, s->cfg.capture_interface_number, 0);
                }
            }
        }
    }

    // The dwell is in 64-bit milliseconds, slept in chunks the int microsecond argument holds, so any int is defined.
    for (long long remaining_ms = s->cfg.post_select_delay_ms; remaining_ms > 0;) {
        const long long chunk_ms = remaining_ms < 2000000 ? remaining_ms : 2000000;
        SleepUs(s, static_cast<int>(chunk_ms * 1000));
        remaining_ms -= chunk_ms;
    }

    s->sizer.sample_rate_hz = s->cfg.sample_rate_hz;
    s->sizer.packet_rate_hz = s->cfg.packet_rate_hz;
    s->sizer.bytes_per_frame = s->cfg.frame_bytes;
    s->sizer.max_packet_bytes = s->cfg.bytes_per_interval;
    s->fb.Reset();
    if (s->derived.feedback_active && s->derived.feedback_discovery) s->fb.Arm();
    // The following starts from the nominal rate, so the first window moves the smoothing by the crystal's error
    // alone. Discovery stays inactive: the octave search belongs to explicit samples.
    if (s->answering_mode) s->fb.smoothed_hz = static_cast<double>(s->cfg.sample_rate_hz);

    bool allocated = true;
    try {
        if (s->derived.dop) {
            s->idle_pattern.resize(static_cast<size_t>(2 * s->cfg.frame_bytes));
            BuildDopIdlePattern(s->cfg.channels, s->derived.idle_byte, s->idle_pattern.data());
        }
        allocated = AllocateSlots(s);
    } catch (const std::bad_alloc&) {
        allocated = false;
    }

    if (!allocated) {
        AbortOpen(s);
        delete s;
        return UAC_ERR_ALLOC;
    }

    // The feedback or capture URBs go out now, so their windows complete, unreaped, until the worker runs.
    SubmitPendingFeedback(s);

    *out = s;
    return UAC_OK;
}

uac_status uac_stream_start(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s) || s->state != State::kOpen) return UAC_ERR_STATE;
    bool refused = s->sys.thread_start != nullptr && s->sys.thread_start(s->sys.user) < 0;
    if (!refused) {
        try {
            s->worker = std::thread(WorkerMain, s);
        } catch (...) {
            refused = true;
        }
    }
    if (refused) {
        // Nothing runs: undo the open, so close and free are no-ops from here.
        std::lock_guard<std::mutex> lock(s->mu);
        AbortOpen(s);
        s->state = State::kClosed;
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

uac_status uac_stream_set_pause_state(uac_stream* s, int paused) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    s->pause_state.store(paused != 0, std::memory_order_release);
    return UAC_OK;
}

uac_status uac_stream_flush(uac_stream* s, uac_flush_fn flush, void* user) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    std::lock_guard<std::mutex> lock(s->mu);
    // Raised under the stream lock, immediately before the flush callback. The flush runs under the lock, which the
    // worker holds across a submit. Raised before the lock, the flag could be cleared by a worker iteration before
    // the flush has run.
    s->seek_active.store(true, std::memory_order_release);
    if (flush != nullptr) flush(user);
    s->sizer.SeedAccumulatorFromRemainder();
    const bool drained = DrainInFlight(s);
    RealignIdleOffset(s);  // with the write-side marker: the phase after the last frame packed
    return drained ? UAC_OK : UAC_ERR_DRAIN;
}

int uac_stream_pack_dop(uac_stream* s, const uint8_t* raw, int frames, int reverse_bits, uint8_t* out) {
    if (s == nullptr || !s->derived.dop || s->state == State::kClosed || raw == nullptr || out == nullptr ||
        frames < 0) {
        return -1;
    }
    bool even = s->dop_marker_even.load();
    const int bytes = PackDop(raw, frames, s->cfg.channels, reverse_bits != 0, &even, out);
    s->dop_marker_even.store(even);
    return bytes;
}

uac_status uac_stream_set_dop_marker(uac_stream* s, int even) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    s->dop_marker_even.store(even != 0);
    return UAC_OK;
}

uac_status uac_stream_set_silence_byte(uac_stream* s, int silence_byte) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    std::lock_guard<std::mutex> lock(s->mu);
    s->derived.idle_byte = static_cast<unsigned char>(silence_byte & 0xFF);
    return UAC_OK;
}

uac_status uac_stream_set_silence_pattern(uac_stream* s, const uint8_t* pattern, int length) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    if (length < 0 || (length > 0 && pattern == nullptr)) return UAC_ERR_CONFIG;
    std::lock_guard<std::mutex> lock(s->mu);
    try {
        s->idle_pattern.assign(pattern, pattern + length);
    } catch (const std::bad_alloc&) {
        return UAC_ERR_ALLOC;
    }
    s->idle_offset = 0;
    return UAC_OK;
}

uac_status uac_stream_request_tail(uac_stream* s) {
    if (s == nullptr || OnWorkerThread(s) || s->state == State::kClosed) return UAC_ERR_STATE;
    RequestTail(s);
    return UAC_OK;
}

int uac_stream_tail_complete(const uac_stream* s) { return s != nullptr && TailComplete(s) ? 1 : 0; }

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

int64_t uac_stream_pipeline_bytes(const uac_stream* s) {
    if (s == nullptr || s->paused.load(std::memory_order_acquire)) return 0;
    return s->inflight_bytes.load();
}

int64_t uac_stream_inflight_source_bytes(const uac_stream* s) { return s == nullptr ? 0 : s->inflight_source_bytes.load(); }

int uac_stream_inflight_urbs(const uac_stream* s) { return s == nullptr ? 0 : s->in_flight.load(); }

int64_t uac_stream_completed_source_bytes(const uac_stream* s) { return s == nullptr ? 0 : s->completed_source_bytes.load(); }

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
    out->answering_cause = s->answering_cause;
    return UAC_OK;
}

}  // extern "C"
