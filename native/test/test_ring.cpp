// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// The source ring of the Android join (android/library/src/main/cpp/uac_jni.cpp): a single-producer,
// single-consumer ring of whole frames in native memory. The JNI file is compiled into this test as it
// stands (against the stand-in headers in jni_shim/), so the code under test is the shipped code, not a copy.
//
// The producer here repeats what UacStream.write does: it reads the consumer's count with nativeRingTail,
// takes only the room that leaves, copies the frames in with a wrap, and publishes the new count with
// nativeRingPublish. The consumer is what the transport's worker does: available, then pull of at most that.
#include <atomic>
#include <chrono>
#include <climits>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

#include "libuac/uac_stream.h"
#include "uac_test.h"

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED 0x5532UL  // only named by nativeBusSpeed, which the host shim never runs
#endif

// The join calls uac_stream_open. A host build has only uac_stream_open_sys, so this stand-in records what it was
// given and refuses; nothing reaches a device.
int g_open_calls = 0;
uac_stream_config g_open_config;
int g_open_fd = 0;
uac_status g_open_result = UAC_ERR_CONFIG;

uac_stream* const kFakeStream = reinterpret_cast<uac_stream*>(static_cast<uintptr_t>(0x1000));
const uac_stream* g_last_stream = nullptr;  // the handle the last control call was given
int g_pause_calls = 0, g_resume_calls = 0, g_start_calls = 0, g_stop_calls = 0;
uac_status g_pause_result = UAC_OK, g_resume_result = UAC_OK;
int g_counters_calls = 0;
int g_last_open_errno = 0, g_last_open_attempts = 0, g_last_open_timeout = 0;

extern "C" {
uac_status uac_stream_open(const uac_stream_config* config, int usbfs_fd, uac_stream** out) {
    g_open_calls++;
    g_open_config = *config;
    g_open_fd = usbfs_fd;
    *out = g_open_result == UAC_OK ? kFakeStream : nullptr;
    return g_open_result;
}
int uac_last_open_errno(void) { return g_last_open_errno; }
int uac_last_open_attempts(void) { return g_last_open_attempts; }
int uac_last_open_timeout_seen(void) { return g_last_open_timeout; }
// Stand-ins for flush and set_dop_marker: flush runs the callback it was given (as the transport does under its lock).
int g_flush_calls = 0, g_marker_calls = 0, g_last_marker = -1;
uac_status g_flush_result = UAC_OK, g_marker_result = UAC_OK;
uac_status uac_stream_flush(uac_stream* s, uac_flush_fn flush, void* user) {
    g_last_stream = s;
    g_flush_calls++;
    if (flush != nullptr) flush(user);
    return g_flush_result;
}
uac_status uac_stream_set_dop_marker(uac_stream* s, int even) {
    g_last_stream = s;
    g_marker_calls++;
    g_last_marker = even;
    return g_marker_result;
}
uac_status uac_stream_start(uac_stream* s) { g_last_stream = s; g_start_calls++; return UAC_OK; }
uac_status uac_stream_pause(uac_stream* s) { g_last_stream = s; g_pause_calls++; return g_pause_result; }
uac_status uac_stream_resume(uac_stream* s) { g_last_stream = s; g_resume_calls++; return g_resume_result; }
uac_status uac_stream_stop(uac_stream* s) { g_last_stream = s; g_stop_calls++; return UAC_OK; }
void uac_stream_close(uac_stream*) {}
int uac_stream_worker_tid(const uac_stream*) { return -1; }
void uac_stream_free(uac_stream*) {}
// Fills the 32 counters in memory order with 1000 + position.
uac_status uac_stream_get_counters(const uac_stream* s, struct uac_stream_counters* out) {
    g_last_stream = s;
    g_counters_calls++;
    if (out->struct_size != sizeof(struct uac_stream_counters)) return UAC_ERR_CONFIG;
    int64_t* p = &out->last_packet_bytes;
    for (int i = 0; i < 32; i++) p[i] = 1000 + i;
    return UAC_OK;
}
}

#include "uac_jni.cpp"  // NOLINT: the translation unit under test

