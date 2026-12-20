// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.ClockPlan
import io.github.magosvox.libuac.clock.ClockResolver
import io.github.magosvox.libuac.clock.Uac1ClockPlan
import io.github.magosvox.libuac.clock.Uac2ClockPlan
import io.github.magosvox.libuac.descriptor.AltFlag
import io.github.magosvox.libuac.descriptor.AltFormat
import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.EndpointPath
import io.github.magosvox.libuac.descriptor.Feedback
import io.github.magosvox.libuac.descriptor.SampleRates
import io.github.magosvox.libuac.descriptor.StreamAlt
import io.github.magosvox.libuac.descriptor.StreamDirection
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.descriptor.UacVersion
import io.github.magosvox.libuac.descriptor.UnsupportedCodes
import io.github.magosvox.libuac.geometry.UsbGeometry
import io.github.magosvox.libuac.geometry.UsbSpeed

/** What to play: the sampling rate and the sample layout the caller will deliver. */
public data class PlaybackRequest(
    public val rateHz: Int,
    public val channels: Int,
    /** Bytes per sample on the wire (the format's subslot size). */
    public val subslotBytes: Int,
    /** True to select an alt that carries raw data (UAC2 `bmFormats` bit 31, the container DSD travels in). */
    public val rawData: Boolean = false,
) {
    init {
        require(rateHz > 0 && channels > 0 && subslotBytes > 0) { "rate, channels and subslotBytes must be positive" }
    }
}

/** The feedback endpoint of a feedback-paced alt. */
public data class PlannedFeedback(
    /** The IN endpoint address, bit 7 set. */
    public val endpointAddress: Int,
    /** Bytes in one feedback value: 3 (10.14 format) at full speed, 4 (16.16 format) at high speed. */
    public val packetSize: Int,
    /** The feedback endpoint's decoded maximum packet size in bytes. */
    public val maxPacketBytes: Int,
    /** The feedback endpoint's `bInterval`, 1..16. */
    public val bInterval: Int,
)

/**
 * Everything a transport needs to open one playback stream, except the caller's own policy
 * (queue depth, bounce, delay after the alt is selected, the silence domain, the sample source).
 * The caller sets the clock with [clock] (see `Uac2ClockConfigurator` and
 * `Uac1EndpointConfigurator`), claims [interfaceNumber], selects [altSetting] and starts the
 * transport in the order those configurators document.
 */
public data class PlaybackPlan(
    public val speed: UsbSpeed,
    /** See [UsbGeometry.datainterval]. */
    public val datainterval: Int,
    /** See [UsbGeometry.packetRateHz]. */
    public val packetRateHz: Int,
    /** See [UsbGeometry.bytesPerInterval]; at most 3072. */
    public val bytesPerInterval: Int,
    public val interfaceNumber: Int,
    /** The alt to select; never 0 (the idle alt). */
    public val altSetting: Int,
    /** The OUT data endpoint address, bit 7 clear. */
    public val endpointAddress: Int,
    public val sync: SyncType,
    /** The explicit feedback endpoint, or null when the data endpoint is paced nominally. */
    public val feedback: PlannedFeedback?,
    public val sampleRateHz: Int,
    public val channels: Int,
    public val subslotBytes: Int,
    /** `subslotBytes * channels`. */
    public val frameBytes: Int,
    /** True when the alt carries raw data. */
    public val rawData: Boolean,
    /** Observations about the alt a caller may want to log (asynchronous without feedback, specification violations). */
    public val flags: Set<AltFlag>,
    public val clock: ClockPlan,
)

/** Why no alt of a function can play a request. */
public enum class PlanRefusal {
    /** The function has no playback alt other than the idle one. */
    NO_PLAYBACK_ALT,

    /** Every playback alt is of a shape the library does not model (for example a non-isochronous data endpoint). */
    ALT_NOT_MODELLED,

    /** The alt's format is not a Type I or Type III format the library reads. */
    FORMAT_NOT_MODELLED,

    CHANNELS,
    SUBSLOT_BYTES,
    RAW_DATA,

