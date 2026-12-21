// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * uac_jni.cpp -- the JNI join between the Kotlin class UacStream and the native transport.
 *
 * The audio source is a single-producer single-consumer ring in native memory. Its frames are wire frames in
 * every domain. For PCM and native DSD, Kotlin writes frames into the ring's direct ByteBuffer and publishes the
 * write index. For the DoP domains, Kotlin passes DSD bytes to nativeRingWriteDop, which packs only the frames the
 * ring has room for into the ring and publishes them, so the write-side DoP marker never runs ahead of the ring.
 * The worker thread's available and pull callbacks read the ring and advance the read index. Both indices are
 * std::atomic counts of frames since open. Nothing here calls into the Java runtime from the worker thread: the
 * callbacks are plain C++ over the ring, and the log hook writes to the Android log.
 */
#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <climits>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <new>

#include "libuac/uac_stream.h"

namespace {

constexpr const char* kLogTag = "libuac";

// Positions in the IntArray that UacStream passes to nativeOpen. Keep in step with ConfigMapping.kt.
enum CfgField {
    kPacketRateHz = 0,
    kBytesPerInterval,
    kInterfaceNumber,
    kAltSetting,
    kEndpointAddress,
    kSync,
    kFeedbackEndpointAddress,
    kFeedbackMaxPacketBytes,
    kFeedbackSizeHint,
    kFeedbackDiscoveryPermitted,
    kSampleRateHz,
    kChannels,
    kSubslotBytes,
    kFrameBytes,
    kDomain,
    kMaxInflightMs,
    kPostSelectDelayMs,
    kSetInterfaceAttempts,
    kForceAlt0Bounce,
    kCaptureInterfaceNumber,
    kCaptureAltSetting,
    kCaptureEndpointAddress,
    kCaptureMaxPacketSize,
    kCaptureBytesPerFrame,
    kAnsweringPermitted,
    kCfgFieldCount
};

static_assert(std::atomic<int64_t>::is_always_lock_free, "the ring indices are read by the worker without a lock");
static_assert(kCfgFieldCount == 25, "the Kotlin side (ConfigMapping) carries 25 fields");

// The counters are copied as one run of 64-bit values from last_packet_bytes to answering_cause. The
// assertions fail the build if the header gains a field, a gap or a different type, so the Kotlin
// side (UacCounters) is changed with it.
constexpr size_t kCounterCount = 33;
constexpr size_t kCounterBase = offsetof(uac_stream_counters, last_packet_bytes);
static_assert(offsetof(uac_stream_counters, last_packet_bytes) >= sizeof(uint32_t), "counters layout");
static_assert(offsetof(uac_stream_counters, answering_cause) + sizeof(int64_t) == sizeof(uac_stream_counters),
              "answering_cause must be the last counter");
static_assert((offsetof(uac_stream_counters, answering_cause) - offsetof(uac_stream_counters, last_packet_bytes)) /
                      sizeof(int64_t) + 1 == kCounterCount,
              "the counters are not the 33 contiguous int64 values UacCounters expects");
// Each counter sits where UacCounters reads it, in this order.
static_assert(offsetof(uac_stream_counters, last_packet_bytes) == kCounterBase + 0 * sizeof(int64_t), "counter 0: last_packet_bytes");
static_assert(offsetof(uac_stream_counters, bytes_written) == kCounterBase + 1 * sizeof(int64_t), "counter 1: bytes_written");
static_assert(offsetof(uac_stream_counters, frames_written) == kCounterBase + 2 * sizeof(int64_t), "counter 2: frames_written");
static_assert(offsetof(uac_stream_counters, write_count) == kCounterBase + 3 * sizeof(int64_t), "counter 3: write_count");
static_assert(offsetof(uac_stream_counters, feedback_submitted) == kCounterBase + 4 * sizeof(int64_t), "counter 4: feedback_submitted");
static_assert(offsetof(uac_stream_counters, feedback_reaped) == kCounterBase + 5 * sizeof(int64_t), "counter 5: feedback_reaped");
static_assert(offsetof(uac_stream_counters, feedback_anomalies) == kCounterBase + 6 * sizeof(int64_t), "counter 6: feedback_anomalies");
static_assert(offsetof(uac_stream_counters, feedback_active) == kCounterBase + 7 * sizeof(int64_t), "counter 7: feedback_active");
static_assert(offsetof(uac_stream_counters, feedback_last_errno) == kCounterBase + 8 * sizeof(int64_t), "counter 8: feedback_last_errno");
static_assert(offsetof(uac_stream_counters, feedback_rate_q16) == kCounterBase + 9 * sizeof(int64_t), "counter 9: feedback_rate_q16");
static_assert(offsetof(uac_stream_counters, feedback_empty_reaps) == kCounterBase + 10 * sizeof(int64_t), "counter 10: feedback_empty_reaps");
static_assert(offsetof(uac_stream_counters, underrun_events) == kCounterBase + 11 * sizeof(int64_t), "counter 11: underrun_events");
static_assert(offsetof(uac_stream_counters, underrun_silence_frames) == kCounterBase + 12 * sizeof(int64_t), "counter 12: underrun_silence_frames");
static_assert(offsetof(uac_stream_counters, pause_silence_frames) == kCounterBase + 13 * sizeof(int64_t), "counter 13: pause_silence_frames");
static_assert(offsetof(uac_stream_counters, seek_silence_frames) == kCounterBase + 14 * sizeof(int64_t), "counter 14: seek_silence_frames");
static_assert(offsetof(uac_stream_counters, graceful_drain_silence_frames) == kCounterBase + 15 * sizeof(int64_t), "counter 15: graceful_drain_silence_frames");
static_assert(offsetof(uac_stream_counters, max_reap_ns) == kCounterBase + 16 * sizeof(int64_t), "counter 16: max_reap_ns");
static_assert(offsetof(uac_stream_counters, max_submit_ns) == kCounterBase + 17 * sizeof(int64_t), "counter 17: max_submit_ns");
static_assert(offsetof(uac_stream_counters, total_reap_ns) == kCounterBase + 18 * sizeof(int64_t), "counter 18: total_reap_ns");
static_assert(offsetof(uac_stream_counters, backpressure_events) == kCounterBase + 19 * sizeof(int64_t), "counter 19: backpressure_events");
static_assert(offsetof(uac_stream_counters, feedback_trusted) == kCounterBase + 20 * sizeof(int64_t), "counter 20: feedback_trusted");
static_assert(offsetof(uac_stream_counters, feedback_convergence) == kCounterBase + 21 * sizeof(int64_t), "counter 21: feedback_convergence");
static_assert(offsetof(uac_stream_counters, feedback_deviation_ppm) == kCounterBase + 22 * sizeof(int64_t), "counter 22: feedback_deviation_ppm");
static_assert(offsetof(uac_stream_counters, drain_timeouts) == kCounterBase + 23 * sizeof(int64_t), "counter 23: drain_timeouts");
static_assert(offsetof(uac_stream_counters, iso_frame_errors) == kCounterBase + 24 * sizeof(int64_t), "counter 24: iso_frame_errors");
static_assert(offsetof(uac_stream_counters, feedback_width_arrived) == kCounterBase + 25 * sizeof(int64_t), "counter 25: feedback_width_arrived");
static_assert(offsetof(uac_stream_counters, feedback_shift) == kCounterBase + 26 * sizeof(int64_t), "counter 26: feedback_shift");
static_assert(offsetof(uac_stream_counters, feedback_discovery) == kCounterBase + 27 * sizeof(int64_t), "counter 27: feedback_discovery");
static_assert(offsetof(uac_stream_counters, packet_clamps) == kCounterBase + 28 * sizeof(int64_t), "counter 28: packet_clamps");
static_assert(offsetof(uac_stream_counters, submit_failures) == kCounterBase + 29 * sizeof(int64_t), "counter 29: submit_failures");
static_assert(offsetof(uac_stream_counters, device_lost) == kCounterBase + 30 * sizeof(int64_t), "counter 30: device_lost");
static_assert(offsetof(uac_stream_counters, last_submit_errno) == kCounterBase + 31 * sizeof(int64_t), "counter 31: last_submit_errno");
static_assert(offsetof(uac_stream_counters, answering_cause) == kCounterBase + 32 * sizeof(int64_t), "counter 32: answering_cause");

struct Ring {
    uint8_t* data = nullptr;
    int64_t capacity_frames = 0;
    int frame_bytes = 0;
    std::atomic<int64_t> head{0};  // frames published by the producer
    std::atomic<int64_t> tail{0};  // frames consumed by the worker
};

struct Handle {
    Ring ring;
    uac_stream* stream = nullptr;
};

// The stream's wire frames hold 3 bytes per channel in the DoP domains.
constexpr int kDopBytesPerChannelFrame = 3;

// Worker thread: whole frames ready now.
int RingAvailable(void* user) {
    const Ring* r = static_cast<const Ring*>(user);
    const int64_t ready = r->head.load(std::memory_order_acquire) - r->tail.load(std::memory_order_relaxed);
    if (ready <= 0) return 0;
    return ready > INT_MAX ? INT_MAX : static_cast<int>(ready);
}

// Worker thread: copies exactly `frames` whole frames, never more than RingAvailable last reported.
void RingPull(void* user, uint8_t* dst, int frames) {
    Ring* r = static_cast<Ring*>(user);
    const int64_t tail = r->tail.load(std::memory_order_relaxed);
    const int64_t pos = tail % r->capacity_frames;
    const int64_t first = (r->capacity_frames - pos) < frames ? (r->capacity_frames - pos) : frames;
    const size_t fb = static_cast<size_t>(r->frame_bytes);
    std::memcpy(dst, r->data + static_cast<size_t>(pos) * fb, static_cast<size_t>(first) * fb);
    if (first < frames) {
        std::memcpy(dst + static_cast<size_t>(first) * fb, r->data, static_cast<size_t>(frames - first) * fb);
    }
    r->tail.store(tail + frames, std::memory_order_release);
}

// Runs under the stream lock from uac_stream_flush: empties the ring.
void RingFlush(void* user) {
    Ring* r = static_cast<Ring*>(user);
    r->head.store(0, std::memory_order_release);
    r->tail.store(0, std::memory_order_release);
}

// Worker thread, native only: the message goes to the Android log.
void LogToAndroid(void* /*user*/, int level, const char* message) {
    const int priority = level <= 0 ? ANDROID_LOG_INFO : (level == 1 ? ANDROID_LOG_WARN : ANDROID_LOG_ERROR);
    __android_log_write(priority, kLogTag, message);
}

Handle* AsHandle(jlong h) { return reinterpret_cast<Handle*>(h); }

}  // namespace

