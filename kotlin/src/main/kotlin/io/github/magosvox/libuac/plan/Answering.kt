// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.descriptor.ConfigurationScope
import io.github.magosvox.libuac.descriptor.Endpoint
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.geometry.UsbGeometry

/**
 * What the descriptors say about the capture stream that answers a UAC2 playback alt which declares
 * no feedback endpoint of its own: the IN data endpoint of a separate capture interface in the same
 * function, marked "implicit feedback data" (USB 2.0 section 9.6.6 and 5.12.4.3; Audio 2.0 Table 4-33).
 *
 * A plan carries one only for an alt that is UAC2, has an asynchronous OUT data endpoint and no
 * feedback endpoint; every other plan carries null. Descriptor truth only: no device identity is read
 * and no control transfer is issued to produce it.
 */
public sealed interface AnsweringWitness {
    /**
     * The partner was found. [captureInterface] and [inEndpointAddress] name it; [bInterval] is the
     * service interval it shares with the playback OUT endpoint; [alts] are the partner's alts that
     * carry that endpoint at that interval, ascending by alt number.
     */
    public data class Source(
        public val captureInterface: Int,
        public val inEndpointAddress: Int,
        public val bInterval: Int,
        public val alts: List<CaptureAlt>,
    ) : AnsweringWitness

    /** The first of the three descriptor conditions that did not hold. */
    public data class Unmet(public val condition: AnsweringCondition) : AnsweringWitness

    /**
     * One capture alt of the partner: [maxPacketBytes] is its `wMaxPacketSize` decoded (bytes per
     * service interval); [bytesPerFrame] is its subslot size times its channel count.
     */
    public data class CaptureAlt(
        public val alt: Int,
        public val maxPacketBytes: Int,
        public val bytesPerFrame: Int,
    )
}

/** Section order of the rule: the function, then the partner, then the interval. */
public enum class AnsweringCondition { FUNCTION, PARTNER, INTERVAL }

/**
 * Why the drain does, or does not, read the device's capture stream in an open. The transport reports
 * 0..4; the two refusals the caller makes itself are [CAPACITY_MISS] and [CLAIM_REFUSED], and show
 * only while the transport reports [OFF].
 */
public enum class AnsweringCause {
    /** No answering source, or the mode was not armed. */
    OFF,

    /** The drain reads the capture stream. */
    ARMED,

    /** The capture alt select was refused, or the capture description was incomplete. */
    ALT_REFUSED,

    /** The capture slots could not be allocated. */
    ALLOC_FAILED,

    /** A capture submit was refused: disarmed for the rest of the open. */
    SUBMIT_REFUSED,

    /** The plan has a source but no capture alt holds this rate's window. */
    CAPACITY_MISS,

    /** The plan has a source and a capture alt, but the capture interface claim was refused. */
    CLAIM_REFUSED;

    public companion object {
        /** The transport's code; any value outside 0..4 is [OFF]. */
        public fun fromNative(code: Int): AnsweringCause = when (code) {
            1 -> ARMED
            2 -> ALT_REFUSED
            3 -> ALLOC_FAILED
            4 -> SUBMIT_REFUSED
            else -> OFF
        }
    }
}

/**
 * The answering witness of a playback alt whose trigger holds (UAC2, asynchronous data endpoint, no
 * feedback endpoint). The active configuration cannot be learned without a control transfer, so it
 * is not guessed: an alt declared in other than exactly one configuration is
 * [AnsweringCondition.FUNCTION] unmet.
 */
internal fun witnessAnswering(
    scopes: List<ConfigurationScope>,
    playbackInterface: Int,
    playbackAlt: Int,
    outEndpointAddress: Int,
    outInterval: Int,
): AnsweringWitness {
    val scope = scopes.filter { it.alt(playbackInterface, playbackAlt) != null }.singleOrNull()
        ?: return AnsweringWitness.Unmet(AnsweringCondition.FUNCTION)
    return resolveAnswering(scope, playbackInterface, outEndpointAddress, outInterval)
}

/**
 * Evaluates the answering rule for one playback alt of [scope]: the function, then the partner, then
 * the interval.
 */