namespace {

JNIEnv g_env;

jlong H(Handle* h) { return reinterpret_cast<jlong>(h); }

void Publish(Handle* h, int64_t head) {
    Java_io_github_magosvox_libuac_android_UacNative_nativeRingPublish(&g_env, nullptr, H(h), head);
}
int64_t Tail(Handle* h) { return Java_io_github_magosvox_libuac_android_UacNative_nativeRingTail(&g_env, nullptr, H(h)); }

// A ring of `capacity` frames of `frame_bytes` bytes, the unpublished bytes poisoned.
struct TestRing {
    Handle handle;
    std::vector<uint8_t> storage;
    int64_t produced = 0;

    TestRing(int64_t capacity, int frame_bytes) : storage(static_cast<size_t>(capacity) * static_cast<size_t>(frame_bytes), 0xEE) {
        handle.ring.data = storage.data();
        handle.ring.capacity_frames = capacity;
        handle.ring.frame_bytes = frame_bytes;
    }

    Ring& ring() { return handle.ring; }

    // Frame k holds the 64-bit value k, little endian, in its first 8 bytes and 0xA5 after. Needs frame_bytes >= 8.
    static void FillFrame(uint8_t* dst, int frame_bytes, uint64_t k) {
        std::memset(dst, 0xA5, static_cast<size_t>(frame_bytes));
        for (int b = 0; b < 8; b++) dst[b] = static_cast<uint8_t>(k >> (8 * b));
    }
    static bool FrameIs(const uint8_t* src, int frame_bytes, uint64_t k) {
        for (int b = 0; b < 8; b++) {
            if (src[b] != static_cast<uint8_t>(k >> (8 * b))) return false;
        }
        for (int b = 8; b < frame_bytes; b++) {
            if (src[b] != 0xA5) return false;
        }
        return true;
    }

    // UacStream.write: takes at most the room left, never blocks, returns the frames taken.
    int Write(const std::vector<uint8_t>& src, int frames) {
        const int fb = ring().frame_bytes;
        const int64_t cap = ring().capacity_frames;
        const int64_t queued = produced - Tail(&handle);
        const int64_t room = cap - queued > 0 ? cap - queued : 0;
        const int taken = static_cast<int>(frames < room ? frames : room);
        if (taken > 0) {
            const int pos = static_cast<int>(produced % cap);
            const int first = taken < cap - pos ? taken : static_cast<int>(cap - pos);
            std::memcpy(storage.data() + static_cast<size_t>(pos) * fb, src.data(), static_cast<size_t>(first) * fb);
            if (taken > first) {
                std::memcpy(storage.data(), src.data() + static_cast<size_t>(first) * fb, static_cast<size_t>(taken - first) * fb);
            }
            produced += taken;
            Publish(&handle, produced);
        }
        return taken;
    }

    // Frames [from, from + n) as the producer would hand them over.
    static std::vector<uint8_t> Frames(int frame_bytes, uint64_t from, int n) {
        std::vector<uint8_t> v(static_cast<size_t>(n) * static_cast<size_t>(frame_bytes));
        for (int i = 0; i < n; i++) FillFrame(v.data() + static_cast<size_t>(i) * frame_bytes, frame_bytes, from + static_cast<uint64_t>(i));
        return v;
    }
};

}  // namespace

TEST(Ring_EmptyReportsNothingAvailable) {
    TestRing r(8, 8);
    CHECK_EQ(RingAvailable(&r.ring()), 0);
}

TEST(Ring_AvailableIsExactlyWhatWasPublishedMinusWhatWasPulled) {
    TestRing r(16, 8);
    CHECK_EQ(r.Write(TestRing::Frames(8, 0, 10), 10), 10);
    CHECK_EQ(RingAvailable(&r.ring()), 10);

    std::vector<uint8_t> out(4 * 8, 0);
    RingPull(&r.ring(), out.data(), 4);
    CHECK_EQ(RingAvailable(&r.ring()), 6);
    CHECK_EQ(Tail(&r.handle), 4);
    for (int i = 0; i < 4; i++) CHECK(TestRing::FrameIs(out.data() + i * 8, 8, static_cast<uint64_t>(i)));
}

TEST(Ring_FramesWrittenIntoTheBufferButNotPublishedAreNotAvailable) {
    TestRing r(8, 8);
    const auto frames = TestRing::Frames(8, 0, 5);
    std::memcpy(r.storage.data(), frames.data(), frames.size());
    CHECK_EQ(RingAvailable(&r.ring()), 0);  // bytes are there, the count has not moved
    Publish(&r.handle, 3);
    CHECK_EQ(RingAvailable(&r.ring()), 3);
}