    /** UAC1: the requested rate is not one the alt lists. */
    RATE_NOT_LISTED,

    /** The alt takes implicit feedback, which the library does not support. */
    IMPLICIT_FEEDBACK,

    /** The alt's second endpoint is not a valid feedback pipe. */
    INVALID_SYNC_PIPE,

    /** One service interval would carry more than 3072 bytes. */
    BYTES_PER_INTERVAL,

    /**
     * The data endpoint's descriptor interval is not the one the packet rate assumes: high speed
     * needs `bInterval` 1..4, full speed needs 1. usbfs sets the interval of an isochronous URB
     * from the descriptor (`drivers/usb/core/devio.c` lines 1899-1908, v7.3-rc7) and a URB has no
     * interval field, so packets sized for a faster rate would be delivered too slowly. The Linux
     * audio driver sets the interval itself (`sound/usb/endpoint.c` line 1275); usbfs cannot.
     */
    DATA_INTERVAL,

    /** The feedback endpoint's `bInterval` is outside 1..16. */
    FEEDBACK_INTERVAL,

    /** The sampling rate is below the packet rate, so some packets would carry no frame (the driver sends empty packets; the transport cannot). */
    RATE_BELOW_PACKET_RATE,

    /** The requested rate and frame size need a larger packet than the endpoint allows. */
    DOES_NOT_FIT,

    /** UAC2: the terminal's clock path does not lead to a clock source. */
    CLOCK_NOT_RESOLVED,
}

/** The result of [planPlayback]. */
public sealed interface PlaybackPlanResult {
    public data class Planned(public val plan: PlaybackPlan) : PlaybackPlanResult

    /** No alt qualifies; [reason] is the furthest check any candidate alt reached before failing. */
    public data class Unsupported(public val reason: PlanRefusal) : PlaybackPlanResult
}

private const val MAX_BYTES_PER_INTERVAL = 3072

/**
 * Chooses the playback alt of [function] that can carry [request] at bus speed [speed] and
 * derives every transport and clock field from it. Alt 0 is never chosen. The first alt, in
 * interface and alt order, that passes every check is taken; when none does, the result names
 * the check that the best candidate failed. The function does no I/O.
 *
 * Checks, in order: the alt is modelled; its format is Type I or III; channels, subslot size and
 * the raw-data flag match; for UAC1 the rate is listed; the feedback arrangement is supported;
 * one service interval carries at most 3072 bytes; the data endpoint's `bInterval` is 1..4 at
 * high speed and 1 at full speed; the feedback `bInterval` is 1..16; the rate is at least the packet
 * rate; the larger packet for the rate fits [UsbGeometry.bytesPerInterval]; for UAC2 the terminal's clock path
 * leads to a clock source.
 */
public fun planPlayback(function: AudioFunction, speed: UsbSpeed, request: PlaybackRequest): PlaybackPlanResult {
    var best: PlanRefusal = PlanRefusal.NO_PLAYBACK_ALT
    var bestStage = -1
    for (stream in function.streams) {
        for (alt in stream.alts) {
            if (alt.altSetting == 0 || alt.isIdle) continue
            when (val evaluated = evaluate(function, stream.interfaceNumber, alt, speed, request)) {
                is Evaluated.Plan -> return PlaybackPlanResult.Planned(evaluated.plan)
                is Evaluated.Reject -> if (evaluated.stage > bestStage) {
                    best = evaluated.reason
                    bestStage = evaluated.stage
                }
            }
        }
    }
    return PlaybackPlanResult.Unsupported(best)
}

private sealed interface Evaluated {
    data class Plan(val plan: PlaybackPlan) : Evaluated
    data class Reject(val stage: Int, val reason: PlanRefusal) : Evaluated
}

