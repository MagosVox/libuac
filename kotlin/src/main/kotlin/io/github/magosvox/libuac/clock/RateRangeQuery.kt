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

/**
 * Reads a UAC2 clock source's sampling frequency range with a Sampling Frequency Control RANGE
 * request (UAC2 §5.2.5.1.1 Clock Source Control, Table 5-7, four-byte RANGE parameter block).
 *
 * The device's ranges are returned as they come: no rate is filtered, expanded or substituted.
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
            // A sub-range whose minimum is above its maximum, or whose maximum is 0 Hz, is not a
            // range of rates; the whole answer is refused rather than trimmed.
            ranges.firstOrNull { it.minHz > it.maxHz || it.maxHz == 0L }?.let {
                return@bracket RateRange.Unknown(ControlOutcome.ResponseRejected(received, "implausible sub-range $it"))
            }
            RateRange.Ranges(ranges)
        }

    private fun ByteArray.u16(offset: Int): Int = (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.u32(offset: Int): Long =
        u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)
}
