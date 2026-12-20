// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import android.hardware.usb.UsbDeviceConnection
import io.github.magosvox.libuac.plan.PlaybackPlan
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * One isochronous playback stream: a [PlaybackPlan] and a [StreamPolicy] bound to the native
 * transport (`uac_stream.h`) and to a source ring that the caller fills.
 *
 * ## Order of calls
 * The transport does no control transfers. The caller claims the AudioStreaming interface
 * (forced); the clock and rate requests are made through the Kotlin control plane in this order
 * (the order the USB Audio specifications leave open):
 * - UAC2: claim, wait 60 ms for the kernel to release bandwidth held by a previous session,
 *   `Uac2ClockConfigurator.configurePreOpen`, check `readyToOpen`, [open], [start].
 * - UAC1: claim, wait 60 ms, [open], `Uac1EndpointConfigurator.configurePostOpen`, check `readyToOpen`, [start].
 *
 * When [open] throws [UacOpenException] with [UacStatus.SET_INTERFACE], a caller may wait and run the
 * clock step and [open] again; [UacOpenException.attempts] and [UacOpenException.timeoutSeen] tell it
 * whether a retry is worthwhile (a timeout makes each further attempt expensive).
 *
 * The configuration is fixed for the life of the stream. A rate or format change is
 * [stop], [close], [free], reconfigure, [open] again.
 *
 * ## Lifecycle
 * `open -> start -> (pause -> resume)* -> stop -> close -> free`. A stream streams once: [start] runs
 * once per open, and a [start] after [stop] returns [UacStatus.STATE]. [open] selects the alternate setting
 * (about 200 ms of settle delays, plus the retries of a refused select) and sends no audio. [start] begins
 * the worker, which waits until the ring holds 50 ms of audio at the nominal rate (so [StreamPolicy.ringFrames]
 * must exceed that); from then on an empty source is played as idle fill. [pause] keeps the bus clocked with
 * idle fill and [resume] returns to the source. [stop] is the natural ending of content: it asks for a 10 ms
 * idle tail and waits at most 50 ms for it, so a DoP receiver keeps lock through the end of the audio; audio the
 * ring still holds beyond that wait is cut when the worker ends, so let the source run empty first. It then ends
 * the worker and plays out what is queued in the kernel; the alternate setting stays selected. The natural path
 * does not realign the DoP idle pattern; a stop on request is [flush] then [stop], which does. A second [stop]
 * after [UacStatus.DRAIN] returns [UacStatus.OK], and the
 * feedback URBs stay in flight after [stop] until [close]. [close] is an abort (no tail) and returns the interface
 * to alternate 0. [free] releases the native handle; after it every other call except [free] and [workerTid]
 * throws [IllegalStateException]. The caller keeps its own interface claim and releases it after [free].
 *
 * To end content cleanly: the source runs empty ([queuedFrames] is 0), [stop] plays out the queue and then
 * the tail, [close], [free]. [stop] ends idle fill after its tail, so a DoP receiver loses lock then; a caller
 * that wants lock held across a gap stays started with an empty source, or pauses.
 *
 * ## Threads
 * [open], [start], [pause], [resume], [flush], [setDopMarker], [stop], [close] and [free] must come from one control
 * thread at a time. All of them block. [counters] may be called from another thread and can wait for [pause],
 * [flush], [stop] or [close] to finish.
 * [write] is for one producer thread (calls are serialized, but the ring is a single-producer ring).
 * The worker is a plain native thread. It never enters the Java runtime: the source is read from native
 * memory, and the transport's log goes to the Android log with the tag `libuac`.
 *
 * ## Worker priority
 * The worker asks the system for nice -19 once and ignores the answer; an unprivileged process may be
 * refused. After a successful [start], read [workerTid] and raise it yourself, for example
 * `Process.setThreadPriority(tid, Process.THREAD_PRIORITY_URGENT_AUDIO)`. Without a raised priority,
 * scheduling delays show up as underruns in [counters]. [workerTid] is -1 when the thread id is not yet known.
 *
 * ## The ring
 * See [write]. One source frame is [sourceFrameBytes] bytes: the wire frame, or in the DoP
 * domains 2 DSD bytes per channel.
 */
