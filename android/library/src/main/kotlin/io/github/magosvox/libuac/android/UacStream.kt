// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import android.hardware.usb.UsbDeviceConnection
import io.github.magosvox.libuac.plan.AnsweringWitness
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
 * (forced), and, to answer from the capture stream, the capture AudioStreaming interface of
 * [io.github.magosvox.libuac.plan.AnsweringWitness.Source] too; the clock and rate requests are made
 * through the Kotlin control plane in this order (the order the USB Audio specifications leave open):
 * - UAC2: claim, wait 60 ms for the kernel to release bandwidth held by a previous session,
 *   `Uac2ClockConfigurator.configurePreOpen`, check `readyToOpen`, [open], [start].
 * - UAC1: claim, wait 60 ms, [open], `Uac1EndpointConfigurator.configurePostOpen`, check `readyToOpen`, [start].
 *
 * A source that supplies DoP sets the marker first and then writes: [setDopMarker] applies to the next
 * frame written.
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
 * (settle delays and the retries of a refused select, set by [StreamPolicy]) and submits the feedback URBs,
 * explicit or capture, but sends no audio; their windows complete, unreaped, until [start]. [start] begins
 * the worker, which waits until the ring holds 50 ms of audio at the nominal rate (so [StreamPolicy.ringFrames]
 * must exceed that); from then on an empty source is played as idle fill. When the worker cannot be created,
 * [start] returns [UacStatus.THREAD] after tearing the open down; the stream is then closed, and [close] and
 * [free] do nothing more. [pause] sets the pause state, so idle fill counts as pause silence, and then
 * keeps the bus clocked with idle fill; [resume] returns to the source and clears the pause state. [stop]
 * is the natural ending of content: it asks for a 10 ms idle tail and waits at most 50 ms for it, so a DoP
 * receiver keeps lock through the end of the audio; audio the ring still holds beyond that wait is cut when
 * the worker ends, so let the source run empty first. It then ends the worker and plays out what is queued in
 * the kernel; the alternate setting stays selected. The natural path does not realign the DoP idle pattern; a
 * stop on request is [flush] then [stop], which does. A second [stop] after [UacStatus.DRAIN] returns
 * [UacStatus.OK], and the feedback URBs stay in flight after [stop] until [close]. A caller that ends content
 * by itself uses [requestTail] and [tailComplete] under its own deadline, then [close]. [close] is an abort
 * (no tail) and returns the interface to alternate 0, the capture interface's too when it is held. [free]
 * releases the native handle; after it every other call except [free] and [workerTid] throws
 * [IllegalStateException]. The caller keeps its own interface claims and releases them after [free].
 *
 * A URB the kernel has not returned by [close] stays retained; see the README (Lifecycle) for what that does
 * to later streams.
 *
 * To end content cleanly: the source runs empty ([queuedFrames] is 0), [stop] plays out the queue and then
 * the tail, [close], [free]. [stop] ends idle fill after its tail, so a DoP receiver loses lock then; a caller
 * that wants lock held across a gap stays started with an empty source, or pauses.
 *
 * ## Threads
 * [open], [start], [pause], [resume], [flush], [setSilenceByte], [setSilencePattern], [stop], [close] and [free]
 * must come from one control thread at a time. All of them block. [setDopMarker] is ordered with [write]
 * under the write lock. [requestTail], [tailComplete], the four readouts ([pipelineBytes], [inflightSourceBytes], [inflightUrbs],
 * [completedSourceBytes]) take no stream lock and may be called from any thread. [counters] may be called from another thread and can wait for [pause],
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
 * See [write]. One ring frame is [sourceFrameBytes] bytes, the wire frame, in every domain. In the DoP
 * domains [write] takes [writeFrameBytes] bytes per frame (2 DSD bytes per channel) and packs them.
 */
