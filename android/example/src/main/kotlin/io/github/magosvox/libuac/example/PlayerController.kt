// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.example

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.Process
import io.github.magosvox.libuac.android.AndroidUsbControlPort
import io.github.magosvox.libuac.android.SilenceDomain
import io.github.magosvox.libuac.android.StreamPolicy
import io.github.magosvox.libuac.android.UacOpenException
import io.github.magosvox.libuac.android.UacStatus
import io.github.magosvox.libuac.android.UacStream
import io.github.magosvox.libuac.clock.RateRange
import io.github.magosvox.libuac.clock.Uac1ClockPlan
import io.github.magosvox.libuac.clock.Uac1EndpointConfigurator
import io.github.magosvox.libuac.clock.Uac2ClockConfigurator
import io.github.magosvox.libuac.clock.Uac2ClockPlan
import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.UacConfiguration
import io.github.magosvox.libuac.descriptor.UacVersion
import io.github.magosvox.libuac.descriptor.parseConfiguration
import io.github.magosvox.libuac.descriptor.volumeFeatureUnit
import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.plan.AnsweringCause
import io.github.magosvox.libuac.plan.AnsweringWitness
import io.github.magosvox.libuac.plan.FidelityPolicy
import io.github.magosvox.libuac.plan.PlaybackPlan
import io.github.magosvox.libuac.plan.PlaybackPlanResult
import io.github.magosvox.libuac.plan.PlaybackRequest
import io.github.magosvox.libuac.plan.RateSwitchMode
import io.github.magosvox.libuac.plan.planPlayback
import io.github.magosvox.libuac.plan.captureAltFor
import io.github.magosvox.libuac.plan.rateSwitchMode
import io.github.magosvox.libuac.plan.scanBaseline
import io.github.magosvox.libuac.port.Clock
import io.github.magosvox.libuac.port.PortSession
import io.github.magosvox.libuac.volume.StallSuppressor
import io.github.magosvox.libuac.volume.VolumeBalance
import io.github.magosvox.libuac.volume.VolumeCapability
import io.github.magosvox.libuac.volume.VolumeController
import io.github.magosvox.libuac.volume.VolumeRange
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** What the example can play. */
internal enum class Mode(val label: String, val rateHz: Int, val dop: Boolean) {
    PCM_44100("PCM 44.1 kHz", 44_100, false),
    PCM_96000("PCM 96 kHz", 96_000, false),
    DOP_DSD64("DoP, DSD64 (176.4 kHz carrier)", 176_400, true),
}

private const val CHANNELS = 2

/** Wait between claiming the interface and the first control transfer, so the kernel releases earlier bandwidth. */
private const val PRE_OPEN_SETTLE_MS = 60L

/** Waits before the first and second re-walk of the open after a transient refusal of the alternate select. */
private val REWALK_WAITS_MS = listOf(100L, 300L)

/**
 * The errnos of a refused alternate select that are worth asking again, by Linux number: EPROTO (71), EINTR (4),
 * EPIPE (32), EIO (5), EBUSY (16), ENOSPC (28) and ENOMEM (12). The transport's own retry uses the same
 * classification (`ClassifySetInterfaceErrno` in `native/src/set_interface_retry.h`).
 */
private val TRANSIENT_SELECT_ERRNOS = setOf(71, 4, 32, 5, 16, 28, 12)

/** The most time a natural or requested end waits for the idle tail to be reaped before the close cancels the queue. */
private const val TAIL_DEADLINE_MS = 50L

/** The poll interval while waiting for the tail. */
private const val TAIL_PARK_NANOS = 1_000_000L

/** A plan with the clock facts the open sequence needs. */
private class Prepared(
    val function: AudioFunction,
    val plan: PlaybackPlan,
    val rateRangeKnown: Boolean,
    val switchMode: RateSwitchMode,
    /** The connection's scan baseline, the rate a refused probe falls back to. */
    val scanRateHz: Int,
)

/**
 * Runs one device through the documented sequence. Every method that touches the device runs on one
 * control thread, because open, stop, the clock sequence and the control requests all block.
 */
