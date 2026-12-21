// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import io.github.magosvox.libuac.plan.AnsweringCause

/**
 * A snapshot of the transport's counters. Every field is a running total since the stream was
 * opened unless noted; the values and names follow `struct uac_stream_counters` in `uac_stream.h`.
 *
 * Read [packetClamps] as a plan failure: a value above 0 means a packet was cut to the endpoint's
 * maximum, so the plan or the rate the device is running at is wrong and the audio is not what the
 * source supplied. It is not a tuning knob and not an expected condition.
 */
public data class UacCounters(
    /** Length of the most recently sized packet. */
    public val lastPacketBytes: Long,
    /** Bytes in audio URBs built, accepted or not; idle URBs count when accepted. */
    public val bytesWritten: Long,
    /** Frames in those bytes. */
    public val framesWritten: Long,
    /** URBs counted in [bytesWritten]. */
    public val writeCount: Long,
    public val feedbackSubmitted: Long,
    public val feedbackReaped: Long,
    /** Bad feedback packets and completions this stream does not own. */
    public val feedbackAnomalies: Long,
    /** 1 while feedback or capture slots are held. */
    public val feedbackActive: Long,
    public val feedbackLastErrno: Long,
    /** Smoothed device rate in Hz * 65536. */
    public val feedbackRateQ16: Long,
    public val feedbackEmptyReaps: Long,
    /** Idle URBs sent, other than for a seek or a tail, while the pause state is clear. */
    public val underrunEvents: Long,
    /** Frames of idle fill sent for those. */
    public val underrunSilenceFrames: Long,
    /** Frames of idle fill sent, other than for a seek or a tail, while the pause state is set. */
    public val pauseSilenceFrames: Long,
    /** Frames of idle fill sent after [UacStream.flush], until the source held more than 50 ms again. */
    public val seekSilenceFrames: Long,
    /** Frames of idle fill sent during the tail, whether asked for by [UacStream.requestTail] or by [UacStream.stop]. */
    public val gracefulDrainSilenceFrames: Long,
    public val maxReapNs: Long,
    public val maxSubmitNs: Long,
    public val totalReapNs: Long,
    /** Worker iterations held back by a full queue. */
    public val backpressureEvents: Long,
    /** 1 once feedback paces the stream (held until close, or until a refused capture submit ends the following). */
    public val feedbackTrusted: Long,
    public val feedbackConvergence: Long,
    /** Smoothed device rate against nominal, in ppm; 0 until trusted. */
    public val feedbackDeviationPpm: Long,
    /** Drains that left URBs un-reaped. */
    public val drainTimeouts: Long,
    /** URBs reaped with a failed packet other than a cancelled one, in every reap mode. */
    public val isoFrameErrors: Long,
    public val feedbackWidthArrived: Long,
    public val feedbackShift: Long,
    /** 0 inactive, 1 searching, 2 locked. */
    public val feedbackDiscovery: Long,
    /** Packets cut to the endpoint's maximum. Above 0 is a plan failure. */
    public val packetClamps: Long,
    /** Refused data or idle submits. */
    public val submitFailures: Long,
    /** 1 once a submit failed with ENODEV, ESHUTDOWN or ENOENT. */
    public val deviceLost: Long,
    public val lastSubmitErrno: Long,
    /**
     * Why the stream does or does not follow the device's capture stream. The meanings are in
     * `uac_stream.h` and [io.github.magosvox.libuac.plan.AnsweringCause]. The transport reports [AnsweringCause.OFF] through
     * [AnsweringCause.SUBMIT_REFUSED] only; the caller's own refusals are not read from here.
     */
    public val answeringCause: AnsweringCause,
) {
    /** True when [packetClamps] is above 0: the plan is wrong. */
    public val planFailed: Boolean get() = packetClamps > 0

    internal companion object {
        /** The number of values the JNI layer returns, in struct order. */
        const val COUNT: Int = 33

        fun fromArray(v: LongArray): UacCounters {
            require(v.size == COUNT) { "expected $COUNT counters, got ${v.size}" }
            return UacCounters(
                v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9],
                v[10], v[11], v[12], v[13], v[14], v[15], v[16], v[17], v[18], v[19],
                v[20], v[21], v[22], v[23], v[24], v[25], v[26], v[27], v[28], v[29], v[30], v[31],
                AnsweringCause.fromNative(v[32].toInt()),
            )
        }
    }
}