TEST(Ring_PullAcrossTheWrapJoinsTheTwoHalvesInOrder) {
    // Capacity 8: write 0..5, pull 6 so the next write starts at slot 6, write 6 frames across the end.
    TestRing r(8, 8);
    CHECK_EQ(r.Write(TestRing::Frames(8, 0, 6), 6), 6);
    std::vector<uint8_t> first(6 * 8);
    RingPull(&r.ring(), first.data(), 6);
    CHECK_EQ(r.Write(TestRing::Frames(8, 6, 6), 6), 6);  // slots 6,7,0,1,2,3
    CHECK_EQ(RingAvailable(&r.ring()), 6);

    std::vector<uint8_t> out(6 * 8);
    RingPull(&r.ring(), out.data(), 6);
    for (int i = 0; i < 6; i++) CHECK(TestRing::FrameIs(out.data() + i * 8, 8, 6u + static_cast<uint64_t>(i)));
    CHECK_EQ(RingAvailable(&r.ring()), 0);
}

TEST(Ring_PullOfTheWholeCapacityFromAMidSlotIsCorrect) {
    TestRing r(8, 8);
    r.Write(TestRing::Frames(8, 0, 3), 3);
    std::vector<uint8_t> sink(3 * 8);
    RingPull(&r.ring(), sink.data(), 3);  // tail at slot 3
    CHECK_EQ(r.Write(TestRing::Frames(8, 3, 8), 8), 8);  // a full ring, wrapped
    std::vector<uint8_t> out(8 * 8);
    RingPull(&r.ring(), out.data(), 8);
    for (int i = 0; i < 8; i++) CHECK(TestRing::FrameIs(out.data() + i * 8, 8, 3u + static_cast<uint64_t>(i)));
}

TEST(Ring_PullTouchesOnlyWholeFramesOfTheRequestedCount) {
    TestRing r(8, 12);  // 12-byte frames, not a power of two
    r.Write(TestRing::Frames(12, 0, 5), 5);
    std::vector<uint8_t> out(5 * 12 + 16, 0x77);
    RingPull(&r.ring(), out.data(), 3);
    for (int i = 0; i < 3; i++) CHECK(TestRing::FrameIs(out.data() + i * 12, 12, static_cast<uint64_t>(i)));
    for (size_t i = 3 * 12; i < out.size(); i++) {
        if (out[i] != 0x77) {
            CHECK(false);  // a byte past the requested frames was written
            break;
        }
    }
    CHECK_EQ(Tail(&r.handle), 3);
}

TEST(Ring_PullNeverReadsPoisonBeyondThePublishedFrames) {
    TestRing r(8, 8);
    r.Write(TestRing::Frames(8, 0, 5), 5);  // slots 5..7 stay poisoned (0xEE)
    std::vector<uint8_t> out(5 * 8);
    RingPull(&r.ring(), out.data(), RingAvailable(&r.ring()));
    for (uint8_t b : out) {
        if (b == 0xEE) {
            CHECK(false);
            break;
        }
    }
    CHECK_EQ(RingAvailable(&r.ring()), 0);
}

TEST(Ring_WriterIsHeldToTheRoomLeftAndNeverOverwritesUnreadFrames) {
    TestRing r(8, 8);
    CHECK_EQ(r.Write(TestRing::Frames(8, 0, 20), 20), 8);  // only the capacity is taken
    CHECK_EQ(r.Write(TestRing::Frames(8, 8, 4), 4), 0);    // full: nothing taken, nothing disturbed
    std::vector<uint8_t> out(3 * 8);
    RingPull(&r.ring(), out.data(), 3);
    CHECK_EQ(r.Write(TestRing::Frames(8, 8, 9), 9), 3);    // room for exactly what was pulled
    std::vector<uint8_t> all(8 * 8);
    RingPull(&r.ring(), all.data(), 8);
    for (int i = 0; i < 8; i++) CHECK(TestRing::FrameIs(all.data() + i * 8, 8, 3u + static_cast<uint64_t>(i)));
}

TEST(Ring_AvailableIsClampedToIntRange) {
    TestRing r(8, 8);
    Publish(&r.handle, INT64_C(1) << 40);
    CHECK_EQ(RingAvailable(&r.ring()), INT_MAX);
}

