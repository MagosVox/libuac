// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import java.nio.ByteBuffer

/**
 * The JNI entry points of `libuac_jni.so`. Nothing outside [UacStream] calls
 * these; the pure Kotlin mapping in [ConfigMapping] never touches this object, so it loads no
 * native library.
 */
internal object UacNative {
    init {
        System.loadLibrary("uac_jni")
    }

    /** Returns `{handle, status, errno, attempts, timeoutSeen}`; handle is 0 on failure. [cfg] is laid out as in [ConfigMapping.fields]. */
    @JvmStatic external fun nativeOpen(usbfsFd: Int, cfg: IntArray, ringFrames: Long): LongArray?

    @JvmStatic external fun nativeRingBuffer(handle: Long): ByteBuffer?

    @JvmStatic external fun nativeRingTail(handle: Long): Long

    @JvmStatic external fun nativeRingPublish(handle: Long, head: Long)

    /** DoP domains: packs and publishes up to [frames] frames, advancing the native head. Returns the frames taken, or -1. */
    @JvmStatic external fun nativeRingWriteDop(handle: Long, src: ByteArray, offset: Int, frames: Int, reverse: Boolean): Int

    @JvmStatic external fun nativeStart(handle: Long): Int

    @JvmStatic external fun nativePause(handle: Long): Int

    @JvmStatic external fun nativeResume(handle: Long): Int

    @JvmStatic external fun nativeSetPauseState(handle: Long, paused: Int): Int

    @JvmStatic external fun nativeFlush(handle: Long): Int

    @JvmStatic external fun nativeSetDopMarker(handle: Long, even: Int): Int

    @JvmStatic external fun nativeSetSilenceByte(handle: Long, silenceByte: Int): Int

    /** A null or empty [pattern] clears the idle pattern. */
    @JvmStatic external fun nativeSetSilencePattern(handle: Long, pattern: ByteArray?): Int

    @JvmStatic external fun nativeRequestTail(handle: Long): Int

    @JvmStatic external fun nativeTailComplete(handle: Long): Int

    @JvmStatic external fun nativePipelineBytes(handle: Long): Long

    @JvmStatic external fun nativeInflightSourceBytes(handle: Long): Long

    @JvmStatic external fun nativeInflightUrbs(handle: Long): Int

    @JvmStatic external fun nativeCompletedSourceBytes(handle: Long): Long

    @JvmStatic external fun nativeStop(handle: Long): Int

    @JvmStatic external fun nativeClose(handle: Long)

    @JvmStatic external fun nativeWorkerTid(handle: Long): Int

    @JvmStatic external fun nativeFree(handle: Long)

    @JvmStatic external fun nativeCounters(handle: Long): LongArray?
}
