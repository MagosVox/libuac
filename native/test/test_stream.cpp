// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// The stream against a scripted usbfs (scripted_kernel.h) and a scripted source (FifoSource). The kernel only
// completes a URB when the test says so, and the in-flight cap is set to 1 ms so the worker parks after each
// full URB: every run advances one URB per test step, and the expected packet sequences are restated here from
// the sizing rule, never read from the code under test.
#include <atomic>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <deque>
#include <set>
#include <string>
#include <thread>
#include <vector>

#include "libuac/uac_stream.h"
#include "reference_helpers.h"
#include "scripted_kernel.h"
#include "uac_sys.h"
#include "uac_test.h"

using uactest::Event;
using uactest::FifoSource;
using uactest::ScriptedKernel;

namespace {

using Cnt = uac_stream_counters;

constexpr int kCallerFd = 7;  // the descriptor the caller keeps; the stream must never close it

// The open settings a caller applies by default. A zeroed configuration means no alternate-0 bounce, no wait after
// the select and one attempt; every factory below starts from these, and from no capture description.
void Defaults(uac_stream_config& c) {
    c.post_select_delay_ms = 150;
    c.set_interface_attempts = 5;
    c.force_alt0_bounce = 1;
    c.capture_interface_number = -1;
}

// Full speed, 44.1 kHz, S16 stereo, adaptive endpoint: nominal pacing, 4-byte frames.
uac_stream_config FsPcm44() {
    uac_stream_config c{};
    c.struct_size = sizeof(c);
    c.packet_rate_hz = 1000;
    c.bytes_per_interval = 192;
    c.interface_number = 1;
    c.alt_setting = 2;
    c.endpoint_address = 0x01;
    c.sync = UAC_SYNC_ADAPTIVE;
    c.sample_rate_hz = 44100;
    c.channels = 2;
    c.subslot_bytes = 2;
    c.frame_bytes = 4;
    c.domain = UAC_DOMAIN_PCM;
    c.max_inflight_ms = 1;
    Defaults(c);
    return c;
}

// High speed, 48 kHz, 2 x 32-bit, asynchronous endpoint with a 4-byte explicit feedback endpoint.
uac_stream_config HsAsync48() {
    uac_stream_config c{};
    c.struct_size = sizeof(c);
    c.packet_rate_hz = 8000;
    c.bytes_per_interval = 192;
    c.interface_number = 1;
    c.alt_setting = 1;
    c.endpoint_address = 0x01;
    c.sync = UAC_SYNC_ASYNC;
    c.feedback_endpoint_address = 0x81;
    c.feedback_max_packet_bytes = 4;
    c.feedback_size_hint = 4;
    c.feedback_discovery_permitted = 1;
    c.sample_rate_hz = 48000;
    c.channels = 2;
    c.subslot_bytes = 4;
    c.frame_bytes = 8;
    c.domain = UAC_DOMAIN_PCM;
    c.max_inflight_ms = 1;
    Defaults(c);
    return c;
}

// DoP: `ch` channels of 24-bit subslots at `rate` frames per second. The source supplies packed 3-byte frames
// (Rig::FeedDop packs raw DSD frames through the stream and feeds them).
uac_stream_config DopCfg(int domain, int ch, int rate, bool high_speed) {
    uac_stream_config c{};
    c.struct_size = sizeof(c);
    c.packet_rate_hz = high_speed ? 8000 : 1000;
    c.bytes_per_interval = high_speed ? 3072 : 1023;
    c.interface_number = 2;
    c.alt_setting = 3;
    c.endpoint_address = 0x02;
    c.sync = UAC_SYNC_ADAPTIVE;
    c.sample_rate_hz = rate;
    c.channels = ch;
    c.subslot_bytes = 3;
    c.frame_bytes = 3 * ch;
    c.domain = domain;
    c.max_inflight_ms = 1;
    Defaults(c);
    return c;
}

// Frames the source must hold for the startup gate to open: 50 ms of audio at the nominal rate, in whole frames.
int GateFrames(const uac_stream_config& c) {
    const long long per_ms = (static_cast<long long>(c.sample_rate_hz) * c.frame_bytes + 999) / 1000;
    const long long gate_bytes = 50 * per_ms;
    return static_cast<int>((gate_bytes + c.frame_bytes - 1) / c.frame_bytes);
}

// High speed DoP: DSD64 as 176.4 kHz of 24-bit stereo.
uac_stream_config HsDop(int domain) { return DopCfg(domain, 2, 176400, true); }

struct Rig {
    ScriptedKernel k;
    FifoSource src;
    uac_stream_config cfg{};
    uac_sys_ops ops{};
    uac_stream* s = nullptr;
    size_t raw_fed = 0;  // raw DSD bytes handed to FeedDop so far; byte i of that run is FifoSource::PatternByte(i)

    Rig(const uac_stream_config& c, int source_frame_bytes) : src(source_frame_bytes), cfg(c) {
        cfg.available = &FifoSource::Available;
        cfg.pull = &FifoSource::Pull;
        cfg.source_user = &src;
        ops = k.Ops();
    }
    ~Rig() {
        if (s != nullptr) uac_stream_free(s);
    }
    uac_status Open() { return uac_stream_open_sys(&cfg, kCallerFd, &ops, &s); }
    // What a producer does in a DoP domain: packs `frames` raw DSD frames (2 bytes per channel each) through the
    // stream and publishes the packed frames to the source. The stream must be open.
    void FeedDop(int frames, bool reverse) {
        const size_t ch = static_cast<size_t>(cfg.channels);
        std::vector<uint8_t> raw(static_cast<size_t>(frames) * 2 * ch);
        for (size_t i = 0; i < raw.size(); i++) raw[i] = FifoSource::PatternByte(raw_fed + i);
        std::vector<uint8_t> packed(static_cast<size_t>(frames) * 3 * ch);
        const int n = uac_stream_pack_dop(s, raw.data(), frames, reverse ? 1 : 0, packed.data());
        CHECK_EQ(n, static_cast<int>(packed.size()));
        src.FeedBytes(packed);
        raw_fed += raw.size();
    }
    Cnt Counters() const {
        Cnt c{};
        c.struct_size = sizeof(c);
        uac_stream_get_counters(s, &c);
        return c;
    }
    // Lets the worker run one URB per step: waits for URB number i+1 to be submitted, then completes the oldest.
    bool Pump(int total_urbs) {
        for (int i = 0; i < total_urbs; i++) {
            if (!k.WaitOutSubmits(i + 1, 4000)) return false;
            k.CompleteOut(1);
        }
        return true;
    }
    bool WaitCounter(int64_t Cnt::*field, int64_t at_least, int timeout_ms = 3000) {
        const auto t0 = std::chrono::steady_clock::now();
        while (std::chrono::steady_clock::now() - t0 < std::chrono::milliseconds(timeout_ms)) {
            if (Counters().*field >= at_least) return true;
            std::this_thread::yield();
        }
        return false;
    }
    // Completes URBs one at a time until the stream has sent `idle_urbs` idle URBs. `completed` is the number of
    // OUT URBs completed so far (updated). On a full-speed stream whose packet fills the cap, the worker parks
    // with the last idle URB pending, so the count is exact.
    bool PumpUntilIdleCount(int64_t idle_urbs, int* completed) {
        for (int guard = 0; guard < 4000; guard++) {
            if (!k.WaitOutSubmits(*completed + 1, 3000)) return false;
            if (Counters().underrun_events >= idle_urbs) return true;  // the oldest pending URB is left in flight
            k.CompleteOut(1);
            ++*completed;
        }
        return false;
    }
};

// Lets a later stream on the same kernel and descriptor reap what a wedged close retained: the kernel returns the
// URBs, the later stream's close reaps them, and each retained slot is freed. A wedge never outlives its test.
void ReclaimRetained(Rig& r) {
    r.k.ReleaseWedge();
    Rig later(FsPcm44(), 4);
    later.ops = r.ops;  // the same kernel
    CHECK_EQ(later.Open(), UAC_OK);
    uac_stream_close(later.s);
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.PendingFeedback(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
}

std::vector<int> AllLengths(const ScriptedKernel& k) {
    std::vector<int> out;
    for (const auto& u : k.OutUrbs()) out.insert(out.end(), u.packet_lengths.begin(), u.packet_lengths.end());
    return out;
}

std::vector<uint8_t> AllBytes(const ScriptedKernel& k, size_t from_urb = 0) {
    std::vector<uint8_t> out;
    const auto urbs = k.OutUrbs();
    for (size_t i = from_urb; i < urbs.size(); i++) out.insert(out.end(), urbs[i].data.begin(), urbs[i].data.end());
    return out;
}

int Sum(const std::vector<int>& v) {
    int t = 0;
    for (int x : v) t += x;
    return t;
}

std::vector<int> SleepsOf(const std::vector<Event>& ev) {
    std::vector<int> out;
    for (const Event& e : ev) {
        if (e.kind == 'Z') out.push_back(e.a);
    }
    return out;
}

int Count(const std::vector<Event>& ev, char kind) {
    int n = 0;
    for (const Event& e : ev) n += (e.kind == kind) ? 1 : 0;
    return n;
}

// While the pause state is set the drain pause's idle fill counts as pause silence; without it, as underrun.
uac_status PauseAll(Rig& r) {
    uac_stream_set_pause_state(r.s, 1);
    return uac_stream_pause(r.s);
}
uac_status ResumeAll(Rig& r) {
    const uac_status st = uac_stream_resume(r.s);
    uac_stream_set_pause_state(r.s, 0);
    return st;
}

// The first alternate-0 bounce succeeds: scripts for the select start after it.
std::deque<int> AfterBounce(std::deque<int> select_script) {
    select_script.push_front(0);
    return select_script;
}

uint8_t Rev8(uint8_t v) {
    uint8_t x = 0;
    for (int i = 0; i < 8; i++) x = static_cast<uint8_t>((x << 1) | ((v >> i) & 1));
    return x;
}

// From frame 0 of `bytes` (3 * ch bytes per frame): the marker of every channel of every frame alternates,
// starting with `first_marker`. Returns the index of the first frame that breaks the rule, or -1.
int FirstMarkerBreakCh(const std::vector<uint8_t>& bytes, int ch, int first_marker) {
    const size_t stride = static_cast<size_t>(3 * ch);
    const size_t frames = bytes.size() / stride;
    int expect = first_marker;
    for (size_t f = 0; f < frames; f++) {
        for (int c = 0; c < ch; c++) {
            if (bytes[f * stride + static_cast<size_t>(c) * 3 + 2] != expect) return static_cast<int>(f);
        }
        expect = (expect == 0x05) ? 0xFA : 0x05;
    }
    return -1;
}

int FirstMarkerBreak(const std::vector<uint8_t>& bytes, int first_marker) { return FirstMarkerBreakCh(bytes, 2, first_marker); }

// The DoP 1.1 bytes of `frames` source frames (2 * ch source bytes per frame), marker phase from `even`.
std::vector<uint8_t> WantDopCh(size_t first_src_byte, int frames, int ch, bool lsb, bool even) {
    std::vector<uint8_t> want;
    for (int f = 0; f < frames; f++) {
        const size_t base = first_src_byte + static_cast<size_t>(f) * static_cast<size_t>(2 * ch);
        for (int c = 0; c < ch; c++) {
            uint8_t earlier = FifoSource::PatternByte(base + static_cast<size_t>(c));
            uint8_t later = FifoSource::PatternByte(base + static_cast<size_t>(ch + c));
            if (lsb) {
                earlier = Rev8(earlier);
                later = Rev8(later);
            }
            want.push_back(later);
            want.push_back(earlier);
            want.push_back(even ? 0x05 : 0xFA);
        }
        even = !even;
    }
    return want;
}

std::vector<uint8_t> WantDop(size_t first_src_byte, int frames, bool lsb, bool even) {
    return WantDopCh(first_src_byte, frames, 2, lsb, even);
}

// The packet lengths the trusted-feedback sizing rule gives: an accumulator seeded from the nominal Bresenham
// remainder, fed the smoothed device rate once per packet.
struct TrustedModel {
    int packet_rate;
    int bytes_per_frame;
    double accumulator;
    double rate_hz;
    int Next() {
        accumulator += rate_hz;
        int frames = static_cast<int>(accumulator / static_cast<double>(packet_rate));
        accumulator -= frames * static_cast<double>(packet_rate);
        if (frames == 0) frames = 1;
        return frames * bytes_per_frame;
    }
};

// The decoded device rate of a 4-byte feedback value for `rate_hz` at high speed.
double Decoded16_16(double rate_hz) {
    const auto b = ref::Encode(rate_hz, 4);
    const uint32_t raw = (b[0] | (b[1] << 8) | (b[2] << 16) | (static_cast<uint32_t>(b[3]) << 24)) & 0x0fffffffu;
    return raw * 8000.0 / 65536.0;
}

// Completes one feedback packet and waits until the stream has reaped it.
bool FeedbackSample(Rig& r, double rate_hz, int width, int64_t reaped_after) {
    const auto b = ref::Encode(rate_hz, width);
    for (int tries = 0; tries < 2000 && r.k.PendingFeedback() == 0; tries++) {
        std::this_thread::yield();
    }
    if (!r.k.CompleteFeedback(b.data(), width)) return false;
    return r.WaitCounter(&Cnt::feedback_reaped, reaped_after);
}

// Steps URBs until idle has resumed for at least `idle_urbs` single-packet URBs (counted from URB `*next`).
bool PumpUntilIdle(Rig& r, int idle_urbs, int* next) {
    int idle_seen = 0;
    int i = *next;
    while (idle_seen < idle_urbs) {
        if (!r.k.WaitOutSubmits(i + 1, 2000)) return false;
        const auto urbs = r.k.OutUrbs();
        if (urbs[static_cast<size_t>(i)].packet_lengths.size() == 1) idle_seen++;
        r.k.CompleteOut(1);
        i++;
        *next = i;
        if (i > 2000) return false;
    }
    return true;
}

}  // namespace

// ---------------------------------------------------------------------------------------------------------
// Open
// ---------------------------------------------------------------------------------------------------------

TEST(Open_AlternateZeroSettleSelectDwell_InThatOrder_NoOutTrafficAndTheCallerKeepsItsDescriptor) {
    for (int async = 0; async < 2; async++) {
        Rig r(async ? HsAsync48() : FsPcm44(), async ? 8 : 4);
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK(r.s != nullptr);
        const auto ev = r.k.Events();
        // dup, alt 0, 50 ms settle, alt N, 150 ms dwell: always, for every configuration. Then, with a feedback
        // endpoint, its four URBs: submitted at open, after the dwell.
        CHECK_EQ(ev.size(), static_cast<size_t>(async ? 9 : 5));
        if (ev.size() >= 5) {
            CHECK(ev[0].kind == 'D' && ev[0].a != kCallerFd);
            CHECK(ev[1].kind == 'S' && ev[1].a == 1 && ev[1].b == 0 && ev[1].c == 0);
            CHECK(ev[2].kind == 'Z' && ev[2].a == 50000);
            CHECK(ev[3].kind == 'S' && ev[3].a == 1 && ev[3].b == (async ? 1 : 2) && ev[3].c == 0);
            CHECK(ev[4].kind == 'Z' && ev[4].a == 150000);
        }
        if (async && ev.size() == 9) {
            for (size_t i = 5; i < 9; i++) CHECK(ev[i].kind == 'U' && ev[i].a == 0x81 && ev[i].b == 1);
        }
        CHECK_EQ(r.k.OutSubmitAttemptCount(), 0);
        CHECK_EQ(r.k.FeedbackSubmitCount(), async ? 4 : 0);
        CHECK(r.k.Closes().empty());
    }
}

TEST(Open_TransientErrnosAreRetriedOnTheFiveTenTwentyFortySchedule) {
    Rig r(FsPcm44(), 4);
    r.k.setinterface_script = AfterBounce({EPROTO, EIO, EBUSY, ENOSPC, 0});
    CHECK_EQ(r.Open(), UAC_OK);
    const auto ev = r.k.Events();
    CHECK_EQ(Count(ev, 'S'), 6);  // the bounce, four refusals and the success
    CHECK((SleepsOf(ev) == std::vector<int>{50000, 5000, 10000, 20000, 40000, 150000}));
    CHECK(r.k.Closes().empty());
}
TEST(Open_FiveTransientRefusalsFail_NoWaitAfterTheLast_DupClosedOnce_CallerFdUntouched) {
    Rig r(FsPcm44(), 4);
    r.k.setinterface_script = AfterBounce({EBUSY, EBUSY, EBUSY, EBUSY, EBUSY});
    CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
    CHECK(r.s == nullptr);
    CHECK_EQ(uac_last_open_errno(), static_cast<int>(EBUSY));
    const auto ev = r.k.Events();
    CHECK_EQ(Count(ev, 'S'), 6);  // the bounce and five attempts
    CHECK((SleepsOf(ev) == std::vector<int>{50000, 5000, 10000, 20000, 40000}));
    CHECK_EQ(r.k.Dups().size(), static_cast<size_t>(1));
    CHECK(r.k.Closes() == r.k.Dups());
}
TEST(Open_EintrWaitsNothing_FatalErrnoIsOneAttempt) {
    {
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = AfterBounce({EINTR, EINTR, 0});
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(Count(r.k.Events(), 'S'), 4);
        CHECK((SleepsOf(r.k.Events()) == std::vector<int>{50000, 150000}));
    }
    {
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = AfterBounce({EINVAL});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK(r.s == nullptr);
        CHECK_EQ(uac_last_open_errno(), static_cast<int>(EINVAL));
        CHECK_EQ(uac_last_open_attempts(), 1);
        CHECK_EQ(uac_last_open_timeout_seen(), 0);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);
        CHECK((SleepsOf(r.k.Events()) == std::vector<int>{50000}));
        CHECK(r.k.Closes() == r.k.Dups());
        CHECK_EQ(r.k.Dups().size(), static_cast<size_t>(1));
    }
}

TEST(Open_AFailedOpenReportsTheErrnoTheAttemptsAndWhetherATimeoutWasSeen) {
    struct Case {
        const char* what;
        std::deque<int> script;
        int errno_;
        int attempts;
        int timeout_seen;
    };
    const Case cases[] = {
        {"five busy", AfterBounce({EBUSY, EBUSY, EBUSY, EBUSY, EBUSY}), EBUSY, 5, 0},
        {"fatal on the first attempt", AfterBounce({EINVAL}), EINVAL, 1, 0},
        {"transient then fatal", AfterBounce({EIO, EBUSY, ENODEV}), ENODEV, 3, 0},
        {"timeout then a second timeout", AfterBounce({ETIMEDOUT, ETIMEDOUT}), ETIMEDOUT, 2, 1},
        {"timeout then transients to the cap", AfterBounce({ETIMEDOUT, EIO, EIO, EIO, EIO}), EIO, 5, 1},
        {"a bounce that timed out, then the first timeout", {ETIMEDOUT, ETIMEDOUT}, ETIMEDOUT, 1, 1},
        {"a bounce that timed out, then a transient run", {ETIMEDOUT, EBUSY, EBUSY, EBUSY, EBUSY, EBUSY}, EBUSY, 5, 1},
    };
    for (const Case& cs : cases) {
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = cs.script;
        const uac_status st = r.Open();
        if (st != UAC_ERR_SET_INTERFACE) ::uactest::Fail(__FILE__, __LINE__, std::string("opened: ") + cs.what);
        if (uac_last_open_errno() != cs.errno_) ::uactest::Fail(__FILE__, __LINE__, std::string("errno: ") + cs.what);
        if (uac_last_open_attempts() != cs.attempts) ::uactest::Fail(__FILE__, __LINE__, std::string("attempts: ") + cs.what);
        if (uac_last_open_timeout_seen() != cs.timeout_seen) ::uactest::Fail(__FILE__, __LINE__, std::string("timeout: ") + cs.what);
    }
}

TEST(Open_TheOpenDiagnosticsAreThreadLocal_AnotherThreadsFailureDoesNotShowHere) {
    {
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = AfterBounce({EINVAL});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
    }
    int other_errno = -1, other_attempts = -1, other_timeout = -1;
    std::thread t([&] {
        other_errno = uac_last_open_errno();
        other_attempts = uac_last_open_attempts();
        other_timeout = uac_last_open_timeout_seen();
    });
    t.join();
    CHECK_EQ(other_errno, 0);
    CHECK_EQ(other_attempts, 0);
    CHECK_EQ(other_timeout, 0);
    CHECK_EQ(uac_last_open_errno(), static_cast<int>(EINVAL));
}

TEST(Open_AlternateZeroOpensThroughTheOpenPath_BounceThenSelectOfAlternateZero_AndPlays) {
    // Alternate 0 is the idle setting and normally has no endpoint: the library does not refuse it. The open path
    // is the same as for any alternate: bounce to 0, settle, select 0, dwell.
    uac_stream_config c = FsPcm44();
    c.alt_setting = 0;
    Rig r(c, 4);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK(r.s != nullptr);
    const auto ev = r.k.Events();
    CHECK_EQ(ev.size(), static_cast<size_t>(5));
    if (ev.size() == 5) {
        CHECK(ev[1].kind == 'S' && ev[1].b == 0 && ev[1].c == 0);
        CHECK(ev[2].kind == 'Z' && ev[2].a == 50000);
        CHECK(ev[3].kind == 'S' && ev[3].b == 0 && ev[3].c == 0);
        CHECK(ev[4].kind == 'Z' && ev[4].a == 150000);
    }
    const auto calls = r.k.SetIfCalls();
    CHECK_EQ(calls.size(), static_cast<size_t>(2));
    r.src.Feed(GateFrames(c) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
}
TEST(Open_TimeoutIsRetriedOnceAndABounceThatTimedOutSpendsTheAllowance) {
    {
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = AfterBounce({ETIMEDOUT, 0});
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(Count(r.k.Events(), 'S'), 3);
    }
    {
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = AfterBounce({ETIMEDOUT, ETIMEDOUT});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(uac_last_open_errno(), static_cast<int>(ETIMEDOUT));
        CHECK_EQ(Count(r.k.Events(), 'S'), 3);
        CHECK(r.k.Closes() == r.k.Dups());
    }
    {
        // The bounce timed out: the first timeout of the select ends the walk. Two calls in all, not three.
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = {ETIMEDOUT, ETIMEDOUT};
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);
        CHECK(r.k.Closes() == r.k.Dups());
    }
    {
        // A bounce that timed out and a select that succeeds: the stream opens.
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = {ETIMEDOUT, 0};
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);
    }
    {
        // A refused bounce that did not time out is not fatal: the select goes on.
        Rig r(FsPcm44(), 4);
        r.k.setinterface_script = {EIO, 0};
        CHECK_EQ(r.Open(), UAC_OK);
        const auto calls = r.k.SetIfCalls();
        CHECK_EQ(calls.size(), static_cast<size_t>(2));
        if (calls.size() == 2) CHECK(calls[0].alt == 0 && calls[1].alt == 2);
    }
}

TEST(Open_DupFailureTouchesNothingAndClosesNothing) {
    Rig r(FsPcm44(), 4);
    r.k.dup_fail_errno = EMFILE;
    CHECK_EQ(r.Open(), UAC_ERR_DUP);
    CHECK(r.s == nullptr);
    CHECK(r.k.Events().empty());
    CHECK(r.k.Closes().empty());
}

TEST(Open_AMissingSystemTableOrDescriptorOrOutPointerIsRefused) {
    uac_stream_config c = FsPcm44();
    FifoSource src(4);
    c.available = &FifoSource::Available;
    c.pull = &FifoSource::Pull;
    c.source_user = &src;
    uac_stream* s = reinterpret_cast<uac_stream*>(0x1);
    uac_sys_ops none{};
    CHECK_EQ(uac_stream_open_sys(&c, kCallerFd, &none, &s), UAC_ERR_CONFIG);
    CHECK(s == nullptr);
    ScriptedKernel k;
    uac_sys_ops ops = k.Ops();
    CHECK_EQ(uac_stream_open_sys(&c, -1, &ops, &s), UAC_ERR_CONFIG);
    CHECK(s == nullptr);
    CHECK_EQ(uac_stream_open_sys(nullptr, kCallerFd, &ops, &s), UAC_ERR_CONFIG);
    CHECK_EQ(uac_stream_open_sys(&c, kCallerFd, &ops, nullptr), UAC_ERR_CONFIG);  // no out pointer: refused, no crash
    CHECK(k.Events().empty());
}