TEST(Ring_RingBufferExposesTheStorageAndItsByteSize) {
    TestRing r(8, 12);
    auto* buffer = static_cast<_jbyteBuffer*>(Java_io_github_magosvox_libuac_android_UacNative_nativeRingBuffer(&g_env, nullptr, H(&r.handle)));
    CHECK(buffer != nullptr);
    CHECK(buffer->address == r.storage.data());
    CHECK_EQ(buffer->capacity, INT64_C(8 * 12));
    delete buffer;
}

TEST(Open_RefusesAWrongConfigArrayOrRingSizeBeforeTouchingTheStream) {
    auto call = [](jintArray cfg, jlong ring_frames, jint frame_bytes) {
        jlongArray out = Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(&g_env, nullptr, -1, cfg, ring_frames, frame_bytes);
        CHECK(out != nullptr);
        const jlong handle = out->values[0];
        const jlong status = out->values[1];
        delete out;
        CHECK_EQ(handle, 0);
        CHECK_EQ(status, static_cast<jlong>(UAC_ERR_CONFIG));
    };
    _jintArray good;
    good.values.assign(kCfgFieldCount, 1);
    _jintArray tooShort;
    tooShort.values.assign(kCfgFieldCount - 1, 1);
    _jintArray tooLong;
    tooLong.values.assign(kCfgFieldCount + 1, 1);

    call(nullptr, 100, 8);
    call(&tooShort, 100, 8);
    call(&tooLong, 100, 8);
    call(&good, 0, 8);                       // no frames
    call(&good, 100, 0);                     // no frame bytes
    call(&good, (INT64_C(1) << 31) / 8 + 1, 8);  // more than 2 GiB
    CHECK_EQ(g_open_calls, 0);
}

TEST(Open_HandsEveryConfigFieldToItsStructMember) {
    // Distinct value per position, in CfgField order (the enum in uac_jni.cpp, mirrored by ConfigMapping.kt).
    _jintArray cfg;
    cfg.values = {8000, 1234, 7, 5, 0x0B, 1, 0x86, 4, 3, 1, 96000, 6, 4, 24, 2, 37};
    CHECK_EQ(static_cast<int>(cfg.values.size()), static_cast<int>(kCfgFieldCount));

    g_open_calls = 0;
    g_open_result = UAC_ERR_CONFIG;
    jlongArray out = Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(&g_env, nullptr, 42, &cfg, 100, 24);
    CHECK(out != nullptr);
    CHECK_EQ(g_open_calls, 1);
    CHECK_EQ(g_open_fd, 42);
    CHECK_EQ(out->values[0], 0);
    CHECK_EQ(out->values[1], static_cast<jlong>(UAC_ERR_CONFIG));
    delete out;

    const uac_stream_config& c = g_open_config;
    CHECK_EQ(c.struct_size, static_cast<uint32_t>(sizeof(uac_stream_config)));
    CHECK_EQ(c.packet_rate_hz, 8000);
    CHECK_EQ(c.bytes_per_interval, 1234);
    CHECK_EQ(c.interface_number, 7);
    CHECK_EQ(c.alt_setting, 5);
    CHECK_EQ(c.endpoint_address, 0x0B);
    CHECK_EQ(c.sync, 1);
    CHECK_EQ(c.feedback_endpoint_address, 0x86);
    CHECK_EQ(c.feedback_max_packet_bytes, 4);
    CHECK_EQ(c.feedback_size_hint, 3);
    CHECK_EQ(c.feedback_discovery_permitted, 1);
    CHECK_EQ(c.sample_rate_hz, 96000);
    CHECK_EQ(c.channels, 6);
    CHECK_EQ(c.subslot_bytes, 4);
    CHECK_EQ(c.frame_bytes, 24);
    CHECK_EQ(c.domain, 2);
    CHECK_EQ(c.max_inflight_ms, 37);
    CHECK(c.available == &RingAvailable);
    CHECK(c.pull == &RingPull);
    CHECK(c.source_user != nullptr);
    CHECK(c.log != nullptr);
}

TEST(Open_ThereIsNoSpeedPositionInTheConfigArray) {
    // The array has one position per member the transport reads; the first is the packet rate.
    CHECK_EQ(static_cast<int>(kCfgFieldCount), 16);
    CHECK_EQ(static_cast<int>(kPacketRateHz), 0);
    CHECK_EQ(static_cast<int>(kMaxInflightMs), 15);
}