internal class PlayerController(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val log: (String) -> Unit,
    private val onStateChanged: () -> Unit,
) {
    private val port = AndroidUsbControlPort(device, connection) // one instance: the port lock is per object
    private val session = PortSession(port, logger = UacLogger { level, message -> log("[$level] $message") })
    private val control = Executors.newSingleThreadExecutor { Thread(it, "libuac-control") }
    private val configuration: UacConfiguration = parseConfiguration(connection.rawDescriptors, session.logger)

    @Volatile var stream: UacStream? = null
        private set

    @Volatile var started = false
        private set

    @Volatile var paused = false
        private set

    /** True after the stream was ended or aborted, until the next open. */
    @Volatile var ended = false
        private set

    private var feeder: Feeder? = null
    private var volume: VolumeBinding? = null

    // Per connection, set when the device is attached (the first plan). A stream does not change the scan baseline;
    // the refused set grows when a clock probe is refused.
    private val refused = mutableSetOf<Int>()  // rates this connection's clock refused a probe for
    // Claims, as indices into the device's interface list: every alternate setting of an interface is its own
    // entry with the same id, and the claim loop walks them all.
    private val claimedInterfaces = mutableListOf<Int>()
    private val captureClaimedInterfaces = mutableListOf<Int>()
    private var claimedPlaybackId = -1
    private var captureClaimRefused = false
    private var claimedCaptureId = -1  // the capture interface the claim loop tried for, or -1 when it tried none
    private var answeringCaptureAlt: AnsweringWitness.CaptureAlt? = null  // set only while the capture claim holds
    private var answeringCause = AnsweringCause.OFF  // the caller's own outcome; the transport reports the rest
    private var pendingSeek: Int? = null  // a seek asked for while paused, run after resume
    private var scanned = false
    private var scanRange: RateRange? = null
    private var scanRate: Int? = null
    private val stall = StallSuppressor()

    val isOpen: Boolean get() = stream != null

    /** Runs [block] on the control thread; failures are logged. */
    fun submit(block: () -> Unit) {
        control.execute {
            try {
                block()
            } catch (t: Throwable) {
                log("error: $t")
            } finally {
                onStateChanged()
            }
        }
    }

    // ---- planning ---------------------------------------------------------------------------

    private fun requestFor(mode: Mode, rateHz: Int): PlaybackRequest = if (mode.dop) {
        // DoP needs a 3-byte subslot (the stream refuses any other), and the planner takes the first PCM alt
        // that lists the carrier rate, so the request names the subslot.
        PlaybackRequest(rateHz, CHANNELS, subslotBytes = 3, dop = true)
    } else {
        PlaybackRequest(rateHz, CHANNELS, sourceBitDepth = SINE_BIT_DEPTH)
    }

    private fun planOnce(mode: Mode, rateHz: Int): PlaybackPlan? =
        when (val result = planPlayback(configuration, requestFor(mode, rateHz), FidelityPolicy.BIT_PERFECT, scanRange)) {
            is PlaybackPlanResult.Planned -> result.plan
            is PlaybackPlanResult.Unsupported -> {
                log("no playable alt for ${mode.label} at $rateHz Hz: ${result.reason}")
                null
            }
        }

    /**
     * Attach: reads the clock's rate range once (UAC2) and finds the scan baseline, the rate the connection
     * falls back to. Both are kept for the connection. Control thread.
     */
    private fun scanOnAttach(mode: Mode): Boolean {
        if (scanned) return true
        val first = when (val r = planPlayback(configuration, requestFor(mode, mode.rateHz), FidelityPolicy.BIT_PERFECT, null)) {
            is PlaybackPlanResult.Planned -> r.plan
            is PlaybackPlanResult.Unsupported -> {
                log("no playable alt for ${mode.label}: ${r.reason}")
                return false
            }
        }
        val clock = first.clock
        if (clock is Uac2ClockPlan) {
            scanRange = Uac2ClockConfigurator.readRateRange(session, clock)
            log("clock rate range: ${if (scanRange is RateRange.Ranges) "read" else "unknown ($scanRange)"}")
        }
        scanRate = scanBaseline(configuration, scanRange)
        if (scanRate == null) {
            log("the device cannot be planned: the scan found no baseline rate")
        } else {
            log("scan baseline: $scanRate Hz")
        }
        scanned = true
        return true
    }

    /**
     * Plans [mode]: the rate switch mode decides whether the source's rate or the scan baseline is requested.
     * The requested rate is the source rate unless the mode is BASELINE_LOCKED, which requests the scan baseline
     * (this example plays under BIT_PERFECT, not WIDE). A device with no scan baseline is refused. The speed is
     * inferred by the plan. Control thread.
     */
    private fun prepare(mode: Mode): Prepared? {
        val function = configuration.function
        if (function == null) {
            log("no audio function in the descriptors")
            return null
        }
        if (!scanOnAttach(mode)) return null
        val known = scanRange is RateRange.Ranges || function.version != UacVersion.UAC2
        val scan = scanRate
        if (scan == null) {
            log("refused: the device has no scan baseline")
            return null
        }
        val switchMode = rateSwitchMode(configuration, mode.rateHz, scan, refused, scanRange)
        val requestedHz = if (switchMode == RateSwitchMode.BASELINE_LOCKED) scan else mode.rateHz
        log("rate switch mode: $switchMode, requesting $requestedHz Hz (source ${mode.rateHz} Hz, baseline $scan Hz)")
        val plan = planOnce(mode, requestedHz) ?: return null
        return Prepared(function, plan, known, switchMode, scan)
    }

    /** Plans [mode] and reads the volume capability of the stream's Feature Unit. Control thread. */
    fun plan(mode: Mode): PlaybackPlan? {
        val found = prepare(mode) ?: return null
        val plan = found.plan
        log("plan: speed=${plan.speed} if=${plan.interfaceNumber} alt=${plan.altSetting} ep=0x${plan.endpointAddress.toString(16)} " +
            "sync=${plan.sync} feedback=${plan.feedback} rate=${plan.sampleRateHz} ch=${plan.channels} " +
            "subslot=${plan.subslotBytes} packets/s=${plan.packetRateHz} max packet=${plan.maxPacketBytes} flags=${plan.flags}")
        volume = bindVolume(found.function)
        return plan
    }

    // ---- the documented sequence -------------------------------------------------------------

    /**
     * Claim, settle, probe, clock and open, in the order for the plan's UAC version: UAC2 sets the clock before
     * the open, UAC1 sets the endpoint rate after it. A UAC2 stream that asks for a rate other than the scan
     * baseline probes the clock first; a refused probe puts the rate in the connection's refused set and plans
     * again at the baseline. A transient refusal of the alternate select with no timeout seen is asked again
     * after 100 ms and then 300 ms, re-running the clock step and the open. The claim is released on any
     * failure. Control thread.
     */
    fun open(mode: Mode): Boolean {
        if (stream != null) return true
        ended = false
        val found = prepare(mode) ?: return false
        if (volume == null) volume = bindVolume(found.function)
        if (!claimAudioInterfaces(found.plan)) return false
        var opened = false
        try {
            opened = openClaimed(mode, found)
        } finally {
            if (!opened) releaseClaims()
        }
        return opened
    }

    /** The capture alternate for [plan] and the capture interface the claim loop should try for, or -1 and null. */
    private fun captureTarget(plan: PlaybackPlan): Pair<Int, AnsweringWitness.CaptureAlt?> {
        val source = plan.answering as? AnsweringWitness.Source ?: return -1 to null
        val alt = source.captureAltFor(plan.sampleRateHz, plan.packetRateHz) ?: return -1 to null
        return source.captureInterface to alt
    }

    /**
     * Sets [answeringCaptureAlt] and [answeringCause] for [plan] from what is claimed now: an answering source
     * whose window no capture alternate holds is CAPACITY_MISS, and one whose capture claim did not hold is
     * CLAIM_REFUSED. Either only means the stream is not armed.
     */
    private fun settleAnswering(plan: PlaybackPlan) {
        val source = plan.answering as? AnsweringWitness.Source
        val (_, alt) = captureTarget(plan)
        answeringCaptureAlt = null
        answeringCause = AnsweringCause.OFF
        if (source != null && alt == null) {
            answeringCause = AnsweringCause.CAPACITY_MISS
        } else if (alt != null) {
            if (captureClaimedInterfaces.isNotEmpty() && !captureClaimRefused) {
                answeringCaptureAlt = alt
            } else {
                answeringCause = AnsweringCause.CLAIM_REFUSED
            }
        }
    }

    /**
     * Claims the plan's AudioStreaming interface and, when the plan has an answering source and a capture
     * alternate that holds the window at this rate, the capture AudioStreaming interface too, both forced, in
     * one walk over the device's interface list. The capture claim never fails the open: a refusal only
     * leaves the stream not armed. Returns false when the playback interface could not be claimed.
     */
    private fun claimAudioInterfaces(plan: PlaybackPlan): Boolean {
        claimedInterfaces.clear()
        captureClaimedInterfaces.clear()
        val (captureId, _) = captureTarget(plan)
        captureClaimRefused = false
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            val isAudioStreaming = iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO && iface.interfaceSubclass == 0x02
            val isPlayback = isAudioStreaming && iface.id == plan.interfaceNumber
            val isCapture = isAudioStreaming && iface.id == captureId
            if (!isPlayback && !isCapture) continue
            val claimed = connection.claimInterface(iface, true)
            log("claim of interface ${iface.id} (alt ${iface.alternateSetting}): $claimed")
            if (isPlayback) {
                if (claimed) claimedInterfaces.add(i)
            } else if (claimed) {
                captureClaimedInterfaces.add(i)
            } else {
                captureClaimRefused = true
            }
        }
        claimedPlaybackId = plan.interfaceNumber
        claimedCaptureId = captureId
        settleAnswering(plan)
        if (claimedInterfaces.isEmpty()) {
            log("claim of interface ${plan.interfaceNumber} failed")
            releaseClaims()
            return false
        }
        return true
    }

    /**
     * After a re-plan: when the new plan names the same playback and capture interfaces, the claims stay and only
     * the capture alternate is resolved again for the new rate; otherwise they are released and claimed anew.
     */
    private fun reclaimForPlan(plan: PlaybackPlan): Boolean {
        if (plan.interfaceNumber == claimedPlaybackId && captureTarget(plan).first == claimedCaptureId) {
            settleAnswering(plan)
            return true
        }
        releaseClaims()
        return claimAudioInterfaces(plan)
    }

    /** Releases every claim, after the stream is closed. Never claims again. */
    private fun releaseClaims() {
        for (i in claimedInterfaces + captureClaimedInterfaces) {
            try {
                connection.releaseInterface(device.getInterface(i))
            } catch (e: Exception) {
                log("release of interface index $i failed: $e")
            }
        }
        claimedInterfaces.clear()
        captureClaimedInterfaces.clear()
        claimedPlaybackId = -1
        claimedCaptureId = -1
        captureClaimRefused = false
        answeringCaptureAlt = null
    }

    private fun openClaimed(mode: Mode, found: Prepared): Boolean {
        var plan = found.plan
        Thread.sleep(PRE_OPEN_SETTLE_MS)
        var clock = plan.clock
        if (found.switchMode == RateSwitchMode.UAC2_PROVISIONAL && clock is Uac2ClockPlan) {
            val accepted = Uac2ClockConfigurator.probeRate(session, clock)
            log("clock probe at ${plan.sampleRateHz} Hz: ${if (accepted) "accepted" else "refused"}")
            if (!accepted) {
                refused.add(plan.sampleRateHz)
                plan = planOnce(mode, found.scanRateHz) ?: return false
                clock = plan.clock
                // The baseline plan may use other interfaces: then the claims are redone, else only the
                // capture alternate is resolved again for the new rate.
                val interfacesChanged = plan.interfaceNumber != claimedPlaybackId || captureTarget(plan).first != claimedCaptureId
                if (!reclaimForPlan(plan)) return false
                if (interfacesChanged) Thread.sleep(PRE_OPEN_SETTLE_MS)
                log("re-planned at the baseline ${plan.sampleRateHz} Hz")
            }
        }
        val domain = if (mode.dop) SilenceDomain.DOP_MSB else SilenceDomain.PCM
        // The three open settings keep their defaults.
        val policy = StreamPolicy(domain, ringFrames = plan.sampleRateHz / 4)
        var opened: UacStream? = null
        var rewalks = 0
        while (opened == null) {
            var discoveryPermitted = false
            if (clock is Uac2ClockPlan) {
                val outcome = Uac2ClockConfigurator.configurePreOpen(
                    session, clock, baselineRateHz = found.scanRateHz, rateRangeKnown = found.rateRangeKnown,
                )
                log("UAC2 clock: ready=${outcome.readyToOpen} source=${outcome.clockSourceId} verdict=${outcome.verdict} valid=${outcome.clockValidPoll}")
                if (!outcome.readyToOpen) return false
                discoveryPermitted = outcome.feedbackDiscoveryPermitted
            }
            try {
                // The claim is not repeated on a re-walk.
                opened = UacStream.open(connection, plan, policy, discoveryPermitted, captureAlt = answeringCaptureAlt)
                log("open: ok (feedback discovery permitted: $discoveryPermitted, answering ${answeringReport(opened)})")
            } catch (e: UacOpenException) {
                log("open failed: ${e.status}, errno ${e.openErrno}, attempts ${e.attempts}, timeout seen ${e.timeoutSeen}")
                val again = e.status == UacStatus.SET_INTERFACE && e.openErrno in TRANSIENT_SELECT_ERRNOS &&
                    !e.timeoutSeen && policy.setInterfaceAttempts > 1 && rewalks < REWALK_WAITS_MS.size
                if (!again) return false
                log("re-walking the open after ${REWALK_WAITS_MS[rewalks]} ms")
                Thread.sleep(REWALK_WAITS_MS[rewalks])
                rewalks++
            } catch (e: IllegalArgumentException) {
                log("open refused before touching the device: ${e.message}")
                return false
            }
        }
        if (clock is Uac1ClockPlan) {
            val outcome = Uac1EndpointConfigurator.configurePostOpen(session, clock)
            log("UAC1 endpoint rate: ready=${outcome.readyToOpen} result=${outcome.resultCode} accepted=${outcome.acceptedRateHz}")
            if (!outcome.readyToOpen) {
                opened.close()
                opened.free()
                return false
            }
        }
        stream = opened
        feeder = Feeder(opened, mode)
        return true
    }

    /** The answering cause: the transport's when it is not OFF, else the caller's own (CAPACITY_MISS, CLAIM_REFUSED). */
    private fun answeringReport(s: UacStream): AnsweringCause {
        val transport = s.counters().answeringCause
        return if (transport != AnsweringCause.OFF) transport else answeringCause
    }

    /** Fills the ring, starts the worker and raises its priority. Control thread. */
    fun start(): Boolean {
        val s = stream ?: return false
        if (started) return true
        val f = feeder ?: return false
        f.prime()
        val status = s.start()
        if (status != UacStatus.OK) {
            log("start refused: $status")
            return false
        }
        started = true
        raiseWorkerPriority(s)
        f.run()
        log("start: ok")
        return true
    }

    /** Pauses the worker's pulling; the bus stays clocked with idle fill. Control thread. */
    fun pause() {
        val s = stream ?: return
        if (!started || paused) return
        val status = s.pause()
        // The transport sets the pause before it drains, so the flag holds even when the drain failed.
        if (status == UacStatus.OK || status == UacStatus.DRAIN) paused = true
        log("pause: $status")
        if (status == UacStatus.DRAIN) {
            log("pause drain failed: ending the session")
            abort()
        }
    }

    /** Ends the pause: the worker pulls from the ring again. Control thread. */
    fun resume() {
        val s = stream ?: return
        if (!started || !paused) return
        val status = s.resume()
        if (status == UacStatus.OK) paused = false
        log("resume: $status")
        if (status == UacStatus.OK) pendingSeek?.let { seconds ->
            pendingSeek = null
            seek(seconds)
        }
    }

    /**
     * Repositions the tone to [seconds] into it: the writer stops, the transport flushes the ring and plays out
     * the queue, the source moves, the DoP marker parity is set from the new position, and the ring is refilled.
     * While the ring holds less than 50 ms the worker sends idle fill. A seek asked for while paused is kept
     * (one pending position) and runs after [resume]. Control thread.
     */
    fun seek(seconds: Int) {
        val s = stream ?: return
        val f = feeder ?: return
        if (!started) return
        if (paused) {
            pendingSeek = seconds
            log("seek: kept until resume")
            return
        }
        f.halt()
        val status = s.flush()
        log("seek: flush $status")
        if (status == UacStatus.DRAIN) {
            log("seek drain failed: ending the session")
            abort()
            return
        }
        val frame = seconds.toLong() * s.plan.sampleRateHz
        f.reposition(frame)
        if (f.isDop) log("seek: set DoP marker ${s.setDopMarker(frame % 2 == 0L)}")
        f.prime(withSilence = false)
        f.run()
    }

    /**
     * Ends the stream: the writer stops, a stop on request ([stopRequested]) flushes the ring so the idle tail
     * reaches the bus (a natural end never flushes), the idle tail is requested and waited for against a 50 ms
     * wall-clock deadline in 1 ms parks, then close, free, and the claims are released. A stream that never
     * started has no tail. Control thread.
     */
    fun end(stopRequested: Boolean = true) {
        val s = stream ?: return
        feeder?.halt()
        pendingSeek = null
        if (started) {
            if (stopRequested) log("flush: ${s.flush()}")
            log("tail request: ${s.requestTail()}")
            val deadline = Clock.SYSTEM.nowMs() + TAIL_DEADLINE_MS
            while (!s.tailComplete() && Clock.SYSTEM.nowMs() < deadline) LockSupport.parkNanos(TAIL_PARK_NANOS)
            log("tail: ${if (s.tailComplete()) "complete" else "timeout"}")
            started = false
        }
        s.close()
        log("close: ok")
        s.free()
        log("free: ok")
        releaseClaims()
        stream = null
        feeder = null
        paused = false
        ended = true
    }

    /**
     * Closes and frees while the worker is running (close is an abort), then releases the claim.
     * The feeder is halted first so nothing writes during the teardown. Control thread.
     */
    fun abort() {
        val s = stream ?: return
        feeder?.halt()
        s.close()
        log("close: ok")
        s.free()
        log("free: ok")
        releaseClaims()
        started = false
        paused = false
        ended = true
        stream = null
        feeder = null
        pendingSeek = null
    }

    /** open, start, pause, resume, stop, close, free on the current selection. Control thread. */
    fun runSequence(mode: Mode) {
        log("sequence: open")
        if (!open(mode)) return
        onStateChanged()
        log("sequence: start")
        if (!start()) return
        onStateChanged()
        Thread.sleep(2_000)
        log("sequence: pause")
        pause()
        onStateChanged()
        Thread.sleep(1_000)
        log("sequence: resume")
        resume()
        onStateChanged()
        Thread.sleep(1_000)
        log("sequence: end")
        end()
        log("sequence: done")
    }

    /** As [shutdown], and returns once the stream is closed, the claim released and the connection closed. */
    fun shutdownAndWait() {
        shutdown()
        control.awaitTermination(15, TimeUnit.SECONDS)
    }

    fun shutdown() {
        control.execute {
            try {
                end()
            } catch (t: Throwable) {
                log("shutdown: $t")
            }
            connection.close()
        }
        control.shutdown()
    }

    /** The worker asks for nice -19 and ignores the answer, so the caller raises its priority after start. */
    private fun raiseWorkerPriority(s: UacStream) {
        val tid = s.workerTid
        if (tid <= 0) {
            log("worker thread id not available; priority not raised")
            return
        }
        try {
            Process.setThreadPriority(tid, Process.THREAD_PRIORITY_URGENT_AUDIO)
            log("worker tid $tid raised to URGENT_AUDIO")
        } catch (e: SecurityException) {
            log("worker tid $tid: priority refused: $e")
        }
    }

    // ---- volume ------------------------------------------------------------------------------

    private class VolumeBinding(
        val controller: VolumeController,
        val unitId: Int,
        val capability: VolumeCapability,
        val range: VolumeRange?,
    )

    /** Binds the Feature Unit the function names for volume, when it offers a usable control. */
    private fun bindVolume(function: AudioFunction): VolumeBinding? {
        val unit = function.volumeFeatureUnit() ?: return null
        val controller = VolumeController(session, function.version, function.controlInterface)
        val c = controller.classify(unit)
        log("feature unit ${unit.id}: ${c.capability} range=${c.range}")
        return when (c.capability) {
            VolumeCapability.MASTER, VolumeCapability.PER_CHANNEL, VolumeCapability.BOTH ->
                VolumeBinding(controller, unit.id, c.capability, c.range)
            VolumeCapability.DEGENERATE, VolumeCapability.ABSENT -> null
        }
    }

    /** The volume range in dB, or null when the unit has no usable volume control. */
    val volumeRange: VolumeRange? get() = volume?.range

    /**
     * Sets the volume (control thread): master channel only for a master control, the two channels for a
     * per-channel control, in one hold of the port lock. The outcome goes to the stall suppressor, which
     * stops further writes after three consecutive failures.
     */
    fun setVolumeDb(db: Float) {
        val v = volume ?: return
        val range = v.range ?: return
        if (stall.isSuppressed) {
            log("volume: writes suppressed after repeated failures")
            return
        }
        val write = v.controller.setLevel(v.unitId, v.capability, db, VolumeBalance(), range)
        val signal = stall.record(write)
        log("volume set $db dB: $write${if (signal != null) " ($signal)" else ""}")
    }
}

