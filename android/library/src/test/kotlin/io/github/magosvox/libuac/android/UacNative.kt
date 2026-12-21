// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import java.nio.ByteBuffer

/**
 * A recording stand-in for the native entry points, with the same name and signatures as the production
 * object, so [UacStream] runs on a JVM with no native library. On the test class path it takes the place
 * of the production object. Every call is appended to [calls]; the values the calls return are set by the test.
 */
internal object UacNative {
    val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())
    var ringTail = 0L
    var dopWriteLimit = Int.MAX_VALUE
    var dopWriteResult: Int? = null
    var tailCompleteResult = 0
    var flushStatus = 0
    var ring: ByteBuffer = ByteBuffer.allocateDirect(1 shl 16)
    @Volatile var onDopWrite: (() -> Unit)? = null
    val dopWrites = mutableListOf<List<Any>>()
    val published = mutableListOf<Long>()

    fun reset() {
        calls.clear()
        dopWrites.clear()
        onDopWrite = null
        published.clear()
        ringTail = 0L
        dopWriteLimit = Int.MAX_VALUE
        dopWriteResult = null
        tailCompleteResult = 0
        flushStatus = 0
        ring = ByteBuffer.allocateDirect(1 shl 16)
    }

    @JvmStatic fun nativeOpen(usbfsFd: Int, cfg: IntArray, ringFrames: Long): LongArray? {
        calls += "open"
        return longArrayOf(1L, 0L, 0L, 0L, 0L)
    }

    @JvmStatic fun nativeRingBuffer(handle: Long): ByteBuffer? = ring

    @JvmStatic fun nativeRingTail(handle: Long): Long = ringTail

    @JvmStatic fun nativeRingPublish(handle: Long, head: Long) {
        calls += "publish($head)"
        published += head
    }

    @JvmStatic fun nativeRingWriteDop(handle: Long, src: ByteArray, offset: Int, frames: Int, reverse: Boolean): Int {
        calls += "writeDop($offset,$frames,$reverse)"
        onDopWrite?.invoke()
        dopWrites += listOf(offset, frames, reverse)
        return dopWriteResult ?: minOf(frames, dopWriteLimit)
    }

    @JvmStatic fun nativeStart(handle: Long): Int = 0.also { calls += "start" }

    @JvmStatic fun nativePause(handle: Long): Int = 0.also { calls += "pause" }

    @JvmStatic fun nativeResume(handle: Long): Int = 0.also { calls += "resume" }

    @JvmStatic fun nativeSetPauseState(handle: Long, paused: Int): Int = 0.also { calls += "setPauseState($paused)" }

    @JvmStatic fun nativeFlush(handle: Long): Int = flushStatus.also { calls += "flush" }

    @JvmStatic fun nativeSetDopMarker(handle: Long, even: Int): Int = 0.also { calls += "setDopMarker($even)" }

    @JvmStatic fun nativeSetSilenceByte(handle: Long, silenceByte: Int): Int = 0.also { calls += "setSilenceByte($silenceByte)" }

    @JvmStatic fun nativeSetSilencePattern(handle: Long, pattern: ByteArray?): Int =
        0.also { calls += "setSilencePattern(${pattern?.toList()})" }

    @JvmStatic fun nativeRequestTail(handle: Long): Int = 0.also { calls += "requestTail" }

    @JvmStatic fun nativeTailComplete(handle: Long): Int = tailCompleteResult.also { calls += "tailComplete" }

    @JvmStatic fun nativePipelineBytes(handle: Long): Long = 111L

    @JvmStatic fun nativeInflightSourceBytes(handle: Long): Long = 222L

    @JvmStatic fun nativeInflightUrbs(handle: Long): Int = 3

    @JvmStatic fun nativeCompletedSourceBytes(handle: Long): Long = 444L

    @JvmStatic fun nativeStop(handle: Long): Int = 0.also { calls += "stop" }

    @JvmStatic fun nativeClose(handle: Long) {
        calls += "close"
    }

    @JvmStatic fun nativeWorkerTid(handle: Long): Int = 42

    @JvmStatic fun nativeFree(handle: Long) {
        calls += "free"
    }

    @JvmStatic fun nativeCounters(handle: Long): LongArray? = LongArray(UacCounters.COUNT)
}