TEST(Open_AFailedSelectCarriesTheErrnoTheAttemptsAndTheTimeoutFlagInTheResult) {
    _jintArray cfg;
    cfg.values.assign(kCfgFieldCount, 1);
    g_open_result = UAC_ERR_SET_INTERFACE;
    g_last_open_errno = 16;
    g_last_open_attempts = 5;
    g_last_open_timeout = 1;
    jlongArray out = Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(&g_env, nullptr, 42, &cfg, 100, 8);
    CHECK(out != nullptr);
    CHECK_EQ(out->values[0], 0);
    CHECK_EQ(out->values[1], static_cast<jlong>(UAC_ERR_SET_INTERFACE));
    CHECK_EQ(out->values[2], 16);
    CHECK_EQ(out->values[3], 5);
    CHECK_EQ(out->values[4], 1);
    delete out;

    // Any other refusal reports zeros: the diagnostics belong to a refused select only.
    g_open_result = UAC_ERR_CONFIG;
    out = Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(&g_env, nullptr, 42, &cfg, 100, 8);
    CHECK(out != nullptr);
    CHECK_EQ(out->values[1], static_cast<jlong>(UAC_ERR_CONFIG));
    CHECK_EQ(out->values[2], 0);
    CHECK_EQ(out->values[3], 0);
    CHECK_EQ(out->values[4], 0);
    delete out;
    g_open_result = UAC_ERR_CONFIG;
    g_last_open_errno = g_last_open_attempts = g_last_open_timeout = 0;
}

TEST(Open_PassesDiscoveryPermissionThroughAsGiven) {
    for (int permitted : {0, 1}) {
        _jintArray cfg;
        cfg.values.assign(kCfgFieldCount, 1);
        cfg.values[kFeedbackDiscoveryPermitted] = permitted;
        g_open_result = UAC_ERR_CONFIG;
        delete Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(&g_env, nullptr, 3, &cfg, 10, 8);
        CHECK_EQ(g_open_config.feedback_discovery_permitted, permitted);
    }
}

TEST(Control_PauseAndResumeReachTheStreamAndReturnItsStatus) {
    Handle h;
    h.stream = kFakeStream;
    g_pause_calls = g_resume_calls = 0;
    g_last_stream = nullptr;

    g_pause_result = UAC_OK;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativePause(&g_env, nullptr, H(&h)), static_cast<jint>(UAC_OK));
    CHECK(g_last_stream == kFakeStream);
    CHECK_EQ(g_pause_calls, 1);
    CHECK_EQ(g_resume_calls, 0);

    g_last_stream = nullptr;
    g_resume_result = UAC_OK;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeResume(&g_env, nullptr, H(&h)), static_cast<jint>(UAC_OK));
    CHECK(g_last_stream == kFakeStream);
    CHECK_EQ(g_resume_calls, 1);

    g_pause_result = UAC_ERR_DRAIN;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativePause(&g_env, nullptr, H(&h)), static_cast<jint>(UAC_ERR_DRAIN));
    g_resume_result = UAC_ERR_STATE;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeResume(&g_env, nullptr, H(&h)), static_cast<jint>(UAC_ERR_STATE));
    g_pause_result = g_resume_result = UAC_OK;
}

TEST(Control_FlushRunsTheRingFlushUnderTheStreamAndReturnsItsStatus) {
    TestRing r(8, 8);
    r.Write(TestRing::Frames(8, 0, 6), 6);
    CHECK_EQ(RingAvailable(&r.ring()), 6);
    r.handle.stream = kFakeStream;
    g_flush_calls = 0;
    g_last_stream = nullptr;
    g_flush_result = UAC_OK;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeFlush(&g_env, nullptr, H(&r.handle)), static_cast<jint>(UAC_OK));
    CHECK_EQ(g_flush_calls, 1);
    CHECK(g_last_stream == kFakeStream);
    // The callback emptied the ring: both counts are zero, so the producer's reset count (0) matches.
    CHECK_EQ(RingAvailable(&r.ring()), 0);
    CHECK_EQ(Tail(&r.handle), 0);
    r.produced = 0;
    CHECK_EQ(r.Write(TestRing::Frames(8, 100, 2), 2), 2);
    std::vector<uint8_t> out(2 * 8);
    RingPull(&r.ring(), out.data(), 2);
    CHECK(TestRing::FrameIs(out.data(), 8, 100));

    g_flush_result = UAC_ERR_DRAIN;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeFlush(&g_env, nullptr, H(&r.handle)), static_cast<jint>(UAC_ERR_DRAIN));
    g_flush_result = UAC_ERR_STATE;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeFlush(&g_env, nullptr, H(&r.handle)), static_cast<jint>(UAC_ERR_STATE));
    g_flush_result = UAC_OK;
}

