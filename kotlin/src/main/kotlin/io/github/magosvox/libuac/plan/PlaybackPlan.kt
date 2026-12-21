// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.ClockPlan
import io.github.magosvox.libuac.clock.ClockResolver
import io.github.magosvox.libuac.clock.FALLBACK_PROBE_RATES
import io.github.magosvox.libuac.clock.RATE_ADMISSION_HZ
import io.github.magosvox.libuac.clock.RateRange
import io.github.magosvox.libuac.clock.Uac1ClockPlan
import io.github.magosvox.libuac.clock.Uac2ClockPlan
import io.github.magosvox.libuac.clock.admittedRates
import io.github.magosvox.libuac.descriptor.AltFlag
import io.github.magosvox.libuac.descriptor.AltFormat
import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.ConfigurationScope
import io.github.magosvox.libuac.descriptor.EndpointPath
import io.github.magosvox.libuac.descriptor.Feedback
import io.github.magosvox.libuac.descriptor.SampleRates
import io.github.magosvox.libuac.descriptor.StreamAlt
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.descriptor.UacConfiguration
import io.github.magosvox.libuac.descriptor.UacVersion
import io.github.magosvox.libuac.geometry.UsbGeometry
import io.github.magosvox.libuac.geometry.UsbSpeed

/**
 * How [planPlayback] ranks the alts that can carry a request.
 *
 * - [BIT_PERFECT]: needs [PlaybackRequest.sourceBitDepth]. An alt is eligible only when it
 *   carries the source exactly: its bit resolution equals the source depth and its subslot is
 *   depth / 8 bytes; or the source is 24-bit and the alt is 24-bit in 4-byte slots, or 32-bit in
 *   4-byte slots; or the source is 16-bit and the alt is 24-bit in 3-byte slots, or 24- or 32-bit
 *   in 4-byte slots. Eligible alts rank by the smallest subslot, then the lowest alt.
 * - [SOURCE_MATCHING]: the bit resolution closest to the source's, one at or above the source's
 *   before one below it, then the smallest subslot, then the lowest alt. Ranks as [WIDE] when
 *   [PlaybackRequest.sourceBitDepth] is null.
 * - [WIDE]: the highest bit resolution, then the smallest subslot, then the lowest alt.
 *
 * Ties on every key go to the lowest alt setting, then the lowest interface number.
 */
public enum class FidelityPolicy { BIT_PERFECT, SOURCE_MATCHING, WIDE }

/** What to play: the sampling rate and the sample layout the caller will deliver. */
public data class PlaybackRequest(
    public val rateHz: Int,
    public val channels: Int,
    /** The bit depth of the source, for [FidelityPolicy.SOURCE_MATCHING] and [FidelityPolicy.BIT_PERFECT]. */
    public val sourceBitDepth: Int? = null,
    /** Bytes per sample on the wire; null leaves the choice to the policy. */
    public val subslotBytes: Int? = null,
    /**
     * True to play native DSD: [rateHz] is then the wire rate of the DSD stream in 32-bit slots
     * (DSD bit rate / 8 / 4), and the alt is a raw-data alt (UAC2 `bmFormats` bit 31).
     */
    public val rawData: Boolean = false,
    /**
     * True to play DSD over PCM (DoP): [rateHz] is then the DoP carrier rate (176400 for DSD64 up
     * to 5644800 for DSD2048) and the alt is a PCM alt.
     */
    public val dop: Boolean = false,
) {
    init {
        require(rateHz > 0 && channels > 0) { "rate and channels must be positive" }
        require(!(rawData && dop)) { "rawData and dop are exclusive" }
        require(subslotBytes == null || subslotBytes > 0) { "subslotBytes must be positive" }
    }
}

/** The feedback endpoint of a feedback-paced alt. */
public data class PlannedFeedback(
    /** The IN endpoint address, bit 7 set. */
    public val endpointAddress: Int,
    /**
     * Bytes in one feedback value: the endpoint's decoded maximum packet size when it is more than
     * 0, otherwise 3 (10.14 format) at full speed or 4 (16.16 format) at high speed; at most 4.
     */
    public val packetSize: Int,
    /** The feedback endpoint's decoded maximum packet size in bytes. */
    public val maxPacketBytes: Int,
    /** The feedback endpoint's `bInterval`, read as at least 1. */
    public val bInterval: Int,
)