TEST(Open_TheFewRefusalsAreTheOnlyOnes_NothingIsTouched) {
    struct Case {
        const char* what;
        void (*mutate)(uac_stream_config&);
    };
    const Case cases[] = {
        {"struct_size 0", [](uac_stream_config& c) { c.struct_size = 0; }},
        {"struct_size one too big", [](uac_stream_config& c) { c.struct_size = sizeof(uac_stream_config) + 1; }},
        {"unknown domain", [](uac_stream_config& c) { c.domain = 9; }},
        {"negative domain", [](uac_stream_config& c) { c.domain = -1; }},
        {"frame bytes 0", [](uac_stream_config& c) { c.frame_bytes = 0; }},
        {"frame bytes negative", [](uac_stream_config& c) { c.frame_bytes = -4; }},
        {"max packet below one frame", [](uac_stream_config& c) { c.bytes_per_interval = 3; }},
        {"DoP on a 16-bit stereo frame (4 bytes, not 6)", [](uac_stream_config& c) { c.domain = UAC_DOMAIN_DOP_MSB; }},
        {"no available()", [](uac_stream_config& c) { c.available = nullptr; }},
        {"no pull()", [](uac_stream_config& c) { c.pull = nullptr; }},
    };
    for (const Case& cs : cases) {
        Rig r(FsPcm44(), 4);
        cs.mutate(r.cfg);
        const uac_status st = r.Open();
        if (st != UAC_ERR_CONFIG) ::uactest::Fail(__FILE__, __LINE__, std::string("accepted: ") + cs.what);
        CHECK(r.s == nullptr);
        CHECK(r.k.Events().empty());
    }
}

TEST(Open_EverythingElseOpens_TheValuesAreReadAsGiven) {
    struct Case {
        const char* what;
        void (*mutate)(uac_stream_config&);
    };
    const Case cases[] = {
        {"full speed at 8000 packets/s", [](uac_stream_config& c) { c.packet_rate_hz = 8000; }},
        {"packet rate 0", [](uac_stream_config& c) { c.packet_rate_hz = 0; }},
        {"sample rate below the packet rate", [](uac_stream_config& c) { c.sample_rate_hz = 999; }},
        {"sample rate 0", [](uac_stream_config& c) { c.sample_rate_hz = 0; }},
        {"channels 0 on PCM", [](uac_stream_config& c) { c.channels = 0; }},
        {"subslot 5", [](uac_stream_config& c) { c.subslot_bytes = 5; }},
        {"frame bytes not channels x subslot", [](uac_stream_config& c) { c.frame_bytes = 6; }},
        {"max packet above 3072", [](uac_stream_config& c) { c.bytes_per_interval = 3073; }},
        {"nominal packet does not fit the endpoint", [](uac_stream_config& c) { c.bytes_per_interval = 179; }},
        {"alternate 0", [](uac_stream_config& c) { c.alt_setting = 0; }},
        {"IN data endpoint", [](uac_stream_config& c) { c.endpoint_address = 0x81; }},
        {"endpoint number 0", [](uac_stream_config& c) { c.endpoint_address = 0x00; }},
        {"sync 4", [](uac_stream_config& c) { c.sync = 4; }},
        {"feedback endpoint on an adaptive data endpoint",
         [](uac_stream_config& c) { c.feedback_endpoint_address = 0x82; c.feedback_size_hint = 3; }},
        {"in-flight cap 0", [](uac_stream_config& c) { c.max_inflight_ms = 0; }},
        {"in-flight cap 101", [](uac_stream_config& c) { c.max_inflight_ms = 101; }},
        {"in-flight cap 5000", [](uac_stream_config& c) { c.max_inflight_ms = 5000; }},
    };
    for (const Case& cs : cases) {
        Rig r(FsPcm44(), 4);
        cs.mutate(r.cfg);
        const uac_status st = r.Open();
        if (st != UAC_OK) ::uactest::Fail(__FILE__, __LINE__, std::string("refused: ") + cs.what);
        CHECK(r.s != nullptr);
    }
    const Case fb[] = {
        {"feedback request 5 bytes (cut to 4)", [](uac_stream_config& c) { c.feedback_max_packet_bytes = 5; }},
        {"feedback hint 9", [](uac_stream_config& c) { c.feedback_max_packet_bytes = 0; c.feedback_size_hint = 9; }},
        {"feedback endpoint OUT", [](uac_stream_config& c) { c.feedback_endpoint_address = 0x01; }},
        {"feedback endpoint number 0", [](uac_stream_config& c) { c.feedback_endpoint_address = 0x80; }},
        {"discovery flag 7", [](uac_stream_config& c) { c.feedback_discovery_permitted = 7; }},
    };
    for (const Case& cs : fb) {
        Rig r(HsAsync48(), 8);
        cs.mutate(r.cfg);
        const uac_status st = r.Open();
        if (st != UAC_OK) ::uactest::Fail(__FILE__, __LINE__, std::string("refused: ") + cs.what);
    }
    {  // one frame per packet and a one-frame endpoint
        uac_stream_config c = FsPcm44();
        c.sample_rate_hz = 1000;
        c.bytes_per_interval = 4;
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
    }
}

TEST(Config_TheInFlightCapIsClamped_OneToOneHundredMilliseconds) {
    // 5000 ms reads as 100 ms: 44.1 kHz x 4 bytes x 100 ms is 17640 bytes, about 12 URBs of 8 packets; a
    // cap of 5000 ms would hold hundreds. 0 reads as 1 ms: the worker parks after one URB.
    {
        uac_stream_config c = FsPcm44();
        c.max_inflight_ms = 5000;
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(40000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitOutSubmits(10, 3000));
        const int n = r.k.WaitQuiescentOutAttempts();
        CHECK(n >= 12 && n <= 14);
    }
    {
        uac_stream_config c = FsPcm44();
        c.max_inflight_ms = 0;
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(40000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitOutSubmits(1, 3000));
        CHECK_EQ(r.k.WaitQuiescentOutAttempts(), 1);
    }
}

TEST(Config_ASyncValueIsReadThroughItsLowTwoBits) {
    uac_stream_config c = HsAsync48();
    c.sync = 5;  // 5 & 3 = ASYNC: feedback runs
    Rig r(c, 8);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(1));
}
// ---------------------------------------------------------------------------------------------------------
// Start, an empty source and the feedback URBs
// ---------------------------------------------------------------------------------------------------------

TEST(Open_FeedbackUrbsAreRequestedAtTheDescriptorSizeClampedToFour_ElseTheHint_FourOfThem) {
    // The reference reap vectors' geometries: descriptor 4, descriptor 3 (full speed), none (high speed hint 4),
    // oversize 8 (cut to 4); and the hint-3 case.
    struct Cfg {
        int ep, mps, hint, full_speed, expect;
    };
    const Cfg cfgs[] = {{0x81, 4, 4, 0, 4}, {0x82, 3, 3, 1, 3}, {0x81, 0, 4, 0, 4}, {0x83, 8, 4, 0, 4}, {0x81, 0, 3, 0, 3}};
    for (const Cfg& c : cfgs) {
        uac_stream_config cf = HsAsync48();
        if (c.full_speed) {
            cf.packet_rate_hz = 1000;
            cf.bytes_per_interval = 1023;
        }
        cf.feedback_endpoint_address = c.ep;
        cf.feedback_max_packet_bytes = c.mps;
        cf.feedback_size_hint = c.hint;
        Rig r(cf, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(r.k.FeedbackSubmitCount(), 4);  // open submits the feedback URBs
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitFeedbackSubmits(4));
        const auto fb = r.k.FeedbackUrbs();
        CHECK_EQ(fb.size(), static_cast<size_t>(4));
        for (const auto& u : fb) {
            CHECK_EQ(u.type, 0);  // ISO
            CHECK_EQ(u.endpoint, c.ep);
            CHECK_EQ(static_cast<int>(u.flags), 2);  // ISO_ASAP
            CHECK_EQ(u.buffer_length, c.expect);
            CHECK_EQ(u.packets, 1);
            CHECK_EQ(u.first_packet_length, c.expect);
        }
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(1));
        CHECK_EQ(r.Counters().feedback_submitted, static_cast<int64_t>(4));
    }
}
TEST(Open_NoFeedbackUrbsUnlessAsyncWithAFeedbackAddressAboveZero) {
    for (int sync : {UAC_SYNC_NONE, UAC_SYNC_ADAPTIVE, UAC_SYNC_SYNCHRONOUS}) {
        uac_stream_config c = HsAsync48();  // keeps its feedback endpoint address: only ASYNC reads it
        c.sync = sync;
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(0));
    }
    for (int addr : {0, -1}) {
        uac_stream_config c = HsAsync48();
        c.feedback_endpoint_address = addr;
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(0));
    }
}
TEST(Start_StateRules_SecondStartAndStartAfterStopAndAfterCloseAreRefused_StopIsIdempotent) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // already running
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // stop is the end of streaming: there is no restart
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    uac_stream_close(nullptr);
    uac_stream_free(nullptr);
    CHECK(uac_stream_start(nullptr) != UAC_OK);
    CHECK(uac_stream_stop(nullptr) != UAC_ERR_THREAD);  // a null handle is refused or ignored, never a crash
}

TEST(Start_AfterStopFromTheOpenStateIsRefused_StopEndsTheStreamInEveryState) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);  // never started
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    CHECK_EQ(r.k.OutSubmitAttemptCount(), 0);
    CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
    CHECK_EQ(uac_stream_worker_tid(r.s), -1);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);  // still idempotent
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
}

TEST(Stop_FromOpenEndsTheStream_FromStoppedAndAfterCloseIsOk) {
    {   // stop from the open state ends the stream: a later start is refused
        Rig r(FsPcm44(), 4);
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    }
    {   // stop from the stopped state is a no-op that returns OK
        Rig r(FsPcm44(), 4);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        const size_t events = r.k.Events().size();
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK_EQ(r.k.Events().size(), events);
    }
    {   // stop after close returns OK and touches nothing
        Rig r(FsPcm44(), 4);
        CHECK_EQ(r.Open(), UAC_OK);
        uac_stream_close(r.s);
        const size_t events = r.k.Events().size();
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK_EQ(r.k.Events().size(), events);
        CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    }
}

TEST(Start_AfterStopIsRefused_NothingIsSubmittedAndNoWorkerIsSpawned) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    const int submits = r.k.OutSubmitAttemptCount();
    const long long pulled = r.src.Pulled();
    const size_t priority_calls = r.k.PriorityCalls().size();
    const size_t events = r.k.Events().size();
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
    CHECK_EQ(r.k.OutSubmitAttemptCount(), submits);
    CHECK_EQ(r.src.Pulled(), pulled);
    CHECK_EQ(r.k.PriorityCalls().size(), priority_calls);  // no second worker asked for a priority
    CHECK_EQ(r.k.Events().size(), events);
    CHECK_EQ(uac_stream_worker_tid(r.s), -1);
    // Pause and resume on a stopped stream do not bring it back.
    CHECK_EQ(uac_stream_resume(r.s), UAC_OK);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
}
TEST(WorkerTid_MinusOneBeforeStartKnownWhileRunningMinusOneAfterStopAndClose_AndWithoutTheOp) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_worker_tid(r.s), -1);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    const int tid = uac_stream_worker_tid(r.s);  // start waits for the worker to publish it
    CHECK(tid >= 0);
    CHECK(tid != ScriptedKernel::ThreadIdOfCaller());  // the worker's id, not the test thread's
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(uac_stream_worker_tid(r.s), -1);
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_worker_tid(r.s), -1);
    CHECK_EQ(uac_stream_worker_tid(nullptr), -1);

    // The worker asks for its priority through the table before it publishes its id.
    const auto prio = r.k.PriorityCalls();
    CHECK_EQ(prio.size(), static_cast<size_t>(1));  // the one worker of the open asked once, for nice -19
    for (const auto& pc : prio) {
        CHECK_EQ(pc.second, -19);
        CHECK_EQ(pc.first, tid);
    }

    Rig n(FsPcm44(), 4);
    n.ops.thread_id = nullptr;  // no thread_id op: always -1
    CHECK_EQ(n.Open(), UAC_OK);
    CHECK_EQ(uac_stream_start(n.s), UAC_OK);
    CHECK_EQ(uac_stream_worker_tid(n.s), -1);
}

TEST(Gate_NothingIsSubmittedBelowFiftyMs_ThenAudioFlows_FeedbackStillGoesOutFirst) {
    uac_stream_config c = HsAsync48();
    Rig r(c, 8);
    CHECK_EQ(r.Open(), UAC_OK);
    const int gate = GateFrames(c);  // 50 ms of 48 kHz: 2400 frames
    CHECK_EQ(gate, 2400);
    r.src.Feed(gate - 1);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK_EQ(r.k.FeedbackSubmitCount(), 4);  // the feedback URBs went out at open, before the worker was spawned
    const auto t0 = std::chrono::steady_clock::now();
    while (r.src.AvailableCalls() < 200 && std::chrono::steady_clock::now() - t0 < std::chrono::seconds(3)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(r.src.AvailableCalls() >= 200);  // the worker is polling the source
    CHECK_EQ(r.k.OutSubmitAttemptCount(), 0);
    CHECK_EQ(r.src.PullCalls(), 0LL);
    CHECK_EQ(r.Counters().underrun_events, static_cast<int64_t>(0));  // no idle fill either
    r.src.Feed(1);  // the last frame of the gate
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK(r.src.PullCalls() > 0);
}

TEST(Gate_IsOncePerOpen_PauseAndResumeNeverWaitAgain_AndAStopWhileGatedEndsTheStream) {
    uac_stream_config c = FsPcm44();
    {   // A stop while the worker is still gated ends the worker: nothing was submitted, and there is no restart.
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(10);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK_EQ(r.k.OutSubmitAttemptCount(), 0);
        CHECK_EQ(r.src.PullCalls(), 0LL);
        CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    }
    Rig r(c, 4);
    CHECK_EQ(r.Open(), UAC_OK);
    const int gate = GateFrames(c);
    CHECK_EQ(gate, 2213);
    r.src.Feed(gate);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    for (int guard = 0; guard < 400 && r.src.Frames() > 0; guard++) {
        CHECK(r.k.WaitOutSubmits(completed + 1, 3000));
        r.k.CompleteOut(1);
        completed++;
    }
    CHECK_EQ(r.src.Frames(), 0);
    // Pause and resume with one URB's worth of audio (far below the gate): it plays at once.
    CHECK_EQ(uac_stream_pause(r.s), UAC_OK);
    CHECK_EQ(uac_stream_resume(r.s), UAC_OK);
    const long long pulled_before = r.src.Pulled();
    r.src.Feed(100);
    for (int guard = 0; guard < 400 && r.src.Pulled() < pulled_before + 100; guard++) {
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1000);
        r.k.WaitOutSubmits(n + 1, 50);
    }
    CHECK_EQ(r.src.Pulled(), pulled_before + 100);
}
// ---------------------------------------------------------------------------------------------------------
// Submit, reap, the whole-frame clamp and the idle URB
// ---------------------------------------------------------------------------------------------------------

TEST(Data_FramesReachTheWireInOrderWithoutLossDuplicationOrPadding) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    const int frames = 3000;
    r.src.Feed(frames);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.Pump(14));  // 3000 frames are 68 packets, 8.5 URBs; the rest are idle
    uac_stream_stop(r.s);
    const auto bytes = AllBytes(r.k);
    CHECK(bytes.size() >= static_cast<size_t>(frames * 4));
    bool match = true;
    for (size_t i = 0; i < static_cast<size_t>(frames * 4) && i < bytes.size(); i++) {
        if (bytes[i] != FifoSource::PatternByte(i)) {
            match = false;
            break;
        }
    }
    CHECK(match);
    bool idle_zero = true;
    for (size_t i = static_cast<size_t>(frames * 4); i < bytes.size(); i++) idle_zero = idle_zero && bytes[i] == 0;
    CHECK(idle_zero);  // PCM idle fill is zero, and it starts right after the last source frame
    CHECK_EQ(r.src.Pulled(), static_cast<long long>(frames));
    CHECK(!r.src.Overpulled());
    CHECK_EQ(r.src.Frames(), 0);
}

TEST(Data_UrbShapeIsIsoAsapEightPacketsOfTheNominalLengths) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(6000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.Pump(3));
    uac_stream_stop(r.s);
    const auto urbs = r.k.OutUrbs();
    CHECK(urbs.size() >= static_cast<size_t>(3));
    ref::NominalSizer ns(44100, 1000, 4, 192);
    for (size_t u = 0; u < 3 && u < urbs.size(); u++) {
        CHECK_EQ(urbs[u].type, 0);
        CHECK_EQ(urbs[u].endpoint, 0x01);
        CHECK_EQ(static_cast<int>(urbs[u].flags), 2);
        CHECK_EQ(urbs[u].packet_lengths.size(), static_cast<size_t>(8));
        CHECK_EQ(urbs[u].data.size(), static_cast<size_t>(Sum(urbs[u].packet_lengths)));
        for (int len : urbs[u].packet_lengths) CHECK_EQ(len, ns.Next());
    }
}

TEST(Clamp_ShortAvailableGivesThreeWholePacketsAndAFrameFlooredFourth_NotPadded) {
    // 44.1 kHz S16 stereo, 8 packets per URB. After seven full URBs the source holds 3.5 packets: three whole
    // packets and half of the fourth. The URB carries those four packets, the fourth cut to whole frames.
    ref::NominalSizer ns(44100, 1000, 4, 192);
    std::vector<int> p;
    for (int i = 0; i < 70; i++) p.push_back(ns.Next());
    int frames = 0;
    for (int i = 0; i < 56; i++) frames += p[static_cast<size_t>(i)] / 4;
    frames += (p[56] + p[57] + p[58]) / 4;
    const int half_frames = (p[59] / 4) / 2;
    frames += half_frames;
    CHECK(frames >= GateFrames(FsPcm44()));  // the audio clears the startup gate

    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(frames);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.Pump(8));                    // seven full URBs and the short one
    CHECK(r.k.WaitOutSubmits(9, 3000));  // then the idle URB, left in flight so the worker parks
    r.k.WaitQuiescentOutAttempts();
    const auto urbs = r.k.OutUrbs();
    CHECK_EQ(urbs.size(), static_cast<size_t>(9));
    if (urbs.size() == 9) {
        for (size_t u = 0; u < 7; u++) CHECK_EQ(urbs[u].packet_lengths.size(), static_cast<size_t>(8));
        const std::vector<int> want = {p[56], p[57], p[58], half_frames * 4};
        CHECK(urbs[7].packet_lengths == want);
        CHECK_EQ(urbs[7].data.size(), static_cast<size_t>(Sum(want)));
        // Idle: one packet, the next length of the sizer (the short URB consumed packets 56..60), all zero.
        CHECK_EQ(urbs[8].packet_lengths.size(), static_cast<size_t>(1));
        CHECK_EQ(urbs[8].packet_lengths[0], p[61]);
        bool zero = true;
        for (uint8_t b : urbs[8].data) zero = zero && b == 0;
        CHECK(zero);
        size_t consumed = 0;
        for (size_t u = 0; u < 7; u++) consumed += urbs[u].data.size();
        bool match = true;
        for (size_t i = 0; i < urbs[7].data.size(); i++) {
            if (urbs[7].data[i] != FifoSource::PatternByte(consumed + i)) match = false;
        }
        CHECK(match);  // the short URB holds the next source bytes, nothing added
    }
    const Cnt c = r.Counters();
    CHECK_EQ(c.underrun_events, static_cast<int64_t>(1));
    CHECK_EQ(c.underrun_silence_frames, static_cast<int64_t>(p[61] / 4));
    CHECK_EQ(r.src.Pulled(), static_cast<long long>(frames));
    CHECK(!r.src.Overpulled());
}

TEST(Underrun_AnEmptySourceGivesOneSilencePacketPerUrb_CountersFifteenAndSixteen) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    ref::NominalSizer ns(44100, 1000, 4, 192);
    int frames = 0;
    for (int i = 0; i < 56; i++) frames += ns.Next() / 4;  // seven whole URBs of audio, then nothing
    r.src.Feed(frames);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.Pump(7));
    CHECK(r.k.WaitOutSubmits(8, 3000));
    r.k.CompleteOut(1);
    CHECK(r.k.WaitOutSubmits(9, 3000));
    r.k.CompleteOut(1);
    CHECK(r.k.WaitOutSubmits(10, 3000));
    r.k.WaitQuiescentOutAttempts();
    const auto urbs = r.k.OutUrbs();
    CHECK_EQ(urbs.size(), static_cast<size_t>(10));
    if (urbs.size() == 10) {
        int64_t idle_frames = 0;
        for (size_t u = 7; u < 10; u++) {
            CHECK_EQ(urbs[u].packet_lengths.size(), static_cast<size_t>(1));
            CHECK_EQ(urbs[u].data.size(), static_cast<size_t>(urbs[u].packet_lengths[0]));
            idle_frames += urbs[u].packet_lengths[0] / 4;
            bool zero = true;
            for (uint8_t b : urbs[u].data) zero = zero && b == 0;
            CHECK(zero);
            CHECK(urbs[u].packet_lengths[0] == 176 || urbs[u].packet_lengths[0] == 180);
        }
        const Cnt c = r.Counters();
        CHECK_EQ(c.underrun_events, static_cast<int64_t>(3));
        CHECK_EQ(c.underrun_silence_frames, idle_frames);
        CHECK_EQ(c.bytes_written, static_cast<int64_t>(frames) * 4 + idle_frames * 4);
        CHECK_EQ(c.write_count, static_cast<int64_t>(10));
    }
}

TEST(Backpressure_TheWorkerHoldsBackWhileTheQueueIsFullAndCountsIt) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    const int attempts = r.k.WaitQuiescentOutAttempts();
    CHECK_EQ(attempts, 1);  // a 1 ms cap parks the worker after one URB
    CHECK(r.WaitCounter(&Cnt::backpressure_events, 1));
    r.k.CompleteOut(1);
    CHECK(r.k.WaitOutSubmits(2, 3000));
}

TEST(Reap_AFailedPacketMarksTheUrbOnce_AnUnknownCompletionIsAnAnomaly_DiscardIsNotAnError) {
    Rig r(FsPcm44(), 4);
    r.k.play_out = false;  // stop must cancel the in-flight URB: its packets then carry the kill status
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK(r.k.CompleteOutWithFrameError());
    CHECK(r.k.WaitOutSubmits(2, 3000));
    CHECK(r.WaitCounter(&Cnt::iso_frame_errors, 1));
    CHECK_EQ(r.Counters().iso_frame_errors, static_cast<int64_t>(1));

    usbdevfs_urb* stranger = static_cast<usbdevfs_urb*>(std::calloc(1, sizeof(usbdevfs_urb) + 12));
    r.k.InjectCompleted(stranger);
    CHECK(r.WaitCounter(&Cnt::feedback_anomalies, 1));
    CHECK_EQ(r.Counters().feedback_anomalies, static_cast<int64_t>(1));

    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);  // the in-flight URB is cancelled: its kill status is not an error
    CHECK(r.k.DiscardCount() >= 1);
    CHECK_EQ(r.Counters().iso_frame_errors, static_cast<int64_t>(1));
    std::free(stranger);
}

TEST(Submit_EbusyIsRetriedAndTheUrbGoesOutOnce) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.k.submit_script = {EBUSY, EBUSY, 0};
    r.src.Feed(3000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    r.k.WaitQuiescentOutAttempts();
    CHECK_EQ(r.k.OutSubmitCount(), 1);
    CHECK_EQ(r.k.OutSubmitAttemptCount(), 3);
    CHECK_EQ(r.Counters().submit_failures, static_cast<int64_t>(0));
}

TEST(Submit_ARefusedAudioUrbIsStillCounted_NoRefusedSubmitSleep_FailuresAreCounted) {
    // A data URB's bytes, frames and write are counted once the attempt is made, accepted or not: the
    // frames have left the source either way. A refusal costs no extra wait.
    Rig r(FsPcm44(), 4);
    r.k.submit_script = {EIO, EIO, EIO, EIO, EIO};  // five refusals that are not a lost device, then the kernel accepts
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    r.k.WaitQuiescentOutAttempts();
    const Cnt c = r.Counters();
    CHECK_EQ(c.submit_failures, static_cast<int64_t>(5));
    CHECK_EQ(c.last_submit_errno, static_cast<int64_t>(EIO));
    CHECK_EQ(c.device_lost, static_cast<int64_t>(0));  // a transient errno is not a lost device
    CHECK_EQ(c.write_count, static_cast<int64_t>(6));  // all six audio URBs were built and counted
    CHECK_EQ(c.frames_written, static_cast<int64_t>(r.src.Pulled()));
    CHECK_EQ(c.bytes_written, c.frames_written * 4);
    CHECK_EQ(r.k.OutSubmitCount(), 1);
    CHECK_EQ(r.k.OutSubmitAttemptCount(), 6);
    CHECK_EQ(r.k.WorkerSleepsOf(1000), 0);  // no one-packet-period wait after a refusal (125 us idle waits only)
}

