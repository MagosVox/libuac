// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import io.github.magosvox.libuac.descriptor.FeatureUnit
import io.github.magosvox.libuac.descriptor.FeatureUnitControl
import io.github.magosvox.libuac.descriptor.UacVersion
import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.port.PortSession
import io.github.magosvox.libuac.port.Requests

/**
 * Feature Unit volume requests for one audio function. Every call blocks until the
 * transfer ends and runs in a claim bracket on the Audio Control interface, under the port lock
 * of the [PortSession]; [classify] holds one bracket across all the range queries of one unit. A
 * failed claim is reported as [ControlOutcome.ClaimFailed]. An answer shorter than the request
 * needs is a [ControlOutcome.TransferFailed].
 *
 * Request layout (USB Audio 1.0 §5.2.2.4, Tables 5-15 to 5-18; USB Audio 2.0 §5.2.5.7, §5.2.2):
 * `wValue` is the control selector in the high byte and the channel number in the low byte
 * (channel 0 is the master channel); `wIndex` is the Feature Unit id in the high byte and the
 * Audio Control interface number in the low byte.
 *
 * - UAC1 volume range: GET_MIN 0x82, GET_MAX 0x83, GET_RES 0x84, two bytes each (§5.2.2.4.3.2).
 *   Current value: SET_CUR 0x01.
 * - UAC2 volume range: one RANGE request (0x02) answered by a two-byte count followed by
 *   (min, max, res) triplets of two bytes each (Table 5-5, Layout 2); the first triplet is used.
 *   Current value: CUR 0x01.
 * - Volume: selector 2, two bytes, signed, 1/256 dB. The library neither reads the current volume
 *   nor reads or sets mute.
 *
 * @param acInterface the Audio Control interface number of the function that owns the unit
 */