/**
 * Everything a transport needs to open one playback stream, except the caller's own policy
 * (queue depth, the silence domain, the sample source). The caller sets the clock with [clock]
 * (see `Uac2ClockConfigurator` and `Uac1EndpointConfigurator`). The order of a stream start is:
 * claim [interfaceNumber] (forced), wait 60 ms, then for UAC2 set the clock
 * (`Uac2ClockConfigurator.configurePreOpen`) and open the transport, which selects [altSetting];
 * for UAC1 open the transport and then set the endpoint rate
 * (`Uac1EndpointConfigurator.configurePostOpen`). Start the transport last. A transport
 * that interprets feedback by discovery is given `Uac2ClockOutcome.feedbackDiscoveryPermitted`
 * from the UAC2 configurator's outcome; a UAC1 stream has no such permission.
 */
public data class PlaybackPlan(
    /** The bus speed class inferred from the descriptors (see [planPlayback]). */
    public val speed: UsbSpeed,
    /** The data endpoint's `bInterval`, read as at least 1. */
    public val bInterval: Int,
    /** See [UsbGeometry.packetRateHz]. */
    public val packetRateHz: Int,
    /** See [UsbGeometry.maxPacketBytes]. */
    public val maxPacketBytes: Int,
    public val interfaceNumber: Int,
    /** The alt to select. */
    public val altSetting: Int,
    /** The OUT data endpoint address, bit 7 clear. */
    public val endpointAddress: Int,
    public val sync: SyncType,
    /** The feedback endpoint of an asynchronous data endpoint, or null when it is paced nominally. */
    public val feedback: PlannedFeedback?,
    /**
     * The capture stream that answers an alt with no feedback endpoint of its own, or null unless
     * the alt is UAC2, asynchronous and has none (see [AnsweringWitness]). A plan never carries both
     * [feedback] and a witness.
     */
    public val answering: AnsweringWitness? = null,
    public val sampleRateHz: Int,
    public val channels: Int,
    public val subslotBytes: Int,
    /** The format's bit resolution. */
    public val bitResolution: Int,
    /** `subslotBytes * channels`. */
    public val frameBytes: Int,
    /** True when the alt carries raw data. */
    public val rawData: Boolean,
    /** Observations about the alt a caller may want to log (asynchronous without feedback, specification violations). */
    public val flags: Set<AltFlag>,
    public val clock: ClockPlan,
)

/** Why no alt can play a request. */
public enum class PlanRefusal {
    /** The device has no audio function, or no alt other than the idle ones. */
    NO_PLAYBACK_ALT,

    /** No playback alt has an OUT isochronous data endpoint. */
    ALT_NOT_MODELLED,

    /** No alt has a Format Type descriptor with usable fields. */
    FORMAT_NOT_MODELLED,

    /** The alt's raw-data flag does not match the request: native DSD needs a raw-data alt; PCM and DoP need a PCM alt. */
    RAW_DATA,

    /** A DSD request whose rate is not a DSD wire rate (native) or DoP carrier rate (DoP). */
    NOT_A_DSD_RATE,

    /** Native DSD: the raw-data alt's slots are not 32 bits wide. */
    DSD_CONTAINER,

    /** DoP: the PCM alt's subslot is under 3 bytes. */
    DOP_SUBSLOT,

    /** BIT_PERFECT: no qualifying alt carries the source exactly (see [FidelityPolicy.BIT_PERFECT]). */
    NO_EXACT_REGIME,

    /** The requested rate is not one the alt admits (see [planPlayback]). */
    RATE_NOT_LISTED,

    /** The alt's channel count differs from the request's (an alt count of 0 matches any). */
    CHANNELS,

    /** The alt's subslot size differs from the request's `subslotBytes`. */
    SUBSLOT_BYTES,