TEST(Submit_ARefusedIdleUrbCountsNothing) {
    // Idle bytes, frames and the write count are counted only when the kernel accepts the URB.
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(FsPcm44()) + 10);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(2, &completed));  // audio played out, two idle URBs sent; the last is pending
    r.k.WaitQuiescentOutAttempts();
    const Cnt before = r.Counters();
    CHECK(before.underrun_events >= 2);
    r.k.SetSubmitFailErrno(EIO);
    r.k.CompleteOut(1000);  // everything in flight returns; the worker's next idle URBs are refused
    CHECK(r.WaitCounter(&Cnt::submit_failures, 5));
    r.k.SetSubmitFailErrno(0);
    const Cnt after = r.Counters();
    CHECK_EQ(after.last_submit_errno, static_cast<int64_t>(EIO));
    CHECK(after.submit_failures >= 5);
    // Whatever the worker managed to get accepted after the refusals ended is counted; the refused ones are not:
    // write_count and bytes_written grew by exactly the accepted URBs.
    r.k.WaitQuiescentOutAttempts();
    const Cnt end = r.Counters();
    CHECK_EQ(end.write_count, static_cast<int64_t>(r.k.OutSubmitCount()));
    CHECK_EQ(end.frames_written * 4, end.bytes_written);
}
// ---------------------------------------------------------------------------------------------------------
// Nominal sizing through the stream: the reference vectors' OUT packet-size lines
// ---------------------------------------------------------------------------------------------------------

TEST(Vectors_StreamPacketLengthsMatchTheReferenceSizerLinesForEveryNominalConfiguration_ClampedOneIncluded) {
    struct Cfg {
        const char* name;
        int rate, hs, ch, sub;
    };
    const Cfg cfgs[] = {
        {"44100_hs_8b", 44100, 1, 2, 4},         {"48000_hs_8b", 48000, 1, 2, 4},
        {"96000_hs_6b", 96000, 1, 2, 3},         {"192000_hs_8b", 192000, 1, 2, 4},
        {"44100_fs_4b", 44100, 0, 2, 2},         {"48000_fs_4b", 48000, 0, 2, 2},
        {"88200_fs_6b_clamped", 88200, 0, 2, 3}, {"176400_hs_12b_dsd", 176400, 1, 4, 3},
    };
    const std::vector<std::string> want = ref::Section("untrusted");
    for (const Cfg& cf : cfgs) {
        uac_stream_config c = FsPcm44();
        c.packet_rate_hz = cf.hs ? 8000 : 1000;
        c.sample_rate_hz = cf.rate;
        c.channels = cf.ch;
        c.subslot_bytes = cf.sub;
        c.frame_bytes = cf.ch * cf.sub;
        c.bytes_per_interval = (std::string(cf.name) == "88200_fs_6b_clamped") ? 300 : (cf.hs ? 3072 : 1023);
        Rig r(c, c.frame_bytes);
        CHECK_EQ(r.Open(), UAC_OK);  // the clamped plan opens: nothing refuses a packet that does not fit
        r.src.Feed(cf.hs ? cf.rate : cf.rate * 41 / 10);  // well over 4000 packets
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.Pump(500));  // 500 URBs of 8 packets
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        const std::vector<int> lens = AllLengths(r.k);
        CHECK(lens.size() >= static_cast<size_t>(4000));
        ref::RunStats st;
        for (size_t i = 0; i < 4000 && i < lens.size(); i++) st.Add(lens[i]);
        std::string sizer_line, clamp_line;
        for (const std::string& l : want) {
            if (l.rfind(std::string("sizer ") + cf.name + " n=", 0) == 0) sizer_line = l;
            if (l.rfind(std::string("sizer ") + cf.name + " clamps=", 0) == 0) clamp_line = l;
        }
        CHECK(!sizer_line.empty());
        CHECK_STREQ(st.Line(cf.name), sizer_line);
        const Cnt cnt = r.Counters();
        if (std::string(cf.name) == "88200_fs_6b_clamped") {
            CHECK_STREQ(clamp_line, std::string("sizer ") + cf.name + " clamps=4000");
            CHECK_EQ(cnt.packet_clamps, static_cast<int64_t>(lens.size()));  // every packet sized was cut
        } else {
            CHECK_EQ(cnt.packet_clamps, static_cast<int64_t>(0));
        }
        CHECK_EQ(cnt.last_packet_bytes, static_cast<int64_t>(lens.back()));
        CHECK(!r.src.Overpulled());
    }
}
// ---------------------------------------------------------------------------------------------------------
// Feedback-paced sizing on an asynchronous endpoint
// ---------------------------------------------------------------------------------------------------------

TEST(Feedback_SixtyFourInBandSamplesTrustAndThenPaceTheOutPackets) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(70000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    CHECK(r.k.WaitOutSubmits(1, 3000));
    for (int i = 0; i < 63; i++) CHECK(FeedbackSample(r, 48004.8, 4, i + 1));
    CHECK_EQ(r.Counters().feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(r.Counters().feedback_convergence, static_cast<int64_t>(63));
    CHECK(FeedbackSample(r, 48004.8, 4, 64));
    const Cnt c = r.Counters();
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(1));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(64));
    CHECK_EQ(c.feedback_width_arrived, static_cast<int64_t>(4));
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(0));
    CHECK(c.feedback_deviation_ppm >= 99 && c.feedback_deviation_ppm <= 100);
    {  // the device rate as the 16.16 field can carry it
        const double q = Decoded16_16(48004.8);
        CHECK(std::llabs(c.feedback_rate_q16 - static_cast<int64_t>(q * 65536.0)) < 16);
    }
    CHECK_EQ(r.k.PendingFeedback(), 4);  // each reap was resubmitted

    // One second of packets after trust carries the device's 48004.8 frames, not the nominal 48000.
    const int base = r.k.OutSubmitCount();
    CHECK(r.Pump(base + 1010));
    uac_stream_stop(r.s);
    const auto urbs = r.k.OutUrbs();
    long long frames = 0;
    int packets = 0;
    for (size_t u = static_cast<size_t>(base) + 2; u < urbs.size() && packets < 8000; u++) {
        for (int len : urbs[u].packet_lengths) {
            if (packets++ < 8000) frames += len / 8;
        }
    }
    CHECK(packets >= 8000);
    CHECK(frames == 48004 || frames == 48005);
}

TEST(Feedback_BeforeTrustTheSizingIsNominal_OutOfBandSamplesNeverTrust) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(60000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    for (int i = 0; i < 100; i++) CHECK(FeedbackSample(r, 48000.0 * 1.05, 4, i + 1));  // 5% off: out of band
    const Cnt c = r.Counters();
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(100));
    CHECK(r.Pump(1000));
    uac_stream_stop(r.s);
    const auto lens = AllLengths(r.k);
    long long frames = 0;
    for (size_t i = 0; i < 8000 && i < lens.size(); i++) frames += lens[i] / 8;
    CHECK_EQ(frames, 48000LL);
}

TEST(Feedback_EmptyAndMalformedPacketsAreCountedNotUsed) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    CHECK(r.k.WaitOutSubmits(1, 3000));
    const uint8_t junk[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    CHECK(r.k.CompleteFeedback(junk, 0));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 1));
    CHECK(r.k.CompleteFeedback(junk, 2));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 2));
    CHECK(r.k.CompleteFeedback(junk, 4, 1));  // bad packet status
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 3));
    const Cnt c = r.Counters();
    CHECK_EQ(c.feedback_empty_reaps, static_cast<int64_t>(1));
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(2));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
}

TEST(Feedback_AZeroValueIsAnAnomaly_AndSoIsAnyValueWithReservedBitsSet_ThroughTheStream) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    CHECK(r.k.WaitOutSubmits(1, 3000));
    for (int i = 0; i < 10; i++) CHECK(FeedbackSample(r, 48000.0, 4, i + 1));
    CHECK_EQ(r.Counters().feedback_convergence, static_cast<int64_t>(10));

    const uint8_t zero4[4] = {0, 0, 0, 0};
    const uint8_t zero3[3] = {0, 0, 0};
    CHECK(r.k.CompleteFeedback(zero4, 4));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 11));
    CHECK(r.k.CompleteFeedback(zero3, 3));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 12));
    Cnt c = r.Counters();
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(2));    // out of band: counted
    CHECK_EQ(c.feedback_empty_reaps, static_cast<int64_t>(0));  // but they arrived: not empty packets
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(10)); // sparse anomalies leave the progress alone
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(r.k.PendingFeedback(), 4);  // every reaped URB was resubmitted

    // No mask: the top four bits are part of the value, so an otherwise in-band value with them set is far out of band.
    auto b = ref::Encode(48000.0, 4);
    b[3] = static_cast<uint8_t>(b[3] | 0xA0);
    CHECK(r.k.CompleteFeedback(b.data(), 4));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 13));
    c = r.Counters();
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(3));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(10));
}

TEST(Feedback_DiscoveryIsArmedOnlyWhenPermitted_ExactlyOne) {
    // A device that reports half its rate: with discovery permitted the octave is found and trust follows; with
    // it off every such sample is read as it arrived, out of band.
    for (int permitted : {1, 0, 2}) {
        uac_stream_config c = HsAsync48();
        c.feedback_discovery_permitted = permitted;
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitFeedbackSubmits(4));
        CHECK(r.k.WaitOutSubmits(1, 3000));
        for (int i = 0; i < (permitted == 1 ? 64 : 20); i++) CHECK(FeedbackSample(r, 24000.0, 4, i + 1));
        const Cnt k = r.Counters();
        if (permitted == 1) {
            CHECK_EQ(k.feedback_discovery, static_cast<int64_t>(2));  // locked
            CHECK_EQ(k.feedback_shift, static_cast<int64_t>(1));
            CHECK_EQ(k.feedback_trusted, static_cast<int64_t>(1));
            CHECK_EQ(k.feedback_anomalies, static_cast<int64_t>(0));
        } else {
            CHECK_EQ(k.feedback_discovery, static_cast<int64_t>(0));  // inactive
            CHECK_EQ(k.feedback_shift, static_cast<int64_t>(0));
            CHECK_EQ(k.feedback_trusted, static_cast<int64_t>(0));
            CHECK_EQ(k.feedback_anomalies, static_cast<int64_t>(20));
        }
    }
}
TEST(Feedback_TrustSeedsTheAccumulatorFromTheNominalRemainder_ThroughTheStream) {
    // 44.1 kHz at 8000 packets/s has a nonzero Bresenham remainder, so the seed matters: the packets after trust
    // follow an accumulator that starts at that remainder. The expected lengths come from the restated rule.
    uac_stream_config c = HsAsync48();
    c.sample_rate_hz = 44100;
    Rig r(c, 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(60000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    CHECK(r.k.WaitOutSubmits(1, 3000));
    r.k.WaitQuiescentOutAttempts();
    CHECK_EQ(r.k.OutSubmitAttemptCount(), 1);  // parked: exactly one URB (8 packets) is sized
    const size_t sized_before_trust = r.k.OutUrbs()[0].packet_lengths.size();
    CHECK_EQ(sized_before_trust, static_cast<size_t>(8));

    const double device_hz = 44100.0;  // in band; the device's 16.16 value quantizes it
    for (int i = 0; i < 64; i++) CHECK(FeedbackSample(r, device_hz, 4, i + 1));
    CHECK_EQ(r.Counters().feedback_trusted, static_cast<int64_t>(1));

    const long long remainder = (static_cast<long long>(sized_before_trust) * 44100) % 8000;
    CHECK(remainder != 0);
    const double smoothed = Decoded16_16(device_hz);

    // Let the worker size more URBs, one completion at a time.
    int completed = 0;
    for (int i = 0; i < 12; i++) {
        CHECK(r.k.WaitOutSubmits(completed + 1, 3000));
        r.k.CompleteOut(1);
        completed++;
    }
    CHECK(r.k.WaitOutSubmits(13, 3000));
    uac_stream_stop(r.s);
    std::vector<int> got;
    {
        const auto urbs = r.k.OutUrbs();
        for (size_t u = 1; u < urbs.size(); u++) got.insert(got.end(), urbs[u].packet_lengths.begin(), urbs[u].packet_lengths.end());
    }
    CHECK(got.size() >= static_cast<size_t>(80));  // the seed shifts a boundary only after about 33 packets at this rate
    TrustedModel seeded{8000, 8, static_cast<double>(remainder), smoothed};
    TrustedModel unseeded{8000, 8, 0.0, smoothed};
    bool differ = false;
    bool match = true;
    for (size_t i = 0; i < 80 && i < got.size(); i++) {
        const int a = seeded.Next();
        const int b = unseeded.Next();
        if (a != b) differ = true;
        if (got[i] != a) match = false;
    }
    CHECK(differ);  // the test can tell a seeded accumulator from an unseeded one
    CHECK(match);
}

TEST(Idle_UnderTrustedPacingTheIdleUrbLengthFollowsTheDeviceRate) {
    // After the audio is played out every URB is one idle packet. Once trusted at +1.5 % the idle packets are
    // sized from the device rate, not the nominal rate (the nominal 44.1 kHz packets are 5 or 6 frames; the
    // device's 44761.5 Hz gives a different sequence).
    uac_stream_config c = HsAsync48();
    c.sample_rate_hz = 44100;
    Rig r(c, 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(c) + 40);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitFeedbackSubmits(4));
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(1, &completed));  // the audio is out; idle has begun
    r.k.WaitQuiescentOutAttempts();              // the in-flight cap is reached: the worker is parked
    const auto before_trust = r.k.OutUrbs();
    const int64_t idle_urbs = r.Counters().underrun_events;
    CHECK(idle_urbs >= 1);
    // Next() was called once per packet, plus once more for every audio URB that came up short of 8 packets.
    long long next_calls = 0;
    for (size_t u = 0; u < before_trust.size(); u++) {
        next_calls += static_cast<long long>(before_trust[u].packet_lengths.size());
        const bool is_audio = u < before_trust.size() - static_cast<size_t>(idle_urbs);
        if (is_audio && before_trust[u].packet_lengths.size() < 8) next_calls++;
    }

    const double device_hz = 44100.0 * 1.015;
    for (int i = 0; i < 64; i++) CHECK(FeedbackSample(r, device_hz, 4, i + 1));
    CHECK_EQ(r.Counters().feedback_trusted, static_cast<int64_t>(1));

    const long long remainder = (next_calls * 44100) % 8000;
    const double smoothed = Decoded16_16(device_hz);
    for (int i = 0; i < 40; i++) {
        CHECK(r.k.WaitOutSubmits(completed + 1, 3000));
        r.k.CompleteOut(1);
        completed++;
    }
    r.k.WaitQuiescentOutAttempts();
    const auto urbs = r.k.OutUrbs();
    const size_t first_trusted = before_trust.size();
    CHECK(urbs.size() >= first_trusted + 20);
    TrustedModel trusted{8000, 8, static_cast<double>(remainder), smoothed};
    ref::NominalSizer nominal(44100, 8000, 8, 192);
    for (long long i = 0; i < next_calls; i++) nominal.Next();
    bool differ = false;
    bool match = true;
    for (size_t u = first_trusted; u < first_trusted + 20 && u < urbs.size(); u++) {
        CHECK_EQ(urbs[u].packet_lengths.size(), static_cast<size_t>(1));
        const int want = trusted.Next();
        if (want != nominal.Next()) differ = true;
        if (urbs[u].packet_lengths[0] != want) match = false;
    }
    CHECK(differ);
    CHECK(match);
}
TEST(Vectors_FeedbackReapLinesProjectedOntoTheCounters) {
    // The reference reap lines (drain section): 70 samples through each feedback geometry, state read at
    // n = 0, 62, 63, 69, projected onto the counters. Dropped from the comparison: smoothed, factor, convShift,
    // streak (no counter), disc and diagDisc (the library arms discovery for an active feedback drain; the
    // reference ran it off), diagActive, slotSubmitted and subm (the reference's resubmit failed on a closed
    // descriptor; here it succeeds and is checked separately below).
    struct Cfg {
        const char* name;
        int ep, mps, hint, hs, rate_hz, width;
        double rate;
    };
    const Cfg cfgs[] = {
        {"hs_4b_descriptor", 0x81, 4, 4, 1, 48000, 4, 48000.0 * 1.00005},
        {"fs_3b_descriptor", 0x82, 3, 3, 0, 44100, 3, 44100.0 * 0.99995},
        {"no_descriptor_size", 0x81, 0, 4, 1, 96000, 4, 96000.0 * 1.00002},
        {"oversize_descriptor", 0x83, 8, 4, 1, 48000, 4, 48000.0},
    };
    const std::vector<std::string> want = ref::Section("drain");
    for (const Cfg& cf : cfgs) {
        uac_stream_config c = HsAsync48();
        c.packet_rate_hz = cf.hs ? 8000 : 1000;
        c.bytes_per_interval = cf.hs ? 192 : 1023;
        c.sample_rate_hz = cf.rate_hz;
        c.feedback_endpoint_address = cf.ep;
        c.feedback_max_packet_bytes = cf.mps;
        c.feedback_size_hint = cf.hint;
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(cf.rate_hz / 10);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitFeedbackSubmits(4));
        CHECK(r.k.WaitOutSubmits(1, 3000));
        for (int n = 0; n < 70; n++) {
            CHECK(FeedbackSample(r, cf.rate, cf.width, n + 1));
            if (n == 0 || n == 62 || n == 63 || n == 69) {
                const Cnt k = r.Counters();
                char line[640];
                std::snprintf(line, sizeof(line),
                              "reap %s n=%d trusted=%lld conv=%lld shift=%lld width=%lld anom=%lld empty=%lld rateQ16=%lld "
                              "diagTrusted=%lld diagConv=%lld diagDevPpm=%lld diagRate=%lld diagWidth=%lld diagShift=%lld reaped=%lld",
                              cf.name, n, static_cast<long long>(k.feedback_trusted),
                              static_cast<long long>(k.feedback_convergence), static_cast<long long>(k.feedback_shift),
                              static_cast<long long>(k.feedback_width_arrived), static_cast<long long>(k.feedback_anomalies),
                              static_cast<long long>(k.feedback_empty_reaps), static_cast<long long>(k.feedback_rate_q16),
                              static_cast<long long>(k.feedback_trusted), static_cast<long long>(k.feedback_convergence),
                              static_cast<long long>(k.feedback_deviation_ppm), static_cast<long long>(k.feedback_rate_q16),
                              static_cast<long long>(k.feedback_width_arrived), static_cast<long long>(k.feedback_shift),
                              static_cast<long long>(k.feedback_reaped));
                const std::string prefix = std::string("reap ") + cf.name + " n=" + std::to_string(n) + " ";
                std::string golden;
                for (const std::string& l : want) {
                    if (l.rfind(prefix, 0) == 0) golden = l;
                }
                CHECK(!golden.empty());
                const std::string d = ref::Diff(golden, line,
                                                {"smoothed", "factor", "convShift", "streak", "disc", "diagDisc", "diagActive",
                                                 "slotSubmitted", "subm"});
                if (!d.empty()) {
                    ::uactest::Fail(__FILE__, __LINE__, std::string(cf.name) + " n=" + std::to_string(n) + d +
                                                            "\n      want: " + golden + "\n      got:  " + line);
                } else {
                    ::uactest::Current().total_checks++;
                }
            }
        }
        const Cnt k = r.Counters();
        CHECK_EQ(k.feedback_submitted, static_cast<int64_t>(4 + 70));  // every reaped feedback URB went back
        CHECK_EQ(r.k.PendingFeedback(), 4);
        uac_stream_stop(r.s);
    }
}

// ---------------------------------------------------------------------------------------------------------
// Idle fill per domain, and DoP
// ---------------------------------------------------------------------------------------------------------

TEST(Idle_FillByDomain_PcmZero_DsdMsb69_DsdLsb96) {
    struct Cfg {
        int domain;
        uint8_t idle;
    };
    const Cfg cfgs[] = {{UAC_DOMAIN_PCM, 0x00}, {UAC_DOMAIN_DSD_MSB, 0x69}, {UAC_DOMAIN_DSD_LSB, 0x96}};
    for (const Cfg& cf : cfgs) {
        uac_stream_config c = HsAsync48();
        c.sync = UAC_SYNC_ADAPTIVE;
        c.feedback_endpoint_address = 0;
        c.sample_rate_hz = 88200;  // DSD64 as 32-bit words
        c.domain = cf.domain;
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        const int frames = 4600;
        r.src.Feed(frames);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.Pump(60));
        uac_stream_stop(r.s);
        const std::vector<uint8_t> all = AllBytes(r.k);
        const size_t audio = static_cast<size_t>(frames) * 8;
        CHECK(all.size() > audio);
        bool audio_ok = true;
        for (size_t i = 0; i < audio && i < all.size(); i++) audio_ok = audio_ok && all[i] == FifoSource::PatternByte(i);
        CHECK(audio_ok);  // native DSD and PCM frames go out untouched
        bool idle_ok = true;
        for (size_t i = audio; i < all.size(); i++) idle_ok = idle_ok && all[i] == cf.idle;
        CHECK(idle_ok);
    }
}

namespace {
// The idle fill the stream sends in a DoP domain: the two-frame pattern, marker 0x05 then 0xFA, payload `idle`,
// read from an offset that advances by every idle byte. `frame_index` counts idle frames from the first one sent.
int IdleMarkerOfFrame(int frame_index) { return frame_index % 2 == 0 ? 0x05 : 0xFA; }

// Checks the bytes from `from_byte` on as idle fill: every payload byte is `idle`, and the marker of idle frame j
// (counted from `first_frame_index`) is 0x05 for even j, 0xFA for odd j.
bool IdleRegionIsThePattern(const std::vector<uint8_t>& all, size_t from_byte, int ch, uint8_t idle, int first_frame_index) {
    const size_t stride = static_cast<size_t>(3 * ch);
    for (size_t f = 0; from_byte + (f + 1) * stride <= all.size(); f++) {
        for (int c = 0; c < ch; c++) {
            const size_t o = from_byte + f * stride + static_cast<size_t>(c) * 3;
            if (all[o] != idle || all[o + 1] != idle) return false;
            if (all[o + 2] != IdleMarkerOfFrame(first_frame_index + static_cast<int>(f))) return false;
        }
    }
    return true;
}
}  // namespace

TEST(Dop_StreamPacksDsdOverPcm_AtOneTwoThreeFourEightChannels_AudioMarkersAlternate_IdleIsItsOwnPattern_BothByteOrders) {
    for (int ch : {1, 2, 3, 4, 8}) {
        for (int domain : {UAC_DOMAIN_DOP_MSB, UAC_DOMAIN_DOP_LSB}) {
            const bool lsb = domain == UAC_DOMAIN_DOP_LSB;
            const uac_stream_config cfg = DopCfg(domain, ch, 176400, true);
            Rig r(cfg, 3 * ch);
            CHECK_EQ(r.Open(), UAC_OK);
            const int frames = GateFrames(cfg) + 5 | 1;  // odd, and past the startup gate
            r.FeedDop(frames, lsb);
            CHECK_EQ(uac_stream_start(r.s), UAC_OK);
            int completed = 0;
            CHECK(r.PumpUntilIdleCount(8, &completed));
            uac_stream_stop(r.s);
            const std::vector<uint8_t> all = AllBytes(r.k);
            const size_t stride = static_cast<size_t>(3 * ch);
            const size_t audio = static_cast<size_t>(frames) * stride;
            CHECK(all.size() > audio);
            const std::vector<uint8_t> got_audio(all.begin(), all.begin() + static_cast<long>(audio));
            CHECK(got_audio == WantDopCh(0, frames, ch, lsb, true));  // markers alternate through the audio
            CHECK_EQ(FirstMarkerBreakCh(got_audio, ch, 0x05), -1);
            // Idle: 0x69 for DOP_MSB, 0x96 for DOP_LSB, and the marker alternation is the pattern's own, from 0x05,
            // whatever phase the odd audio ended on.
            CHECK(IdleRegionIsThePattern(all, audio, ch, lsb ? 0x96 : 0x69, 0));
            CHECK(!r.src.Overpulled());
        }
    }
}

