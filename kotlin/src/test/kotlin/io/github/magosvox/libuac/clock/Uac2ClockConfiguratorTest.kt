// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Functions
import io.github.magosvox.libuac.support.Transfer
import io.github.magosvox.libuac.support.Uac2Device
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Uac2ClockConfigurator.configurePreOpen]: the sequence that runs before the caller selects the
 * streaming alt (wire invariant W1). Each request is its own bracket on the Audio Control
 * interface (interface 0 here); the streaming interface (1) is never touched. A refusal comes
 * back as a [RateVerdict] in the outcome; nothing is thrown.
 */
class Uac2ClockConfiguratorTest {

    private val ac = 0
    private val function: AudioFunction = Functions.parse(Functions.uac2())

    private fun run(
        device: Uac2Device = Uac2Device(),
        function: AudioFunction = this.function,
        settleMs: Long = 50L,
        rate: Int = 48_000,
    ): Triple<FakePort, Uac2ClockOutcome, Uac2Device> {
        val port = device.port()
        val outcome = Uac2ClockConfigurator.configurePreOpen(port.session(), Uac2ClockPlan(function, 1, rate), settleMs)
        return Triple(port, outcome, device)
    }

    private fun kinds(port: FakePort): List<String> = port.transfers.map { t: Transfer ->
        val entity = t.index shr 8
        when {
            t.requestType == 0xA1 && t.request == 0x02 -> "range"
            t.requestType == 0xA1 && t.value == 0x0200 -> "poll"
            t.requestType == 0xA1 && entity == Functions.SELECTOR -> "selectorRead"
            t.requestType == 0xA1 -> "rateRead"
            entity == Functions.SELECTOR -> "selectorWrite"
            else -> "rateWrite"
        }
    }

    // ---- order (W1) ----

    @Test
    fun `range, baseline, rate SET_CUR, settle, readback and the validity poll run in that order`() {
        val (port, outcome, device) = run(Uac2Device(readbacks = listOf(44_100, 48_000)), Functions.parse(Functions.uac2(selector = false)))
        assertEquals(listOf("range", "rateRead", "rateWrite", "rateRead", "poll"), kinds(port))
        val events = port.events
        val sleepAt = events.indexOf("sleep(50)")
        assertTrue(sleepAt > events.indexOfFirst { it.startsWith("xfer(0x21,0x1,0x100,0xa00") })
        assertTrue(sleepAt < events.indexOfLast { it.startsWith("xfer(0xa1,0x1,0x100,0xa00") })
        assertTrue(outcome.readyToOpen)
        assertEquals(10, outcome.clockSourceId)
        assertEquals(RateRange.Ranges(listOf(RateSubRange(44_100, 192_000, 0))), outcome.rateRange)
        assertEquals(44_100, outcome.baselineRateHz)
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertEquals(48_000, outcome.readbackRateHz)
        assertEquals(ClockValidPollResult.VALID, outcome.clockValidPoll)
        assertEquals(4, outcome.resultCode)
        assertEquals(listOf(10 to 48_000), device.rateWrites)
        assertEquals(0, outcome.selectorRequestsIssued)
    }

    @Test
    fun `only the Audio Control interface is claimed, always with force, and every claim is released`() {
        val (port, _, _) = run(Uac2Device(activePin = 2))
        assertTrue(port.claims.isNotEmpty())
        assertTrue(port.claims.all { it == ac to true })
        assertEquals(port.claims.size, port.releases.size)
        assertTrue(port.releases.all { it == ac })
    }

    @Test
    fun `the settle pause is taken between brackets, never while an interface is held`() {
        val (port, _, _) = run()
        val events = port.events
        val sleepAt = events.indexOf("sleep(50)")
        assertEquals(events.take(sleepAt).count { it.startsWith("claim") }, events.take(sleepAt).count { it.startsWith("release") })
    }

    // ---- selector: follow versus write ----

    @Test
    fun `a writable selector whose active pin differs is written to the resolved pin before the rate`() {
        val (port, outcome, device) = run(Uac2Device(activePin = 2))
        assertEquals(listOf("selectorRead", "selectorWrite", "range", "rateRead", "rateWrite", "rateRead", "poll"), kinds(port))
        assertEquals(listOf(1), device.selectorWrites)
        assertEquals(1, outcome.selectorRequestsIssued)
        assertEquals(0, outcome.selectorRequestsFailed)
        assertEquals(10, outcome.clockSourceId)
        assertEquals(listOf(10 to 48_000), device.rateWrites)
    }