    /** The alt's subslot size and bit resolution match no packing the library knows. */
    NO_KNOWN_PACKER,

    /** The requested rate and frame size need a larger packet than the endpoint allows, or the endpoint has no packet rate. */
    DOES_NOT_FIT,

    /** UAC2: the terminal's clock path does not lead to a clock source. */
    CLOCK_NOT_RESOLVED,

    /** The policy is [FidelityPolicy.BIT_PERFECT] and the request has no source bit depth. */
    NO_SOURCE_FORMAT,
}

/** The result of [planPlayback]. */
public sealed interface PlaybackPlanResult {
    public data class Planned(public val plan: PlaybackPlan) : PlaybackPlanResult

    /** No alt qualifies; [reason] is the furthest check any candidate alt reached before failing. */
    public data class Unsupported(public val reason: PlanRefusal) : PlaybackPlanResult
}

/** The rates a UAC2 alt admits: the set [rateRange] gives, or the standard set when it is null or unreadable. */
internal fun admittedRatesOf(rateRange: RateRange?): Set<Int> = rateRange?.admittedRates() ?: FALLBACK_PROBE_RATES.toSet()

/**
 * True when [format] admits [rateHz]: UAC2 by the admitted set [uac2Rates]; UAC1 by its discrete
 * rates or its continuous range. A DSD or DoP credit ([dsd]) reads the canonical rates the
 * range expands to instead of the whole range.
 */
internal fun listsRate(format: AltFormat.Typed, rateHz: Int, uac2Rates: Set<Int>, dsd: Boolean): Boolean {
    val rates = format.rates ?: return rateHz in uac2Rates
    val range = rates.continuous
    return rateHz in rates.discrete ||
        (range != null && if (dsd) rateHz in continuousExpansion(range.first, range.last) else rateHz in range)
}

/** The canonical rates inside a continuous range whose bounds both lie in the admission band. */
internal fun continuousExpansion(min: Int, max: Int): List<Int> {
    if (min !in RATE_ADMISSION_HZ || max !in RATE_ADMISSION_HZ || min > max) return emptyList()
    return FALLBACK_PROBE_RATES.filter { it in min..max }
}

/**
 * Chooses the playback alt of the device's audio function that can carry [request] and derives
 * every transport and clock field from it. The function does no I/O.
 *
 * Every alt with endpoints is a candidate, alt 0 included. For a PCM request a candidate
 * qualifies when, in this order: it has an OUT isochronous data endpoint; its Format Type was
 * read; it is not a raw-data alt; the clock leads to a clock source (UAC2); the rate is admitted;
 * the channel count matches (a count of 0 matches any); the subslot size matches when the request
 * gives one; the subslot size and bit resolution have a packing (see below); and the larger
 * packet for the rate fits the endpoint. Qualifying alts are then ranked by [policy]
 * ([FidelityPolicy]); under BIT_PERFECT the exactness rule filters them first and a request with
 * no source bit depth is refused.
 *
 * A native DSD request ([PlaybackRequest.rawData]) takes the first raw-data alt, in (interface,
 * alt) order, that lists the rate (a continuous range lists the canonical rates it expands to), whose rate is a DSD wire rate in 32-bit slots (DSD64 to DSD2048), whose slots are 32 bits
 * wide and whose endpoint carries the widest stereo packet. A DoP request
 * ([PlaybackRequest.dop]) takes the first PCM alt, in the same order, that lists the carrier rate and has a subslot
 * of at least 3 bytes. Neither uses the policy, the channel filter or the packings.
 *
 * Rate admission. UAC1: a discrete rate in 8000..6000000 Hz that the alt lists, or any rate inside
 * its continuous range. UAC2: a rate in the set [RateRange.admittedRates] gives for [rateRange]
 * (the standard sampling-rate set when [rateRange] is null or unreadable).
 *
 * Packings: subslot 2 with at most 16 bits; subslot 3 with 24 bits; subslot 4 with 24 bits;
 * subslot 4 with 32 bits.
 *
 * Bus speed is inferred, because the host does not report it. A device whose `bcdUSB` is below
 * 0x0200 is full speed and one at 0x0300 or above is high speed. Otherwise a UAC2 alt is high
 * speed when its data endpoint's `bInterval` is 1 to 4, and a UAC1 alt is high speed when its
 * decoded maximum packet size is above 1023 bytes or is smaller than the bytes per millisecond
 * the alt's highest rate needs.
 *
 * When none qualifies the result names the check that the furthest-reaching candidate failed.
 */