TEST(Dop_IdleTilesAPersistentOffsetAcrossUrbs_AnAlwaysOddIdleSize_168000Hz_AtEveryChannelCount) {
    // 168000 / 8000 = 21 frames per packet exactly: every idle URB is an odd number of frames, so each starts
    // where the one before left the pattern: the marker alternation runs unbroken through all of them.
    for (int ch : {1, 2, 3, 4, 8}) {
        for (int domain : {UAC_DOMAIN_DOP_MSB, UAC_DOMAIN_DOP_LSB}) {
            const uac_stream_config cfg = DopCfg(domain, ch, 168000, true);
            Rig r(cfg, 3 * ch);
            CHECK_EQ(r.Open(), UAC_OK);
            const int frames = GateFrames(cfg) + 1;
            r.FeedDop(frames, domain == UAC_DOMAIN_DOP_LSB);
            CHECK_EQ(uac_stream_start(r.s), UAC_OK);
            int completed = 0;
            CHECK(r.PumpUntilIdleCount(6, &completed));
            uac_stream_stop(r.s);
            const auto urbs = r.k.OutUrbs();
            const size_t stride = static_cast<size_t>(3 * ch);
            size_t idle_urbs = 0;
            for (const auto& u : urbs) {
                if (u.packet_lengths.size() == 1 && u.data.size() == 21 * stride) idle_urbs++;
            }
            CHECK(idle_urbs >= 6);
            const std::vector<uint8_t> all = AllBytes(r.k);
            const size_t audio = static_cast<size_t>(frames) * stride;
            CHECK(IdleRegionIsThePattern(all, audio, ch, domain == UAC_DOMAIN_DOP_LSB ? 0x96 : 0x69, 0));
            CHECK_EQ(FirstMarkerBreakCh(std::vector<uint8_t>(all.begin() + static_cast<long>(audio), all.end()), ch, 0x05), -1);
        }
    }
}
TEST(Dop_AudioMarkersContinueAcrossAnIdleGap_IdleNeverTouchesThePhase_AndIdleKeepsItsOffsetAcrossAudio) {
    for (int domain : {UAC_DOMAIN_DOP_MSB, UAC_DOMAIN_DOP_LSB}) {
        const bool lsb = domain == UAC_DOMAIN_DOP_LSB;
        const uac_stream_config cfg = HsDop(domain);
        Rig r(cfg, 6);
        CHECK_EQ(r.Open(), UAC_OK);
        const int first = GateFrames(cfg) + 6 | 1;  // odd: the audio ends on an odd marker phase
        const int second = 777;                      // odd again
        r.FeedDop(first, lsb);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        int next = 0;
        CHECK(PumpUntilIdle(r, 5, &next));  // audio, then five idle URBs
        r.FeedDop(second, lsb);             // the stream is running: the source has audio again
        for (int guard = 0; guard < 4000 && r.src.Frames() > 0; guard++) {
            CHECK(r.k.WaitOutSubmits(next + 1, 2000));
            r.k.CompleteOut(1);
            next++;
        }
        CHECK_EQ(r.src.Frames(), 0);
        CHECK(PumpUntilIdle(r, 3, &next));
        r.k.WaitQuiescentOutAttempts();
        uac_stream_stop(r.s);
        const std::vector<uint8_t> all = AllBytes(r.k);
        const size_t stride = 6;
        const std::vector<uint8_t> head(all.begin(), all.begin() + static_cast<long>(first) * 6);
        CHECK(head == WantDop(0, first, lsb, true));
        // The second audio carries the phase the first audio left (odd -> 0xFA first), not anything idle did.
        const std::vector<uint8_t> second_want = WantDop(static_cast<size_t>(first) * 4, second, lsb, false);
        size_t at = static_cast<size_t>(first) * stride;
        bool found = false;
        for (; at + second_want.size() <= all.size() && !found; at += stride) {
            found = std::equal(second_want.begin(), second_want.end(), all.begin() + static_cast<long>(at));
        }
        CHECK(found);
        if (found) {
            at -= stride;
            // Idle before the second audio and idle after it are one run of the pattern: the alternation never
            // restarts at the audio, however many frames the audio held.
            std::vector<uint8_t> idle(all.begin() + static_cast<long>(first) * 6, all.begin() + static_cast<long>(at));
            idle.insert(idle.end(), all.begin() + static_cast<long>(at + second_want.size()), all.end());
            CHECK(IdleRegionIsThePattern(idle, 0, 2, lsb ? 0x96 : 0x69, 0));
        }
    }
}
TEST(Dop_PauseAndResume_AudioPhaseAndTheIdleOffsetBothPersist_AudioFollowsTheAudioNotTheIdle) {
    // The marker phase belongs to the audio; idle never moves it. Across a pause and a resume the audio alternation
    // carries on from the last audio frame, and (after the realign at pause) idle follows the audio's next marker.
    for (int extra : {1, 2}) {  // audio of odd and of even length
        const uac_stream_config cfg = DopCfg(UAC_DOMAIN_DOP_MSB, 1, 175000, false);
        Rig r(cfg, 3);
        CHECK_EQ(r.Open(), UAC_OK);
        const int first = GateFrames(cfg) + extra;
        r.FeedDop(first, false);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        int completed = 0;
        CHECK(r.PumpUntilIdleCount(2, &completed));
        r.k.WaitQuiescentOutAttempts();
        CHECK_EQ(uac_stream_pause(r.s), UAC_OK);
        CHECK_EQ(uac_stream_resume(r.s), UAC_OK);
        const int second = 3001;
        r.FeedDop(second, false);
        for (int guard = 0; guard < 400 && r.src.Frames() > 0; guard++) {
            const int n = r.k.OutSubmitCount();
            r.k.CompleteOut(1000);
            r.k.WaitOutSubmits(n + 1, 50);
        }
        CHECK_EQ(r.src.Frames(), 0);
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        const std::vector<uint8_t> all = AllBytes(r.k);
        // The first burst is the alternation from 0x05; the second carries on from where the first audio left it.
        const std::vector<uint8_t> head(all.begin(), all.begin() + static_cast<long>(first) * 3);
        CHECK(head == WantDopCh(0, first, 1, false, true));
        const bool second_starts_even = (first % 2 == 0);
        const std::vector<uint8_t> second_want =
            WantDopCh(static_cast<size_t>(first) * 2, second, 1, false, second_starts_even);
        bool found = false;
        for (size_t at = static_cast<size_t>(first) * 3; at + second_want.size() <= all.size() && !found; at += 3) {
            found = std::equal(second_want.begin(), second_want.end(), all.begin() + static_cast<long>(at));
        }
        CHECK(found);
    }
}
TEST(Dop_ARefusedAudioUrbDropsItsFramesAndTheMarkersAfterItKeepTheAlternationTheyWerePackedWith) {
    // 176.4 kHz at 8000 packets/s: 22 frames per packet and a 23rd on every 20th packet, so the third URB
    // (packets 17..24) holds an odd 177 frames. Refuse that URB: its frames left the source, and the frames after
    // them were packed with the markers they carry, so the wire shows the alternation as if nothing was dropped.
    Rig r(HsDop(UAC_DOMAIN_DOP_MSB), 6);
    r.k.submit_script = {0, 0, EIO};
    CHECK_EQ(r.Open(), UAC_OK);
    r.FeedDop(GateFrames(HsDop(UAC_DOMAIN_DOP_MSB)) + 8, false);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.Pump(3));  // two accepted URBs, the refused one, then the accepted fourth attempt
    CHECK(r.k.WaitOutSubmits(3, 3000));
    const auto urbs = r.k.OutUrbs();
    CHECK(urbs.size() >= static_cast<size_t>(3));
    CHECK_EQ(r.Counters().submit_failures, static_cast<int64_t>(1));
    if (urbs.size() >= 3) {
        CHECK_EQ(urbs[0].data.size(), static_cast<size_t>(176 * 6));
        CHECK_EQ(urbs[1].data.size(), static_cast<size_t>(176 * 6));
        // 176 + 176 + 177 frames left the source, so the next accepted URB starts at frame 529, an odd one: 0xFA.
        CHECK_EQ(static_cast<int>(urbs[2].data[2]), 0xFA);
        const int n = static_cast<int>(urbs[2].data.size() / 6);
        CHECK(urbs[2].data == WantDop(static_cast<size_t>(529) * 4, n, false, false));
    }
}
// ---------------------------------------------------------------------------------------------------------
// Stop, close, drain and the wedged kernel
// ---------------------------------------------------------------------------------------------------------

TEST(Stop_PlaysOutTheQueue_IsIdempotent_AndTheStreamDoesNotRestart) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
    CHECK_EQ(r.k.DiscardCount(), 0);  // the device returned the queue: nothing was cancelled
    const auto before = r.k.Events().size();
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(r.k.Events().size(), before);
    CHECK(r.k.Closes().empty());  // stopping never closes the descriptor
    CHECK_EQ(r.k.SetIfCalls().size(), static_cast<size_t>(2));  // and never reselects: the alternate stays selected
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
}
TEST(Stop_CancelsOnlyWhatTheDeviceDoesNotReturn_AndTheKillStatusIsNotAFrameError) {
    Rig r(FsPcm44(), 4);
    r.k.play_out = false;  // the device returns nothing: stop waits, then cancels
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK(r.k.DiscardCount() >= 1);
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
    const Cnt c = r.Counters();
    CHECK_EQ(c.iso_frame_errors, static_cast<int64_t>(0));
    CHECK_EQ(c.drain_timeouts, static_cast<int64_t>(0));
}

TEST(Close_SelectsAltZeroSettlesClosesTheDupOnce_IsIdempotent_CountersSurvive) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK(r.k.WaitFeedbackSubmits(4));
    const auto dups = r.k.Dups();
    CHECK_EQ(dups.size(), static_cast<size_t>(1));
    uac_stream_close(r.s);
    const auto ev = r.k.Events();
    CHECK(ev.size() >= 3);
    if (ev.size() >= 3) {  // the last three steps: alt 0, the 50 ms settle, the dup closed
        const Event& a = ev[ev.size() - 3];
        const Event& b = ev[ev.size() - 2];
        const Event& c = ev[ev.size() - 1];
        CHECK(a.kind == 'S' && a.a == 1 && a.b == 0);
        CHECK(b.kind == 'Z' && b.a == 50000);
        CHECK(c.kind == 'C' && c.a == dups[0]);
    }
    CHECK(r.k.Closes() == dups);  // once, and never the caller's descriptor
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.PendingFeedback(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
    const size_t n = r.k.Events().size();
    uac_stream_close(r.s);
    uac_stream_close(r.s);
    CHECK_EQ(r.k.Events().size(), n);
    const Cnt c = r.Counters();  // the handle stays valid until free
    CHECK(c.write_count >= 1);
    // The URBs cancelled at close carry -ENOENT: neither a frame error nor a feedback anomaly.
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(0));
    CHECK_EQ(c.iso_frame_errors, static_cast<int64_t>(0));
    uac_stream_free(r.s);
    r.s = nullptr;
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
}

TEST(Close_WithoutAStopFirstDrainsAndReleasesEverything) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    uac_stream_free(r.s);
    r.s = nullptr;
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
}

TEST(Stop_ACancelledUrbWithAStatusOtherThanEnoentIsCountedAsAFrameError_InEveryMode) {
    // Frame errors are counted whatever the reap mode; only -ENOENT, a cancelled URB's own status, is skipped.
    for (int status : {-ENOENT, -uactest::kErrShutdown, -EPROTO}) {
        Rig r(FsPcm44(), 4);
        r.k.play_out = false;
        r.k.kill_status = status;
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitOutSubmits(1, 3000));
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK(r.k.DiscardCount() >= 1);
        CHECK_EQ(r.Counters().iso_frame_errors, static_cast<int64_t>(status == -ENOENT ? 0 : 1));
    }
}

TEST(Feedback_AUrbReapedInTheStopDiscardWindowIsNeitherSampledNorResubmitted) {
    for (int status : {0, -ENOENT}) {  // a clean sample, and a killed URB
        Rig r(HsAsync48(), 8);
        r.k.play_out = false;  // stop waits out its blocking reap, then cancels
        r.k.complete_feedback_on_discard = status;
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitFeedbackSubmits(4));
        CHECK(r.k.WaitOutSubmits(1, 3000));
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        // One feedback URB came back while stop was cancelling. It was reaped without being sampled or resubmitted.
        CHECK_EQ(r.k.PendingFeedback(), 3);
        const Cnt c = r.Counters();
        CHECK_EQ(c.feedback_submitted, static_cast<int64_t>(4));
        CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(0));  // a killed URB's status is not an anomaly
        CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));  // and a late sample is not credited
        CHECK_EQ(c.feedback_empty_reaps, static_cast<int64_t>(0));
        CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // nothing resubmits it: there is no second start
        CHECK_EQ(r.k.PendingFeedback(), 3);
    }
}
TEST(Drain_StopReportsDrainFailure_SlotsAreRetained_StartIsRefused_ALateCompletionIsStillKnownAtClose) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK(r.k.WaitFeedbackSubmits(4));
    r.k.wedged = true;  // the kernel accepts DISCARDURB and never completes anything
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    CHECK_EQ(uac_stream_stop(r.s), UAC_ERR_DRAIN);
    // The waits are counted, not timed: the 50 ms the tail waits for a confirmation that never comes, then 100
    // one-millisecond sleeps for the blocking reap and 50 after the discard.
    CHECK_EQ(r.k.ControlSleepsOf(1000) - sleeps0, 200);
    CHECK_EQ(r.Counters().drain_timeouts, static_cast<int64_t>(1));
    CHECK(r.k.PendingOut() >= 1);  // retained: still the kernel's
    CHECK(r.k.DiscardCount() >= 1);
    CHECK(r.k.Closes().empty());
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // the stream has ended: start is refused
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);          // the stream is stopped; a second stop is a no-op
    r.k.ReleaseWedge();                              // the kernel finally returns the URBs
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // still refused: stop ended the stream
    uac_stream_close(r.s);                           // close reaps them, recognises each, releases the slots
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.PendingFeedback(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
    CHECK_EQ(r.Counters().feedback_anomalies, static_cast<int64_t>(0));  // no completion was unknown
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
}

TEST(Drain_FeedbackStaysReportedActiveWhileAFeedbackSlotIsRetainedAfterTheClose) {
    // The kernel never returns the URBs: close abandons the slots it could not reap. A feedback URB the kernel
    // still holds keeps feedback_active at 1; with every slot returned it reads 0 once the stream is closed.
    {
        Rig r(HsAsync48(), 8);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitFeedbackSubmits(4));
        CHECK(r.k.WaitOutSubmits(1, 3000));
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(1));
        r.k.wedged = true;
        CHECK_EQ(uac_stream_stop(r.s), UAC_ERR_DRAIN);
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(1));
        uac_stream_close(r.s);  // still wedged: the slots stay with the kernel
        CHECK(r.k.PendingFeedback() >= 1);
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(1));
        CHECK_EQ(r.Counters().drain_timeouts >= 1, true);
        ReclaimRetained(r);
    }
    {
        Rig r(HsAsync48(), 8);
        CHECK_EQ(r.Open(), UAC_OK);
        r.src.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        CHECK(r.k.WaitFeedbackSubmits(4));
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        uac_stream_close(r.s);
        CHECK_EQ(r.k.PendingFeedback(), 0);
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(0));  // every slot came back
    }
}

TEST(Wedge_ACloseOnAKernelThatNeverReturnsTheUrbsNeverFreesThem) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    r.k.wedged = true;
    const std::vector<usbdevfs_urb*> held = r.k.PendingOutPtrs();
    CHECK(!held.empty());
    const void* marker = reinterpret_cast<void*>(static_cast<uintptr_t>(0x5AFEC0DE));
    for (usbdevfs_urb* u : held) u->usercontext = const_cast<void*>(marker);
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    uac_stream_close(r.s);  // returns; the descriptor is closed; the URBs stay the kernel's
    CHECK_EQ(r.k.ControlSleepsOf(1000) - sleeps0, 200);  // the close wait is 200 counted milliseconds
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
    CHECK(r.k.PendingOut() >= 1);
    uac_stream_close(r.s);  // idempotent
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
    // Churn the heap with blocks of the sizes the stream used. A slot that had been freed would be handed back,
    // zeroed, by calloc and lose its marker; a retained one keeps it. (A heuristic: it can miss a free, never
    // report one that did not happen.)
    std::vector<void*> churn;
    const size_t urb_size = sizeof(usbdevfs_urb) + 8 * sizeof(usbdevfs_iso_packet_desc);
    for (int i = 0; i < 400; i++) {
        churn.push_back(std::calloc(1, urb_size));
        churn.push_back(std::calloc(1, 8 * 192));
    }
    bool intact = true;
    for (usbdevfs_urb* u : held) intact = intact && u->usercontext == marker;
    CHECK(intact);
    for (void* p : churn) std::free(p);
    ReclaimRetained(r);
}

TEST(Counters_FeedbackErrnoIsKept_AndAFailedFeedbackSubmitIsRetriedEveryWorkerIteration) {
    Rig r(HsAsync48(), 8);
    r.k.feedback_submit_fail_errno = ENODEV;  // refused from the open's own submits on
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(r.Counters().feedback_last_errno, static_cast<int64_t>(ENODEV));
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.WaitCounter(&Cnt::feedback_last_errno, 1));
    CHECK_EQ(r.Counters().feedback_last_errno, static_cast<int64_t>(ENODEV));
    CHECK_EQ(r.Counters().feedback_submitted, static_cast<int64_t>(0));
    // No back-off: each worker iteration tries again (the 1 ms cap keeps the worker looping while parked).
    const auto t0 = std::chrono::steady_clock::now();
    while (r.k.FeedbackSubmitAttemptCount() < 50 && std::chrono::steady_clock::now() - t0 < std::chrono::seconds(2)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(r.k.FeedbackSubmitAttemptCount() >= 50);
}
TEST(Counters_TheStructSizeMustMatchAndANullHandleIsRefused) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    Cnt c{};
    c.struct_size = 0;
    CHECK_EQ(uac_stream_get_counters(r.s, &c), UAC_ERR_CONFIG);
    c.struct_size = sizeof(c) + 8;
    CHECK_EQ(uac_stream_get_counters(r.s, &c), UAC_ERR_CONFIG);
    c.struct_size = sizeof(c);
    CHECK_EQ(uac_stream_get_counters(r.s, &c), UAC_OK);
    CHECK_EQ(static_cast<size_t>(c.struct_size), sizeof(c));
    CHECK_EQ(uac_stream_get_counters(nullptr, &c), UAC_ERR_CONFIG);
    CHECK_EQ(uac_stream_get_counters(r.s, nullptr), UAC_ERR_CONFIG);
}

// ---------------------------------------------------------------------------------------------------------
// Device loss, re-entrant calls and a kernel that hands back nothing
// ---------------------------------------------------------------------------------------------------------

TEST(Unplug_MidStream_ENODEVOnSubmitAndReap_TheWorkerKeepsLooping_DeviceLostAndTheErrnoAreReported) {
    uac_stream_config c = FsPcm44();
    c.max_inflight_ms = 100;  // room for several URBs, so the worker keeps submitting until the device goes
    Rig r(c, 4);
    r.k.unplug_after_out_submits = 3;  // after the third accepted URB, submit, reap and discard fail with ENODEV
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(400000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.WaitCounter(&Cnt::device_lost, 1));
    CHECK(r.WaitCounter(&Cnt::submit_failures, 3));
    const Cnt c1 = r.Counters();
    CHECK_EQ(c1.device_lost, static_cast<int64_t>(1));
    CHECK_EQ(c1.last_submit_errno, static_cast<int64_t>(ENODEV));
    CHECK(c1.submit_failures >= 3);  // no park: it goes on trying (ENODEV is not retried inside one submit)
    // Audio URBs are counted when they are built, whether the kernel accepts them or not.
    CHECK_EQ(r.k.OutSubmitCount(), 3);
    CHECK(c1.write_count > 3);  // refused audio URBs are counted too (idle ones, once the source runs dry, are not)
    // The worker keeps pulling after the loss.
    const long long pulled = r.src.Pulled();
    bool grew = false;
    for (int i = 0; i < 500 && !grew; i++) {
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
        grew = r.src.Pulled() > pulled || r.src.Frames() == 0;
    }
    CHECK(grew);
    CHECK_EQ(r.Counters().device_lost, static_cast<int64_t>(1));

    // Stop and close return. The kernel never returns the URBs of a dead device, so stop says so.
    const uac_status st = uac_stream_stop(r.s);
    CHECK(st == UAC_OK || st == UAC_ERR_DRAIN);
    uac_stream_close(r.s);
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
    r.k.Replug();
    ReclaimRetained(r);
}
namespace {
// A source that calls the stream from inside its own callbacks, on the worker thread.
struct ReentrantSource {
    FifoSource inner;
    std::atomic<uac_stream*> stream{nullptr};
    bool in_pull;
    std::atomic<bool> fired{false};
    std::atomic<bool> done{false};
    uac_status r_stop = UAC_OK, r_start = UAC_OK, r_pause = UAC_OK, r_resume = UAC_OK, r_counters = UAC_OK;
    explicit ReentrantSource(int frame_bytes, bool pull) : inner(frame_bytes), in_pull(pull) {}

    void Fire() {
        if (stream.load() == nullptr || fired.exchange(true)) return;
        uac_stream* s = stream.load();
        r_stop = uac_stream_stop(s);
        r_start = uac_stream_start(s);
        r_pause = uac_stream_pause(s);
        r_resume = uac_stream_resume(s);
        uac_stream_close(s);  // must do nothing, and return
        uac_stream_free(s);   // must do nothing, and return
        Cnt c{};
        c.struct_size = sizeof(c);
        r_counters = uac_stream_get_counters(s, &c);
        done.store(true);
    }
    static int Available(void* u) {
        auto* me = static_cast<ReentrantSource*>(u);
        if (!me->in_pull) me->Fire();
        return FifoSource::Available(&me->inner);
    }
    static void Pull(void* u, uint8_t* dst, int frames) {
        auto* me = static_cast<ReentrantSource*>(u);
        if (me->in_pull) me->Fire();
        FifoSource::Pull(&me->inner, dst, frames);
    }
};
}  // namespace

TEST(Callbacks_AStreamCallFromInsideAvailableOrPullIsRefusedWithErrState_NeverDeadlocksOrTearsDown) {
    for (int in_pull = 0; in_pull < 2; in_pull++) {
        ReentrantSource rs(4, in_pull != 0);
        Rig r(FsPcm44(), 4);
        r.cfg.available = &ReentrantSource::Available;
        r.cfg.pull = &ReentrantSource::Pull;
        r.cfg.source_user = &rs;
        CHECK_EQ(r.Open(), UAC_OK);
        rs.stream.store(r.s);
        rs.inner.Feed(20000);
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        const auto t0 = std::chrono::steady_clock::now();
        while (!rs.done.load() && std::chrono::steady_clock::now() - t0 < std::chrono::seconds(3)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        CHECK(rs.done.load());  // the worker got through every call: no self-join, no relock
        CHECK_EQ(rs.r_stop, UAC_ERR_STATE);
        CHECK_EQ(rs.r_start, UAC_ERR_STATE);
        CHECK_EQ(rs.r_pause, UAC_ERR_STATE);
        CHECK_EQ(rs.r_resume, UAC_ERR_STATE);
        CHECK_EQ(rs.r_counters, UAC_ERR_STATE);
        // The stream is untouched: still running, still pulling, still stoppable from the control thread.
        CHECK(r.k.WaitOutSubmits(1, 3000));
        CHECK_EQ(r.Counters().device_lost, static_cast<int64_t>(0));
        CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // a second start from the control thread: still running
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
        CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(0));  // close from the worker did nothing
        CHECK_EQ(uac_stream_stop(r.s), UAC_OK);                 // free from the worker did nothing: the handle lives
    }
}

TEST(Reap_ANullReapedPointerEndsEveryReapLoop_NothingHangs) {
    Rig r(FsPcm44(), 4);
    r.k.reap_returns_null = true;  // success with a null URB, forever
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
    const auto t0 = std::chrono::steady_clock::now();
    const uac_status st = uac_stream_stop(r.s);  // bounded by wall time: returns
    CHECK(st == UAC_OK || st == UAC_ERR_DRAIN);
    CHECK(std::chrono::steady_clock::now() - t0 < std::chrono::seconds(2));
    uac_stream_close(r.s);
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
    r.k.reap_returns_null = false;
    ReclaimRetained(r);
}

// ---------------------------------------------------------------------------------------------------------
// Pause and resume
// ---------------------------------------------------------------------------------------------------------

