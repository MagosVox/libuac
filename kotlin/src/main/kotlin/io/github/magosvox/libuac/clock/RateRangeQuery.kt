// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.port.PortSession
import io.github.magosvox.libuac.port.Requests

/** One sub-range of a clock's sampling frequency: [minHz] to [maxHz] in steps of [resHz] (0 means any value). */
public data class RateSubRange(
    public val minHz: Long,
    public val maxHz: Long,
    public val resHz: Long,
)

/** The sampling rates a UAC2 clock source reports. */
public sealed interface RateRange {
    /** The device's own sub-ranges, in the order it listed them, unchanged. */
    public data class Ranges(public val subRanges: List<RateSubRange>) : RateRange

    /** The query failed or its answer was unusable; [outcome] says how. */
    public data class Unknown(public val outcome: ControlOutcome.Failure) : RateRange
}

/** The rates tried when the device's range cannot be read. */
public val FALLBACK_PROBE_RATES: List<Int> = listOf(
    44100, 48000, 88200, 96000, 176400, 192000,
    352800, 384000, 705600, 768000,
    1411200, 1536000,
)

/** The rates a descriptor or range may supply: anything outside is not admitted. */
public val RATE_ADMISSION_HZ: IntRange = 8_000..6_000_000

/** Most rates one stepped sub-range expands to. */
private const val MAX_RATES_PER_SUB_RANGE = 64

/**
 * The set of sampling rates this answer admits. [RateRange.Unknown] admits [FALLBACK_PROBE_RATES].
 * For [RateRange.Ranges], a sub-range whose minimum or maximum lies outside [RATE_ADMISSION_HZ], or
 * whose minimum is above its maximum, adds nothing; a sub-range with a step of 1 or more adds
 * `min, min + step, ...` up to its maximum, at most 64 rates; a sub-range with no step adds its
 * minimum and its maximum.
 */
public fun RateRange.admittedRates(): Set<Int> = when (this) {
    is RateRange.Unknown -> FALLBACK_PROBE_RATES.toSet()
    is RateRange.Ranges -> buildSet {
        for (sub in subRanges) {
            if (sub.minHz !in RATE_ADMISSION_HZ.first.toLong()..RATE_ADMISSION_HZ.last.toLong()) continue
            if (sub.maxHz !in RATE_ADMISSION_HZ.first.toLong()..RATE_ADMISSION_HZ.last.toLong()) continue
            if (sub.minHz > sub.maxHz) continue
            val min = sub.minHz.toInt()
            val max = sub.maxHz.toInt()
            if (sub.resHz in 1..Int.MAX_VALUE.toLong()) {
                var rate = min.toLong()
                var count = 0
                while (rate <= max && count < MAX_RATES_PER_SUB_RANGE) {
                    add(rate.toInt())
                    rate += sub.resHz
                    count++
                }
            } else {
                add(min)
                if (max != min) add(max)
            }
        }
    }
}

/**
 * Reads a UAC2 clock source's sampling frequency range with a Sampling Frequency Control RANGE
 * request (UAC2 §5.2.5.1.1 Clock Source Control, Table 5-7, four-byte RANGE parameter block).
 *
 * A complete answer is returned as read, whatever its sub-ranges hold; [RateRange.admittedRates]
 * is where rates are filtered and expanded.
 */
internal object RateRangeQuery {
    /** The Sampling Frequency Control selector. */
    private const val CS_SAM_FREQ_CONTROL = 0x01

    /** Most sub-ranges accepted; a larger count is a malformed answer. */
    private const val MAX_SUB_RANGES = 255

    /** The first request asks for this many bytes: the two-byte count plus one sub-range. */
    private const val PROBE_BYTES = 14

    internal fun query(session: PortSession, clockSourceId: Int, acInterface: Int): RateRange =
        session.bracket(
            acInterface,
            onClaimFailed = { RateRange.Unknown(it) },
        ) {
            val wValue = CS_SAM_FREQ_CONTROL shl 8
            val wIndex = (clockSourceId shl 8) or acInterface
            val probe = ByteArray(PROBE_BYTES)
            val probed = session.transfer(
                Requests.IN_INTERFACE, Requests.UAC2_RANGE, wValue, wIndex, probe, ConfiguratorDefaults.RANGE_TIMEOUT_MS,
            )
            session.log(UacLogger.INFO, "rate RANGE probe: clock=$clockSourceId result=$probed")
            if (probed < 2) return@bracket RateRange.Unknown(ControlOutcome.TransferFailed(probed))

            val count = probe.u16(0)
            if (count == 0 || count > MAX_SUB_RANGES) {
                return@bracket RateRange.Unknown(ControlOutcome.ResponseRejected(probed, "wNumSubRanges=$count"))
            }
            val fullSize = 2 + count * 12
            val buffer: ByteArray
            val received: Int
            if (probed >= fullSize) {
                buffer = probe
                received = probed
            } else {
                buffer = ByteArray(fullSize)
                received = session.transfer(
                    Requests.IN_INTERFACE, Requests.UAC2_RANGE, wValue, wIndex, buffer,
                    ConfiguratorDefaults.RANGE_TIMEOUT_MS,
                )
                session.log(UacLogger.INFO, "rate RANGE full: clock=$clockSourceId result=$received need=$fullSize")
            }
            if (received < fullSize) return@bracket RateRange.Unknown(ControlOutcome.TransferFailed(received))

            val ranges = (0 until count).map { i ->
                val base = 2 + i * 12
                RateSubRange(buffer.u32(base), buffer.u32(base + 4), buffer.u32(base + 8))
            }
            RateRange.Ranges(ranges)
        }

    private fun ByteArray.u16(offset: Int): Int = (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.u32(offset: Int): Long =
        u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)
}
