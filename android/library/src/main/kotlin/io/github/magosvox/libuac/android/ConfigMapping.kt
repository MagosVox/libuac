// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.plan.PlaybackPlan

/**
 * What the transport sends as idle fill when the source has no frame, and so what the frames in
 * the source are. The caller chooses it for every stream; there is no default, because a wrong
 * choice puts the wrong pattern on the wire (a PCM zero is not silence in a DSD container).
 */
public enum class SilenceDomain {
    /** Wire-ready PCM frames; idle fill is zero bytes. The plan must not be raw data. */
    PCM,

    /** Wire-ready native DSD, MSB first; idle fill is `0x69`. The plan must be raw data. */
    DSD_MSB,

    /** Wire-ready native DSD, LSB first; idle fill is `0x96`. The plan must be raw data. */
    DSD_LSB,

    /**
     * The source supplies raw DSD bytes, MSB first, and the transport packs DSD over PCM (DoP).
     * One source frame is 2 DSD bytes per channel, every channel's earlier byte first and then every
     * channel's later byte. The plan must be a 3-byte-subslot PCM alt that is not raw data. Idle fill
     * is a persistent two-frame pattern (markers `0x05` then `0xFA`, payload `0x69`) that advances with every
     * idle byte sent and is realigned to the audio's next marker only by [UacStream.pause] and [UacStream.flush].
     */
    DOP_MSB,

    /** As [DOP_MSB], with LSB-first source bytes that the transport reverses while packing; the idle payload is `0x96`. */
    DOP_LSB,
}

/**
 * The caller's policy for one stream, beside what the [PlaybackPlan] fixes.
 *
 * @property domain the silence domain; always set by the caller.
 * @property ringFrames capacity of the source ring in source frames. It must hold more than 50 ms of
 *   audio at the nominal rate, or the first [UacStream.start] never begins its worker (the startup gate waits
 *   for 50 ms in the source). It should also exceed the audio in the kernel queue plus the producer's write
 *   granularity; about 250 ms is a sensible start. It is not checked.
 * @property maxInflightMs the most audio held in the kernel queue. A value outside 1..100 is clamped to that
 *   range. It must exceed the audio in one URB (8 packets), or the bus runs dry between submissions; 100 is the default.
 */
public data class StreamPolicy(
    public val domain: SilenceDomain,
    public val ringFrames: Int,
    public val maxInflightMs: Int = DEFAULT_MAX_INFLIGHT_MS,
) {
    public companion object {
        public const val DEFAULT_MAX_INFLIGHT_MS: Int = 100
    }
}

/** Plan-to-native mapping, free of any native-library load so it can be unit tested on a JVM. */
internal object ConfigMapping {
    // Native uac_sync.
    private const val SYNC_NONE = 0
    private const val SYNC_ASYNC = 1
    private const val SYNC_ADAPTIVE = 2
    private const val SYNC_SYNCHRONOUS = 3

    // Native uac_domain.
    private const val DOMAIN_PCM = 0
    private const val DOMAIN_DSD_MSB = 1
    private const val DOMAIN_DSD_LSB = 2
    private const val DOMAIN_DOP_MSB = 3
    private const val DOMAIN_DOP_LSB = 4

    /** Number of fields in the array [fields] returns; the JNI layer refuses any other length. */
    const val FIELD_COUNT: Int = 16

    fun sync(sync: SyncType): Int = when (sync) {
        SyncType.NONE -> SYNC_NONE
        SyncType.ASYNCHRONOUS -> SYNC_ASYNC
        SyncType.ADAPTIVE -> SYNC_ADAPTIVE
        SyncType.SYNCHRONOUS -> SYNC_SYNCHRONOUS
    }

    fun domain(domain: SilenceDomain): Int = when (domain) {
        SilenceDomain.PCM -> DOMAIN_PCM
        SilenceDomain.DSD_MSB -> DOMAIN_DSD_MSB
        SilenceDomain.DSD_LSB -> DOMAIN_DSD_LSB
        SilenceDomain.DOP_MSB -> DOMAIN_DOP_MSB
        SilenceDomain.DOP_LSB -> DOMAIN_DOP_LSB
    }

    fun isDop(domain: SilenceDomain): Boolean = domain == SilenceDomain.DOP_MSB || domain == SilenceDomain.DOP_LSB

    /** Bytes in one frame of the source ring: the wire frame, except in the DoP domains (2 DSD bytes per channel). */
    fun sourceFrameBytes(plan: PlaybackPlan, domain: SilenceDomain): Int =
        if (isDop(domain)) 2 * plan.channels else plan.frameBytes

    /** Throws [IllegalArgumentException] when [policy] cannot go with [plan]. Nothing is opened. */
    fun validate(plan: PlaybackPlan, policy: StreamPolicy) {
        require(plan.channels == 2) { "the transport plays two channels, the plan has ${plan.channels}" }
        when (policy.domain) {
            SilenceDomain.PCM ->
                require(!plan.rawData) { "a raw-data plan carries DSD; use DSD_MSB or DSD_LSB, not PCM" }
            SilenceDomain.DSD_MSB, SilenceDomain.DSD_LSB ->
                require(plan.rawData) { "${policy.domain} needs a raw-data plan" }
            SilenceDomain.DOP_MSB, SilenceDomain.DOP_LSB -> {
                require(!plan.rawData) { "DoP travels in a PCM alt, not a raw-data one" }
                require(plan.subslotBytes == 3) { "DoP needs a 3-byte subslot, the plan has ${plan.subslotBytes}" }
            }
        }
        require(policy.ringFrames > 0) { "ringFrames must be positive" }
        val ringBytes = policy.ringFrames.toLong() * sourceFrameBytes(plan, policy.domain)
        require(ringBytes <= Int.MAX_VALUE) { "the ring would hold more than 2 GiB" }
    }

    /**
     * The native configuration as the JNI layer reads it. Call [validate] first.
     * [feedbackDiscoveryPermitted] is 1 in the array only when it is true.
     */
    fun fields(plan: PlaybackPlan, policy: StreamPolicy, feedbackDiscoveryPermitted: Boolean): IntArray {
        val feedback = plan.feedback
        return intArrayOf(
            plan.packetRateHz,
            plan.maxPacketBytes,
            plan.interfaceNumber,
            plan.altSetting,
            plan.endpointAddress,
            sync(plan.sync),
            feedback?.endpointAddress ?: 0,
            feedback?.maxPacketBytes ?: 0,
            feedback?.packetSize ?: 0,
            if (feedbackDiscoveryPermitted) 1 else 0,
            plan.sampleRateHz,
            plan.channels,
            plan.subslotBytes,
            plan.frameBytes,
            domain(policy.domain),
            policy.maxInflightMs.coerceIn(1, 100),
        )
    }
}