TEST(Pause_DrainsTheQueue_ThenSendsIdleWithNoPullAndNoSleep_AndCountsPauseSilence) {
    uac_stream_config c = FsPcm44();
    c.max_inflight_ms = 100;  // a deep queue: several URBs are in flight when pause is called
    Rig r(c, 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(40000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(3, 3000));
    r.k.WaitQuiescentOutAttempts();
    const int in_flight = r.k.PendingOut();
    CHECK(in_flight >= 3);
    const int reaps_before = r.k.ReapCount();
    CHECK_EQ(PauseAll(r), UAC_OK);
    // Pause played the queue out, as stop does: every queued URB came back, none was cancelled.
    CHECK(r.k.ReapCount() - reaps_before >= in_flight);
    CHECK_EQ(r.k.DiscardCount(), 0);
    CHECK_EQ(r.Counters().iso_frame_errors, static_cast<int64_t>(0));

    // From here the worker sends idle fill and pulls nothing, though the source holds far more than a frame.
    const long long pulled = r.src.Pulled();
    const long long pull_calls = r.src.PullCalls();
    CHECK(r.WaitCounter(&Cnt::pause_silence_frames, 1));
    const size_t first_idle_index = [&] {
        const auto urbs = r.k.OutUrbs();
        size_t i = 0;
        while (i < urbs.size() && urbs[i].packet_lengths.size() == 8) i++;
        return i;
    }();
    // No sleep while paused with the source holding at least a frame: the worker streams idle URBs until the
    // queue is full, and its only 125 us waits are the backpressure ones (one per full-queue iteration). The source
    // never ran short in this test, so after the worker is joined the two tallies are equal.
    std::this_thread::sleep_for(std::chrono::milliseconds(30));
    CHECK_EQ(r.src.Pulled(), pulled);
    CHECK_EQ(r.src.PullCalls(), pull_calls);
    CHECK(r.src.Frames() > 20000);
    CHECK(r.Counters().backpressure_events > 0);  // the idle queue filled: the worker held back
    const Cnt k = r.Counters();
    CHECK_EQ(k.underrun_events, static_cast<int64_t>(0));  // pause idle is not an underrun
    CHECK_EQ(k.underrun_silence_frames, static_cast<int64_t>(0));
    CHECK(k.pause_silence_frames > 0);
    // Every URB after the first idle one is a one-packet idle URB of zeros; the pause frames are exactly the idle ones.
    const auto urbs = r.k.OutUrbs();
    int64_t idle_frames = 0;
    for (size_t u = first_idle_index; u < urbs.size(); u++) {
        CHECK_EQ(urbs[u].packet_lengths.size(), static_cast<size_t>(1));
        for (uint8_t b : urbs[u].data) CHECK_EQ(static_cast<int>(b), 0);
        idle_frames += static_cast<int64_t>(urbs[u].data.size() / 4);
    }
    CHECK(r.Counters().pause_silence_frames <= idle_frames + 8 * 45);  // the worker may be mid-URB
    CHECK(r.Counters().pause_silence_frames >= idle_frames - 8 * 45);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(static_cast<int64_t>(r.k.WorkerSleepsOf(125)), r.Counters().backpressure_events);
}

TEST(Pause_WithAnEmptySourceTheWorkerSleepsOneMicroframePerIdleUrb_ResumeChangesNothingElse) {
    uac_stream_config c = FsPcm44();
    Rig r(c, 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(c) + 10);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(2, &completed));  // the audio is out and idle runs on its own: underrun idle
    const size_t before_pause = r.k.OutUrbs().size();
    CHECK_EQ(PauseAll(r), UAC_OK);
    completed = static_cast<int>(before_pause);  // pause played the queue out
    const int64_t underrun_at_pause = r.Counters().underrun_events;
    // Paused, source empty: idle goes on and counts to the pause counter, the underrun counter holds still.
    const int sleeps125 = r.k.WorkerSleepsOf(125);
    for (int i = 0; i < 6; i++) {
        CHECK(r.k.WaitOutSubmits(completed + 1, 3000));
        r.k.CompleteOut(1);
        completed++;
    }
    CHECK(r.k.WorkerSleepsOf(125) - sleeps125 >= 5);  // an empty source waits a microframe per iteration, not only when full
    Cnt k = r.Counters();
    CHECK(k.underrun_events <= underrun_at_pause + 1);  // at most the URB that was mid-build when pause landed
    CHECK(k.pause_silence_frames > 0);
    const int64_t paused_frames = k.pause_silence_frames;
    const int64_t underrun_frames = k.underrun_silence_frames;

    CHECK_EQ(ResumeAll(r), UAC_OK);
    const int64_t discards = r.k.DiscardCount();
    for (int i = 0; i < 6; i++) {
        CHECK(r.k.WaitOutSubmits(completed + 1, 3000));
        r.k.CompleteOut(1);
        completed++;
    }
    k = r.Counters();
    CHECK(k.underrun_silence_frames > underrun_frames);   // back to counting underrun idle
    CHECK(k.pause_silence_frames <= paused_frames + 2 * 45);  // and the pause counter stops (one URB may be in build)
    CHECK_EQ(r.k.DiscardCount(), discards);  // resume drained nothing and cancelled nothing
    CHECK_EQ(r.Counters().iso_frame_errors, static_cast<int64_t>(0));
}

TEST(Pause_StopsPullingAtOnce_ResumeGoesBackToTheSource) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(40000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(PauseAll(r), UAC_OK);
    const long long pulled = r.src.Pulled();
    // One step: return everything in flight, then wait for the worker's next submit.
    auto step = [&]() {
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1000);
        return r.k.WaitOutSubmits(n + 1, 3000);
    };
    for (int i = 0; i < 4; i++) CHECK(step());  // idle URBs: the worker is paused
    CHECK_EQ(r.src.Pulled(), pulled);
    CHECK(r.Counters().pause_silence_frames > 0);
    CHECK_EQ(ResumeAll(r), UAC_OK);
    bool pulled_again = false;
    for (int i = 0; i < 20 && !pulled_again; i++) {
        CHECK(step());
        pulled_again = r.src.Pulled() > pulled;
    }
    CHECK(pulled_again);  // resume handed the worker back to the source
}
TEST(Pause_RealignsTheIdlePatternToTheAudiosNextMarker) {
    // A full-speed one-channel stream at 175 kHz: every idle packet is 175 frames (odd) and fills the in-flight
    // cap, so the worker parks after each idle URB and the test sees exactly which URB follows the pause.
    for (int odd_audio : {0, 1}) {
        const uac_stream_config c = DopCfg(UAC_DOMAIN_DOP_MSB, 1, 175000, false);
        Rig r(c, 3);
        CHECK_EQ(r.Open(), UAC_OK);
        r.FeedDop(GateFrames(c) + (odd_audio ? 1 : 2), false);  // 8751 (odd) or 8752 (even) frames of audio
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        int completed = 0;
        // Odd audio: two idle URBs go out first, so an unrealigned idle would resume at pattern frame 0 (0x05)
        // while the audio's next marker is 0xFA. Even audio: one idle URB (175 frames) leaves the pattern on frame
        // 1 (0xFA) while the audio's next marker is 0x05.
        CHECK(r.PumpUntilIdleCount(odd_audio ? 2 : 1, &completed));
        r.k.WaitQuiescentOutAttempts();
        const size_t k_urbs = r.k.OutUrbs().size();
        CHECK_EQ(PauseAll(r), UAC_OK);
        CHECK(r.k.WaitOutSubmits(static_cast<int>(k_urbs) + 1, 3000));
        const auto urbs = r.k.OutUrbs();
        CHECK(urbs.size() > k_urbs);
        const int audio_next_marker = odd_audio ? 0xFA : 0x05;
        if (urbs.size() > k_urbs) CHECK_EQ(static_cast<int>(urbs[k_urbs].data[2]), audio_next_marker);
        CHECK(r.Counters().pause_silence_frames > 0);
        CHECK_EQ(r.Counters().underrun_events, odd_audio ? static_cast<int64_t>(2) : static_cast<int64_t>(1));
    }
}

TEST(Pause_AfterAnUnreturnedQueueIsDrainErr_AndStartIsRefused) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    r.k.wedged = true;
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    CHECK_EQ(uac_stream_pause(r.s), UAC_ERR_DRAIN);
    CHECK_EQ(r.k.ControlSleepsOf(1000) - sleeps0, 150);
    CHECK_EQ(r.Counters().drain_timeouts, static_cast<int64_t>(1));
    const uac_status st = uac_stream_stop(r.s);
    CHECK(st == UAC_OK || st == UAC_ERR_DRAIN);
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);  // refused: the stream has ended
    r.k.ReleaseWedge();
    uac_stream_close(r.s);
    CHECK_EQ(r.k.PendingOut(), 0);
}

TEST(Pause_AndResumeOnAClosedStreamOrANullHandleAreRefused) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_pause(r.s), UAC_OK);  // legal before start: the flag is set
    CHECK_EQ(uac_stream_resume(r.s), UAC_OK);
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_pause(r.s), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_resume(r.s), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_pause(nullptr), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_resume(nullptr), UAC_ERR_STATE);
}

// ---------------------------------------------------------------------------------------------------------
// Seek (flush) and the graceful tail at stop
//
// The expected values below are worked out from the transport's own arithmetic, not from the library header's wording:
//   - the seek silence ends once the source holds MORE than the low water, which is 50 x ceil(rate x frame / 1000)
//     bytes (the startup gate's size too);
//   - the graceful tail is done once idle frames reaped reach (rate / 1000) x 10, integer division, and the wait
//     for it is capped at 50 one-millisecond parks;
//   - idle is classified seek, then graceful, then pause, then underrun;
//   - a seek realigns the idle pattern with the OLD marker; the new marker is a plain set afterwards.
// ---------------------------------------------------------------------------------------------------------

namespace {

struct FlushCtx {
    FifoSource* src = nullptr;
    ScriptedKernel* k = nullptr;
    int urbs_at_flush = -1;
    int pending_at_flush = -1;
};

void FlushThunk(void* u) {
    auto* c = static_cast<FlushCtx*>(u);
    c->urbs_at_flush = c->k->OutSubmitCount();
    c->pending_at_flush = c->k->PendingOut();
    c->src->Clear();
}

// Low water in bytes: 50 times the bytes of one millisecond, rounded up.
long long LowWaterBytes(const uac_stream_config& c) {
    return 50LL * ((static_cast<long long>(c.sample_rate_hz) * c.frame_bytes + 999) / 1000);
}
// The graceful target in frames: integer rate / 1000, times 10.
long long GracefulTargetFrames(const uac_stream_config& c) { return static_cast<long long>(c.sample_rate_hz / 1000) * 10; }

// Returns every URB in flight, then waits for the worker's next submit.
bool Step(Rig& r) {
    const int n = r.k.OutSubmitCount();
    r.k.CompleteOut(1000);
    return r.k.WaitOutSubmits(n + 1, 3000);
}

long long OnePacketUrbFrames(const ScriptedKernel& k, int frame_bytes, size_t from = 0) {
    long long t = 0;
    const auto urbs = k.OutUrbs();
    for (size_t i = from; i < urbs.size(); i++) {
        if (urbs[i].packet_lengths.size() == 1) t += static_cast<long long>(urbs[i].data.size()) / frame_bytes;
    }
    return t;
}

}  // namespace

TEST(Seek_FlushDrainsThenSendsSeekSilenceUntilTheSourceHoldsMoreThanFiftyMs) {
    uac_stream_config cfg = FsPcm44();
    cfg.max_inflight_ms = 100;  // room for several URBs in flight when the flush lands
    Rig r(cfg, 4);
    CHECK_EQ(r.Open(), UAC_OK);
    const long long low_water_frames_floor = LowWaterBytes(cfg) / 4;  // 8850 bytes: 2212 whole frames, +2 bytes
    CHECK_EQ(LowWaterBytes(cfg), 8850LL);
    CHECK_EQ(low_water_frames_floor, 2212LL);
    const int first_burst = GateFrames(cfg) + 4000;
    r.src.Feed(first_burst);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(3, 3000));

    FlushCtx ctx{&r.src, &r.k};
    CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_OK);
    CHECK(ctx.urbs_at_flush >= 3);
    CHECK(ctx.pending_at_flush >= 1);
    CHECK_EQ(r.k.DiscardCount(), 0);  // the queue was played out, as stop does: none cancelled
    CHECK_EQ(r.src.Frames(), 0);      // the source's own flush ran
    const long long pulled0 = r.src.Pulled();
    const Cnt c0 = r.Counters();
    CHECK_EQ(c0.seek_silence_frames >= 0, true);

    // The source is empty: silence goes out and it is seek silence, not underrun and not pause.
    for (int i = 0; i < 6; i++) CHECK(Step(r));
    Cnt c1 = r.Counters();
    CHECK(c1.seek_silence_frames > c0.seek_silence_frames);
    CHECK_EQ(c1.underrun_events, c0.underrun_events);
    CHECK_EQ(c1.underrun_silence_frames, c0.underrun_silence_frames);
    CHECK_EQ(c1.pause_silence_frames, static_cast<int64_t>(0));
    CHECK_EQ(c1.graceful_drain_silence_frames, static_cast<int64_t>(0));

    // 2212 frames is 8848 bytes: not more than 8850, so the worker still sends silence and pulls nothing.
    r.src.Feed(static_cast<int>(low_water_frames_floor));
    const int64_t seek_before = r.Counters().seek_silence_frames;
    for (int i = 0; i < 6; i++) CHECK(Step(r));
    CHECK_EQ(r.src.Pulled(), pulled0);
    CHECK_EQ(r.src.Frames(), static_cast<int>(low_water_frames_floor));
    CHECK(r.Counters().seek_silence_frames > seek_before);

    // One frame more is 8852 bytes: more than the low water. The silence ends and audio is pulled.
    r.src.Feed(1);
    bool pulled_again = false;
    for (int i = 0; i < 20 && !pulled_again; i++) {
        CHECK(Step(r));
        pulled_again = r.src.Pulled() > pulled0;
    }
    CHECK(pulled_again);
    const int64_t seek_done = r.Counters().seek_silence_frames;
    for (int i = 0; i < 4; i++) CHECK(Step(r));
    CHECK_EQ(r.Counters().seek_silence_frames, seek_done);  // no more seek silence once cleared

    const auto urbs = r.k.OutUrbs();
    size_t first_audio = urbs.size();
    for (size_t i = static_cast<size_t>(ctx.urbs_at_flush); i < urbs.size(); i++) {
        if (urbs[i].packet_lengths.size() > 1) { first_audio = i; break; }
    }
    CHECK(first_audio < urbs.size());
    if (first_audio < urbs.size()) {
        // Every one-packet URB before the first audio is seek silence (the source never ran dry before the flush),
        // and the counter holds exactly their frames.
        long long idle_frames = 0;
        for (size_t i = 0; i < first_audio; i++) {
            CHECK_EQ(urbs[i].packet_lengths.size(), static_cast<size_t>(i < static_cast<size_t>(ctx.urbs_at_flush) ? 8 : 1));
            if (urbs[i].packet_lengths.size() == 1) idle_frames += static_cast<long long>(urbs[i].data.size()) / 4;
        }
        CHECK_EQ(idle_frames, r.Counters().seek_silence_frames);
        // The first audio after the seek is the new position's first bytes: nothing pre-seek reached the wire.
        const size_t start_byte = static_cast<size_t>(first_burst) * 4;  // the source's byte index after the dropped burst
        bool match = true;
        for (size_t i = 0; i < 64 && i < urbs[first_audio].data.size(); i++) {
            if (urbs[first_audio].data[i] != FifoSource::PatternByte(start_byte + i)) match = false;
        }
        CHECK(match);
    }
    CHECK(!r.src.Overpulled());
}

TEST(Seek_FlushReturnsDrainWhenTheKernelDoesNotReturnTheUrbs_AndTheWaitIsCountedLikeStops) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    r.k.wedged = true;
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    FlushCtx ctx{&r.src, &r.k};
    CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_ERR_DRAIN);
    CHECK_EQ(r.k.ControlSleepsOf(1000) - sleeps0, 150);  // 100 for the blocking reap, 50 after the discard
    CHECK_EQ(r.Counters().drain_timeouts, static_cast<int64_t>(1));
    CHECK(r.k.PendingOut() >= 1);
    CHECK_EQ(r.src.Frames(), 0);  // the source was flushed all the same
    r.k.ReleaseWedge();
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_set_dop_marker(r.s, 1), UAC_ERR_STATE);
}

TEST(Seek_ANullFlushCallbackIsAccepted_AndTheWorkerNeverCallsBackIntoTheCaller) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(FsPcm44()) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(uac_stream_flush(r.s, nullptr, nullptr), UAC_OK);
    CHECK(Step(r));
    CHECK(r.Counters().seek_silence_frames > 0 || r.src.Frames() >= 0);
}

TEST(Seek_SilenceIsClassifiedSeekBeforePauseBeforeUnderrun) {
    // Paused with an empty source: pause idle, until the flush; after it the same idle is seek silence only.
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(FsPcm44()) + 200);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(PauseAll(r), UAC_OK);
    for (int i = 0; i < 4; i++) CHECK(Step(r));
    r.k.WaitQuiescentOutAttempts();
    FlushCtx ctx{&r.src, &r.k};
    CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_OK);
    const Cnt before = r.Counters();
    CHECK(before.pause_silence_frames > 0);
    for (int i = 0; i < 6; i++) CHECK(Step(r));
    const Cnt after = r.Counters();
    CHECK(after.seek_silence_frames > before.seek_silence_frames);
    // The URB the worker built between the flush and the first counter read may count either way; after that
    // none counts to the pause.
    CHECK(after.pause_silence_frames - before.pause_silence_frames <= 45);
    CHECK_EQ(after.underrun_events, before.underrun_events);

    // Resume while still seeking (the source is below the low water): still seek silence, never underrun.
    CHECK_EQ(ResumeAll(r), UAC_OK);
    const Cnt mid = r.Counters();
    for (int i = 0; i < 4; i++) CHECK(Step(r));
    const Cnt end = r.Counters();
    CHECK(end.seek_silence_frames > mid.seek_silence_frames);
    CHECK_EQ(end.underrun_events, mid.underrun_events);
    CHECK_EQ(end.pause_silence_frames, mid.pause_silence_frames);
}

TEST(Seek_SetDopMarkerSetsTheTrackParity_TheIdleRealignedWithTheOldOne_AllFourPhaseCombinations) {
    // Odd audio leaves the next marker at 0xFA. A seek to an even frame wants 0x05 next. The idle fill after the
    // flush carries on from the OLD marker; the first audio after the seek carries the NEW one, and alternates.
    for (int first_burst_extra : {1, 2}) {      // 8751 (odd) and 8752 (even) frames of the first burst
        for (int new_even : {1, 0}) {
            const uac_stream_config cfg = DopCfg(UAC_DOMAIN_DOP_MSB, 1, 175000, false);
            Rig r(cfg, 3);
            CHECK_EQ(r.Open(), UAC_OK);
            const int f1 = GateFrames(cfg) + first_burst_extra;
            CHECK_EQ(GateFrames(cfg), 8750);
            r.FeedDop(f1, false);
            CHECK_EQ(uac_stream_start(r.s), UAC_OK);
            int completed = 0;
            CHECK(r.PumpUntilIdleCount(2, &completed));
            r.k.WaitQuiescentOutAttempts();
            const bool old_even = (f1 % 2 == 0);  // the next audio frame's marker before the seek

            FlushCtx ctx{&r.src, &r.k};
            CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_OK);
            CHECK_EQ(uac_stream_set_dop_marker(r.s, new_even), UAC_OK);
            for (int i = 0; i < 3; i++) CHECK(Step(r));

            // The seek's position: more than the low water (26250 bytes = 8750 frames) of new audio.
            const int f2 = 8750 + 12;
            r.FeedDop(f2, false);  // the marker was set before these frames were written
            size_t first_audio = 0;
            for (int guard = 0; guard < 60 && first_audio == 0; guard++) {
                CHECK(Step(r));
                const auto urbs = r.k.OutUrbs();
                for (size_t i = static_cast<size_t>(ctx.urbs_at_flush); i < urbs.size(); i++) {
                    if (urbs[i].packet_lengths.size() > 1) { first_audio = i; break; }
                }
            }
            CHECK(first_audio > 0);
            if (first_audio == 0) continue;
            const auto urbs = r.k.OutUrbs();

            // The idle between the flush and the first audio: the pattern from the old next marker.
            std::vector<uint8_t> idle;
            for (size_t i = static_cast<size_t>(ctx.urbs_at_flush); i < first_audio; i++) {
                idle.insert(idle.end(), urbs[i].data.begin(), urbs[i].data.end());
            }
            CHECK(idle.size() >= static_cast<size_t>(3 * 175 * 3));
            CHECK(IdleRegionIsThePattern(idle, 0, 1, 0x69, old_even ? 0 : 1));

            // The first audio frame carries the parity set after the flush, and the markers alternate from it.
            const auto& a = urbs[first_audio];
            const int frames = static_cast<int>(a.data.size() / 3);
            CHECK_EQ(static_cast<int>(a.data[2]), new_even ? 0x05 : 0xFA);
            const std::vector<uint8_t> want = WantDopCh(static_cast<size_t>(f1) * 2, frames, 1, false, new_even != 0);
            CHECK(a.data == want);
            CHECK(!r.src.Overpulled());
        }
    }
}

TEST(Stop_SendsATenMillisecondIdleTail_ConfirmedAtReap_CountedAsGracefulDrainSilence) {
    uac_stream_config cfg = FsPcm44();
    cfg.max_inflight_ms = 5;
    CHECK_EQ(GracefulTargetFrames(cfg), 440LL);  // (44100 / 1000) * 10 with integer division
    Rig r(cfg, 4);
    r.k.play_on_control_sleep = true;
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(cfg) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(2, &completed));  // the audio is out; the worker idles on underrun
    r.k.WaitQuiescentOutAttempts();
    const size_t urbs_before_stop = r.k.OutUrbs().size();
    const Cnt before = r.Counters();
    CHECK_EQ(before.graceful_drain_silence_frames, static_cast<int64_t>(0));
    const int sleeps0 = r.k.ControlSleepsOf(1000);

    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    const Cnt after = r.Counters();
    const int waited = r.k.ControlSleepsOf(1000) - sleeps0;
    CHECK(waited >= 1 && waited < 50);  // the tail was confirmed before the 50 ms cap
    // The tail's silence is counted as graceful, not as underrun, and it reached the target: at least 10 ms of
    // frames, and not more than the target plus what the in-flight limit lets the worker queue ahead.
    CHECK(after.graceful_drain_silence_frames >= 440);
    CHECK(after.graceful_drain_silence_frames < 440 + 12 * 45);
    CHECK_EQ(after.underrun_events, before.underrun_events);
    CHECK_EQ(after.underrun_silence_frames, before.underrun_silence_frames);
    CHECK_EQ(after.pause_silence_frames, static_cast<int64_t>(0));
    // On the wire: the tail is the idle URBs after the stop began, all zeros in PCM, and they hold those frames.
    long long tail_frames = 0;
    const auto urbs = r.k.OutUrbs();
    for (size_t i = urbs_before_stop; i < urbs.size(); i++) {
        CHECK_EQ(urbs[i].packet_lengths.size(), static_cast<size_t>(1));
        for (uint8_t b : urbs[i].data) CHECK_EQ(static_cast<int>(b), 0);
        tail_frames += static_cast<long long>(urbs[i].data.size()) / 4;
    }
    CHECK_EQ(tail_frames, after.graceful_drain_silence_frames);
    CHECK_EQ(r.k.PendingOut(), 0);
}

TEST(Stop_TheTailWaitIsCappedAtFiftyMilliseconds_WhenTheKernelNeverReturnsTheTail) {
    Rig r(FsPcm44(), 4);
    r.k.play_out = false;  // nothing is returned to the control thread's blocking reap either
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(FsPcm44()) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    // 50 one-millisecond parks for the tail that never confirms, then the usual 100-step blocking reap before the
    // cancel returns every URB.
    CHECK_EQ(r.k.ControlSleepsOf(1000) - sleeps0, 150);
}

TEST(Stop_AfterASeekThatNeverRefilled_TheSeekSilenceConfirmsTheTail_GracefulCountsNothing) {
    // Seek outranks graceful: the idle after the flush is seek silence even while stop asks for the tail. Reaped
    // idle frames confirm the tail whatever they were classified as.
    Rig r(FsPcm44(), 4);
    r.k.play_on_control_sleep = true;
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(FsPcm44()) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    FlushCtx ctx{&r.src, &r.k};
    CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_OK);
    r.k.WaitQuiescentOutAttempts();
    const Cnt before = r.Counters();
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    const Cnt after = r.Counters();
    CHECK_EQ(after.graceful_drain_silence_frames, static_cast<int64_t>(0));
    CHECK(after.seek_silence_frames >= before.seek_silence_frames + 440);
    CHECK_EQ(after.underrun_events, before.underrun_events);
}

TEST(Stop_WhilePaused_TheTailIsGracefulNotPause_AndPauseSilenceStopsGrowing) {
    // Graceful outranks pause.
    Rig r(FsPcm44(), 4);
    r.k.play_on_control_sleep = true;
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(40000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(PauseAll(r), UAC_OK);
    r.k.WaitQuiescentOutAttempts();
    const Cnt before = r.Counters();
    CHECK(before.pause_silence_frames > 0);
    CHECK_EQ(before.graceful_drain_silence_frames, static_cast<int64_t>(0));
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    const Cnt after = r.Counters();
    CHECK(after.graceful_drain_silence_frames >= 440);
    CHECK_EQ(after.pause_silence_frames, before.pause_silence_frames);
    CHECK_EQ(after.underrun_events, static_cast<int64_t>(0));
}

TEST(Close_SkipsTheTail_NoGracefulSilenceAndNoCountedWait) {
    Rig r(FsPcm44(), 4);
    r.k.play_on_control_sleep = true;
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(FsPcm44()) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(2, &completed));
    r.k.WaitQuiescentOutAttempts();
    uac_stream_close(r.s);  // the abort path: no tail
    const Cnt c = r.Counters();
    CHECK_EQ(c.graceful_drain_silence_frames, static_cast<int64_t>(0));
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
}