TEST(Control_SetDopMarkerPassesTheParityAndReturnsItsStatus) {
    Handle h;
    h.stream = kFakeStream;
    g_marker_calls = 0;
    g_last_stream = nullptr;
    g_marker_result = UAC_OK;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeSetDopMarker(&g_env, nullptr, H(&h), 1), static_cast<jint>(UAC_OK));
    CHECK(g_last_stream == kFakeStream);
    CHECK_EQ(g_last_marker, 1);
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeSetDopMarker(&g_env, nullptr, H(&h), 0), static_cast<jint>(UAC_OK));
    CHECK_EQ(g_last_marker, 0);
    CHECK_EQ(g_marker_calls, 2);
    g_marker_result = UAC_ERR_STATE;
    CHECK_EQ(Java_io_github_magosvox_libuac_android_UacNative_nativeSetDopMarker(&g_env, nullptr, H(&h), 1), static_cast<jint>(UAC_ERR_STATE));
    g_marker_result = UAC_OK;
}

TEST(Counters_AllThirtyTwoAreCopiedInStructOrder) {
    Handle h;
    h.stream = kFakeStream;
    jlongArray out = Java_io_github_magosvox_libuac_android_UacNative_nativeCounters(&g_env, nullptr, H(&h));
    CHECK(out != nullptr);
    CHECK_EQ(static_cast<int>(out->values.size()), 32);
    CHECK_EQ(kCounterCount, static_cast<size_t>(32));
#define SLOT(name) CHECK_EQ(out->values[(offsetof(uac_stream_counters, name) - offsetof(uac_stream_counters, last_packet_bytes)) / 8], \
                            1000 + static_cast<jlong>((offsetof(uac_stream_counters, name) - offsetof(uac_stream_counters, last_packet_bytes)) / 8))
    SLOT(last_packet_bytes); SLOT(bytes_written); SLOT(frames_written); SLOT(write_count); SLOT(feedback_submitted);
    SLOT(feedback_reaped); SLOT(feedback_anomalies); SLOT(feedback_active); SLOT(feedback_last_errno); SLOT(feedback_rate_q16);
    SLOT(feedback_empty_reaps); SLOT(underrun_events); SLOT(underrun_silence_frames); SLOT(pause_silence_frames); SLOT(seek_silence_frames); SLOT(graceful_drain_silence_frames);
    SLOT(max_reap_ns); SLOT(max_submit_ns); SLOT(total_reap_ns); SLOT(backpressure_events); SLOT(feedback_trusted);
    SLOT(feedback_convergence); SLOT(feedback_deviation_ppm); SLOT(drain_timeouts); SLOT(iso_frame_errors);
    SLOT(feedback_width_arrived); SLOT(feedback_shift); SLOT(feedback_discovery); SLOT(packet_clamps);
    SLOT(submit_failures); SLOT(device_lost); SLOT(last_submit_errno);
#undef SLOT
    // pause_silence_frames follows underrun_silence_frames; seek and graceful follow it; max_reap_ns follows those.
    CHECK_EQ(out->values[12], 1012);
    CHECK_EQ(out->values[13], 1013);
    CHECK_EQ(out->values[14], 1014);
    CHECK_EQ(out->values[15], 1015);
    CHECK_EQ(out->values[16], 1016);
    CHECK_EQ(out->values[31], 1031);
    delete out;
}

TEST(Open_ReportsTheTransportsRefusalAndNeverHandsOutAHandle) {
    _jintArray cfg;
    cfg.values.assign(kCfgFieldCount, 1);
    for (uac_status status : {UAC_ERR_STATE, UAC_ERR_DUP, UAC_ERR_ALLOC, UAC_ERR_THREAD}) {
        g_open_result = status;
        jlongArray out = Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(&g_env, nullptr, 3, &cfg, 10, 8);
        CHECK(out != nullptr);
        CHECK_EQ(out->values[0], 0);
        CHECK_EQ(out->values[1], static_cast<jlong>(status));
        delete out;
    }
    g_open_result = UAC_ERR_CONFIG;
}

// --------------------------------------------------------------------------------------------------------
// Concurrent producer and consumer.
// --------------------------------------------------------------------------------------------------------