/** The producer: generates frames and writes them to the stream's ring from its own thread. */
internal class Feeder(
    private val stream: UacStream,
    mode: Mode,
) {
    private val plan = stream.plan
    private val source: FrameSource = if (mode.dop) {
        DopToneSource(plan.channels, leadInFrames = plan.sampleRateHz / 4)
    } else {
        PcmSineSource(plan.sampleRateHz, plan.subslotBytes, plan.channels)
    }

    val isDop: Boolean = mode.dop

    @Volatile private var running = false
    private var thread: Thread? = null
    private var pending: ByteArray? = null
    private var pendingOffset = 0 // frames of [pending] already written

    /** Fills the ring before the worker starts: 100 ms of the domain's silence, then audio. */
    fun prime(withSilence: Boolean = true) {
        if (withSilence) writeSilence(plan.sampleRateHz / 10)
        fill(stream.ringFrames / 2)
    }

    /** Writes [frames] of the domain's silence (100 ms is what the first start gets), as one block. */
    private fun writeSilence(frames: Int) {
        val block = source.silence(frames)
        var written = 0
        while (written < frames) {
            val taken = stream.write(block, written * source.frameBytes, frames - written)
            if (taken == 0) break
            written += taken
        }
    }

    fun run() {
        running = true
        thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val target = stream.ringFrames * 3 / 4
            while (running) {
                try {
                    fill(target)
                } catch (_: IllegalStateException) {
                    break // the stream was freed
                }
                Thread.sleep(5)
            }
        }, "libuac-feeder").also { it.start() }
    }

    /** Moves the tone to [frame] (a source frame index) and drops any block the ring had not taken. */
    fun reposition(frame: Long) {
        source.seekTo(frame)
        pending = null
        pendingOffset = 0
    }

    fun halt() {
        running = false
        thread?.join()
        thread = null
        pending = null
    }

    /** Tops the ring up to [targetQueued] frames. A block the ring could not take whole is finished on the next call. */
    private fun fill(targetQueued: Int) {
        val bytesPerFrame = source.frameBytes
        while (true) {
            var block = pending
            if (block == null) {
                val want = minOf(CHUNK_FRAMES, targetQueued - stream.queuedFrames())
                if (want <= 0) return
                block = source.generate(want)
                pending = block
                pendingOffset = 0
            }
            val total = block.size / bytesPerFrame
            pendingOffset += stream.write(block, pendingOffset * bytesPerFrame, total - pendingOffset)
            if (pendingOffset < total) return
            pending = null
        }
    }

    private companion object {
        const val CHUNK_FRAMES = 1024
    }
}