internal fun resolveAnswering(
    scope: ConfigurationScope,
    playbackInterface: Int,
    outEndpointAddress: Int,
    outInterval: Int,
): AnsweringWitness {
    // Function: the IAD covering the playback interface; with no IAD in the configuration, the
    // device's single AudioControl interface makes the whole configuration one function.
    val function: IntRange? = if (scope.functionRanges.isEmpty()) {
        if (scope.controlInterfaces.size != 1) return AnsweringWitness.Unmet(AnsweringCondition.FUNCTION)
        null
    } else {
        scope.functionRanges.firstOrNull { playbackInterface in it }
            ?: return AnsweringWitness.Unmet(AnsweringCondition.FUNCTION)
    }

    // Partner: implicit-feedback data IN endpoints of the function's other interfaces. An alt whose
    // frame size is not known cannot be a partner alt.
    val partners = scope.streamingAlts
        .filter { it.interfaceNumber != playbackInterface && (function == null || it.interfaceNumber in function) }
        .filter { it.frameBytes > 0 }
        .flatMap { alt -> alt.endpoints.filter(::isImplicitFeedbackDataIn).map { alt to it } }
        .groupBy { (alt, endpoint) -> alt.interfaceNumber to endpoint.address }
    // The IN endpoint number may not exceed the OUT's (USB 2.0 section 9.6.6); the greatest such number wins.
    val outNumber = outEndpointAddress and 0x0F
    val eligible = partners.keys.filter { (_, address) -> address and 0x0F <= outNumber }
    val bestNumber = eligible.maxOfOrNull { (_, address) -> address and 0x0F }
        ?: return AnsweringWitness.Unmet(AnsweringCondition.PARTNER)
    val chosen = eligible.singleOrNull { (_, address) -> address and 0x0F == bestNumber }
        ?: return AnsweringWitness.Unmet(AnsweringCondition.PARTNER)

    // Interval: the partner's alts that run at the OUT endpoint's service interval.
    val alts = partners.getValue(chosen)
        .filter { (_, endpoint) -> endpoint.bInterval.coerceAtLeast(1) == outInterval }
        .sortedBy { (alt, _) -> alt.altSetting }
        .map { (alt, endpoint) ->
            AnsweringWitness.CaptureAlt(
                alt = alt.altSetting,
                maxPacketBytes = UsbGeometry.decodeMaxPacketBytes(endpoint.wMaxPacketSizeRaw),
                bytesPerFrame = alt.frameBytes,
            )
        }
    if (alts.isEmpty()) return AnsweringWitness.Unmet(AnsweringCondition.INTERVAL)
    return AnsweringWitness.Source(
        captureInterface = chosen.first,
        inEndpointAddress = chosen.second,
        bInterval = outInterval,
        alts = alts,
    )
}

/**
 * The partner alt that can carry this stream's capture window at [sampleRateHz], or null when none
 * can (the mode is not armed for that rate). A window of one service interval holds
 * ceil(rate / packet rate) + 1 frames, so an alt qualifies when its `wMaxPacketSize` holds that many
 * of its own frames; among those, the smallest `wMaxPacketSize` wins and a tie goes to the lowest alt
 * number. Pass the plan's `sampleRateHz` and `packetRateHz`.
 */
public fun AnsweringWitness.Source.captureAltFor(sampleRateHz: Int, packetRateHz: Int): AnsweringWitness.CaptureAlt? {
    if (sampleRateHz <= 0 || packetRateHz <= 0) return null
    val framesPerWindow = (sampleRateHz + packetRateHz - 1) / packetRateHz + 1
    return alts
        .filter { it.alt > 0 && it.bytesPerFrame > 0 && it.maxPacketBytes >= framesPerWindow * it.bytesPerFrame }
        .minWithOrNull(compareBy({ it.maxPacketBytes }, { it.alt }))
}

/** IN, isochronous, asynchronous, usage bits 5:4 = 10 (implicit feedback data). */
private fun isImplicitFeedbackDataIn(endpoint: Endpoint): Boolean =
    endpoint.isIn &&
        endpoint.isIsochronous &&
        endpoint.syncType == SyncType.ASYNCHRONOUS &&
        endpoint.usageType == Endpoint.USAGE_IMPLICIT_FEEDBACK
