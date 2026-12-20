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

/** The outcome of the Clock Valid poll. */
public enum class ClockValidPollResult {
    /** The device reported the clock locked. */
    VALID,

    /** The device answered that the clock is not locked. */
    NOT_VALID,

    /** The control is not declared, or the Audio Control interface could not be claimed. */
    UNSUPPORTED,

    /** The control is declared but no usable answer came within the budget. */
    TIMED_OUT_UNKNOWN,
}

/**
 * Clock Source requests of UAC2 §5.2.5.1 (Sampling Frequency Control §5.2.5.1.1, Clock Validity
 * Control §5.2.5.1.2). Each call claims the Audio Control interface, sends, and releases, under
 * the port lock.
 *
 * Every request addresses the entity in the high byte of `wIndex` and the Audio Control
 * interface in the low byte (UAC2 §5.2.1, "Request Layout").
 */
internal object ClockSourceControl {
    private const val CS_SAM_FREQ_CONTROL = 0x01
    private const val CS_CLOCK_VALID_CONTROL = 0x02

    fun index(entityId: Int, acInterface: Int): Int = (entityId shl 8) or (acInterface and 0xFF)

    /** SET_CUR of the sampling frequency: four bytes, little endian. */
    fun setRate(session: PortSession, clockSourceId: Int, acInterface: Int, rateHz: Int): ControlOutcome<Unit> =
        session.bracket(acInterface, onClaimFailed = { it }) {
            val data = byteArrayOf(
                (rateHz and 0xFF).toByte(),
                ((rateHz shr 8) and 0xFF).toByte(),
                ((rateHz shr 16) and 0xFF).toByte(),
                ((rateHz shr 24) and 0xFF).toByte(),
            )
            val result = session.transfer(
                Requests.OUT_INTERFACE, Requests.SET_CUR, CS_SAM_FREQ_CONTROL shl 8,
                index(clockSourceId, acInterface), data, ConfiguratorDefaults.SET_CUR_TIMEOUT_MS,
            )
            session.log(UacLogger.INFO, "SET_CUR rate $rateHz Hz clock=$clockSourceId result=$result")
            if (result >= 0) ControlOutcome.Answered(Unit, result) else ControlOutcome.TransferFailed(result)
        }

    /**
     * GET_CUR of the sampling frequency. The four bytes are read as a signed little-endian value;
     * a zero or negative reading is data, not an error, and callers decide what it means (see
     * [ConfiguratorDefaults.READBACK_CEILING_HZ]).
     */
    fun readRate(session: PortSession, clockSourceId: Int, acInterface: Int): ControlOutcome<Int> =
        session.bracket(acInterface, onClaimFailed = { it }) {
            val data = ByteArray(4)
            val result = session.transfer(
                Requests.IN_INTERFACE, Requests.UAC2_CUR, CS_SAM_FREQ_CONTROL shl 8,
                index(clockSourceId, acInterface), data, ConfiguratorDefaults.READBACK_TIMEOUT_MS,
            )
            session.log(UacLogger.INFO, "GET_CUR rate clock=$clockSourceId result=$result")
            if (result < 4) ControlOutcome.TransferFailed(result) else ControlOutcome.Answered(decodeRate(data), result)
        }

    fun decodeRate(data: ByteArray): Int =
        (data[0].toInt() and 0xFF) or
            ((data[1].toInt() and 0xFF) shl 8) or
            ((data[2].toInt() and 0xFF) shl 16) or
            ((data[3].toInt() and 0xFF) shl 24)

    /**
     * Polls the Clock Valid Control (selector 0x02, one byte, bit 0 = valid; UAC2 Layout 1) until
     * the clock reports locked or [ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS] has passed.
     * [present] is the descriptor's declaration of the control; when false nothing is claimed or sent.
     *
     * One claim of the Audio Control interface covers the whole poll, pauses included, and the port
     * lock is held throughout; the interface is released at the end whatever happens. A failed claim
     * gives [ClockValidPollResult.UNSUPPORTED]. A transfer of 1 or more bytes is an answer (bit 0
     * decides); a negative result is a stall and an empty one is no information; both are polled
     * through. A real answer outranks stalls and empty answers in the final result.
     */
    fun pollValid(session: PortSession, present: Boolean, clockSourceId: Int, acInterface: Int): ClockValidPollResult {
        if (!present) return ClockValidPollResult.UNSUPPORTED
        return session.bracket(acInterface, onClaimFailed = { ClockValidPollResult.UNSUPPORTED }) {
            var sawLocked = false
            var sawNotLocked = false
            val start = session.clock.nowMs()
            // The time budget is the real bound; the iteration cap only guards a clock that never advances.
            val maxIterations =
                (ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS / ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS).toInt() * 4
            var iterations = 0
            val data = ByteArray(1)
            while (session.clock.nowMs() - start < ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS && iterations < maxIterations) {
                val result = session.transfer(
                    Requests.IN_INTERFACE, Requests.UAC2_CUR, CS_CLOCK_VALID_CONTROL shl 8,
                    index(clockSourceId, acInterface), data, ConfiguratorDefaults.CLOCK_VALID_TIMEOUT_MS,
                )
                if (result >= 1) {
                    if ((data[0].toInt() and 0x01) == 1) sawLocked = true else sawNotLocked = true
                }
                if (sawLocked) break
                session.sleeper.sleepMs(ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS)
                iterations++
            }
            when {
                sawLocked -> ClockValidPollResult.VALID
                sawNotLocked -> ClockValidPollResult.NOT_VALID
                else -> ClockValidPollResult.TIMED_OUT_UNKNOWN
            }
        }
    }
}

/**
 * Result of [ClockSelectorControl.apply]: how many selector requests were sent, how many of them
 * the device refused, and whether the whole sequence went through.
 */
internal data class SelectorApplyResult(val issued: Int, val failed: Int, val ok: Boolean)

/**
 * Clock Selector Control (UAC2 §5.2.5.2.1; one-byte CUR parameter block, Table 5-2). The
 * selected input pin is 1-based.
 */
internal object ClockSelectorControl {
    private const val CS_CLOCK_SELECTOR_CONTROL = 0x01

    /**
     * Sends one SET_CUR per entry of [controls], in order, under one claim of the Audio Control
     * interface. A request is counted as issued before its result is checked; the first failure
     * stops the sequence and later entries are not sent. A failed claim sends nothing and counts
     * nothing. An empty list sends nothing and is ok.
     */
    fun apply(session: PortSession, controls: List<SelectorControl>, acInterface: Int): SelectorApplyResult {
        if (controls.isEmpty()) return SelectorApplyResult(0, 0, true)
        return session.bracket(acInterface, onClaimFailed = { SelectorApplyResult(0, 0, false) }) {
            var issued = 0
            for (control in controls) {
                val result = session.transfer(
                    Requests.OUT_INTERFACE, Requests.SET_CUR, CS_CLOCK_SELECTOR_CONTROL shl 8,
                    ClockSourceControl.index(control.selectorEntityId, acInterface),
                    byteArrayOf(control.chosenSourceIndex.toByte()), ConfiguratorDefaults.SELECTOR_TIMEOUT_MS,
                )
                issued++
                session.log(
                    UacLogger.INFO,
                    "SET_CUR selector ${control.selectorEntityId} pin ${control.chosenSourceIndex} result=$result",
                )
                if (result < 0) return@bracket SelectorApplyResult(issued, 1, false)
            }
            SelectorApplyResult(issued, 0, true)
        }
    }
}