    @Test
    fun `a writable selector already on the resolved pin is read and not written`() {
        val (port, outcome, device) = run(Uac2Device(activePin = 1))
        assertEquals("selectorRead", kinds(port).first())
        assertFalse(kinds(port).contains("selectorWrite"))
        assertEquals(0, outcome.selectorRequestsIssued)
        assertTrue(device.selectorWrites.isEmpty())
    }

    @Test
    fun `a read-only selector is followed, and the rate goes to the active source`() {
        val readOnly = Functions.parse(Functions.uac2(selectorProgrammable = false))
        val (port, outcome, device) = run(Uac2Device(activePin = 2), readOnly)
        assertFalse(kinds(port).contains("selectorWrite"))
        assertEquals(11, outcome.clockSourceId)
        assertEquals(listOf(11 to 48_000), device.rateWrites)
        assertTrue(device.rateReads.all { it == 11 })
        assertTrue(port.transfers.last().index shr 8 == 11)
    }

    @Test
    fun `a failed selector write is counted and the active pin is followed`() {
        val (_, outcome, device) = run(Uac2Device(activePin = 2, selectorWriteResult = -1))
        assertEquals(1, outcome.selectorRequestsIssued)
        assertEquals(1, outcome.selectorRequestsFailed)
        assertEquals(11, outcome.clockSourceId)
        assertEquals(listOf(11 to 48_000), device.rateWrites)
    }

    @Test
    fun `a read-only selector that cannot be read falls back to the resolved pin`() {
        val readOnly = Functions.parse(Functions.uac2(selectorProgrammable = false))
        val (_, outcome, _) = run(Uac2Device(selectorReadStalls = true), readOnly)
        assertEquals(10, outcome.clockSourceId)
    }

    // ---- rate SET_CUR failure ----