namespace {

struct RunResult {
    int64_t consumed = 0;
    int64_t order_errors = 0;
    int64_t over_report = 0;      // available above what the producer had published
    int64_t over_pull = 0;        // consumed beyond the producer's published count
    int64_t pull_past_end = 0;    // a pull that took more than the available it was sized from
    int64_t room_errors = 0;      // the producer saw more queued than the ring holds, or fewer than zero
    bool timed_out = false;
};

RunResult RunConcurrent(int64_t capacity, int frame_bytes, int64_t total, int max_write, int max_pull) {
    TestRing r(capacity, frame_bytes);
    std::atomic<int64_t> upper_bound{0};  // raised before every publish, so it is never below the true head
    std::atomic<bool> producer_done{false};
    RunResult result;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);

    std::thread consumer([&] {
        std::vector<uint8_t> out(static_cast<size_t>(max_pull) * static_cast<size_t>(frame_bytes));
        uint32_t seed = 12345;
        int64_t next = 0;
        while (next < total) {
            const int available = RingAvailable(&r.ring());
            const int64_t bound = upper_bound.load(std::memory_order_acquire);
            if (available > bound - next) result.over_report++;
            if (available <= 0) {
                if (std::chrono::steady_clock::now() > deadline) {
                    result.timed_out = true;
                    break;
                }
                std::this_thread::yield();
                continue;
            }
            seed = seed * 1664525u + 1013904223u;
            int n = static_cast<int>(1 + (seed >> 8) % static_cast<uint32_t>(max_pull));
            if (n > available) n = available;
            RingPull(&r.ring(), out.data(), n);
            if (n > available) result.pull_past_end++;
            for (int i = 0; i < n; i++) {
                if (!TestRing::FrameIs(out.data() + static_cast<size_t>(i) * frame_bytes, frame_bytes, static_cast<uint64_t>(next + i))) {
                    result.order_errors++;
                }
            }
            next += n;
            if (next > upper_bound.load(std::memory_order_acquire)) result.over_pull++;
        }
        result.consumed = next;
    });

    uint32_t seed = 98765;
    int64_t sent = 0;
    while (sent < total && !result.timed_out) {
        seed = seed * 1664525u + 1013904223u;
        int want = static_cast<int>(1 + (seed >> 8) % static_cast<uint32_t>(max_write));
        if (want > total - sent) want = static_cast<int>(total - sent);
        const int64_t queued = r.produced - Tail(&r.handle);
        if (queued < 0 || queued > capacity) result.room_errors++;
        const auto frames = TestRing::Frames(frame_bytes, static_cast<uint64_t>(sent), want);
        // Raise the bound first: the consumer must never see a count above it.
        upper_bound.store(sent + want, std::memory_order_release);
        const int taken = r.Write(frames, want);
        if (taken < want) upper_bound.store(sent + taken, std::memory_order_release);
        sent += taken;
        if (taken == 0) {
            if (std::chrono::steady_clock::now() > deadline) {
                result.timed_out = true;
                break;
            }
            std::this_thread::yield();
        }
    }
    producer_done = true;
    consumer.join();
    return result;
}

}  // namespace

TEST(Ring_ConcurrentWriterAndReaderKeepOrderAcrossManyWraps) {
    // 61 frames of 8 bytes: odd capacity, so a wrap lands at a different place on almost every pass.
    const RunResult r = RunConcurrent(61, 8, 60000, 37, 29);
    CHECK(!r.timed_out);
    CHECK_EQ(r.consumed, 60000);
    CHECK_EQ(r.order_errors, 0);
    CHECK_EQ(r.over_report, 0);
    CHECK_EQ(r.over_pull, 0);
    CHECK_EQ(r.pull_past_end, 0);
    CHECK_EQ(r.room_errors, 0);
}

TEST(Ring_ConcurrentWithWideFramesAndASmallRing) {
    // 24-byte frames (6 channels of 4 bytes) in an 8-frame ring: nearly every write and pull wraps.
    const RunResult r = RunConcurrent(8, 24, 30000, 8, 8);
    CHECK(!r.timed_out);
    CHECK_EQ(r.consumed, 30000);
    CHECK_EQ(r.order_errors, 0);
    CHECK_EQ(r.over_report, 0);
    CHECK_EQ(r.over_pull, 0);
    CHECK_EQ(r.room_errors, 0);
}