public class VolumeController(
    private val session: PortSession,
    private val version: UacVersion,
    private val acInterface: Int,
) {
    /**
     * Decides what volume control [unit] offers and reads the range, all in one claim of the
     * Audio Control interface.
     *
     * The descriptor gives the channel model first. For [VolumeCapability.MASTER] the range of
     * channel 0 is queried. For per-channel units channels 1 and 2 are queried. Channel 1 decides:
     * when channel 2 fails, or the two ranges overlap by less than one coarsest step, channel 1's
     * range is used alone and the capability stays per-channel (the channel 2 outcome is logged);
     * otherwise the range is the intersection (highest minimum, lowest maximum, coarsest
     * resolution). When the unit declares both and the per-channel query fails, channel 0 is
     * tried; a unit that declares only per-channel controls and fails them is
     * [VolumeCapability.DEGENERATE]. The returned outcome is the one that decided the verdict.
     */
    public fun classify(unit: FeatureUnit): VolumeClassification {
        val declared = ChannelModel.of(unit).preRangeCapability()
        if (declared == VolumeCapability.ABSENT) return VolumeClassification(unit.id, declared, null, null)

        val outcome: ControlOutcome<VolumeRange> = session.bracket(acInterface, onClaimFailed = { it }) {
            when (declared) {
                VolumeCapability.MASTER -> queryRange(unit.id, 0)
                else -> {
                    val perChannel = queryPair(unit.id)
                    if (perChannel is ControlOutcome.Answered || declared != VolumeCapability.BOTH) {
                        perChannel
                    } else {
                        queryRange(unit.id, 0)
                    }
                }
            }
        }
        val range = (outcome as? ControlOutcome.Answered)?.value
        val capability = if (range == null) VolumeCapability.DEGENERATE else declared
        session.log(UacLogger.INFO, "volume unit ${unit.id}: $capability range=$range outcome=$outcome")
        return VolumeClassification(unit.id, capability, range, outcome)
    }

    private fun queryPair(unitId: Int): ControlOutcome<VolumeRange> {
        val left = queryRange(unitId, 1)
        if (left !is ControlOutcome.Answered) return left
        val right = queryRange(unitId, 2)
        if (right !is ControlOutcome.Answered) {
            session.log(UacLogger.WARN, "volume unit $unitId: channel 2 range unusable ($right); using channel 1")
            return left
        }
        val a = left.value
        val b = right.value
        val min = maxOf(a.usableMinDb, b.usableMinDb)
        val max = minOf(a.maxDb, b.maxDb)
        val res = maxOf(a.resDb, b.resDb)
        if (min >= max || max - min < res) {
            session.log(UacLogger.WARN, "volume unit $unitId: channel ranges overlap by less than one step; using channel 1")
            return left
        }
        return ControlOutcome.Answered(VolumeRange(min, max, res), left.bytesTransferred)
    }

    /** Reads and validates the volume range of one channel; the caller holds the claim. */
    private fun queryRange(unitId: Int, channel: Int): ControlOutcome<VolumeRange> =
        when (version) {
            UacVersion.UAC1 -> queryRangeUac1(unitId, channel)
            UacVersion.UAC2 -> queryRangeUac2(unitId, channel)
        }

    private fun queryRangeUac2(unitId: Int, channel: Int): ControlOutcome<VolumeRange> {
        val buffer = ByteArray(RANGE_BUFFER_BYTES)
        val result = session.transfer(
            Requests.IN_INTERFACE, Requests.UAC2_RANGE, valueFor(FeatureUnitControl.VOLUME, channel),
            indexFor(unitId), buffer, TIMEOUT_MS,
        )
        if (result < FIRST_TRIPLET_BYTES) return ControlOutcome.TransferFailed(result)
        val subRanges = buffer.u16(0)
        if (subRanges < 1) return ControlOutcome.ResponseRejected(result, "RANGE answer with $subRanges sub-ranges")
        return rangeOutcome(buffer.u16(2), buffer.u16(4), buffer.u16(6), result)
    }

    private fun queryRangeUac1(unitId: Int, channel: Int): ControlOutcome<VolumeRange> {
        val value = valueFor(FeatureUnitControl.VOLUME, channel)
        val index = indexFor(unitId)
        val words = IntArray(3)
        var total = 0
        // MIN, MAX, then RES. A short or failed answer to any of the three fails the whole read.
        for ((position, request) in listOf(Requests.UAC1_GET_MIN, Requests.UAC1_GET_MAX, Requests.UAC1_GET_RES).withIndex()) {
            val data = ByteArray(2)
            val result = session.transfer(Requests.IN_INTERFACE, request, value, index, data, TIMEOUT_MS)
            if (result < 2) return ControlOutcome.TransferFailed(result)
            words[position] = data.u16(0)
            total += result
        }
        return rangeOutcome(words[0], words[1], words[2], total)
    }

    private fun rangeOutcome(min: Int, max: Int, res: Int, bytes: Int): ControlOutcome<VolumeRange> {
        val range = VolumeRange.fromRaw(min, max, res)
            ?: return ControlOutcome.ResponseRejected(bytes, "unusable range min=$min max=$max res=$res")
        return ControlOutcome.Answered(range, bytes)
    }

    /**
     * SET_CUR of the volume of [channel]. [db] is clamped and snapped first ([VolumeRange.clampAndSnap]:
     * to [range], or to -60..0 dB unsnapped when [range] is null, and under [ceilingDb] when
     * given), so the request always lies inside what the device reported. The value sent is returned.
     */
    internal fun setVolumeDb(
        unitId: Int,
        channel: Int,
        db: Float,
        range: VolumeRange?,
        ceilingDb: Float? = null,
    ): ControlOutcome<Float> =
        session.bracket(acInterface, onClaimFailed = { it }) {
            val snapped = VolumeRange.clampAndSnap(db, range, ceilingDb)
            val data = VolumeRange.encodeQ78(snapped)
            val result = session.transfer(
                Requests.OUT_INTERFACE, Requests.SET_CUR, valueFor(FeatureUnitControl.VOLUME, channel), indexFor(unitId),
                data, TIMEOUT_MS,
            )
            session.log(UacLogger.INFO, "SET_CUR volume unit=$unitId ch=$channel $snapped dB result=$result")
            if (result >= 0) ControlOutcome.Answered(snapped, result) else ControlOutcome.TransferFailed(result)
        }

    /**
     * Sets the level of the unit by its [capability]. The level is clamped and snapped twice: once
     * on [db] alone, then again on each channel's value with its balance offset added:
     * - [VolumeCapability.MASTER]: channel 0 only, with [db]; balance does not apply.
     * - [VolumeCapability.PER_CHANNEL] and [VolumeCapability.BOTH]: channels 1 and 2 only, with
     *   [db] plus the channel's [balance] offset. A unit with both never has its master written.
     * - [VolumeCapability.DEGENERATE] and [VolumeCapability.ABSENT]: nothing is sent and the
     *   result counts as a success.
     *
     * Each value is clamped and snapped to [range] (to -60..0 dB when null) and under [ceilingDb]
     * ([VolumeRange.clampAndSnap]). Each channel is its own claim bracket; the left write, the
     * right write and nothing else run under one hold of the port lock. Feed the result to
     * [StallSuppressor.record].
     */
    public fun setLevel(
        unitId: Int,
        capability: VolumeCapability,
        db: Float,
        balance: VolumeBalance,
        range: VolumeRange?,
        ceilingDb: Float? = null,
    ): VolumeWrite = session.locked {
        fun write(channel: Int, level: Float): Boolean =
            setVolumeDb(unitId, channel, level, range, ceilingDb) is ControlOutcome.Answered
        val effective = VolumeRange.clampAndSnap(db, range, ceilingDb)
        when (capability) {
            VolumeCapability.MASTER -> VolumeWrite(null, null, write(0, effective))
            VolumeCapability.PER_CHANNEL, VolumeCapability.BOTH -> {
                val left = write(1, effective + balance.leftDb)
                val right = write(2, effective + balance.rightDb)
                VolumeWrite(left, right, left || right)
            }
            VolumeCapability.DEGENERATE, VolumeCapability.ABSENT -> VolumeWrite(null, null, true)
        }
    }

    private fun valueFor(control: FeatureUnitControl, channel: Int): Int = (control.selector shl 8) or (channel and 0xFF)

    private fun indexFor(unitId: Int): Int = (unitId shl 8) or (acInterface and 0xFF)

    private fun ByteArray.u16(offset: Int): Int = (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private companion object {
        const val TIMEOUT_MS = 250

        /** The RANGE request length: a two-byte count and room for four (min, max, res) triplets (2 + 6 * 4). */
        const val RANGE_BUFFER_BYTES = 26

        /** The count plus the first triplet. */
        const val FIRST_TRIPLET_BYTES = 8
    }
}

/** The per-channel offsets, in dB, added to the level of a unit with per-channel controls. */
public data class VolumeBalance(public val leftDb: Float = 0f, public val rightDb: Float = 0f)

/**
 * The outcome of [VolumeController.setLevel]. [left] and [right] say whether each per-channel
 * write was accepted, and are null when the unit was written on its master channel or not at all;
 * [any] is true when at least one write was accepted (or nothing was written).
 */
public data class VolumeWrite(
    public val left: Boolean?,
    public val right: Boolean?,
    public val any: Boolean,
)