public class UacStream private constructor(
    /** The plan this stream was opened with. */
    public val plan: PlaybackPlan,
    /** The policy this stream was opened with. */
    public val policy: StreamPolicy,
    private var handle: Long,
    private var ring: ByteBuffer?,
) {
    /** Bytes in one frame of the source ring. */
    public val sourceFrameBytes: Int = ConfigMapping.sourceFrameBytes(plan, policy.domain)

    /** Capacity of the source ring in source frames. */
    public val ringFrames: Int = policy.ringFrames

    private val life = ReentrantReadWriteLock()
    private val writeLock = Any()
    private var produced: Long = 0L

    private var freed = false

    /**
     * Copies up to [frames] whole source frames from [src], starting at byte [offset], into the ring
     * and publishes them to the worker. Returns the number of frames taken, which is less than
     * [frames] when the ring is full. It never blocks. Frames are in the layout the domain defines
     * (see [SilenceDomain]).
     *
     * The ring is a single-producer, single-consumer queue over a direct [ByteBuffer] in native
     * memory. The producer's frame count is kept here; the worker's is an atomic in native memory.
     * Each write copies into the buffer and then makes one JNI call that publishes the new count
     * with release ordering. The worker reads both counts with acquire ordering and copies out of the
     * buffer, so it never sees a frame that has not been written. No call crosses into Java on the worker.
     */
    public fun write(src: ByteArray, offset: Int, frames: Int): Int {
        require(offset >= 0 && frames >= 0) { "offset and frames must not be negative" }
        require(offset.toLong() + frames.toLong() * sourceFrameBytes <= src.size) { "the source array is shorter than $frames frames" }
        return life.read {
            checkLive()
            synchronized(writeLock) {
                val buffer = checkNotNull(ring)
                val queued = produced - UacNative.nativeRingTail(handle)
                val room = (ringFrames - queued).coerceAtLeast(0L)
                val taken = minOf(frames.toLong(), room).toInt()
                if (taken > 0) {
                    val position = (produced % ringFrames).toInt()
                    val first = minOf(taken, ringFrames - position)
                    buffer.position(position * sourceFrameBytes)
                    buffer.put(src, offset, first * sourceFrameBytes)
                    if (taken > first) {
                        buffer.position(0)
                        buffer.put(src, offset + first * sourceFrameBytes, (taken - first) * sourceFrameBytes)
                    }
                    produced += taken
                    UacNative.nativeRingPublish(handle, produced)
                }
                taken
            }
        }
    }

    /** Frames the ring can take now. */
    public fun writableFrames(): Int = ringFrames - queuedFrames()

    /** Frames written and not yet consumed by the worker. */
    public fun queuedFrames(): Int = life.read {
        checkLive()
        synchronized(writeLock) { (produced - UacNative.nativeRingTail(handle)).toInt() }
    }

    /**
     * Repositions the source. Under the transport's lock it empties the ring, waits for the queued URBs to
     * play out and realigns the DoP idle pattern with the marker of the last audio frame; the producer's
     * count is reset with it. From then on the worker sends idle fill (see [UacCounters.seekSilenceFrames])
     * until the ring holds more than 50 ms again. Write the new position's frames afterwards and, for DoP,
     * call [setDopMarker] once the source holds the new position. Returns [UacStatus.DRAIN] when the kernel did not return every URB
     * (their slots are retained and [close] releases them), [UacStatus.STATE] after [close].
     */
    public fun flush(): UacStatus = life.read {
        checkLive()
        synchronized(writeLock) {
            val status = UacStatus.fromCode(UacNative.nativeFlush(handle))
            if (status != UacStatus.STATE) produced = 0L
            status
        }
    }

    /**
     * Sets the marker phase of the next audio frame in a DoP domain: `true` for the `0x05` marker. Call it after
     * [flush], once the source holds the new position. Returns [UacStatus.STATE] after [close].
     */
    public fun setDopMarker(even: Boolean): UacStatus = life.read {
        checkLive()
        UacStatus.fromCode(UacNative.nativeSetDopMarker(handle, if (even) 1 else 0))
    }

    /**
     * Starts the worker, once per open. Returns [UacStatus.OK], or the transport's refusal
     * ([UacStatus.STATE] after [stop] or [close], [UacStatus.THREAD]). Raise the worker's priority afterwards: see [workerTid].
     */
    public fun start(): UacStatus = life.read {
        checkLive()
        val status = UacStatus.fromCode(UacNative.nativeStart(handle))
        status
    }

    /**
     * Ends the pulling of audio and keeps the bus clocked with idle fill; [resume] goes back to the
     * source. It waits for the queued URBs to play out, as [stop] does, and returns [UacStatus.DRAIN]
     * when the kernel did not return them (their slots are retained, [close] releases them, and the pause stays
     * in force). The worker keeps running and the ring keeps its frames. Returns [UacStatus.STATE] after [close].
     */
    public fun pause(): UacStatus = life.read {
        checkLive()
        UacStatus.fromCode(UacNative.nativePause(handle))
    }

    /** Ends a [pause]: the worker pulls from the source again. Returns [UacStatus.STATE] after [close]. */
    public fun resume(): UacStatus = life.read {
        checkLive()
        UacStatus.fromCode(UacNative.nativeResume(handle))
    }

    /**
     * Ends the worker after the idle tail and plays out the queued audio. Returns [UacStatus.DRAIN] when the
     * kernel did not return every URB; their slots are retained and [close] releases them. [start] after [stop]
     * returns [UacStatus.STATE].
     */
    public fun stop(): UacStatus = life.read {
        checkLive()
        val status = UacStatus.fromCode(UacNative.nativeStop(handle))
        status
    }

    /**
     * The worker's Linux thread id while started, else -1. Apply a priority to it after [start].
     */
    public val workerTid: Int
        get() = life.read { if (freed) -1 else UacNative.nativeWorkerTid(handle) }

    /**
     * The counters, copied under the stream lock. Valid from [open] until [free], including after
     * [close]. Check [UacCounters.planFailed]: a packet cut to the endpoint maximum means the plan is wrong.
     */
    public fun counters(): UacCounters = life.read {
        checkLive()
        val values = checkNotNull(UacNative.nativeCounters(handle)) { "the transport refused the counters call" }
        UacCounters.fromArray(values)
    }

    /** Aborts: selects alternate 0, cancels and reaps the queue. Idempotent. The counters stay readable. */
    public fun close() {
        life.read {
            checkLive()
            UacNative.nativeClose(handle)
        }
    }

    /** Closes if still open and releases the native handle and the ring. Idempotent; the stream is unusable afterwards. */
    public fun free() {
        life.write {
            if (freed) return
            freed = true
            ring = null
            UacNative.nativeFree(handle)
            handle = 0L
        }
    }

    private fun checkLive() {
        check(!freed) { "the stream has been freed" }
    }

    public companion object {
        /**
         * Opens a stream on the device behind [connection]. The interface [PlaybackPlan.interfaceNumber]
         * must already be claimed, and the clock set as the class documentation describes.
         *
         * The transport duplicates the descriptor and owns only the duplicate; the connection stays the
         * caller's. Use no other reaper on that connection while the stream lives (an Android `UsbRequest`
         * counts): usbfs keeps one completion queue per open file, and a second reaper would take this
         * stream's completions.
         *
         * @param feedbackDiscoveryPermitted true lets the transport search for an octave shift in the
         *   feedback value. Pass `Uac2ClockOutcome.feedbackDiscoveryPermitted` for a UAC2 stream and
         *   false for a UAC1 stream.
         * @throws IllegalArgumentException when [policy] cannot go with [plan] (see [SilenceDomain]).
         * @throws UacOpenException when the transport refuses.
         */
        public fun open(
            connection: UsbDeviceConnection,
            plan: PlaybackPlan,
            policy: StreamPolicy,
            feedbackDiscoveryPermitted: Boolean = false,
        ): UacStream = open(connection.fileDescriptor, plan, policy, feedbackDiscoveryPermitted)

        /** As the connection overload, over a usbfs file descriptor. */
        public fun open(
            usbfsFd: Int,
            plan: PlaybackPlan,
            policy: StreamPolicy,
            feedbackDiscoveryPermitted: Boolean = false,
        ): UacStream {
            ConfigMapping.validate(plan, policy)
            val sourceFrameBytes = ConfigMapping.sourceFrameBytes(plan, policy.domain)
            val result = checkNotNull(
                UacNative.nativeOpen(usbfsFd, ConfigMapping.fields(plan, policy, feedbackDiscoveryPermitted), policy.ringFrames.toLong(), sourceFrameBytes),
            ) { "the native open call failed" }
            val status = UacStatus.fromCode(result[1].toInt())
            if (status != UacStatus.OK) {
                throw UacOpenException(status, result[2].toInt(), result[3].toInt(), result[4] != 0L)
            }
            val handle = result[0]
            val ring = UacNative.nativeRingBuffer(handle)
            if (ring == null) {
                UacNative.nativeFree(handle)
                throw UacOpenException(UacStatus.ALLOC, 0)
            }
            return UacStream(plan, policy, handle, ring)
        }
    }
}