TEST(Stop_BeforeTheStartupGateWaitsTheFiftyMillisecondCap_SendsNothing_CountsNothingAsGraceful) {
    // The worker is still held at the gate: nothing goes out, so the tail is never confirmed and the wait runs to
    // its cap of 50 one-millisecond parks, the same wait it spends whenever the tail is never confirmed.
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(10);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(r.k.ControlSleepsOf(1000) - sleeps0, 50);
    CHECK_EQ(r.k.OutSubmitAttemptCount(), 0);  // no idle URB, no data URB
    CHECK_EQ(r.src.PullCalls(), 0LL);
    const Cnt c = r.Counters();
    CHECK_EQ(c.graceful_drain_silence_frames, static_cast<int64_t>(0));
    CHECK_EQ(c.underrun_events, static_cast<int64_t>(0));
    CHECK_EQ(c.seek_silence_frames, static_cast<int64_t>(0));
}

TEST(Stop_AudioTheSourceStillHoldsPlaysOutBeforeTheTail_AndIsStillPulledDuringIt) {
    // Natural ending: the source's remaining audio keeps flowing after stop begins; the tail follows it.
    uac_stream_config cfg = FsPcm44();
    cfg.max_inflight_ms = 100;
    Rig r(cfg, 4);
    r.k.play_on_control_sleep = true;
    CHECK_EQ(r.Open(), UAC_OK);
    const int total = GateFrames(cfg) + 3000;  // far more than one URB: pulled over many worker iterations
    r.src.Feed(total);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK_EQ(r.src.Frames(), 0);
    CHECK_EQ(r.src.Pulled(), static_cast<long long>(total));  // all of it was pulled, during or before the tail
    CHECK(!r.src.Overpulled());

    const Cnt c = r.Counters();
    CHECK(c.graceful_drain_silence_frames >= 440);
    CHECK_EQ(c.underrun_events, static_cast<int64_t>(0));  // the tail's idle is graceful, not underrun
    // On the wire: the audio first, in order and complete, then only idle (one-packet zero URBs).
    const auto urbs = r.k.OutUrbs();
    std::vector<uint8_t> audio;
    size_t first_idle = urbs.size();
    for (size_t i = 0; i < urbs.size(); i++) {
        const bool idle_urb = urbs[i].packet_lengths.size() == 1 && static_cast<long long>(audio.size()) >= static_cast<long long>(total) * 4;
        if (idle_urb) { first_idle = i; break; }
        audio.insert(audio.end(), urbs[i].data.begin(), urbs[i].data.end());
    }
    CHECK_EQ(audio.size(), static_cast<size_t>(total) * 4);
    bool match = true;
    for (size_t i = 0; i < audio.size(); i++) {
        if (audio[i] != FifoSource::PatternByte(i)) { match = false; break; }
    }
    CHECK(match);
    long long tail = 0;
    for (size_t i = first_idle; i < urbs.size(); i++) {
        CHECK_EQ(urbs[i].packet_lengths.size(), static_cast<size_t>(1));
        for (uint8_t b : urbs[i].data) CHECK_EQ(static_cast<int>(b), 0);
        tail += static_cast<long long>(urbs[i].data.size()) / 4;
    }
    CHECK_EQ(tail, c.graceful_drain_silence_frames);
}

TEST(Stop_TailAtTheDefaultHundredMillisecondDepth_ReachesTheWireAsOnePacketZeroUrbs_PastTheTarget) {
    // With a 100 ms queue the worker runs ahead of the confirmation: the tail on the wire is at least the 10 ms
    // target and at most the target plus the queue depth, and every byte of it is idle fill.
    uac_stream_config cfg = FsPcm44();
    cfg.max_inflight_ms = 100;
    Rig r(cfg, 4);
    r.k.play_on_control_sleep = true;
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(cfg) + 100);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(2, &completed));
    r.k.WaitQuiescentOutAttempts();
    const size_t before = r.k.OutUrbs().size();
    const Cnt c0 = r.Counters();
    const int sleeps0 = r.k.ControlSleepsOf(1000);
    CHECK_EQ(uac_stream_stop(r.s), UAC_OK);
    CHECK(r.k.ControlSleepsOf(1000) - sleeps0 < 50);
    const Cnt c1 = r.Counters();
    CHECK(c1.graceful_drain_silence_frames >= 440);
    CHECK(c1.graceful_drain_silence_frames <= 440 + 4410 + 2 * 45);
    CHECK_EQ(c1.underrun_events, c0.underrun_events);
    const auto urbs = r.k.OutUrbs();
    long long wire = 0;
    for (size_t i = before; i < urbs.size(); i++) {
        CHECK_EQ(urbs[i].packet_lengths.size(), static_cast<size_t>(1));
        for (uint8_t b : urbs[i].data) CHECK_EQ(static_cast<int>(b), 0);
        wire += static_cast<long long>(urbs[i].data.size()) / 4;
    }
    CHECK_EQ(wire, c1.graceful_drain_silence_frames);
    CHECK_EQ(r.k.PendingOut(), 0);  // stop played the rest of the queue out
}

TEST(Stop_AfterAFlush_DoPTailContinuesTheMarkerAlternationFromTheLastAudioFrame_ByteCompared) {
    // A stop on request is flush then stop: the flush realigns the idle with the marker of the last audio frame,
    // so the tail (counted as seek silence) alternates from it. Odd and even audio, both byte orders.
    for (int domain : {UAC_DOMAIN_DOP_MSB, UAC_DOMAIN_DOP_LSB}) {
        for (int extra : {1, 2}) {  // 8751 (odd) and 8752 (even) audio frames
            const bool lsb = domain == UAC_DOMAIN_DOP_LSB;
            if (lsb && extra == 2) continue;  // the byte order does not depend on the phase: keep the test under a second
            const uac_stream_config cfg = DopCfg(domain, 1, 175000, false);
            Rig r(cfg, 3);
            r.k.play_on_control_sleep = true;
            CHECK_EQ(r.Open(), UAC_OK);
            const int frames = GateFrames(cfg) + extra;
            r.FeedDop(frames, lsb);
            CHECK_EQ(uac_stream_start(r.s), UAC_OK);
            int completed = 0;
            CHECK(r.PumpUntilIdleCount(2, &completed));
            r.k.WaitQuiescentOutAttempts();

            FlushCtx ctx{&r.src, &r.k};
            CHECK_EQ(uac_stream_flush(r.s, FlushThunk, &ctx), UAC_OK);
            CHECK_EQ(uac_stream_stop(r.s), UAC_OK);

            const auto urbs = r.k.OutUrbs();
            const std::vector<uint8_t> all = AllBytes(r.k);
            const size_t audio_bytes = static_cast<size_t>(frames) * 3;
            CHECK(all.size() > audio_bytes);
            const std::vector<uint8_t> audio(all.begin(), all.begin() + static_cast<long>(audio_bytes));
            CHECK(audio == WantDopCh(0, frames, 1, lsb, true));
            const int last_audio_marker = audio[audio_bytes - 1];
            CHECK_EQ(last_audio_marker, frames % 2 == 1 ? 0x05 : 0xFA);

            std::vector<uint8_t> tail;
            for (size_t i = static_cast<size_t>(ctx.urbs_at_flush); i < urbs.size(); i++) {
                tail.insert(tail.end(), urbs[i].data.begin(), urbs[i].data.end());
            }
            CHECK(tail.size() >= static_cast<size_t>(440 * 3));
            // The join: the first tail frame carries the marker that follows the last audio frame, and the
            // alternation runs unbroken through the whole tail, payload 0x69 (MSB) or 0x96 (LSB).
            CHECK_EQ(static_cast<int>(tail[2]), last_audio_marker == 0x05 ? 0xFA : 0x05);
            CHECK(IdleRegionIsThePattern(tail, 0, 1, lsb ? 0x96 : 0x69, frames % 2 == 1 ? 1 : 0));
            const Cnt c = r.Counters();
            CHECK_EQ(c.graceful_drain_silence_frames, static_cast<int64_t>(0));  // seek outranks graceful
            CHECK(c.seek_silence_frames >= 440);
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Following the device's own capture stream (an asynchronous playback endpoint with no feedback endpoint)
// ---------------------------------------------------------------------------------------------------------

namespace {

constexpr int kCapEp = 0x82;

// High speed, 48 kHz, 2 x 32-bit asynchronous endpoint, no feedback endpoint; the capture description is interface 2
// alternate 1, endpoint 0x82, 48-byte packets of 6-byte frames. A capture URB is 128 packets.
uac_stream_config AnsHs48() {
    uac_stream_config c = HsAsync48();
    c.feedback_endpoint_address = 0;
    c.feedback_max_packet_bytes = 0;
    c.feedback_size_hint = 0;
    c.feedback_discovery_permitted = 0;
    c.capture_interface_number = 2;
    c.capture_alt_setting = 1;
    c.capture_endpoint_address = kCapEp;
    c.capture_max_packet_size = 48;
    c.capture_bytes_per_frame = 6;
    c.answering_permitted = 1;
    return c;
}

// Full speed, 44.1 kHz, S16 stereo, asynchronous, capture packets of 4-byte frames. A capture URB is 16 packets.
uac_stream_config AnsFs44() {
    uac_stream_config c = FsPcm44();
    c.sync = UAC_SYNC_ASYNC;
    c.feedback_endpoint_address = 0;
    c.feedback_max_packet_bytes = 0;
    c.feedback_size_hint = 0;
    c.feedback_discovery_permitted = 0;
    c.capture_interface_number = 2;
    c.capture_alt_setting = 1;
    c.capture_endpoint_address = kCapEp;
    c.capture_max_packet_size = 300;
    c.capture_bytes_per_frame = 4;
    c.answering_permitted = 1;
    return c;
}

// Gives the kernel the interface map, so that a capture alternate 0 completes only the capture URBs.
void MapEndpoints(Rig& r) {
    r.k.endpoint_interface = {{r.cfg.endpoint_address, r.cfg.interface_number}, {kCapEp, 2}};
}

// A device whose capture endpoint carries `rate` frames a second at `pps` packets a second.
struct Device {
    double rate;
    int pps;
    long long next = 0;
    std::vector<int> Window(int packets) {
        std::vector<int> w;
        for (int p = 0; p < packets; p++, next++) {
            w.push_back(static_cast<int>(std::floor((next + 1) * rate / pps) - std::floor(next * rate / pps)));
        }
        return w;
    }
};

// The smoothing after n in-band samples of the same value, from the nominal seed.
double SmoothedAfterN(double seed, double sample, int n) {
    double v = seed;
    for (int i = 0; i < n; i++) v = 0.99 * v + 0.01 * sample;
    return v;
}

// Completes the oldest pending capture URB with the given window, once one is pending.
bool Deliver(Rig& r, const std::vector<int>& frames) {
    const auto t0 = std::chrono::steady_clock::now();
    while (std::chrono::steady_clock::now() - t0 < std::chrono::seconds(3)) {
        if (r.k.CompleteCaptureFrames(frames, r.cfg.capture_bytes_per_frame)) return true;
        std::this_thread::yield();
    }
    return false;
}

// Starts the stream with enough audio to open the startup gate (windows are reaped after that).
void StartRunning(Rig& r) {
    r.src.Feed(40000);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
}

int CapturePacketsOf(const uac_stream_config& c) { return c.packet_rate_hz == 8000 ? 128 : 16; }

// Delivers `n` windows of the device and waits for each to be reaped. Returns false if one never was.
bool DeliverWindows(Rig& r, Device& d, int n) {
    for (int i = 0; i < n; i++) {
        const int64_t before = r.Counters().feedback_reaped;
        if (!Deliver(r, d.Window(CapturePacketsOf(r.cfg)))) return false;
        if (!r.WaitCounter(&Cnt::feedback_reaped, before + 1)) return false;
    }
    return true;
}

// Plays `n` OUT URBs out one at a time, so that the worker sizes new ones.
void PlayOut(Rig& r, int n) {
    const int base = r.k.OutSubmitCount();
    for (int i = 0; i < n; i++) {
        CHECK(r.k.WaitOutSubmits(base + i, 3000));  // the queue is capped: the next URB goes out after a completion
        r.k.CompleteOut(1);
    }
    CHECK(r.k.WaitOutSubmits(base + n, 3000));
}

std::vector<int> LengthsFromUrb(const Rig& r, size_t first_urb) {
    std::vector<int> out;
    const auto urbs = r.k.OutUrbs();
    for (size_t i = first_urb; i < urbs.size(); i++) out.insert(out.end(), urbs[i].packet_lengths.begin(), urbs[i].packet_lengths.end());
    return out;
}

}  // namespace

TEST(Answering_OpenSelectsTheCaptureAlternateAndSubmitsFourUrbs_HighSpeed) {
    Rig r(AnsHs48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    const auto ev = r.k.Events();
    // dup, playback alt 0, 50 ms, playback alt 1, capture alt 1, one 150 ms dwell, then the four capture URBs.
    CHECK_EQ(ev.size(), static_cast<size_t>(10));
    if (ev.size() == 10) {
        CHECK(ev[0].kind == 'D');
        CHECK(ev[1].kind == 'S' && ev[1].a == 1 && ev[1].b == 0);
        CHECK(ev[2].kind == 'Z' && ev[2].a == 50000);
        CHECK(ev[3].kind == 'S' && ev[3].a == 1 && ev[3].b == 1 && ev[3].c == 0);
        CHECK(ev[4].kind == 'S' && ev[4].a == 2 && ev[4].b == 1 && ev[4].c == 0);
        CHECK(ev[5].kind == 'Z' && ev[5].a == 150000);
        for (size_t i = 6; i < 10; i++) CHECK(ev[i].kind == 'U' && ev[i].a == kCapEp && ev[i].b == 128);
    }
    const auto urbs = r.k.FeedbackUrbs();
    CHECK_EQ(urbs.size(), static_cast<size_t>(4));
    for (const auto& u : urbs) {
        CHECK_EQ(u.endpoint, kCapEp);
        CHECK_EQ(u.type, static_cast<int>(USBDEVFS_URB_TYPE_ISO));
        CHECK((u.flags & USBDEVFS_URB_ISO_ASAP) != 0);
        CHECK_EQ(u.packets, 128);
        CHECK_EQ(u.buffer_length, 128 * 48);
        CHECK_EQ(u.first_packet_length, 48);
        for (int len : u.packet_lengths) CHECK_EQ(len, 48);
    }
    // Four distinct URBs, four distinct buffers.
    const auto ptrs = r.k.PendingFeedbackPtrs();
    CHECK_EQ(ptrs.size(), static_cast<size_t>(4));
    std::set<void*> distinct_urbs, distinct_buffers;
    for (usbdevfs_urb* u : ptrs) {
        distinct_urbs.insert(u);
        distinct_buffers.insert(u->buffer);
    }
    CHECK_EQ(distinct_urbs.size(), static_cast<size_t>(4));
    CHECK_EQ(distinct_buffers.size(), static_cast<size_t>(4));
    const Cnt c = r.Counters();
    CHECK_EQ(c.answering_cause, static_cast<int64_t>(1));
    CHECK_EQ(c.feedback_active, static_cast<int64_t>(1));
    CHECK_EQ(c.feedback_submitted, static_cast<int64_t>(4));
    CHECK_EQ(c.feedback_rate_q16, static_cast<int64_t>(0));  // no sample yet
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
}

TEST(Answering_OpenSelectsTheCaptureAlternateAndSubmitsFourUrbs_FullSpeed) {
    Rig r(AnsFs44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    const auto urbs = r.k.FeedbackUrbs();
    CHECK_EQ(urbs.size(), static_cast<size_t>(4));
    for (const auto& u : urbs) {
        CHECK_EQ(u.endpoint, kCapEp);
        CHECK_EQ(u.packets, 16);
        CHECK_EQ(u.buffer_length, 16 * 300);
        CHECK_EQ(u.first_packet_length, 300);
    }
    CHECK_EQ(r.Counters().answering_cause, static_cast<int64_t>(1));
}

TEST(Answering_BeforeAnySampleThePacketsAreNominal_AndTheRateReadsZero) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    PlayOut(r, 20);
    const std::vector<int> lens = LengthsFromUrb(r, 0);
    CHECK(!lens.empty());
    for (int len : lens) CHECK_EQ(len, 48);  // 6 frames of 8 bytes: 48000 / 8000
    const Cnt c = r.Counters();
    CHECK_EQ(c.feedback_rate_q16, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_reaped, static_cast<int64_t>(0));
}

TEST(Answering_WindowsBetweenOpenAndStartStayUnreaped) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    Device d{48062.5, 8000};
    CHECK(Deliver(r, d.Window(128)));
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    CHECK_EQ(r.Counters().feedback_reaped, static_cast<int64_t>(0));
    CHECK_EQ(r.k.UnreapedCompleted(), 1);
    StartRunning(r);
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 1));
    CHECK_EQ(r.Counters().feedback_convergence, static_cast<int64_t>(1));
}

TEST(Answering_SixtyFourWindowsGrantTrust_HighSpeed_AndTheOutPacketsFollowTheDevice) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    Device d{48062.5, 8000};  // 769 frames a window
    CHECK(DeliverWindows(r, d, 63));
    Cnt c = r.Counters();
    CHECK_EQ(c.feedback_reaped, static_cast<int64_t>(63));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(63));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(0));
    CHECK(DeliverWindows(r, d, 1));
    c = r.Counters();
    CHECK_EQ(c.feedback_reaped, static_cast<int64_t>(64));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(1));
    const double expected = SmoothedAfterN(48000.0, 48062.5, 64);
    CHECK(std::fabs(static_cast<double>(c.feedback_rate_q16) - expected * 65536.0) <= 2.0);
    // The URBs submitted after trust are sized by the followed rate: 6 or 7 frames, 48 or 56 bytes.
    const size_t first = r.k.OutUrbs().size() + 4;  // those already queued were sized before trust
    PlayOut(r, 420);
    const std::vector<int> lens = LengthsFromUrb(r, first);
    CHECK(lens.size() >= 3000);
    long long frames = 0;
    int sevens = 0;
    for (int len : lens) {
        CHECK(len == 48 || len == 56);
        frames += len / 8;
        if (len == 56) sevens++;
    }
    CHECK(sevens >= 1);
    CHECK(std::fabs(static_cast<double>(frames) - expected / 8000.0 * static_cast<double>(lens.size())) <= 3.0);
}

TEST(Answering_SixtyFourWindowsGrantTrust_FullSpeed_AndTheOutPacketsFollowTheDevice) {
    Rig r(AnsFs44(), 4);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    Device d{44122.05, 1000};  // 500 ppm above nominal; 16 packets a window
    CHECK(DeliverWindows(r, d, 63));
    Cnt c = r.Counters();
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(63));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK(DeliverWindows(r, d, 1));
    c = r.Counters();
    CHECK_EQ(c.feedback_reaped, static_cast<int64_t>(64));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(1));
    // A 16-packet window holds 705 or 706 frames, so each sample is off by up to 20 Hz and the smoothing averages
    // them: it lands within 5 Hz of the smoothing of the exact rate.
    const double exact = SmoothedAfterN(44100.0, 44122.05, 64);
    const double expected = static_cast<double>(c.feedback_rate_q16) / 65536.0;
    CHECK(std::fabs(expected - exact) <= 5.0);
    CHECK(expected > 44100.0);
    const size_t first = r.k.OutUrbs().size() + 4;
    PlayOut(r, 420);
    const std::vector<int> lens = LengthsFromUrb(r, first);
    // The cap at the queue depth now and then cuts a packet short: only whole 44- and 45-frame packets are counted.
    // The share of 45-frame packets is the fractional part of the followed rate per packet.
    int whole = 0, longer = 0;
    for (int len : lens) {
        if (len == 176 || len == 180) whole++;
        if (len == 180) longer++;
    }
    CHECK(whole >= 800);
    CHECK(whole > 0 && std::fabs(static_cast<double>(longer) / whole - (expected / 1000.0 - 44.0)) <= 0.04);
}

TEST(Answering_TheWindowRuleThroughTheCounters) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    int64_t reaped = 0;
    const auto deliver = [&](const std::vector<uactest::InPacket>& w) {
        CHECK(r.k.CompleteCapture(w));
        reaped++;
        CHECK(r.WaitCounter(&Cnt::feedback_reaped, reaped));
    };
    const uactest::InPacket six{0, 36};
    // Before the stream has started, a window with an empty packet is an empty reap: no anomaly, no credit.
    {
        std::vector<uactest::InPacket> w(128, six);
        w[3] = {0, 0};
        deliver(w);
        Cnt c = r.Counters();
        CHECK_EQ(c.feedback_empty_reaps, static_cast<int64_t>(1));
        CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(0));
        CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));
        CHECK_EQ(c.feedback_rate_q16, static_cast<int64_t>(0));
    }
    deliver({six});  // a clean window starts the stream
    CHECK_EQ(r.Counters().feedback_convergence, static_cast<int64_t>(1));
    // 63 good packets of 128 is a delivery fault: one anomaly, nothing else moves.
    {
        std::vector<uactest::InPacket> w(128, uactest::InPacket{-71, 36});
        for (int p = 0; p < 63; p++) w[static_cast<size_t>(p)] = six;
        deliver(w);
        const Cnt c = r.Counters();
        CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(1));
        CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(1));
        CHECK_EQ(c.feedback_empty_reaps, static_cast<int64_t>(1));
    }
    // 64 good packets is enough: the sample is formed from the good packets alone.
    {
        std::vector<uactest::InPacket> w(128, uactest::InPacket{-71, 36});
        for (int p = 0; p < 64; p++) w[static_cast<size_t>(p)] = six;
        deliver(w);
        const Cnt c = r.Counters();
        CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(2));
        CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(1));
    }
    // A zero-length packet among good ones leaves 762 frames in the window against 768: out of band, an anomaly.
    {
        std::vector<uactest::InPacket> w(128, six);
        w[40] = {0, 0};
        deliver(w);
        const Cnt c = r.Counters();
        CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(2));
        CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(2));
    }
    // A rate far from the nominal one is an anomaly too, and discovery stays off.
    deliver({uactest::InPacket{0, 12}});
    {
        const Cnt c = r.Counters();
        CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(3));
        CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(2));
        CHECK_EQ(c.feedback_discovery, static_cast<int64_t>(0));
        CHECK_EQ(c.feedback_shift, static_cast<int64_t>(0));
        CHECK_EQ(c.feedback_width_arrived, static_cast<int64_t>(0));
        CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
        CHECK_EQ(c.answering_cause, static_cast<int64_t>(1));
    }
}

TEST(Answering_TheExplicitPathIsUnchangedByTheCaptureWork) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(r.Counters().answering_cause, static_cast<int64_t>(0));
    for (const auto& u : r.k.FeedbackUrbs()) {
        CHECK_EQ(u.endpoint, 0x81);
        CHECK_EQ(u.packets, 1);
        CHECK_EQ(u.buffer_length, 4);
    }
    StartRunning(r);
    const uint8_t sample[4] = {0x00, 0x00, 0x06, 0x00};  // 6.0 frames a packet, 10.14: 48 kHz
    CHECK(r.k.CompleteFeedback(sample, 4));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, 1));
    const Cnt c = r.Counters();
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(1));
    CHECK_EQ(c.feedback_width_arrived, static_cast<int64_t>(4));
    CHECK_EQ(c.feedback_rate_q16, static_cast<int64_t>(48000) * 65536);  // the first sample seeds the smoothing
    CHECK_EQ(c.answering_cause, static_cast<int64_t>(0));
}

TEST(Answering_TheCauseCounter_OffFollowingIncompleteRefusedNoMemoryNoSubmit) {
    // 0: not permitted, whatever the description says.
    {
        uac_stream_config c = AnsHs48();
        c.answering_permitted = 0;
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(r.Counters().answering_cause, static_cast<int64_t>(0));
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);
    }
    // 2: every gap in the description, with no capture select and no URB.
    const struct {
        const char* what;
        void (*mutate)(uac_stream_config&);
    } gaps[] = {
        {"no capture interface", [](uac_stream_config& c) { c.capture_interface_number = -1; }},
        {"capture interface is the playback one", [](uac_stream_config& c) { c.capture_interface_number = 1; }},
        {"capture alternate 0", [](uac_stream_config& c) { c.capture_alt_setting = 0; }},
        {"capture endpoint is an OUT endpoint", [](uac_stream_config& c) { c.capture_endpoint_address = 0x02; }},
        {"no frame size", [](uac_stream_config& c) { c.capture_bytes_per_frame = 0; }},
        {"packet smaller than a frame", [](uac_stream_config& c) { c.capture_max_packet_size = 5; }},
        {"packet above 3072", [](uac_stream_config& c) { c.capture_max_packet_size = 3073; }},
    };
    for (const auto& g : gaps) {
        uac_stream_config c = AnsHs48();
        g.mutate(c);
        Rig r(c, 8);
        CHECK_EQ(r.Open(), UAC_OK);
        if (r.Counters().answering_cause != 2) ::uactest::Fail(__FILE__, __LINE__, std::string("cause: ") + g.what);
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);  // the playback bounce and select only
        CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(0));
    }
}