private fun evaluate(
    function: AudioFunction,
    interfaceNumber: Int,
    alt: StreamAlt,
    speed: UsbSpeed,
    request: PlaybackRequest,
): Evaluated {
    val path = alt.path as? EndpointPath.Streaming
    if (path == null || path.direction != StreamDirection.PLAYBACK) {
        return Evaluated.Reject(0, PlanRefusal.ALT_NOT_MODELLED)
    }
    val format = alt.format as? AltFormat.Typed ?: return Evaluated.Reject(1, PlanRefusal.FORMAT_NOT_MODELLED)
    if (format.channels != request.channels) return Evaluated.Reject(2, PlanRefusal.CHANNELS)
    if (format.subslotBytes != request.subslotBytes) return Evaluated.Reject(3, PlanRefusal.SUBSLOT_BYTES)
    if (format.rawData != request.rawData) return Evaluated.Reject(4, PlanRefusal.RAW_DATA)
    val listed = when (val rates = format.rates) {
        is SampleRates.Discrete -> request.rateHz in rates.rates
        is SampleRates.Continuous -> request.rateHz in rates.minHz..rates.maxHz
        null -> true
    }
    if (!listed) return Evaluated.Reject(5, PlanRefusal.RATE_NOT_LISTED)

    val feedback = path.feedback
    if (feedback is Feedback.Unsupported) {
        val reason = if (feedback.code == UnsupportedCodes.IMPLICIT_FEEDBACK) {
            PlanRefusal.IMPLICIT_FEEDBACK
        } else {
            PlanRefusal.INVALID_SYNC_PIPE
        }
        return Evaluated.Reject(6, reason)
    }

    val data = path.data
    val geometry = UsbGeometry.of(speed, data.bInterval, data.wMaxPacketSizeRaw)
    if (geometry.bytesPerInterval > MAX_BYTES_PER_INTERVAL) return Evaluated.Reject(7, PlanRefusal.BYTES_PER_INTERVAL)

    val intervalOk = if (speed == UsbSpeed.HIGH) data.bInterval in 1..4 else data.bInterval == 1
    if (!intervalOk) return Evaluated.Reject(8, PlanRefusal.DATA_INTERVAL)

    var planned: PlannedFeedback? = null
    if (feedback is Feedback.Explicit) {
        if (feedback.bInterval !in 1..16) return Evaluated.Reject(9, PlanRefusal.FEEDBACK_INTERVAL)
        val feedbackGeometry = UsbGeometry.of(speed, feedback.bInterval, feedback.wMaxPacketSizeRaw)
        planned = PlannedFeedback(
            endpointAddress = feedback.address,
            packetSize = if (speed == UsbSpeed.HIGH) 4 else 3,
            maxPacketBytes = feedbackGeometry.bytesPerInterval,
            bInterval = feedback.bInterval,
        )
    }

    if (request.rateHz < geometry.packetRateHz) return Evaluated.Reject(10, PlanRefusal.RATE_BELOW_PACKET_RATE)

    val frameBytes = format.subslotBytes * request.channels
    if (!geometry.fits(request.rateHz, frameBytes)) return Evaluated.Reject(11, PlanRefusal.DOES_NOT_FIT)

    val clock: ClockPlan = if (function.version == UacVersion.UAC2) {
        val terminalLink = alt.terminalLink
        if (terminalLink == null || ClockResolver.resolve(function, terminalLink).clockSourceId == null) {
            return Evaluated.Reject(12, PlanRefusal.CLOCK_NOT_RESOLVED)
        }
        Uac2ClockPlan(function, terminalLink, request.rateHz)
    } else {
        Uac1ClockPlan(data.address, data.classSpecific?.samplingFrequencyControl ?: false, request.rateHz)
    }

    return Evaluated.Plan(
        PlaybackPlan(
            speed = speed,
            datainterval = geometry.datainterval,
            packetRateHz = geometry.packetRateHz,
            bytesPerInterval = geometry.bytesPerInterval,
            interfaceNumber = interfaceNumber,
            altSetting = alt.altSetting,
            endpointAddress = data.address,
            sync = data.syncType,
            feedback = planned,
            sampleRateHz = request.rateHz,
            channels = request.channels,
            subslotBytes = format.subslotBytes,
            frameBytes = frameBytes,
            rawData = format.rawData,
            flags = path.flags,
            clock = clock,
        ),
    )
}