extern "C" {

// Returns {handle, status, errno, attempts, timeoutSeen}. handle is 0 on failure; the last three are 0 unless the
// alternate select was refused. The ring memory belongs to the handle.
JNIEXPORT jlongArray JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeOpen(
        JNIEnv* env, jclass, jint usbfs_fd, jintArray cfg, jlong ring_frames) {
    jlong out[5] = {0, UAC_ERR_CONFIG, 0, 0, 0};
    jlongArray result = env->NewLongArray(5);
    if (result == nullptr) return nullptr;

    jint f[kCfgFieldCount];
    if (cfg == nullptr || env->GetArrayLength(cfg) != kCfgFieldCount || ring_frames < 1) {
        env->SetLongArrayRegion(result, 0, 5, out);
        return result;
    }
    env->GetIntArrayRegion(cfg, 0, kCfgFieldCount, f);
    // The ring holds wire frames in every domain, so a source frame is a wire frame. A ring of 2^31 bytes or more
    // is refused.
    const int source_frame_bytes = f[kFrameBytes];
    if (source_frame_bytes < 1 || ring_frames >= (INT64_C(1) << 31) / source_frame_bytes) {
        env->SetLongArrayRegion(result, 0, 5, out);
        return result;
    }

    Handle* h = new (std::nothrow) Handle();
    if (h == nullptr) {
        out[1] = UAC_ERR_ALLOC;
        env->SetLongArrayRegion(result, 0, 5, out);
        return result;
    }
    h->ring.capacity_frames = ring_frames;
    h->ring.frame_bytes = source_frame_bytes;
    h->ring.data = new (std::nothrow) uint8_t[static_cast<size_t>(ring_frames) * static_cast<size_t>(source_frame_bytes)]();
    if (h->ring.data == nullptr) {
        delete h;
        out[1] = UAC_ERR_ALLOC;
        env->SetLongArrayRegion(result, 0, 5, out);
        return result;
    }

    uac_stream_config c;
    std::memset(&c, 0, sizeof(c));
    c.struct_size = sizeof(c);
    c.packet_rate_hz = f[kPacketRateHz];
    c.bytes_per_interval = f[kBytesPerInterval];
    c.interface_number = f[kInterfaceNumber];
    c.alt_setting = f[kAltSetting];
    c.endpoint_address = f[kEndpointAddress];
    c.sync = f[kSync];
    c.feedback_endpoint_address = f[kFeedbackEndpointAddress];
    c.feedback_max_packet_bytes = f[kFeedbackMaxPacketBytes];
    c.feedback_size_hint = f[kFeedbackSizeHint];
    c.feedback_discovery_permitted = f[kFeedbackDiscoveryPermitted];
    c.sample_rate_hz = f[kSampleRateHz];
    c.channels = f[kChannels];
    c.subslot_bytes = f[kSubslotBytes];
    c.frame_bytes = f[kFrameBytes];
    c.domain = f[kDomain];
    c.max_inflight_ms = f[kMaxInflightMs];
    c.post_select_delay_ms = f[kPostSelectDelayMs];
    c.set_interface_attempts = f[kSetInterfaceAttempts];
    c.force_alt0_bounce = f[kForceAlt0Bounce];
    c.capture_interface_number = f[kCaptureInterfaceNumber];
    c.capture_alt_setting = f[kCaptureAltSetting];
    c.capture_endpoint_address = f[kCaptureEndpointAddress];
    c.capture_max_packet_size = f[kCaptureMaxPacketSize];
    c.capture_bytes_per_frame = f[kCaptureBytesPerFrame];
    c.answering_permitted = f[kAnsweringPermitted];
    c.available = RingAvailable;
    c.pull = RingPull;
    c.source_user = &h->ring;
    c.log = LogToAndroid;
    c.log_user = nullptr;

    uac_stream* stream = nullptr;
    const uac_status status = uac_stream_open(&c, usbfs_fd, &stream);
    // The errno is thread-local to this call, so it is read here.
    const int open_errno = status == UAC_ERR_SET_INTERFACE ? uac_last_open_errno() : 0;
    if (status != UAC_OK) {
        delete[] h->ring.data;
        delete h;
        out[1] = status;
        out[2] = open_errno;
        if (status == UAC_ERR_SET_INTERFACE) {
            out[3] = uac_last_open_attempts();
            out[4] = uac_last_open_timeout_seen();
        }
        env->SetLongArrayRegion(result, 0, 5, out);
        return result;
    }
    h->stream = stream;
    out[0] = reinterpret_cast<jlong>(h);
    out[1] = UAC_OK;
    env->SetLongArrayRegion(result, 0, 5, out);
    return result;
}

// The ring's storage as a direct ByteBuffer. It is valid until nativeFree. For the DoP domains the producer
// writes through nativeRingWriteDop instead.
JNIEXPORT jobject JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeRingBuffer(JNIEnv* env, jclass, jlong h) {
    Handle* handle = AsHandle(h);
    return env->NewDirectByteBuffer(handle->ring.data, handle->ring.capacity_frames * handle->ring.frame_bytes);
}

JNIEXPORT jlong JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeRingTail(JNIEnv*, jclass, jlong h) {
    return AsHandle(h)->ring.tail.load(std::memory_order_acquire);
}

// Publishes the producer's frame count. The bytes below it were written into the buffer before this call.
JNIEXPORT void JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeRingPublish(JNIEnv*, jclass, jlong h, jlong head) {
    AsHandle(h)->ring.head.store(head, std::memory_order_release);
}

// DoP domains only. Packs up to `frames` DSD frames from src (starting at byte `offset`; 2 DSD bytes per channel per
// frame, every channel's earlier byte first, then every channel's later byte) into the ring, only as many as the
// ring has room for, and publishes them. The write-side marker advances by exactly the frames published. Returns the
// frames taken, or -1 for a bad argument or a stream that is not in a DoP domain. The ring's own write index is
// the producer's frame count: the caller adds the result to its count, and RingFlush resets both.
JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeRingWriteDop(
        JNIEnv* env, jclass, jlong h, jbyteArray src, jint offset, jint frames, jboolean reverse_bits) {
    Handle* handle = AsHandle(h);
    Ring& ring = handle->ring;
    if (src == nullptr || offset < 0 || frames < 0 || ring.frame_bytes % kDopBytesPerChannelFrame != 0) return -1;
    const int64_t in_stride = 2 * (ring.frame_bytes / kDopBytesPerChannelFrame);
    if (static_cast<int64_t>(offset) + static_cast<int64_t>(frames) * in_stride > env->GetArrayLength(src)) return -1;

    const int64_t head = ring.head.load(std::memory_order_relaxed);
    const int64_t queued = head - ring.tail.load(std::memory_order_acquire);
    const int64_t room = queued >= ring.capacity_frames ? 0 : ring.capacity_frames - queued;
    const int64_t taken = frames < room ? frames : room;
    if (taken == 0) return 0;

    jbyte* raw = env->GetByteArrayElements(src, nullptr);
    if (raw == nullptr) return -1;
    const uint8_t* in = reinterpret_cast<const uint8_t*>(raw) + offset;
    const int64_t pos = head % ring.capacity_frames;
    const int64_t first = (ring.capacity_frames - pos) < taken ? (ring.capacity_frames - pos) : taken;
    const size_t fb = static_cast<size_t>(ring.frame_bytes);
    int64_t packed = -1;
    if (uac_stream_pack_dop(handle->stream, in, static_cast<int>(first), reverse_bits != 0,
                            ring.data + static_cast<size_t>(pos) * fb) >= 0) {
        packed = first;
        if (taken > first) {
            packed = uac_stream_pack_dop(handle->stream, in + first * in_stride, static_cast<int>(taken - first),
                                         reverse_bits != 0, ring.data) >= 0
                         ? taken
                         : -1;
        }
    }
    env->ReleaseByteArrayElements(src, raw, JNI_ABORT);
    if (packed < 0) return -1;
    ring.head.store(head + taken, std::memory_order_release);
    return static_cast<jint>(taken);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeStart(JNIEnv*, jclass, jlong h) {
    return uac_stream_start(AsHandle(h)->stream);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativePause(JNIEnv*, jclass, jlong h) {
    return uac_stream_pause(AsHandle(h)->stream);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeResume(JNIEnv*, jclass, jlong h) {
    return uac_stream_resume(AsHandle(h)->stream);
}

// Sets how idle fill is counted (pause silence or underrun); lock-free. Call it before nativePause.
JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeSetPauseState(JNIEnv*, jclass, jlong h, jint paused) {
    return uac_stream_set_pause_state(AsHandle(h)->stream, paused);
}

// Empties the ring under the stream lock, waits for the queued URBs and realigns the DoP idle pattern with the
// write-side marker. The caller resets its producer count.
JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeFlush(JNIEnv*, jclass, jlong h) {
    Handle* handle = AsHandle(h);
    return uac_stream_flush(handle->stream, RingFlush, &handle->ring);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeSetDopMarker(JNIEnv*, jclass, jlong h, jint even) {
    return uac_stream_set_dop_marker(AsHandle(h)->stream, even);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeSetSilenceByte(JNIEnv*, jclass, jlong h, jint silence_byte) {
    return uac_stream_set_silence_byte(AsHandle(h)->stream, silence_byte);
}

// A null or empty array clears the idle pattern.
JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeSetSilencePattern(JNIEnv* env, jclass, jlong h, jbyteArray pattern) {
    const jsize length = pattern == nullptr ? 0 : env->GetArrayLength(pattern);
    if (length == 0) return uac_stream_set_silence_pattern(AsHandle(h)->stream, nullptr, 0);
    jbyte* bytes = env->GetByteArrayElements(pattern, nullptr);
    if (bytes == nullptr) return UAC_ERR_ALLOC;
    const jint status = uac_stream_set_silence_pattern(AsHandle(h)->stream, reinterpret_cast<const uint8_t*>(bytes), length);
    env->ReleaseByteArrayElements(pattern, bytes, JNI_ABORT);
    return status;
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeRequestTail(JNIEnv*, jclass, jlong h) {
    return uac_stream_request_tail(AsHandle(h)->stream);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeTailComplete(JNIEnv*, jclass, jlong h) {
    return uac_stream_tail_complete(AsHandle(h)->stream);
}

// The four lock-free readouts of what is queued in the kernel. The caller adds the frames its ring still holds.
JNIEXPORT jlong JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativePipelineBytes(JNIEnv*, jclass, jlong h) {
    return uac_stream_pipeline_bytes(AsHandle(h)->stream);
}

JNIEXPORT jlong JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeInflightSourceBytes(JNIEnv*, jclass, jlong h) {
    return uac_stream_inflight_source_bytes(AsHandle(h)->stream);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeInflightUrbs(JNIEnv*, jclass, jlong h) {
    return uac_stream_inflight_urbs(AsHandle(h)->stream);
}

JNIEXPORT jlong JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeCompletedSourceBytes(JNIEnv*, jclass, jlong h) {
    return uac_stream_completed_source_bytes(AsHandle(h)->stream);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeStop(JNIEnv*, jclass, jlong h) {
    return uac_stream_stop(AsHandle(h)->stream);
}

JNIEXPORT void JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeClose(JNIEnv*, jclass, jlong h) {
    uac_stream_close(AsHandle(h)->stream);
}

JNIEXPORT jint JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeWorkerTid(JNIEnv*, jclass, jlong h) {
    return uac_stream_worker_tid(AsHandle(h)->stream);
}

// Releases the stream first (it joins the worker), then the ring the worker read.
JNIEXPORT void JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeFree(JNIEnv*, jclass, jlong h) {
    Handle* handle = AsHandle(h);
    uac_stream_free(handle->stream);
    delete[] handle->ring.data;
    delete handle;
}

// The counters in struct order, or null when the call is refused.
JNIEXPORT jlongArray JNICALL Java_io_github_magosvox_libuac_android_UacNative_nativeCounters(JNIEnv* env, jclass, jlong h) {
    uac_stream_counters c;
    std::memset(&c, 0, sizeof(c));
    c.struct_size = sizeof(c);
    if (uac_stream_get_counters(AsHandle(h)->stream, &c) != UAC_OK) return nullptr;
    jlongArray result = env->NewLongArray(static_cast<jsize>(kCounterCount));
    if (result == nullptr) return nullptr;
    static_assert(sizeof(jlong) == sizeof(int64_t), "jlong is 64 bits");
    env->SetLongArrayRegion(result, 0, static_cast<jsize>(kCounterCount), reinterpret_cast<const jlong*>(&c.last_packet_bytes));
    return result;
}

}  // extern "C"