public fun planPlayback(
    configuration: UacConfiguration,
    request: PlaybackRequest,
    policy: FidelityPolicy,
    rateRange: RateRange? = null,
): PlaybackPlanResult {
    val function = configuration.function ?: return PlaybackPlanResult.Unsupported(PlanRefusal.NO_PLAYBACK_ALT)
    val bcdUsb = configuration.device?.bcdUsb ?: 0
    val uac2Rates = admittedRatesOf(rateRange)
    var best: PlanRefusal = PlanRefusal.NO_PLAYBACK_ALT
    var bestStage = -1
    val candidates = mutableListOf<Candidate>()
    val mode = when {
        request.rawData -> Mode.NATIVE_DSD
        request.dop -> Mode.DOP
        else -> Mode.PCM
    }
    for (stream in function.streams) {
        for (alt in stream.alts) {
            if (alt.isIdle) continue
            when (val evaluated = evaluate(function, configuration.scopes, bcdUsb, stream.interfaceNumber, alt, request, uac2Rates, mode)) {
                is Evaluated.Pass -> candidates.add(evaluated.candidate)
                is Evaluated.Reject -> if (evaluated.stage > bestStage) {
                    best = evaluated.reason
                    bestStage = evaluated.stage
                }
            }
        }
    }
    if (candidates.isEmpty()) return PlaybackPlanResult.Unsupported(best)
    if (mode != Mode.PCM) {
        // The first alt in (interface, alt) order credits the rate.
        return PlaybackPlanResult.Planned(
            candidates.minWith(compareBy<Candidate> { it.plan.interfaceNumber }.thenBy { it.plan.altSetting }).plan,
        )
    }
    var eligible: List<Candidate> = candidates
    if (policy == FidelityPolicy.BIT_PERFECT) {
        val source = request.sourceBitDepth ?: return PlaybackPlanResult.Unsupported(PlanRefusal.NO_SOURCE_FORMAT)
        eligible = candidates.filter { carriesExactly(it.plan, source) }
        if (eligible.isEmpty()) return PlaybackPlanResult.Unsupported(PlanRefusal.NO_EXACT_REGIME)
    }
    return PlaybackPlanResult.Planned(rank(eligible, policy, request.sourceBitDepth).plan)
}

/** The BIT_PERFECT container rule: tight pack, or a container that holds the source MSB-justified. */
private fun carriesExactly(plan: PlaybackPlan, source: Int): Boolean {
    val bits = plan.bitResolution
    val subslot = plan.subslotBytes
    val tight = bits == source && subslot == source / 8
    val twentyFourIn32 = source == 24 && subslot == 4 && (bits == 24 || bits == 32)
    val sixteenIn24 = source == 16 && bits == 24 && subslot == 3
    val sixteenIn32 = source == 16 && (bits == 24 || bits == 32) && subslot == 4
    return tight || twentyFourIn32 || sixteenIn24 || sixteenIn32
}

private enum class Mode { PCM, NATIVE_DSD, DOP }

/** DoP carrier rates (DSD64 to DSD2048). */
private val DOP_CARRIER_RATES = setOf(176_400, 352_800, 705_600, 1_411_200, 2_822_400, 5_644_800)

/** The DSD bit rates DSD64 to DSD2048. */
private val DSD_BIT_RATES = (0..5).map { 2_822_400L shl it }.toSet()

/** The only container native DSD is sent in: 32-bit slots. */
private const val NATIVE_DSD_SUBSLOT_BYTES = 4