    @Test
    fun `a failed rate SET_CUR with a known range is tolerated and skips readback and poll`() {
        val (port, outcome, _) = run(Uac2Device(setRateResult = -1), Functions.parse(Functions.uac2(selector = false)))
        assertEquals(listOf("range", "rateRead", "rateWrite"), kinds(port))
        assertEquals(-1, outcome.resultCode)
        assertEquals(RateVerdict.UnverifiedAccept, outcome.verdict)
        assertNull(outcome.readbackRateHz)
        assertNull(outcome.clockValidPoll)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a failed SET_CUR with an unknown range and a changed rate is refused in the outcome, not thrown`() {
        val (port, outcome, _) = run(Uac2Device(ranges = null, setRateResult = -1, readbacks = listOf(44_100)), Functions.parse(Functions.uac2(selector = false)))
        assertFalse(outcome.readyToOpen)
        assertEquals(RateVerdict.Refused(RefusalKind.TRANSFER_REFUSED, null), outcome.verdict)
        assertTrue(outcome.rateRange is RateRange.Unknown)
        assertFalse(port.events.any { it.startsWith("sleep") })
        assertFalse(kinds(port).contains("poll"))
    }

    @Test
    fun `a failed SET_CUR with an unknown range and an unknown baseline is refused`() {
        val (_, outcome, _) = run(Uac2Device(ranges = null, setRateResult = -1, readbacks = listOf(null)), Functions.parse(Functions.uac2(selector = false)))
        assertFalse(outcome.readyToOpen)
        assertEquals(RateVerdict.Refused(RefusalKind.TRANSFER_REFUSED, null), outcome.verdict)
    }

    @Test
    fun `a failed SET_CUR with an unknown range is tolerated when the clock already runs at the rate`() {
        val (_, outcome, _) = run(Uac2Device(ranges = null, setRateResult = -1, readbacks = listOf(48_000)), Functions.parse(Functions.uac2(selector = false)))
        assertTrue(outcome.readyToOpen)
        assertEquals(RateVerdict.UnverifiedAccept, outcome.verdict)
    }

    @Test
    fun `the unverified-stall rule is a truth table`() {
        val rule = Uac2ClockConfigurator::refuseUnverifiedStall
        assertTrue(rule(false, false, -1, 48_000, 44_100))
        assertTrue(rule(false, false, -1, 48_000, null))
        assertFalse(rule(true, false, -1, 48_000, 44_100))
        assertFalse(rule(false, true, 4, 48_000, 44_100))
        assertFalse(rule(false, false, -1, 48_000, 48_000))
        assertFalse(rule(false, false, 0, 48_000, 44_100))
    }

    // ---- readback: re-read before refusal ----

    @Test
    fun `a first readback that differs is re-read, and a device that settles is verified`() {
        // baseline 44100, first readback 44100 (not yet committed), then 48000 twice
        val device = Uac2Device(readbacks = listOf(44_100, 44_100, 48_000, 48_000))
        val (port, outcome, _) = run(device, Functions.parse(Functions.uac2(selector = false)))
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertTrue(outcome.readyToOpen)
        assertEquals(48_000, outcome.readbackRateHz)
        assertEquals(4, device.rateReads.size)
        assertTrue(port.events.count { it == "sleep(25)" } >= 2)
        assertEquals(ClockValidPollResult.VALID, outcome.clockValidPoll)
    }

    @Test
    fun `a device stuck on another rate is refused only after the read series`() {
        val device = Uac2Device(readbacks = listOf(44_100))
        val (port, outcome, _) = run(device, Functions.parse(Functions.uac2(selector = false)))
        assertEquals(RateVerdict.Refused(RefusalKind.REPORTED_DIFFERENT_RATE, 44_100), outcome.verdict)
        assertFalse(outcome.readyToOpen)
        assertTrue("re-read before refusing, got ${device.rateReads.size}", device.rateReads.size > 3)
        assertNull(outcome.clockValidPoll)
        assertFalse(kinds(port).contains("poll"))
    }

    @Test
    fun `a first readback that matches is verified without a re-read`() {
        val device = Uac2Device(readbacks = listOf(44_100, 48_000))
        run(device, Functions.parse(Functions.uac2(selector = false)))
        assertEquals(2, device.rateReads.size)
    }

    @Test
    fun `an implausible, zero or failed readback is an absence`() {
        for (readback in listOf(8_000_000, 0, -1, null)) {
            val (_, outcome, _) = run(Uac2Device(readbacks = listOf(44_100, readback)), Functions.parse(Functions.uac2(selector = false)))
            assertNull("readback $readback", outcome.readbackRateHz)
            assertEquals(RateVerdict.UnverifiedAccept, outcome.verdict)
            assertTrue(outcome.readyToOpen)
        }
    }

    // ---- validity poll and readiness ----

    @Test
    fun `a clock that never reports lock is not ready to open`() {
        val (_, outcome, _) = run(Uac2Device(valid = 0), Functions.parse(Functions.uac2(selector = false)))
        assertEquals(ClockValidPollResult.NOT_VALID, outcome.clockValidPoll)
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertFalse(outcome.readyToOpen)
    }

    @Test
    fun `a stalled poll is TIMED_OUT_UNKNOWN and not ready to open`() {
        val (_, outcome, _) = run(Uac2Device(valid = null), Functions.parse(Functions.uac2(selector = false)))
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, outcome.clockValidPoll)
        assertFalse(outcome.readyToOpen)
    }

    @Test
    fun `an undeclared Clock Validity control skips the poll and is ready`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(),
            Desc.clockSource(10, 0x03, 0x03), Desc.inputTerminal2(1, clock = 10),
            Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
        )
        val (port, outcome, _) = run(function = Functions.parse(raw))
        assertEquals(ClockValidPollResult.UNSUPPORTED, outcome.clockValidPoll)
        assertFalse(kinds(port).contains("poll"))
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a settle of zero takes no pause`() {
        val (port, _, _) = run(settleMs = 0L, function = Functions.parse(Functions.uac2(selector = false)))
        assertFalse(port.events.any { it == "sleep(0)" })
    }

    @Test
    fun `the library constants are the stated spec and mainline defaults`() {
        assertEquals(50L, ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS)
        assertEquals(500L, ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS)
        assertEquals(25L, ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS)
        assertEquals(500L, ConfiguratorDefaults.READ_SERIES_BUDGET_MS)
        assertEquals(25L, ConfiguratorDefaults.READ_SERIES_INTERVAL_MS)
        assertEquals(1000, ConfiguratorDefaults.UAC1_TRANSFER_TIMEOUT_MS)
    }
}