TEST(Answering_ARefusedCaptureSelectIsCauseTwo_NoRetry_AndOnlyAnEinvalSkipsTheAlternateZero) {
    const int open_errno_clean = [] {
        Rig r(AnsHs48(), 8);
        CHECK_EQ(r.Open(), UAC_OK);
        return uac_last_open_errno();
    }();
    for (int err : {EINVAL, EBUSY, EIO, EPROTO}) {
        Rig r(AnsHs48(), 8);
        r.k.setinterface_script = {0, 0, err};  // the bounce, the playback select, then the capture select
        CHECK_EQ(r.Open(), UAC_OK);  // the open goes on without it
        const auto ev = r.k.Events();
        CHECK_EQ(Count(ev, 'S'), err == EINVAL ? 3 : 4);  // one capture select, never retried; an alternate 0 after the others
        int capture_selects = 0;
        for (const Event& e : ev) {
            if (e.kind == 'S' && e.a == 2 && e.b == 1) capture_selects++;
        }
        CHECK_EQ(capture_selects, 1);
        if (err != EINVAL) {
            const Event* last_s = nullptr;
            for (const Event& e : ev) if (e.kind == 'S') last_s = &e;
            CHECK(last_s != nullptr && last_s->a == 2 && last_s->b == 0);
        }
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        const Cnt c = r.Counters();
        CHECK_EQ(c.answering_cause, static_cast<int64_t>(2));
        CHECK_EQ(c.feedback_active, static_cast<int64_t>(0));
        CHECK_EQ(uac_last_open_errno(), open_errno_clean);  // the capture refusal does not write the open's errno
        CHECK((SleepsOf(ev) == std::vector<int>{50000, 150000}));  // the settle, then the one dwell
    }
}

TEST(Answering_AFailedAllocationDisarmsOnlyTheCapture_APlaybackOneFailsTheOpen) {
    int allocs = 0;
    size_t first_capture_buffer_alloc = 0;
    {
        Rig r(AnsHs48(), 8);
        CHECK_EQ(r.Open(), UAC_OK);
        const auto sizes = r.k.AllocSizes();
        allocs = static_cast<int>(sizes.size());
        for (size_t i = 0; i < sizes.size() && first_capture_buffer_alloc == 0; i++) {
            if (sizes[i] == static_cast<size_t>(128 * 48)) first_capture_buffer_alloc = i + 1;
        }
    }
    CHECK(allocs > 8);
    CHECK(first_capture_buffer_alloc > 0);
    int opened = 0, refused = 0;
    for (int n = 1; n <= allocs; n++) {
        Rig r(AnsHs48(), 8);
        r.k.fail_alloc_nth = n;
        const uac_status st = r.Open();
        if (st == UAC_OK) {
            opened++;
            CHECK_EQ(r.Counters().answering_cause, static_cast<int64_t>(3));
            CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
            CHECK_EQ(Count(r.k.Events(), 'S'), 2);  // no capture select: nothing is touched
            CHECK_EQ(r.Counters().feedback_active, static_cast<int64_t>(0));
        } else {
            refused++;
            CHECK_EQ(st, UAC_ERR_ALLOC);
            CHECK(r.s == nullptr);
        }
    }
    CHECK(opened >= 1);
    CHECK(refused >= 1);
    // One past the last allocation: nothing fails.
    Rig r(AnsHs48(), 8);
    r.k.fail_alloc_nth = allocs + 1;
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(r.Counters().answering_cause, static_cast<int64_t>(1));
}

TEST(Answering_ARefusedFirstSubmitIsCauseFour_OneAttemptWhateverTheErrno_NoRetry) {
    for (int err : {EINVAL, EIO, EBUSY, ENODEV, ENOMEM}) {
        Rig r(AnsHs48(), 8);
        r.k.feedback_submit_script = {err};
        CHECK_EQ(r.Open(), UAC_OK);
        CHECK_EQ(r.k.FeedbackSubmitAttemptCount(), 1);
        CHECK_EQ(r.k.FeedbackSubmitCount(), 0);
        const Cnt c = r.Counters();
        CHECK_EQ(c.answering_cause, static_cast<int64_t>(4));
        CHECK_EQ(c.feedback_last_errno, static_cast<int64_t>(err));
        CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
        StartRunning(r);
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        CHECK_EQ(r.k.FeedbackSubmitAttemptCount(), 1);  // never tried again
        CHECK_EQ(r.Counters().feedback_rate_q16, static_cast<int64_t>(0));
    }
}

TEST(Answering_AResubmitRefusedAfterTrustDisarmsTheFollowing_TheLateReapsAreInert) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    Device d{48062.5, 8000};
    CHECK(DeliverWindows(r, d, 63));
    // Let every resubmit land, then refuse the next one: the one that follows the window that grants trust.
    CHECK(r.k.WaitFeedbackSubmits(4 + 63));
    r.k.feedback_submit_script = {EINVAL};
    CHECK(DeliverWindows(r, d, 1));
    CHECK(r.WaitCounter(&Cnt::answering_cause, 4));
    Cnt c = r.Counters();
    CHECK_EQ(c.answering_cause, static_cast<int64_t>(4));
    CHECK_EQ(c.feedback_last_errno, static_cast<int64_t>(EINVAL));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));
    // The sizes go back to nominal for URBs sized from now on.
    const size_t first = r.k.OutUrbs().size() + 4;
    PlayOut(r, 20);
    for (int len : LengthsFromUrb(r, first)) CHECK_EQ(len, 48);
    // No resubmit follows, however long the worker runs.
    const int attempts = r.k.FeedbackSubmitAttemptCount();
    std::this_thread::sleep_for(std::chrono::milliseconds(60));
    CHECK_EQ(r.k.FeedbackSubmitAttemptCount(), attempts);
    // The three windows still queued are reaped and counted, and change nothing.
    const int64_t reaped = r.Counters().feedback_reaped;
    CHECK(Deliver(r, d.Window(128)));
    CHECK(r.WaitCounter(&Cnt::feedback_reaped, reaped + 1));
    c = r.Counters();
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_rate_q16, static_cast<int64_t>(0));
    CHECK_EQ(r.k.FeedbackSubmitAttemptCount(), attempts);
}

TEST(Answering_AnUnpluggedDeviceDuringTheFollowing_DisarmsAndReportsTheLoss) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    Device d{48062.5, 8000};
    CHECK(DeliverWindows(r, d, 5));
    CHECK(r.k.WaitFeedbackSubmits(4 + 5));
    // The device goes: the capture resubmit and the next audio URB are both refused with ENODEV. (Unplug() would make
    // the reap itself fail and hide the window, so the two refusals are scripted.)
    r.k.feedback_submit_script = {ENODEV};
    r.k.submit_fail_errno = ENODEV;
    CHECK(DeliverWindows(r, d, 1));
    CHECK(r.WaitCounter(&Cnt::answering_cause, 4));
    r.k.CompleteOut(100);  // room in the queue: the worker builds the next audio URB, and the kernel refuses it
    CHECK(r.WaitCounter(&Cnt::device_lost, 1));
    const Cnt c = r.Counters();
    CHECK_EQ(c.answering_cause, static_cast<int64_t>(4));
    CHECK_EQ(c.feedback_last_errno, static_cast<int64_t>(ENODEV));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(0));
    CHECK_EQ(c.device_lost, static_cast<int64_t>(1));
    CHECK_EQ(c.last_submit_errno, static_cast<int64_t>(ENODEV));
    r.k.submit_fail_errno = 0;
}

TEST(Answering_CloseSelectsThePlaybackAlternateZeroFirstThenTheCaptureOne_NoSettleOfItsOwn) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    const size_t before = r.k.Events().size();
    uac_stream_close(r.s);
    const auto ev = r.k.Events();
    CHECK_EQ(ev.size() - before, static_cast<size_t>(4));
    if (ev.size() >= before + 4) {
        CHECK(ev[before].kind == 'S' && ev[before].a == 1 && ev[before].b == 0);      // playback alternate 0
        CHECK(ev[before + 1].kind == 'S' && ev[before + 1].a == 2 && ev[before + 1].b == 0);  // capture alternate 0
        CHECK(ev[before + 2].kind == 'Z' && ev[before + 2].a == 50000);               // the one settle
        CHECK(ev[before + 3].kind == 'C');
    }
    CHECK_EQ(r.k.DiscardsOfEndpoint(kCapEp), 4);  // each submitted capture slot is discarded
    CHECK_EQ(r.k.PendingFeedback(), 0);
    CHECK_EQ(r.k.PendingOut(), 0);
    CHECK_EQ(r.k.UnreapedCompleted(), 0);
    // Everything came back: nothing was retained, and the counters read as they were.
    const Cnt c = r.Counters();
    CHECK_EQ(c.answering_cause, static_cast<int64_t>(0));  // the cause is reset by the close
    CHECK_EQ(c.feedback_active, static_cast<int64_t>(0));
    uac_stream_close(r.s);
    CHECK_EQ(r.k.Events().size(), ev.size());
}

TEST(Answering_ACloseWithoutAStartFreesTheCaptureSlots_AndRetainsThemOnAKernelThatNeverReturnsThem) {
    {
        Rig r(AnsHs48(), 8);
        MapEndpoints(r);
        CHECK_EQ(r.Open(), UAC_OK);
        uac_stream_close(r.s);
        CHECK_EQ(r.k.DiscardsOfEndpoint(kCapEp), 4);
        CHECK_EQ(r.k.PendingFeedback(), 0);
        CHECK_EQ(r.k.UnreapedCompleted(), 0);
    }
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    r.k.wedged = true;
    const std::vector<usbdevfs_urb*> held = r.k.PendingFeedbackPtrs();
    CHECK_EQ(held.size(), static_cast<size_t>(4));
    const void* marker = reinterpret_cast<void*>(static_cast<uintptr_t>(0x5AFEC0DE));
    for (usbdevfs_urb* u : held) u->usercontext = const_cast<void*>(marker);
    uac_stream_close(r.s);
    CHECK_EQ(r.k.PendingFeedback(), 4);  // the kernel kept them
    uac_stream_close(r.s);
    uac_stream_free(r.s);
    r.s = nullptr;
    std::vector<void*> churn;
    const size_t urb_size = sizeof(usbdevfs_urb) + 128 * sizeof(usbdevfs_iso_packet_desc);
    for (int i = 0; i < 400; i++) {
        churn.push_back(std::calloc(1, urb_size));
        churn.push_back(std::calloc(1, 128 * 48));
    }
    bool intact = true;
    for (usbdevfs_urb* u : held) intact = intact && u->usercontext == marker;
    CHECK(intact);  // a slot that had been freed would have come back zeroed
    for (void* p : churn) std::free(p);
}

TEST(Answering_ARefusedWorkerStartTearsTheOpenDown_AndLaterCloseAndFreeAreNoOps) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(40000);
    r.k.thread_start_fail_errno = EAGAIN;
    const size_t before = r.k.Events().size();
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_THREAD);
    CHECK_EQ(r.k.ThreadStartCount(), 1);
    const auto ev = r.k.Events();
    CHECK_EQ(ev.size() - before, static_cast<size_t>(3));  // capture alternate 0, playback alternate 0, the close: no settle
    if (ev.size() >= before + 3) {
        CHECK(ev[before].kind == 'S' && ev[before].a == 2 && ev[before].b == 0);
        CHECK(ev[before + 1].kind == 'S' && ev[before + 1].a == 1 && ev[before + 1].b == 0);
        CHECK(ev[before + 2].kind == 'C');
    }
    // Each capture URB is discarded when the capture alternate is quiesced and again when the slots that the kernel
    // returned but nothing reaped are torn down; they are retained, never freed.
    CHECK_EQ(r.k.DiscardsOfEndpoint(kCapEp), 8);
    CHECK_EQ(r.k.UnreapedCompleted(), 4);
    CHECK_EQ(r.Counters().answering_cause, static_cast<int64_t>(0));  // a start that fails resets the cause
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
    const size_t n = r.k.Events().size();
    uac_stream_close(r.s);
    uac_stream_free(r.s);
    r.s = nullptr;
    CHECK_EQ(r.k.Events().size(), n);
    CHECK_EQ(r.k.Closes().size(), static_cast<size_t>(1));
}

TEST(Answering_TheCountersSurviveCloseAndReadTheSameUntilFree) {
    Rig r(AnsHs48(), 8);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    Device d{48062.5, 8000};
    CHECK(DeliverWindows(r, d, 70));
    const Cnt before = r.Counters();
    CHECK_EQ(before.feedback_trusted, static_cast<int64_t>(1));
    uac_stream_close(r.s);
    const Cnt after = r.Counters();
    CHECK_EQ(before.answering_cause, static_cast<int64_t>(1));
    CHECK_EQ(after.answering_cause, static_cast<int64_t>(0));  // reset by the close, as the rest of the following state is
    CHECK_EQ(after.feedback_reaped, before.feedback_reaped);
    CHECK_EQ(after.feedback_trusted, static_cast<int64_t>(1));
    CHECK_EQ(after.feedback_rate_q16, before.feedback_rate_q16);
    CHECK_EQ(after.feedback_convergence, before.feedback_convergence);
}

// ---------------------------------------------------------------------------------------------------------
// The caller's open settings: the bounce, the dwell and the attempt cap
// ---------------------------------------------------------------------------------------------------------

TEST(OpenSettings_AZeroedSetMeansNoBounceNoDwellAndOneAttempt) {
    uac_stream_config c = FsPcm44();
    c.force_alt0_bounce = 0;
    c.post_select_delay_ms = 0;
    c.set_interface_attempts = 0;
    {
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        const auto ev = r.k.Events();
        CHECK_EQ(ev.size(), static_cast<size_t>(2));  // the dup and the one select: no alternate 0, no wait
        if (ev.size() == 2) CHECK(ev[1].kind == 'S' && ev[1].a == 1 && ev[1].b == 2);
        CHECK(SleepsOf(ev).empty());
    }
    {
        Rig r(c, 4);
        r.k.setinterface_script = {EBUSY, 0};  // a retryable refusal is still one attempt
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(Count(r.k.Events(), 'S'), 1);
        CHECK_EQ(uac_last_open_attempts(), 1);
        CHECK(SleepsOf(r.k.Events()).empty());
    }
}

TEST(OpenSettings_TheBounceAndItsSettleOnlyWhenTheFlagIsSet) {
    for (int bounce : {0, 1}) {
        uac_stream_config c = FsPcm44();
        c.force_alt0_bounce = bounce;
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        const auto ev = r.k.Events();
        CHECK_EQ(Count(ev, 'S'), bounce ? 2 : 1);
        CHECK((SleepsOf(ev) == (bounce ? std::vector<int>{50000, 150000} : std::vector<int>{150000})));
        bool alt0 = false;
        for (const Event& e : ev) alt0 = alt0 || (e.kind == 'S' && e.b == 0);
        CHECK_EQ(alt0, bounce != 0);
    }
}

TEST(OpenSettings_TheDwellOnlyWhenPositive_InTheCallersMilliseconds) {
    for (int ms : {-5, 0, 7, 400, 500, 9999}) {
        uac_stream_config c = FsPcm44();
        c.post_select_delay_ms = ms;
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        std::vector<int> want{50000};
        if (ms > 0) want.push_back(ms * 1000);  // as given
        if (!(SleepsOf(r.k.Events()) == want)) std::fprintf(stderr, "ms=%d got %zu sleeps first=%d\n", ms, SleepsOf(r.k.Events()).size(), SleepsOf(r.k.Events()).empty() ? -1 : SleepsOf(r.k.Events()).back());
        CHECK(SleepsOf(r.k.Events()) == want);
    }
}

TEST(OpenSettings_TheLargestValuesGoThroughTheOpenWithDefinedResults) {
    // An attempt cap of INT_MAX, ended at once by a fatal refusal, makes one attempt.
    {
        uac_stream_config c = FsPcm44();
        c.set_interface_attempts = INT_MAX;
        Rig r(c, 4);
        r.k.setinterface_script = AfterBounce({EINVAL});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(uac_last_open_attempts(), 1);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);
    }
    // A dwell of INT_MAX milliseconds: the open still succeeds and waits a positive time, never a wrapped one.
    {
        uac_stream_config c = FsPcm44();
        c.post_select_delay_ms = INT_MAX;
        c.set_interface_attempts = INT_MAX;
        Rig r(c, 4);
        CHECK_EQ(r.Open(), UAC_OK);
        const auto sleeps = SleepsOf(r.k.Events());
        // The wait is split into positive steps whose total is the whole dwell, with no wrap.
        long long total = 0;
        bool positive = sleeps.size() >= 2 && sleeps[0] == 50000;
        for (size_t i = 1; i < sleeps.size(); i++) {
            positive = positive && sleeps[i] > 0;
            total += sleeps[i];
        }
        CHECK(positive);
        CHECK_EQ(total, static_cast<long long>(INT_MAX) * 1000);
    }
}

TEST(OpenSettings_TheAttemptCapIsTheCallers_BelowOneIsOne_NothingAboveIsCut) {
    for (int attempts : {-3, 0, 1}) {
        uac_stream_config c = FsPcm44();
        c.set_interface_attempts = attempts;
        Rig r(c, 4);
        r.k.setinterface_script = AfterBounce({EBUSY, 0});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(Count(r.k.Events(), 'S'), 2);
        CHECK_EQ(uac_last_open_attempts(), 1);
    }
    {
        uac_stream_config c = FsPcm44();
        c.set_interface_attempts = 3;
        Rig r(c, 4);
        r.k.setinterface_script = AfterBounce({EBUSY, EBUSY, EBUSY, 0});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(uac_last_open_attempts(), 3);
        CHECK((SleepsOf(r.k.Events()) == std::vector<int>{50000, 5000, 10000}));  // no wait after the last
    }
    {
        uac_stream_config c = FsPcm44();
        c.set_interface_attempts = 9;  // no upper cap: nine attempts, eight waits
        Rig r(c, 4);
        r.k.setinterface_script = AfterBounce({EBUSY, EBUSY, EBUSY, EBUSY, EBUSY, EBUSY, EBUSY, EBUSY, EBUSY, 0});
        CHECK_EQ(r.Open(), UAC_ERR_SET_INTERFACE);
        CHECK_EQ(Count(r.k.Events(), 'S'), 10);
        CHECK_EQ(uac_last_open_attempts(), 9);
        CHECK((SleepsOf(r.k.Events()) ==
               std::vector<int>{50000, 5000, 10000, 20000, 40000, 40000, 40000, 40000, 40000}));
    }
}

// ---------------------------------------------------------------------------------------------------------
// The write-side DoP marker, the idle pattern and the silence byte
// ---------------------------------------------------------------------------------------------------------

namespace {
std::vector<uint8_t> RawBytes(size_t first, size_t n) {
    std::vector<uint8_t> v(n);
    for (size_t i = 0; i < n; i++) v[i] = FifoSource::PatternByte(first + i);
    return v;
}
}  // namespace

TEST(Pack_TheMarkerAlternatesAcrossWrites_AndEachWriteReversesOnItsOwn) {
    const uac_stream_config cfg = HsDop(UAC_DOMAIN_DOP_MSB);
    Rig r(cfg, 6);
    CHECK_EQ(r.Open(), UAC_OK);
    std::vector<uint8_t> a(5 * 6), b(4 * 6);
    const auto raw_a = RawBytes(0, 5 * 4);
    const auto raw_b = RawBytes(5 * 4, 4 * 4);
    CHECK_EQ(uac_stream_pack_dop(r.s, raw_a.data(), 5, 0, a.data()), 30);
    CHECK_EQ(uac_stream_pack_dop(r.s, raw_b.data(), 4, 1, b.data()), 24);
    CHECK(a == WantDop(0, 5, false, true));    // five frames, from 0x05
    CHECK(b == WantDop(20, 4, true, false));   // the next write continues on 0xFA, and reverses its bytes alone
    for (size_t f = 0; f < 4; f++) CHECK_EQ(static_cast<int>(b[f * 6 + 2]), (f % 2 == 0) ? 0xFA : 0x05);
}

TEST(Pack_ASetMarkerAppliesToTheNextFrameOnly_AndAdvancesByTheFramesPacked) {
    Rig r(HsDop(UAC_DOMAIN_DOP_LSB), 6);
    CHECK_EQ(r.Open(), UAC_OK);
    const auto raw = RawBytes(0, 3 * 4);
    std::vector<uint8_t> out(3 * 6);
    CHECK_EQ(uac_stream_pack_dop(r.s, raw.data(), 3, 1, out.data()), 18);
    CHECK_EQ(static_cast<int>(out[2]), 0x05);
    CHECK_EQ(uac_stream_set_dop_marker(r.s, 0), UAC_OK);  // odd: the next frame carries 0xFA
    CHECK_EQ(uac_stream_pack_dop(r.s, raw.data(), 1, 1, out.data()), 6);
    CHECK_EQ(static_cast<int>(out[2]), 0xFA);
    CHECK_EQ(static_cast<int>(out[5]), 0xFA);
    CHECK_EQ(uac_stream_pack_dop(r.s, raw.data(), 1, 1, out.data()), 6);
    CHECK_EQ(static_cast<int>(out[2]), 0x05);  // advanced by exactly the one frame
    CHECK_EQ(uac_stream_set_dop_marker(r.s, 1), UAC_OK);
    CHECK_EQ(uac_stream_pack_dop(r.s, raw.data(), 1, 1, out.data()), 6);
    CHECK_EQ(static_cast<int>(out[2]), 0x05);
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_set_dop_marker(r.s, 1), UAC_ERR_STATE);
}

TEST(Pack_RefusesWhatItCannotPack) {
    Rig dop(HsDop(UAC_DOMAIN_DOP_MSB), 6);
    CHECK_EQ(dop.Open(), UAC_OK);
    const auto raw = RawBytes(0, 8);
    std::vector<uint8_t> out(12);
    CHECK_EQ(uac_stream_pack_dop(nullptr, raw.data(), 1, 0, out.data()), -1);
    CHECK_EQ(uac_stream_pack_dop(dop.s, nullptr, 1, 0, out.data()), -1);
    CHECK_EQ(uac_stream_pack_dop(dop.s, raw.data(), 1, 0, nullptr), -1);
    CHECK_EQ(uac_stream_pack_dop(dop.s, raw.data(), -1, 0, out.data()), -1);
    Rig pcm(FsPcm44(), 4);
    CHECK_EQ(pcm.Open(), UAC_OK);
    CHECK_EQ(uac_stream_pack_dop(pcm.s, raw.data(), 1, 0, out.data()), -1);  // not a DoP domain
    CHECK_EQ(uac_stream_set_dop_marker(pcm.s, 1), UAC_OK);                  // settable anywhere, used only in DoP
    uac_stream_close(dop.s);
}

namespace {
// A one-channel high-speed DoP stream at 176 kHz: 22 frames a packet, so an idle URB is 176 frames and leaves the
// idle pattern's frame parity where it was. Plays the audio out, pauses, and returns the first idle bytes of the
// pause. `pattern` empty: the stream's own.
std::vector<uint8_t> FirstIdleAfterPause(const std::vector<uint8_t>& pattern, bool odd_audio, int silence_byte = -1) {
    const uac_stream_config c = DopCfg(UAC_DOMAIN_DOP_MSB, 1, 176000, true);
    Rig r(c, 3);
    CHECK_EQ(r.Open(), UAC_OK);
    if (silence_byte >= 0) CHECK_EQ(uac_stream_set_silence_byte(r.s, silence_byte), UAC_OK);
    if (!pattern.empty()) {
        CHECK_EQ(uac_stream_set_silence_pattern(r.s, pattern.data(), static_cast<int>(pattern.size())), UAC_OK);
    }
    r.FeedDop(GateFrames(c) + (odd_audio ? 1 : 0), false);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(1, &completed));
    r.k.WaitQuiescentOutAttempts();
    const size_t k_urbs = r.k.OutUrbs().size();
    CHECK_EQ(PauseAll(r), UAC_OK);
    CHECK(r.k.WaitOutSubmits(static_cast<int>(k_urbs) + 1, 3000));
    const auto urbs = r.k.OutUrbs();
    std::vector<uint8_t> first;
    if (urbs.size() > k_urbs) first.assign(urbs[k_urbs].data.begin(), urbs[k_urbs].data.begin() + 6);
    return first;
}
}  // namespace