public class UacStream private constructor(
    /** The plan this stream was opened with. */
    public val plan: PlaybackPlan,
    /** The policy this stream was opened with. */
    public val policy: StreamPolicy,
    private var handle: Long,
    private var ring: ByteBuffer?,
) {
    /** Bytes in one frame of the source ring: the wire frame, in every domain. */
    public val sourceFrameBytes: Int = ConfigMapping.sourceFrameBytes(plan)

    /** Bytes [write] takes per frame: [sourceFrameBytes], or in the DoP domains 2 DSD bytes per channel. */
    public val writeFrameBytes: Int = ConfigMapping.writeFrameBytes(plan, policy.domain)

    /** Capacity of the source ring in source frames. */
    public val ringFrames: Int = policy.ringFrames

    private val life = ReentrantReadWriteLock()
    private val writeLock = Any()
    private var produced: Long = 0L

    private var freed = false

    @Volatile private var closed = false

    /**
     * Copies up to [frames] whole frames from [src], starting at byte [offset], into the ring and publishes
     * them to the worker. It throws [IllegalStateException] after [close] or a refused [start]. Returns the number of frames taken, which is less than [frames] when the ring is
     * full. It waits only while [flush] or [setDopMarker] holds the write lock. A frame is [writeFrameBytes] bytes, in the layout the domain defines (see
     * [SilenceDomain]).
     *
     * In the DoP domains the transport packs the frames into DoP as it copies them, and only the frames it
     * takes advance its marker phase. [reverseBits] reverses every input byte first, for LSB-first DSD; it
     * defaults to true for [SilenceDomain.DOP_LSB] and false otherwise, and it can be true only in a DoP
     * domain. It may change from call to call.
     *
     * The ring is a single-producer, single-consumer queue over a direct [ByteBuffer] in native memory.
     * The producer's frame count is kept here; the worker's is an atomic in native memory. A PCM or DSD write
     * copies into the buffer and then makes one JNI call that publishes the new count with release ordering;
     * a DoP write is one JNI call that packs, copies and publishes. The worker reads both counts with acquire
     * ordering and copies out of the buffer, so it never sees a frame that has not been written. No call
     * crosses into Java on the worker.
     */
    public fun write(
        src: ByteArray,
        offset: Int,
        frames: Int,
        reverseBits: Boolean = policy.domain == SilenceDomain.DOP_LSB,
    ): Int {
        require(offset >= 0 && frames >= 0) { "offset and frames must not be negative" }
        require(offset.toLong() + frames.toLong() * writeFrameBytes <= src.size) { "the source array is shorter than $frames frames" }
        val dop = ConfigMapping.isDop(policy.domain)
        require(dop || !reverseBits) { "reverseBits applies to the DoP domains only" }
        return life.read {
            checkLive()
            check(!closed) { "the stream is closed" }
            synchronized(writeLock) {
                val queued = produced - UacNative.nativeRingTail(handle)
                val room = (ringFrames - queued).coerceAtLeast(0L)
                val taken = minOf(frames.toLong(), room).toInt()
                if (dop) {
                    val packed = UacNative.nativeRingWriteDop(handle, src, offset, taken, reverseBits)
                    check(packed >= 0) { "the transport refused the DoP write" }
                    produced += packed
                    packed
                } else {
                    if (taken > 0) {
                        val buffer = checkNotNull(ring)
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
     * play out and realigns the DoP idle pattern with the marker phase of the next frame to be written; the
     * producer's count is reset with it. From then on the worker sends idle fill (see
     * [UacCounters.seekSilenceFrames]) until the ring holds more than 50 ms again. It holds [write] and
     * [setDopMarker] off for the whole drain. For DoP, call
     * [setDopMarker] first and then write the new position's frames. Returns [UacStatus.DRAIN] when the kernel did not return every URB
     * ([close] moves any URB the kernel has not returned to the process-wide retained list; see the README, Lifecycle), [UacStatus.STATE] after [close].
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
     * Sets the marker phase of the next frame [write] packs in a DoP domain: `true` for the `0x05` marker.
     * Call it before writing the frames of a new position, normally after [flush]. It is ordered with
     * [write] and [flush] (it waits for either to finish), so a write in progress is never split by it.
     * Returns [UacStatus.STATE] after [close].
     */
    public fun setDopMarker(even: Boolean): UacStatus = life.read {
        checkLive()
        synchronized(writeLock) {
            UacStatus.fromCode(UacNative.nativeSetDopMarker(handle, if (even) 1 else 0))
        }
    }

    /**
     * Starts the worker, once per open. Returns [UacStatus.OK], or the transport's refusal
     * ([UacStatus.STATE] after [stop] or [close], [UacStatus.THREAD]). Raise the worker's priority afterwards: see [workerTid].
     */
    public fun start(): UacStatus = life.read {
        checkLive()
        val status = UacStatus.fromCode(UacNative.nativeStart(handle))
        if (status == UacStatus.THREAD) closed = true // the transport tore the open down
        status
    }

    /**
     * Sets the pause state, then ends the pulling of audio and keeps the bus clocked with idle fill; [resume]
     * goes back to the source. The pause state decides only how idle fill is counted: as
     * [UacCounters.pauseSilenceFrames] while set, else as an underrun, whether or not the pulling is paused.
     * It waits for the queued URBs to play out, as [stop] does, and returns [UacStatus.DRAIN]
     * when the kernel did not return them ([close] moves any URB the kernel has not returned to the process-wide retained list; see the README, Lifecycle; and the pause stays
     * in force). The worker keeps running and the ring keeps its frames. Returns [UacStatus.STATE] after [close].
     */
    public fun pause(): UacStatus = life.read {
        checkLive()
        UacNative.nativeSetPauseState(handle, 1)
        UacStatus.fromCode(UacNative.nativePause(handle))
    }

    /**
     * Ends a [pause]: the worker pulls from the source again, and then the pause state is cleared. Returns
     * [UacStatus.STATE] after [close].
     */
    public fun resume(): UacStatus = life.read {
        checkLive()
        val status = UacStatus.fromCode(UacNative.nativeResume(handle))
        UacNative.nativeSetPauseState(handle, 0)
        status
    }

    /**
     * Sets the byte that idle fill repeats while no idle pattern is set. The idle pattern's position is not
     * touched. Returns [UacStatus.STATE] after [close].
     */
    public fun setSilenceByte(silenceByte: Int): UacStatus = life.read {
        checkLive()
        UacStatus.fromCode(UacNative.nativeSetSilenceByte(handle, silenceByte))
    }

    /**
     * Replaces the idle pattern that idle fill tiles, in order from its start, and zeroes its position. An empty
     * or null [pattern] clears it, so idle fill repeats the silence byte again. Returns [UacStatus.STATE] after
     * [close].
     */
    public fun setSilencePattern(pattern: ByteArray?): UacStatus = life.read {
        checkLive()
        UacStatus.fromCode(UacNative.nativeSetSilencePattern(handle, pattern))
    }

    /**
     * Asks the worker for an idle tail of 10 ms; a second request starts it over. It takes no stream lock.
     * Returns [UacStatus.STATE] after [close].
     */
    public fun requestTail(): UacStatus = life.read {
        checkLive()
        UacStatus.fromCode(UacNative.nativeRequestTail(handle))
    }

    /** True once a requested tail has been reaped. It takes no stream lock. */
    public fun tailComplete(): Boolean = life.read {
        checkLive()
        UacNative.nativeTailComplete(handle) != 0
    }

    /**
     * Bytes in URBs queued in the kernel, idle fill included; 0 while the pulling is paused. The transport
     * owns no reservoir: add the audio the ring still holds ([queuedFrames] times [sourceFrameBytes]).
     */
    public fun pipelineBytes(): Long = life.read {
        checkLive()
        UacNative.nativePipelineBytes(handle)
    }

    /** Bytes of source audio in URBs queued in the kernel, idle fill excluded. */
    public fun inflightSourceBytes(): Long = life.read {
        checkLive()
        UacNative.nativeInflightSourceBytes(handle)
    }

    /** URBs queued in the kernel, idle fill included. */
    public fun inflightUrbs(): Int = life.read {
        checkLive()
        UacNative.nativeInflightUrbs(handle)
    }

    /** Bytes of source audio in URBs that have completed, in total since open. */
    public fun completedSourceBytes(): Long = life.read {
        checkLive()
        UacNative.nativeCompletedSourceBytes(handle)
    }

    /**
     * Ends the worker after the idle tail and plays out the queued audio. Returns [UacStatus.DRAIN] when the
     * kernel did not return every URB; [close] moves any URB the kernel has not returned to the process-wide retained list (see the README, Lifecycle). [start] after [stop]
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
            closed = true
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
         * @param captureAlt the capture alternate the caller resolved with
         *   [io.github.magosvox.libuac.plan.captureAltFor] for this plan, which arms the answering stage; null
         *   leaves the stream paced by the nominal rate. Pass one only when the caller holds the claim on
         *   [io.github.magosvox.libuac.plan.AnsweringWitness.Source.captureInterface]. It has no effect for a plan with no source or
         *   with no capture alternate that holds the window at the plan's rate (see
         *   [io.github.magosvox.libuac.plan.captureAltFor]). [UacCounters.answeringCause] reports the outcome.
         * @throws IllegalArgumentException when [policy] cannot go with [plan] (see [SilenceDomain]).
         * @throws UacOpenException when the transport refuses.
         */
        public fun open(
            connection: UsbDeviceConnection,
            plan: PlaybackPlan,
            policy: StreamPolicy,
            feedbackDiscoveryPermitted: Boolean = false,
            captureAlt: AnsweringWitness.CaptureAlt? = null,
        ): UacStream = open(connection.fileDescriptor, plan, policy, feedbackDiscoveryPermitted, captureAlt)

        /** As the connection overload, over a usbfs file descriptor. */
        public fun open(
            usbfsFd: Int,
            plan: PlaybackPlan,
            policy: StreamPolicy,
            feedbackDiscoveryPermitted: Boolean = false,
            captureAlt: AnsweringWitness.CaptureAlt? = null,
        ): UacStream {
            ConfigMapping.validate(plan, policy)
            val fields = ConfigMapping.fields(plan, policy, feedbackDiscoveryPermitted, captureAlt)
            val result = checkNotNull(
                UacNative.nativeOpen(usbfsFd, fields, policy.ringFrames.toLong()),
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