private class Candidate(val plan: PlaybackPlan)

private fun rank(candidates: List<Candidate>, policy: FidelityPolicy, sourceBitDepth: Int?): Candidate {
    val order: Comparator<Candidate> = when {
        policy == FidelityPolicy.BIT_PERFECT -> compareBy { it.plan.subslotBytes }
        policy == FidelityPolicy.SOURCE_MATCHING && sourceBitDepth != null ->
            compareBy<Candidate> { kotlin.math.abs(it.plan.bitResolution - sourceBitDepth) }
                .thenBy { if (it.plan.bitResolution >= sourceBitDepth) 0 else 1 }
                .thenBy { it.plan.subslotBytes }
        else -> compareByDescending<Candidate> { it.plan.bitResolution }.thenBy { it.plan.subslotBytes }
    }
    return candidates.sortedWith(
        order.thenBy { it.plan.altSetting }.thenBy { it.plan.interfaceNumber },
    ).first()
}

private sealed interface Evaluated {
    data class Pass(val candidate: Candidate) : Evaluated
    data class Reject(val stage: Int, val reason: PlanRefusal) : Evaluated
}

private fun packerKnown(subslot: Int, bits: Int): Boolean = when {
    subslot == 2 && bits <= 16 -> true
    subslot == 3 && bits == 24 -> true
    subslot == 4 && bits == 24 -> true
    subslot == 4 && bits == 32 -> true
    else -> false
}

private fun inferSpeed(
    bcdUsb: Int,
    uac2: Boolean,
    bInterval: Int,
    maxPacketBytes: Int,
    maxRateHz: Int,
    channels: Int,
    subslotBytes: Int,
): UsbSpeed = when {
    bcdUsb < 0x0200 -> UsbSpeed.FULL
    bcdUsb >= 0x0300 -> UsbSpeed.HIGH
    uac2 -> if (bInterval in 1..4) UsbSpeed.HIGH else UsbSpeed.FULL
    else -> {
        val bytesPerMs = if (maxRateHz > 0) (maxRateHz.toLong() * channels * subslotBytes + 999) / 1000 else 0L
        when {
            maxPacketBytes > 1023 -> UsbSpeed.HIGH
            bytesPerMs > maxPacketBytes -> UsbSpeed.HIGH
            else -> UsbSpeed.FULL
        }
    }
}

