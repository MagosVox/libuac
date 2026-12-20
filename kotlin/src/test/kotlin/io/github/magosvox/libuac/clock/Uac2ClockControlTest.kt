// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Transfer
import io.github.magosvox.libuac.support.reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Clock Valid poll and the Clock Source and Clock Selector requests, through a scripted port.
 * Request layouts: USB Audio 2.0 §5.2.1 (wIndex = entity in the high byte, interface in the low
 * byte), Table 5-2 and Table 5-4 (parameter blocks), Table 5-6 (4-byte CUR) and Table 5-7 (4-byte
 * RANGE); control selectors from §A.17.1 and §A.17.2 (sampling frequency 1, clock valid 2).
 */
class Uac2ClockControlTest {

    private class Answer(val result: Int, val bValid: Int)

    private val stall = Answer(-1, 0)
    private val notLocked = Answer(1, 0)
    private val locked = Answer(1, 1)
    private val empty = Answer(0, 0)

    /** Cap on iterations at the defaults: budget / interval. */
    private val pollsInBudget = (ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS / ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS).toInt()

    private fun scripted(vararg script: Answer, advance: Long = 0L): FakePort {
        var step = 0
        return FakePort(transferAdvancesClockBy = advance, responder = { _, buffer ->
            val answer = script.getOrElse(step) { script.last() }
            step++
            if (answer.result >= 1) buffer!![0] = answer.bValid.toByte()
            answer.result
        })
    }

    private fun poll(port: FakePort, present: Boolean = true, clock: Int = 5, ac: Int = 2) =
        ClockSourceControl.pollValid(port.session(), present, clock, ac)

    // ---- the truth table ----

    @Test
    fun `a stall then locked polls through the stall to VALID`() {
        val port = scripted(stall, locked)
        assertEquals(ClockValidPollResult.VALID, poll(port))
        assertEquals(2, port.transfers.size)
        assertEquals(listOf(25L), port.time.sleeps)
    }