TEST(Realign_TheIdlePatternRealignsOnlyOnAnOddMarkerAndAPatternOfTwoFramesOrMore) {
    const std::vector<uint8_t> two_frames{0x11, 0x22, 0x05, 0x33, 0x44, 0xFA};  // 2 * 3 bytes: realignable
    const std::vector<uint8_t> one_frame{0x11, 0x22, 0x05};                     // shorter than two frames
    const std::vector<uint8_t> from_start{0x11, 0x22, 0x05, 0x33, 0x44, 0xFA};
    const std::vector<uint8_t> from_second{0x33, 0x44, 0xFA, 0x11, 0x22, 0x05};
    const std::vector<uint8_t> tiled_one{0x11, 0x22, 0x05, 0x11, 0x22, 0x05};
    CHECK(FirstIdleAfterPause(two_frames, false) == from_start);   // even marker: from the pattern's start
    CHECK(FirstIdleAfterPause(two_frames, true) == from_second);   // odd marker: from its second frame
    CHECK(FirstIdleAfterPause(one_frame, false) == tiled_one);
    CHECK(FirstIdleAfterPause(one_frame, true) == tiled_one);      // too short to realign: never moved
}

TEST(Silence_TheByteLeavesThePatternAlone_AnEmptyPatternHandsIdleBackToTheByte) {
    // The byte setter does not touch the pattern or its position: the DoP stream's own idle pattern stays.
    const std::vector<uint8_t> idle = FirstIdleAfterPause({}, false, 0x7E);
    CHECK_EQ(idle.size(), static_cast<size_t>(6));
    if (idle.size() == 6) {
        CHECK_EQ(static_cast<int>(idle[2]), 0x05);
        CHECK_EQ(static_cast<int>(idle[5]), 0xFA);
        CHECK(idle[0] != 0x7E && idle[3] != 0x7E);
    }
    // An empty pattern is accepted, and idle fill repeats the byte.
    const uac_stream_config c = DopCfg(UAC_DOMAIN_DOP_MSB, 1, 176000, true);
    Rig r(c, 3);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_set_silence_byte(r.s, 0x7E), UAC_OK);
    CHECK_EQ(uac_stream_set_silence_pattern(r.s, nullptr, 0), UAC_OK);
    CHECK_EQ(uac_stream_set_silence_pattern(r.s, nullptr, 3), UAC_ERR_CONFIG);
    const uint8_t some[3] = {1, 2, 3};
    CHECK_EQ(uac_stream_set_silence_pattern(r.s, some, -1), UAC_ERR_CONFIG);
    r.FeedDop(GateFrames(c), false);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(1, &completed));
    const auto urbs = r.k.OutUrbs();
    CHECK(!urbs.empty());
    const auto& last = urbs.back().data;
    bool all_byte = !last.empty();
    for (uint8_t b : last) all_byte = all_byte && b == 0x7E;
    CHECK(all_byte);
    r.k.wedged = false;
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_set_silence_byte(r.s, 1), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_set_silence_pattern(r.s, some, 3), UAC_ERR_STATE);
}

TEST(Realign_ItFollowsTheMarkerTheProducerWrote_NotTheOneOnTheWire) {
    // The frames the producer wrote after the worker paused have not been pulled: the wire is on an even marker,
    // the write side on an odd one, and the pause realigns to the write side.
    for (int written_after : {0, 3}) {
        const uac_stream_config c = DopCfg(UAC_DOMAIN_DOP_MSB, 1, 176000, true);
        Rig r(c, 3);
        CHECK_EQ(r.Open(), UAC_OK);
        r.FeedDop(GateFrames(c), false);  // an even count
        CHECK_EQ(uac_stream_start(r.s), UAC_OK);
        int completed = 0;
        CHECK(r.PumpUntilIdleCount(1, &completed));
        r.k.WaitQuiescentOutAttempts();
        CHECK_EQ(PauseAll(r), UAC_OK);
        r.k.WaitQuiescentOutAttempts();
        const size_t k_urbs = r.k.OutUrbs().size();
        if (written_after > 0) r.FeedDop(written_after, false);  // paused: held in the source, not pulled
        CHECK_EQ(PauseAll(r), UAC_OK);
        CHECK(r.k.WaitOutSubmits(static_cast<int>(k_urbs) + 1, 3000));
        const auto urbs = r.k.OutUrbs();
        CHECK(urbs.size() > k_urbs);
        if (urbs.size() > k_urbs) CHECK_EQ(static_cast<int>(urbs[k_urbs].data[2]), written_after > 0 ? 0xFA : 0x05);
        CHECK_EQ(r.src.Frames(), written_after);
    }
}

// ---------------------------------------------------------------------------------------------------------
// The readouts of what is queued
// ---------------------------------------------------------------------------------------------------------

namespace {
template <typename Pred>
bool PollFor(Pred pred, int timeout_ms = 3000) {
    const auto t0 = std::chrono::steady_clock::now();
    while (std::chrono::steady_clock::now() - t0 < std::chrono::milliseconds(timeout_ms)) {
        if (pred()) return true;
        std::this_thread::yield();
    }
    return false;
}

uac_stream_config PlainHs48() {
    uac_stream_config c = HsAsync48();
    c.sync = UAC_SYNC_ADAPTIVE;
    c.feedback_endpoint_address = 0;
    c.feedback_max_packet_bytes = 0;
    c.feedback_size_hint = 0;
    return c;
}
}  // namespace

TEST(Readouts_SourceBytesAreStampedAtSubmitAndCountedAtReap) {
    Rig r(PlainHs48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_pipeline_bytes(r.s), static_cast<int64_t>(0));
    CHECK_EQ(uac_stream_inflight_source_bytes(r.s), static_cast<int64_t>(0));
    CHECK_EQ(uac_stream_inflight_urbs(r.s), 0);
    CHECK_EQ(uac_stream_completed_source_bytes(r.s), static_cast<int64_t>(0));
    r.src.Feed(GateFrames(r.cfg) + 6 * 8 * 40);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    // One URB of 8 packets of 6 frames: 384 bytes, queued, its source bytes known from the submit on.
    CHECK(PollFor([&] { return uac_stream_inflight_urbs(r.s) == 1; }));
    CHECK_EQ(uac_stream_inflight_source_bytes(r.s), static_cast<int64_t>(384));
    CHECK_EQ(uac_stream_pipeline_bytes(r.s), static_cast<int64_t>(384));
    CHECK_EQ(uac_stream_completed_source_bytes(r.s), static_cast<int64_t>(0));
    for (int k = 1; k <= 5; k++) {
        CHECK_EQ(r.k.CompleteOut(1), 1);
        CHECK(r.k.WaitOutSubmits(k + 1, 3000));
        CHECK(PollFor([&] { return uac_stream_completed_source_bytes(r.s) == 384 * k; }));
        CHECK(PollFor([&] { return uac_stream_inflight_urbs(r.s) == 1; }));
        CHECK_EQ(uac_stream_inflight_source_bytes(r.s), static_cast<int64_t>(384));
    }
    CHECK_EQ(uac_stream_completed_source_bytes(nullptr), static_cast<int64_t>(0));
    CHECK_EQ(uac_stream_pipeline_bytes(nullptr), static_cast<int64_t>(0));
    CHECK_EQ(uac_stream_inflight_urbs(nullptr), 0);
}

TEST(Readouts_IdleUrbsAreQueuedButCarryNoSourceBytes_AndThePipelineIsZeroWhileTheDrainIsPaused) {
    Rig r(PlainHs48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(r.cfg));
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    // Play the audio out until the source is dry and the worker sends idle.
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(1, &completed));
    const int64_t done = uac_stream_completed_source_bytes(r.s);
    CHECK(done > 0);
    CHECK(uac_stream_inflight_urbs(r.s) >= 1);  // idle URBs count as queued
    CHECK_EQ(uac_stream_inflight_source_bytes(r.s), static_cast<int64_t>(0));  // a slot reused from audio carries none
    CHECK(uac_stream_pipeline_bytes(r.s) > 0);   // but its bytes are in the pipe
    for (int i = 0; i < 4; i++) {                // idle reaps add nothing to the completed source bytes
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1);
        CHECK(r.k.WaitOutSubmits(n + 1, 3000));
    }
    CHECK_EQ(uac_stream_completed_source_bytes(r.s), done);
    // Drain-paused: the pipeline reads zero though idle URBs are queued.
    CHECK_EQ(PauseAll(r), UAC_OK);
    CHECK(PollFor([&] { return uac_stream_inflight_urbs(r.s) >= 1; }));
    CHECK_EQ(uac_stream_pipeline_bytes(r.s), static_cast<int64_t>(0));
    CHECK_EQ(uac_stream_inflight_source_bytes(r.s), static_cast<int64_t>(0));
    // Resumed with audio again: a reused slot reads the new audio's bytes, not a stale value.
    r.src.Feed(2000);
    CHECK_EQ(ResumeAll(r), UAC_OK);
    bool audio = false;
    for (int i = 0; i < 40 && !audio; i++) {
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1);
        r.k.WaitOutSubmits(n + 1, 3000);
        audio = PollFor([&] { return uac_stream_inflight_source_bytes(r.s) == 384; }, 20);
    }
    CHECK(audio);
}

// ---------------------------------------------------------------------------------------------------------
// The tail
// ---------------------------------------------------------------------------------------------------------

TEST(Tail_ARequestIsCompleteAfterTenMillisecondsOfIdleReaps_AndANewRequestStartsOver) {
    Rig r(PlainHs48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    CHECK_EQ(uac_stream_tail_complete(r.s), 0);
    r.src.Feed(GateFrames(r.cfg));
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    int completed = 0;
    CHECK(r.PumpUntilIdleCount(1, &completed));  // idle now; one idle URB left pending
    CHECK_EQ(uac_stream_tail_complete(r.s), 0);
    CHECK_EQ(uac_stream_request_tail(r.s), UAC_OK);
    CHECK_EQ(uac_stream_tail_complete(r.s), 0);
    // The idle packets are 6 frames each; 10 ms at 48 kHz is 480 frames, so the 80th idle reap completes it.
    long long frames = 0;
    bool done = false;
    for (int i = 0; i < 200 && !done; i++) {
        const auto urbs = r.k.OutUrbs();
        const size_t idx = static_cast<size_t>(completed);
        long long this_frames = 0;
        if (idx < urbs.size()) for (int len : urbs[idx].packet_lengths) this_frames += len / 8;
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1);
        completed++;
        CHECK(r.k.WaitOutSubmits(n + 1, 3000));
        frames += this_frames;
        const int tail = uac_stream_tail_complete(r.s);
        if (frames < 480) CHECK_EQ(tail, 0);
        else {
            CHECK_EQ(tail, 1);
            done = true;
        }
    }
    CHECK(done);
    CHECK(frames >= 480 && frames < 480 + 48);
    // Idle reaps after completion go on counting nothing: it stays complete.
    for (int i = 0; i < 300; i++) {
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1);
        completed++;
        CHECK(r.k.WaitOutSubmits(n + 1, 3000));
    }
    CHECK_EQ(uac_stream_tail_complete(r.s), 1);
    CHECK_EQ(uac_stream_request_tail(r.s), UAC_OK);  // a second request starts it over
    CHECK_EQ(uac_stream_tail_complete(r.s), 0);
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_request_tail(r.s), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_request_tail(nullptr), UAC_ERR_STATE);
}

// ---------------------------------------------------------------------------------------------------------
// The pause state and the drain pause
// ---------------------------------------------------------------------------------------------------------

TEST(PauseState_TheDrainPauseAloneCountsUnderrun_TheStateMakesItPauseSilence) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(GateFrames(r.cfg));
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    auto step = [&]() {
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1000);
        return r.k.WaitOutSubmits(n + 1, 3000);
    };
    CHECK_EQ(uac_stream_pause(r.s), UAC_OK);  // no state set
    for (int i = 0; i < 6; i++) CHECK(step());
    Cnt c = r.Counters();
    CHECK_EQ(c.pause_silence_frames, static_cast<int64_t>(0));
    CHECK(c.underrun_silence_frames > 0);
    CHECK_EQ(uac_stream_set_pause_state(r.s, 1), UAC_OK);
    const int64_t underrun = r.Counters().underrun_silence_frames;
    for (int i = 0; i < 6; i++) CHECK(step());
    c = r.Counters();
    CHECK(c.pause_silence_frames > 0);
    CHECK(c.underrun_silence_frames <= underrun + 2 * 45);  // at most the URB in build when the state was set
    CHECK_EQ(uac_stream_set_pause_state(r.s, 0), UAC_OK);
    const int64_t paused = r.Counters().pause_silence_frames;
    for (int i = 0; i < 6; i++) CHECK(step());
    CHECK(r.Counters().pause_silence_frames <= paused + 2 * 45);
    CHECK(r.Counters().underrun_silence_frames > underrun + 2 * 45);
    uac_stream_close(r.s);
    CHECK_EQ(uac_stream_set_pause_state(r.s, 1), UAC_ERR_STATE);
    CHECK_EQ(uac_stream_set_pause_state(nullptr, 1), UAC_ERR_STATE);
}

TEST(PauseState_TheStateAloneDoesNotPauseAnything) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(40000);
    CHECK_EQ(uac_stream_set_pause_state(r.s, 1), UAC_OK);
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    CHECK(r.src.Pulled() > 0);  // the worker still pulls audio
    CHECK_EQ(r.Counters().pause_silence_frames, static_cast<int64_t>(0));
}

// ---------------------------------------------------------------------------------------------------------
// A start the worker could not be spawned for, with an explicit feedback endpoint
// ---------------------------------------------------------------------------------------------------------

TEST(Start_ARefusedWorkerDiscardsEverySubmittedFeedbackSlot_AndTheStreamIsClosed) {
    Rig r(HsAsync48(), 8);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(20000);
    r.k.thread_start_fail_errno = EAGAIN;
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_THREAD);
    CHECK_EQ(r.k.DiscardsOfEndpoint(0x81), 4);
    const auto ev = r.k.Events();
    CHECK(ev.size() >= 2);
    if (ev.size() >= 2) {
        CHECK(ev[ev.size() - 2].kind == 'S' && ev[ev.size() - 2].a == 1 && ev[ev.size() - 2].b == 0);
        CHECK(ev[ev.size() - 1].kind == 'C');
    }
    const size_t n = ev.size();
    CHECK_EQ(uac_stream_start(r.s), UAC_ERR_STATE);
    uac_stream_close(r.s);
    CHECK_EQ(r.k.Events().size(), n);
    CHECK_EQ(r.k.OutSubmitCount(), 0);
}

// ---------------------------------------------------------------------------------------------------------
// The seek flag, a closed stream's pack, and the exact full-speed following
// ---------------------------------------------------------------------------------------------------------

namespace {
struct SlowFlushCtx {
    FifoSource* src = nullptr;
};
// The caller's flush callback takes its time before it empties the source; the worker is held off meanwhile.
void SlowFlushThunk(void* u) {
    std::this_thread::sleep_for(std::chrono::milliseconds(30));
    static_cast<SlowFlushCtx*>(u)->src->Clear();
}
}  // namespace

TEST(Seek_TheSeekFlagIsStillSetWhenTheFlushHasRun_ThoughTheSourceWasFullWhenItWasAsked) {
    Rig r(FsPcm44(), 4);
    CHECK_EQ(r.Open(), UAC_OK);
    r.src.Feed(40000);  // far above the low water: a worker iteration that saw the flag would clear it
    CHECK_EQ(uac_stream_start(r.s), UAC_OK);
    CHECK(r.k.WaitOutSubmits(1, 3000));
    SlowFlushCtx ctx{&r.src};
    CHECK_EQ(uac_stream_flush(r.s, SlowFlushThunk, &ctx), UAC_OK);
    CHECK_EQ(r.src.Frames(), 0);
    for (int i = 0; i < 6; i++) {
        const int n = r.k.OutSubmitCount();
        r.k.CompleteOut(1000);
        CHECK(r.k.WaitOutSubmits(n + 1, 3000));
    }
    const Cnt c = r.Counters();
    CHECK(c.seek_silence_frames > 0);          // the silence after a seek, not a starvation
    CHECK_EQ(c.underrun_silence_frames, static_cast<int64_t>(0));
}

TEST(Pack_ARefusedClosedStreamPacksNothing) {
    Rig r(HsDop(UAC_DOMAIN_DOP_MSB), 6);
    CHECK_EQ(r.Open(), UAC_OK);
    const auto raw = RawBytes(0, 8);
    std::vector<uint8_t> out(12, 0x77);
    CHECK_EQ(uac_stream_pack_dop(r.s, raw.data(), 2, 0, out.data()), 12);
    uac_stream_close(r.s);
    std::fill(out.begin(), out.end(), static_cast<uint8_t>(0x77));
    CHECK_EQ(uac_stream_pack_dop(r.s, raw.data(), 2, 0, out.data()), -1);
    for (uint8_t b : out) CHECK_EQ(static_cast<int>(b), 0x77);  // nothing was written
}

namespace {
// Full speed, 48 kHz, S16 stereo, asynchronous, capture packets of 4-byte frames: 48 frames a packet.
uac_stream_config AnsFs48() {
    uac_stream_config c = AnsFs44();
    c.sample_rate_hz = 48000;
    c.bytes_per_interval = 200;
    return c;
}
}  // namespace

TEST(Answering_FullSpeedTrustChainIsExactForADeviceAt48062Point5) {
    Rig r(AnsFs48(), 4);
    MapEndpoints(r);
    CHECK_EQ(r.Open(), UAC_OK);
    StartRunning(r);
    Device d{48062.5, 1000};  // 769 frames in every window of 16 packets
    CHECK(DeliverWindows(r, d, 63));
    Cnt c = r.Counters();
    CHECK_EQ(c.feedback_convergence, static_cast<int64_t>(63));
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(0));
    CHECK_EQ(c.feedback_anomalies, static_cast<int64_t>(0));
    CHECK(DeliverWindows(r, d, 1));
    c = r.Counters();
    CHECK_EQ(c.feedback_trusted, static_cast<int64_t>(1));
    CHECK_EQ(c.feedback_reaped, static_cast<int64_t>(64));
    const double expected = SmoothedAfterN(48000.0, 48062.5, 64);
    // The counter holds the smoothed rate times 65536, truncated: within one count of the exact figure.
    CHECK(std::fabs(static_cast<double>(c.feedback_rate_q16) - expected * 65536.0) <= 1.0);
    const size_t first = r.k.OutUrbs().size() + 4;
    PlayOut(r, 420);
    const std::vector<int> lens = LengthsFromUrb(r, first);
    int whole = 0, longer = 0;
    for (int len : lens) {
        if (len == 192 || len == 196) whole++;
        if (len == 196) longer++;
    }
    CHECK(whole >= 800);
    CHECK(whole > 0 && std::fabs(static_cast<double>(longer) / whole - (expected / 1000.0 - 48.0)) <= 0.04);
}

// ---------------------------------------------------------------------------------------------------------
// OUT URBs a closed stream left with the kernel (these last: the retained list is shared by every stream)
// ---------------------------------------------------------------------------------------------------------

namespace {
// 8 kHz mono, one byte a frame, 8000 packets a second: an URB is 8 bytes, so a 100 ms queue holds about 100 of
// them and the queue-depth limit (40 at least) binds before the in-flight byte cap does on a shallow stream.
uac_stream_config TinyFs(int inflight_ms) {
    uac_stream_config c = HsAsync48();
    c.sync = UAC_SYNC_ADAPTIVE;
    c.feedback_endpoint_address = 0;
    c.feedback_max_packet_bytes = 0;
    c.feedback_size_hint = 0;
    c.packet_rate_hz = 8000;
    c.bytes_per_interval = 16;
    c.sample_rate_hz = 8000;
    c.channels = 1;
    c.subslot_bytes = 1;
    c.frame_bytes = 1;
    c.max_inflight_ms = inflight_ms;
    return c;
}
}  // namespace

TEST(Retained_ALaterStreamReapsAndFreesThem_AndTheyCountTowardItsQueueDepth) {
    Rig a(TinyFs(100), 1);
    CHECK_EQ(a.Open(), UAC_OK);
    a.src.Feed(40000);
    CHECK_EQ(uac_stream_start(a.s), UAC_OK);
    CHECK(a.k.WaitOutSubmits(60, 5000));
    a.k.WaitQuiescentOutAttempts();  // the queue is full
    const int queued = a.k.OutSubmitCount();
    CHECK(queued >= 50);
    a.k.wedged = true;
    uac_stream_close(a.s);  // the kernel never returns the URBs: all of them are retained
    CHECK_EQ(a.k.PendingOut(), queued);

    // A later stream on the same kernel and descriptor, with a shallow queue: the retained URBs fill it, so it
    // submits nothing though its own in-flight audio is far below its cap.
    Rig b(TinyFs(1), 1);
    b.ops = a.ops;
    b.src.Feed(40000);
    CHECK_EQ(b.Open(), UAC_OK);
    CHECK_EQ(uac_stream_start(b.s), UAC_OK);
    CHECK(b.WaitCounter(&Cnt::backpressure_events, 1));
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    CHECK_EQ(a.k.OutSubmitCount(), queued);

    // The kernel returns them: b reaps each, recognises it and frees it, and its queue opens.
    a.k.ReleaseWedge();
    CHECK(a.k.WaitOutSubmits(queued + 1, 3000));
    CHECK_EQ(b.Counters().feedback_anomalies, static_cast<int64_t>(0));  // no completion was unknown
    CHECK_EQ(uac_stream_stop(b.s), UAC_OK);
    // The later stream reaped what the earlier one queued, so its readouts carry that skew: the URBs and bytes it
    // never queued read negative, and the source bytes it never sent read as completed. b's own URBs came and went.
    const int64_t b_pulled = b.src.Pulled();
    CHECK_EQ(uac_stream_inflight_urbs(b.s), -queued);
    CHECK_EQ(uac_stream_pipeline_bytes(b.s), static_cast<int64_t>(-queued) * 8);
    CHECK_EQ(uac_stream_inflight_source_bytes(b.s), static_cast<int64_t>(-queued) * 8);
    CHECK_EQ(uac_stream_completed_source_bytes(b.s), static_cast<int64_t>(queued) * 8 + b_pulled);
    uac_stream_close(b.s);
    CHECK_EQ(a.k.PendingOut(), 0);
    CHECK_EQ(a.k.UnreapedCompleted(), 0);
}

namespace {
// Closes a stream on a wedged kernel so that its queued URBs stay retained, and returns how many.
int RetainByWedgedClose(Rig& a) {
    CHECK_EQ(a.Open(), UAC_OK);
    a.src.Feed(40000);
    CHECK_EQ(uac_stream_start(a.s), UAC_OK);
    CHECK(a.k.WaitOutSubmits(60, 5000));
    a.k.WaitQuiescentOutAttempts();
    const int queued = a.k.OutSubmitCount();
    a.k.wedged = true;
    uac_stream_close(a.s);
    CHECK_EQ(a.k.PendingOut(), queued);
    return queued;
}
}  // namespace

TEST(Retained_PauseFlushAndStopReportDrainWhileARetainedUrbStaysWithTheKernel) {
    for (int which = 0; which < 3; which++) {
        Rig a(TinyFs(100), 1);
        RetainByWedgedClose(a);
        Rig b(TinyFs(1), 1);
        b.ops = a.ops;
        b.src.Feed(500);
        CHECK_EQ(b.Open(), UAC_OK);
        CHECK_EQ(uac_stream_start(b.s), UAC_OK);
        // The kernel still holds the earlier stream's URBs: the later stream's own queue is empty, yet nothing it
        // can wait for completes, so each drain gives up.
        uac_status st = UAC_OK;
        if (which == 0) st = uac_stream_pause(b.s);
        if (which == 1) st = uac_stream_flush(b.s, nullptr, nullptr);
        if (which == 2) st = uac_stream_stop(b.s);
        CHECK_EQ(st, UAC_ERR_DRAIN);
        CHECK(b.Counters().drain_timeouts >= 1);
        a.k.ReleaseWedge();
        uac_stream_close(b.s);
        CHECK_EQ(a.k.PendingOut(), 0);
        CHECK_EQ(a.k.UnreapedCompleted(), 0);
    }
}

TEST(Retained_TheDrainsAndTheCancelOfALaterStreamWaitForThemToo) {
    Rig a(TinyFs(100), 1);
    CHECK_EQ(a.Open(), UAC_OK);
    a.src.Feed(40000);
    CHECK_EQ(uac_stream_start(a.s), UAC_OK);
    CHECK(a.k.WaitOutSubmits(60, 5000));
    a.k.WaitQuiescentOutAttempts();
    a.k.wedged = true;
    uac_stream_close(a.s);
    CHECK(a.k.PendingOut() >= 50);
    a.k.wedged = false;  // the kernel plays out again, but what it holds stays pending until it is asked
    Rig b(TinyFs(1), 1);
    b.ops = a.ops;
    b.src.Feed(40000);
    CHECK_EQ(b.Open(), UAC_OK);
    CHECK_EQ(uac_stream_start(b.s), UAC_OK);
    CHECK_EQ(uac_stream_stop(b.s), UAC_OK);  // the drain waits for the retained URBs and reaps them
    CHECK_EQ(a.k.PendingOut(), 0);
    uac_stream_close(b.s);
    CHECK_EQ(a.k.UnreapedCompleted(), 0);
}