private fun evaluate(
    function: AudioFunction,
    scopes: List<ConfigurationScope>,
    bcdUsb: Int,
    interfaceNumber: Int,
    alt: StreamAlt,
    request: PlaybackRequest,
    uac2Rates: Set<Int>,
    mode: Mode,
): Evaluated {
    val path = alt.path as? EndpointPath.Streaming ?: return Evaluated.Reject(0, PlanRefusal.ALT_NOT_MODELLED)
    val format = alt.format as? AltFormat.Typed ?: return Evaluated.Reject(1, PlanRefusal.FORMAT_NOT_MODELLED)
    if (format.rawData != (mode == Mode.NATIVE_DSD)) return Evaluated.Reject(2, PlanRefusal.RAW_DATA)

    val uac2 = function.version == UacVersion.UAC2
    val terminalLink = alt.terminalLink
    if (uac2 && (terminalLink == null || ClockResolver.resolve(function, terminalLink).clockSourceId == null)) {
        return Evaluated.Reject(3, PlanRefusal.CLOCK_NOT_RESOLVED)
    }
    val dsd = mode != Mode.PCM
    val listed = listsRate(format, request.rateHz, uac2Rates, dsd)
    val rates = format.rates
    val maxRateHz = if (rates == null) {
        uac2Rates.maxOrNull() ?: 0
    } else {
        (rates.discrete + (rates.continuous?.let { continuousExpansion(it.first, it.last) } ?: emptyList())).maxOrNull() ?: 0
    }
    if (!listed) return Evaluated.Reject(4, PlanRefusal.RATE_NOT_LISTED)
    when (mode) {
        Mode.PCM -> {
            if (format.channels != 0 && format.channels != request.channels) return Evaluated.Reject(5, PlanRefusal.CHANNELS)
            if (request.subslotBytes != null && format.subslotBytes != request.subslotBytes) {
                return Evaluated.Reject(6, PlanRefusal.SUBSLOT_BYTES)
            }
            if (!packerKnown(format.subslotBytes, format.bitResolution)) return Evaluated.Reject(7, PlanRefusal.NO_KNOWN_PACKER)
        }
        Mode.NATIVE_DSD -> {
            if (request.rateHz.toLong() * 8L * format.subslotBytes !in DSD_BIT_RATES) {
                return Evaluated.Reject(5, PlanRefusal.NOT_A_DSD_RATE)
            }
            if (format.subslotBytes != NATIVE_DSD_SUBSLOT_BYTES) return Evaluated.Reject(6, PlanRefusal.DSD_CONTAINER)
        }
        Mode.DOP -> {
            if (request.rateHz !in DOP_CARRIER_RATES) return Evaluated.Reject(5, PlanRefusal.NOT_A_DSD_RATE)
            if (format.subslotBytes < 3) return Evaluated.Reject(6, PlanRefusal.DOP_SUBSLOT)
        }
    }

    val data = path.data
    val frameBytes = format.subslotBytes * request.channels
    val interval = data.bInterval.coerceAtLeast(1)
    val maxPacketBytes = UsbGeometry.decodeMaxPacketBytes(data.wMaxPacketSizeRaw)
    val speed = inferSpeed(bcdUsb, uac2, interval, maxPacketBytes, maxRateHz, format.channels, format.subslotBytes)
    val geometry = UsbGeometry.of(speed, interval, data.wMaxPacketSizeRaw)
    // Native DSD is credited on the widest stereo packet; a DoP alt is taken as the scan finds it.
    val fitFrameBytes = if (mode == Mode.NATIVE_DSD) format.subslotBytes * 2 else frameBytes
    if (mode != Mode.DOP && !geometry.fits(request.rateHz, fitFrameBytes)) return Evaluated.Reject(8, PlanRefusal.DOES_NOT_FIT)

    val feedbackEndpoint = path.feedback as? Feedback.Explicit
    val planned = if (data.syncType == SyncType.ASYNCHRONOUS && feedbackEndpoint != null) {
        val feedbackBytes = UsbGeometry.decodeMaxPacketBytes(feedbackEndpoint.wMaxPacketSizeRaw)
        val fallbackSize = if (speed == UsbSpeed.HIGH) 4 else 3
        PlannedFeedback(
            endpointAddress = feedbackEndpoint.address,
            packetSize = minOf(if (feedbackBytes > 0) feedbackBytes else fallbackSize, 4),
            maxPacketBytes = feedbackBytes,
            bInterval = feedbackEndpoint.bInterval,
        )
    } else {
        null
    }

    val answering = if (uac2 && AltFlag.AsyncWithoutFeedback in path.flags) {
        witnessAnswering(scopes, interfaceNumber, alt.altSetting, data.address, geometry.bInterval)
    } else {
        null
    }

    val clock: ClockPlan = if (uac2) {
        Uac2ClockPlan(function, terminalLink!!, request.rateHz)
    } else {
        Uac1ClockPlan(data.address, data.classSpecific?.samplingFrequencyControl ?: false, request.rateHz)
    }

    return Evaluated.Pass(
        Candidate(
            PlaybackPlan(
                speed = speed,
                bInterval = geometry.bInterval,
                packetRateHz = geometry.packetRateHz,
                maxPacketBytes = geometry.maxPacketBytes,
                interfaceNumber = interfaceNumber,
                altSetting = alt.altSetting,
                endpointAddress = data.address,
                sync = data.syncType,
                feedback = planned,
                answering = answering,
                sampleRateHz = request.rateHz,
                channels = request.channels,
                subslotBytes = format.subslotBytes,
                bitResolution = format.bitResolution,
                frameBytes = frameBytes,
                rawData = format.rawData,
                flags = path.flags,
                clock = clock,
            ),
        ),
    )
}