    @Test
    fun `stall throughout is TIMED_OUT_UNKNOWN after the whole budget`() {
        val port = scripted(stall)
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, poll(port))
        assertEquals(pollsInBudget, port.transfers.size)
        assertEquals(pollsInBudget, port.time.sleeps.size)
        assertEquals(List(pollsInBudget) { 2 }, port.releases)
    }

    @Test
    fun `a clean not-locked answer throughout is NOT_VALID`() {
        val port = scripted(notLocked)
        assertEquals(ClockValidPollResult.NOT_VALID, poll(port))
        assertEquals(pollsInBudget, port.transfers.size)
    }

    @Test
    fun `not locked then locked is VALID`() {
        val port = scripted(notLocked, locked)
        assertEquals(ClockValidPollResult.VALID, poll(port))
        assertEquals(2, port.transfers.size)
    }

    @Test
    fun `a zero-length answer throughout is uninformative, never a stall label`() {
        val port = scripted(empty)
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, poll(port))
        assertEquals(pollsInBudget, port.transfers.size)
    }

    @Test
    fun `a real not-locked answer outranks stalls and empty answers`() {
        val port = scripted(stall, notLocked, stall, empty, stall)
        assertEquals(ClockValidPollResult.NOT_VALID, poll(port))
    }

    @Test
    fun `only bit 0 of bValid counts as locked`() {
        val port = scripted(Answer(1, 0xFE))
        assertEquals(ClockValidPollResult.NOT_VALID, poll(port))
    }

    // ---- entry gate and claim ----

    @Test
    fun `an undeclared control is UNSUPPORTED at zero cost`() {
        val port = scripted(locked)
        assertEquals(ClockValidPollResult.UNSUPPORTED, poll(port, present = false))
        assertTrue(port.events.isEmpty())
    }

    @Test
    fun `a failed claim is UNSUPPORTED with no transfer and no release`() {
        val port = scripted(locked)
        port.claimResult = false
        assertEquals(ClockValidPollResult.UNSUPPORTED, poll(port))
        assertTrue(port.transfers.isEmpty())
        assertTrue(port.releases.isEmpty())
        assertEquals(listOf(2 to true), port.claims)
    }

    @Test
    fun `each poll read is its own forced claim bracket and the pause falls between brackets`() {
        val port = scripted(stall, stall, locked)
        poll(port, ac = 3)
        assertEquals(List(3) { 3 to true }, port.claims)
        assertEquals(List(3) { 3 }, port.releases)
        val events = port.events
        assertEquals("release(3)", events[events.indexOf("sleep(25)") - 1])
    }

    // ---- wall-clock bound ----

    @Test
    fun `a device that blocks on every transfer is bounded by elapsed time, not by a count`() {
        val port = scripted(stall, advance = 250L)
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, poll(port))
        assertTrue("got ${port.transfers.size} transfers", port.transfers.size < pollsInBudget / 2)
    }

    @Test(timeout = 5000)
    fun `a clock that never advances ends the poll at the iteration cap`() {
        val port = scripted(stall)
        port.time.advanceOnSleep = false
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, poll(port))
        assertTrue(port.transfers.size <= pollsInBudget * 4)
    }

    // ---- request fidelity ----

    @Test
    fun `the poll's request is GET CUR of the Clock Valid control with a one byte buffer and 250 ms`() {
        val port = scripted(locked)
        poll(port, clock = 7, ac = 3)
        val t = port.transfers.single()
        assertEquals(listOf(0xA1, 0x01, 0x0200, (7 shl 8) or 3, 1, 250), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
    }

    @Test
    fun `wIndex packs the clock source in the high byte and the interface in the low byte`() {
        val port = scripted(locked)
        poll(port, clock = 0xAB, ac = 0x02)
        assertEquals(0xAB02, port.transfers.single().index)
    }

    // ---- sampling frequency ----

    @Test
    fun `setRate sends four little-endian bytes to the clock source`() {
        val port = FakePort(responder = { t, _ -> t.length })
        val outcome = ClockSourceControl.setRate(port.session(), clockSourceId = 5, acInterface = 2, rateHz = 48000)
        assertEquals(ControlOutcome.Answered(Unit, 4), outcome)
        val t = port.transfers.single()
        assertEquals(listOf(0x21, 0x01, 0x0100, (5 shl 8) or 2, 4, 1000), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(listOf(0x80, 0xBB, 0x00, 0x00), t.data)
        assertEquals(listOf(2 to true), port.claims)
        assertEquals(listOf(2), port.releases)
    }

    @Test
    fun `setRate encodes the high rates across all four bytes`() {
        for ((rate, bytes) in mapOf(
            44100 to listOf(0x44, 0xAC, 0x00, 0x00),
            192000 to listOf(0x00, 0xEE, 0x02, 0x00),
            768000 to listOf(0x00, 0xB8, 0x0B, 0x00),
            1536000 to listOf(0x00, 0x70, 0x17, 0x00),
        )) {
            val port = FakePort(responder = { t, _ -> t.length })
            ClockSourceControl.setRate(port.session(), 5, 2, rate)
            assertEquals("rate $rate", bytes, port.transfers.single().data)
        }
    }

    @Test
    fun `setRate reports a failed transfer with the port's result and a failed claim as CLAIM_FAILED`() {
        val stalled = FakePort(responder = { _, _ -> -9 })
        assertEquals(ControlOutcome.TransferFailed(-9), ClockSourceControl.setRate(stalled.session(), 5, 2, 48000))
        val unclaimed = FakePort(claimResult = false)
        assertEquals(
            ControlOutcome.ClaimFailed(2),
            ClockSourceControl.setRate(unclaimed.session(), 5, 2, 48000),
        )
        assertTrue(unclaimed.transfers.isEmpty())
    }

    @Test
    fun `readRate decodes four little-endian bytes`() {
        for ((bytes, hz) in listOf(
            intArrayOf(0x80, 0xBB, 0x00, 0x00) to 48000,
            intArrayOf(0x44, 0xAC, 0x00, 0x00) to 44100,
            intArrayOf(0x00, 0xEE, 0x02, 0x00) to 192000,
            intArrayOf(0x00, 0xB8, 0x0B, 0x00) to 768000,
            intArrayOf(0x00, 0x70, 0x17, 0x00) to 1536000,
            intArrayOf(0x00, 0x00, 0x00, 0x00) to 0,
            intArrayOf(0xFF, 0xFF, 0xFF, 0xFF) to -1,
        )) {
            val port = FakePort(responder = { _, buffer -> reply(buffer, *bytes) })
            assertEquals("$hz Hz", ControlOutcome.Answered(hz, 4), ClockSourceControl.readRate(port.session(), 5, 2))
            val t = port.transfers.single()
            assertEquals(listOf(0xA1, 0x01, 0x0100, (5 shl 8) or 2, 4, 250), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        }
    }

    @Test
    fun `readRate treats fewer than four bytes as a failed transfer`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 0x80, 0xBB) })
        assertEquals(ControlOutcome.TransferFailed(2), ClockSourceControl.readRate(port.session(), 5, 2))
    }

    // ---- selectors ----

    @Test
    fun `selector requests go out in order, each in its own forced bracket`() {
        val port = FakePort(responder = { t, _ -> t.length })
        val result = ClockSelectorControl.apply(port.session(), listOf(SelectorControl(12, 2), SelectorControl(13, 1)), acInterface = 2)
        assertEquals(SelectorApplyResult(2, null), result)
        assertTrue(result.ok)
        assertEquals(listOf(2 to true, 2 to true), port.claims)
        assertEquals(listOf(2, 2), port.releases)
        val sent: List<Transfer> = port.transfers
        assertEquals(listOf(0x21, 0x21), sent.map { it.requestType })
        assertEquals(listOf((12 shl 8) or 2, (13 shl 8) or 2), sent.map { it.index })
        assertEquals(listOf(listOf(2), listOf(1)), sent.map { it.data })
        assertEquals(listOf(0x0100, 0x0100), sent.map { it.value })
    }

    @Test
    fun `the first failed selector request stops the sequence`() {
        val port = FakePort(responder = { _, _ -> -1 })
        val result = ClockSelectorControl.apply(port.session(), listOf(SelectorControl(12, 2), SelectorControl(13, 1)), 2)
        assertEquals(SelectorApplyResult(issued = 1, failure = ControlOutcome.TransferFailed(-1)), result)
        assertEquals(1, port.transfers.size)
        assertEquals(listOf(2), port.releases)
    }

    @Test
    fun `selector read is GET_CUR of selector control 1 with one byte`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 2) })
        assertEquals(ControlOutcome.Answered(2, 1), ClockSelectorControl.read(port.session(), 12, 2))
        val t = port.transfers.single()
        assertEquals(listOf(0xA1, 0x01, 0x0100, (12 shl 8) or 2, 1, 1000), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(ControlOutcome.TransferFailed(-1), ClockSelectorControl.read(FakePort().session(), 12, 2))
        assertEquals(ControlOutcome.TransferFailed(0), ClockSelectorControl.read(FakePort(responder = { _, _ -> 0 }).session(), 12, 2))
    }

    @Test
    fun `no selectors means no claim at all`() {
        val port = FakePort()
        assertEquals(SelectorApplyResult(0, null), ClockSelectorControl.apply(port.session(), emptyList(), 2))
        assertTrue(port.events.isEmpty())
    }

    @Test
    fun `a failed claim sends no selector request and is not ok`() {
        val port = FakePort(claimResult = false)
        val result = ClockSelectorControl.apply(port.session(), listOf(SelectorControl(12, 1)), 2)
        assertEquals(SelectorApplyResult(0, ControlOutcome.ClaimFailed(2)), result)
        assertFalse(result.ok)
        assertTrue(port.transfers.isEmpty())
    }
}
