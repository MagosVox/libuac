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
     * [present] is the descriptor's declaration of the control; when false nothing is sent.
     *
     * Each read is its own claim bracket; the pause between reads is taken outside the lock. A
     * failed claim on the first read gives [ClockValidPollResult.UNSUPPORTED]; on a later read it
     * counts as no answer. A real answer outranks a stall or an empty one in the final result.
     */
    fun pollValid(session: PortSession, present: Boolean, clockSourceId: Int, acInterface: Int): ClockValidPollResult {
        if (!present) return ClockValidPollResult.UNSUPPORTED
        var sawLocked = false
        var sawNotLocked = false
        val start = session.clock.nowMs()
        // The time budget is the real bound; the iteration cap only guards a clock that never advances.
        val maxIterations =
            (ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS / ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS).toInt() * 4
        var iterations = 0
        while (session.clock.nowMs() - start < ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS && iterations < maxIterations) {
            val data = ByteArray(1)
            val outcome = session.bracket(acInterface, onClaimFailed = { it }) {
                val result = session.transfer(
                    Requests.IN_INTERFACE, Requests.UAC2_CUR, CS_CLOCK_VALID_CONTROL shl 8,
                    index(clockSourceId, acInterface), data, ConfiguratorDefaults.CLOCK_VALID_TIMEOUT_MS,
                )
                if (result >= 1) ControlOutcome.Answered(data[0].toInt() and 0x01, result) else ControlOutcome.TransferFailed(result)
            }
            if (outcome is ControlOutcome.ClaimFailed && iterations == 0) return ClockValidPollResult.UNSUPPORTED
            if (outcome is ControlOutcome.Answered) {
                if (outcome.value == 1) sawLocked = true else sawNotLocked = true
            }
            if (sawLocked) break
            session.sleeper.sleepMs(ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS)
            iterations++
        }
        return when {
            sawLocked -> ClockValidPollResult.VALID
            sawNotLocked -> ClockValidPollResult.NOT_VALID
            else -> ClockValidPollResult.TIMED_OUT_UNKNOWN
        }
    }
}

/** Result of [ClockSelectorControl.apply]: how many selector requests were sent and what stopped them. */
internal data class SelectorApplyResult(
    val issued: Int,
    /** The failure that stopped the sequence, or null when every request succeeded. */
    val failure: ControlOutcome.Failure?,
) {
    /** True when nothing failed (also true when there was nothing to send). */
    val ok: Boolean get() = failure == null
}

/**
 * Clock Selector Control (UAC2 §5.2.5.2.1; one-byte CUR parameter block, Table 5-2). The
 * selected input pin is 1-based. The Linux driver reads the active pin first and writes only a
 * writable selector (`sound/usb/clock.c` lines 326-420).
 */
internal object ClockSelectorControl {
    private const val CS_CLOCK_SELECTOR_CONTROL = 0x01

    /** GET_CUR of the selected pin of [selectorId]. */
    fun read(session: PortSession, selectorId: Int, acInterface: Int): ControlOutcome<Int> =
        session.bracket(acInterface, onClaimFailed = { it }) {
            val data = ByteArray(1)
            val result = session.transfer(
                Requests.IN_INTERFACE, Requests.UAC2_CUR, CS_CLOCK_SELECTOR_CONTROL shl 8,
                ClockSourceControl.index(selectorId, acInterface), data, ConfiguratorDefaults.SELECTOR_TIMEOUT_MS,
            )
            session.log(UacLogger.INFO, "GET_CUR selector $selectorId result=$result")
            if (result < 1) ControlOutcome.TransferFailed(result) else ControlOutcome.Answered(data[0].toInt() and 0xFF, result)
        }

    /** SET_CUR of one selector pin. */
    fun write(session: PortSession, control: SelectorControl, acInterface: Int): ControlOutcome<Unit> =
        session.bracket(acInterface, onClaimFailed = { it }) {
            val result = session.transfer(
                Requests.OUT_INTERFACE, Requests.SET_CUR, CS_CLOCK_SELECTOR_CONTROL shl 8,
                ClockSourceControl.index(control.selectorEntityId, acInterface),
                byteArrayOf(control.chosenSourceIndex.toByte()), ConfiguratorDefaults.SELECTOR_TIMEOUT_MS,
            )
            session.log(
                UacLogger.INFO,
                "SET_CUR selector ${control.selectorEntityId} pin ${control.chosenSourceIndex} result=$result",
            )
            if (result >= 0) ControlOutcome.Answered(Unit, result) else ControlOutcome.TransferFailed(result)
        }

    /**
     * Sends one SET_CUR per entry of [controls], in order. The first failure (including a failed
     * claim) stops the sequence; later entries are not sent.
     */
    fun apply(session: PortSession, controls: List<SelectorControl>, acInterface: Int): SelectorApplyResult {
        var issued = 0
        for (control in controls) {
            val outcome = write(session, control, acInterface)
            if (outcome is ControlOutcome.Failure) {
                if (outcome !is ControlOutcome.ClaimFailed) issued++
                session.log(UacLogger.WARN, "clock selector request failed: $outcome")
                return SelectorApplyResult(issued, outcome)
            }
            issued++
        }
        return SelectorApplyResult(issued, null)
    }
}
