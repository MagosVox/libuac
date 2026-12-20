// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.diagnostics.ControlOutcome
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
 * streaming alt: the clock is set and checked first, and only then does the caller select the alt.
 * The sequence is selector SET_CUR requests in one bracket, the rate
 * SET_CUR, one settle pause, one readback, then the validity poll, which never gates readiness.
 * A refusal comes back as a [RateVerdict] in the outcome; nothing is thrown. The streaming
 * interface is never touched.
 */
class Uac2ClockConfiguratorTest {

    private val ac = 0
    private val function: AudioFunction = Functions.parse(Functions.uac2())
    private val noSelector: AudioFunction = Functions.parse(Functions.uac2(selector = false))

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

    // ---- order (clock before the alt is opened) and the brackets ----

    @Test
    fun `without a selector the order is rate SET_CUR, settle, one readback, then the poll`() {
        val (port, outcome, device) = run(Uac2Device(readbacks = listOf(48_000)), noSelector)
        assertEquals(listOf("rateWrite", "rateRead", "poll"), kinds(port))
        val events = port.events
        val sleepAt = events.indexOf("sleep(50)")
        assertTrue(sleepAt > events.indexOfFirst { it.startsWith("xfer(0x21,0x1,0x100,0xa00") })
        assertTrue(sleepAt < events.indexOfFirst { it.startsWith("xfer(0xa1,0x1,0x100,0xa00") })
        assertTrue(outcome.readyToOpen)
        assertEquals(10, outcome.clockSourceId)
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertEquals(48_000, outcome.readbackRateHz)
        assertEquals(ClockValidPollResult.VALID, outcome.clockValidPoll)
        assertEquals(4, outcome.resultCode)
        assertEquals(listOf(10 to 48_000), device.rateWrites)
        assertEquals(0, outcome.selectorRequestsIssued)
    }

    @Test
    fun `no RANGE request and no baseline read are issued before the rate SET_CUR`() {
        val (port, _, _) = run(Uac2Device(), function)
        assertFalse(kinds(port).contains("range"))
        assertEquals("selectorWrite", kinds(port).first())
        assertEquals(1, kinds(port).count { it == "rateRead" })
    }

    @Test
    fun `only the Audio Control interface is claimed, always with force, and every claim is released`() {
        val (port, _, _) = run()
        assertTrue(port.claims.isNotEmpty())
        assertTrue(port.claims.all { it == ac to true })
        assertEquals(port.claims.size, port.releases.size)
    }

    @Test
    fun `the settle pause is taken between brackets, never while an interface is held`() {
        val (port, _, _) = run(Uac2Device(readbacks = listOf(48_000)), noSelector)
        val events = port.events
        val sleepAt = events.indexOf("sleep(50)")
        assertEquals(events.take(sleepAt).count { it.startsWith("claim") }, events.take(sleepAt).count { it.startsWith("release") })
    }

    // ---- selector: SET_CUR of every selector on the first-pin path, one claim ----

    @Test
    fun `a selector is written to the first pin without a read, even when it is already active`() {
        for (active in listOf(1, 2)) {
            val (port, outcome, device) = run(Uac2Device(activePin = active))
            assertEquals(listOf("selectorWrite", "rateWrite", "rateRead", "poll"), kinds(port))
            assertEquals(listOf(1), device.selectorWrites)
            assertEquals(1, outcome.selectorRequestsIssued)
            assertEquals(0, outcome.selectorRequestsFailed)
            assertEquals(10, outcome.clockSourceId)
            assertEquals(listOf(10 to 48_000), device.rateWrites)
        }
    }

    @Test
    fun `the selector request is SET_CUR of the selector control with one data byte`() {
        val (port, _, _) = run()
        val t = port.transfers.first()
        assertEquals(listOf(0x21, 0x01, 0x0100, (Functions.SELECTOR shl 8) or ac, 1, 1000), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(listOf(1), t.data)
    }

    @Test
    fun `a read-only selector is written all the same, the rate goes to the first-pin source`() {
        val readOnly = Functions.parse(Functions.uac2(selectorProgrammable = false))
        val (port, outcome, device) = run(Uac2Device(activePin = 2), readOnly)
        assertEquals(listOf(1), device.selectorWrites)
        assertEquals(10, outcome.clockSourceId)
        assertEquals(listOf(10 to 48_000), device.rateWrites)
        assertTrue(port.transfers.filter { it.requestType == 0xA1 && it.value == 0x0100 }.all { it.index shr 8 == 10 })
    }

    @Test
    fun `the selector requests share one claim bracket and the rate request has its own`() {
        val (port, _, _) = run(Uac2Device(readbacks = listOf(48_000)))
        val events = port.events
        val firstRelease = events.indexOfFirst { it.startsWith("release") }
        assertEquals(1, events.take(firstRelease).count { it.startsWith("xfer") })
        assertEquals(listOf("claim", "xfer", "release"), events.take(3).map { it.substringBefore('(') })
        assertEquals(listOf("claim", "xfer", "release"), events.drop(3).take(3).map { it.substringBefore('(') })
    }

    @Test
    fun `a failed selector request is counted, stops the selector run and the rate still goes out`() {
        val (_, outcome, device) = run(Uac2Device(selectorWriteResult = -1))
        assertEquals(1, outcome.selectorRequestsIssued)
        assertEquals(1, outcome.selectorRequestsFailed)
        assertEquals(10, outcome.clockSourceId)
        assertEquals(listOf(10 to 48_000), device.rateWrites)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a failed claim sends no selector request and counts none`() {
        val port = Uac2Device().port().also { it.claimResult = false }
        val outcome = Uac2ClockConfigurator.configurePreOpen(port.session(), Uac2ClockPlan(function, 1, 48_000), 0L)
        assertEquals(0, outcome.selectorRequestsIssued)
        assertEquals(0, outcome.selectorRequestsFailed)
        assertTrue(port.transfers.isEmpty())
    }

    // ---- rate SET_CUR failure ----

    @Test
    fun `a failed rate SET_CUR at the baseline rate is tolerated and skips readback and poll`() {
        val (port, outcome, _) = run(Uac2Device(setRateResult = -1), noSelector)
        assertEquals(listOf("rateWrite"), kinds(port))
        assertEquals(-1, outcome.resultCode)
        assertNull(outcome.readbackRateHz)
        assertNull(outcome.clockValidPoll)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `no baseline read and no RANGE request - the baseline is an input and defaults to the requested rate`() {
        // the range is a separate public call
        val (port, _, _) = run(Uac2Device(setRateResult = -1), noSelector)
        assertEquals(listOf("rateWrite"), kinds(port))
    }

    @Test
    fun `with the range unknown and a baseline other than the request, a stalled SET_CUR is refused at once`() {
        val device = Uac2Device(setRateResult = -1)
        val port = device.port()
        val outcome = Uac2ClockConfigurator.configurePreOpen(
            port.session(), Uac2ClockPlan(noSelector, 1, 48_000), 50L, baselineRateHz = 44_100, rateRangeKnown = false,
        )
        assertFalse(outcome.readyToOpen)
        assertEquals(RateVerdict.Refused(RefusalKind.TRANSFER_REFUSED, null), outcome.verdict)
        assertFalse(port.events.any { it.startsWith("sleep") })
        assertEquals(listOf("rateWrite"), kinds(port))
    }

    @Test
    fun `with the range unknown and the baseline equal to the request, a stalled SET_CUR is tolerated`() {
        val device = Uac2Device(setRateResult = -1)
        val outcome = Uac2ClockConfigurator.configurePreOpen(
            device.port().session(), Uac2ClockPlan(noSelector, 1, 48_000), 0L, baselineRateHz = 48_000, rateRangeKnown = false,
        )
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a stalled SET_CUR with a known range is tolerated whatever the baseline`() {
        val device = Uac2Device(setRateResult = -1)
        val outcome = Uac2ClockConfigurator.configurePreOpen(
            device.port().session(), Uac2ClockPlan(noSelector, 1, 48_000), 0L, baselineRateHz = 44_100, rateRangeKnown = true,
        )
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `feedback discovery is permitted only when the readback equals the request`() {
        val (_, verified, _) = run(Uac2Device(readbacks = listOf(48_000)), noSelector)
        assertTrue(verified.feedbackDiscoveryPermitted)
        for (readback in listOf(0, -1, null)) {
            val (_, absent, _) = run(Uac2Device(readbacks = listOf(readback)), noSelector)
            assertFalse("readback $readback", absent.feedbackDiscoveryPermitted)
        }
        val (_, different, _) = run(Uac2Device(readbacks = listOf(44_100)), noSelector)
        assertFalse(different.feedbackDiscoveryPermitted)
        val (_, stalled, _) = run(Uac2Device(setRateResult = -1), noSelector)
        assertFalse(stalled.feedbackDiscoveryPermitted)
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

    // ---- readback: one read, a mismatch is refused at once ----

    @Test
    fun `a readback that differs from the request is refused at once, with no re-read`() {
        val device = Uac2Device(readbacks = listOf(44_100))
        val (port, outcome, _) = run(device, noSelector)
        assertEquals(RateVerdict.Refused(RefusalKind.REPORTED_DIFFERENT_RATE, 44_100), outcome.verdict)
        assertFalse(outcome.readyToOpen)
        assertEquals(1, device.rateReads.size)
        assertEquals(1, port.events.count { it.startsWith("sleep") })
    }

    @Test
    fun `a readback that matches is verified with one read`() {
        val device = Uac2Device(readbacks = listOf(48_000))
        val (_, outcome, _) = run(device, noSelector)
        assertEquals(1, device.rateReads.size)
        assertEquals(RateVerdict.Verified, outcome.verdict)
    }

    @Test
    fun `the readback is one transfer of 4 bytes with a 250 ms timeout`() {
        val (port, _, _) = run(Uac2Device(readbacks = listOf(48_000)), noSelector)
        val t = port.transfers.first { it.requestType == 0xA1 && it.value == 0x0100 }
        assertEquals(listOf(4, 250), listOf(t.length, t.timeoutMs))
    }

    @Test
    fun `an implausible, zero or failed readback is an absence and the rate is accepted unverified`() {
        for (readback in listOf(8_000_000, 0, -1, null)) {
            val (_, outcome, _) = run(Uac2Device(readbacks = listOf(readback)), noSelector)
            assertNull("readback $readback", outcome.readbackRateHz)
            assertEquals(RateVerdict.UnverifiedAccept, outcome.verdict)
            assertTrue(outcome.readyToOpen)
        }
    }

    // ---- validity poll never changes readiness, one claim for the whole poll ----

    @Test
    fun `a clock that never reports lock is still ready to open`() {
        val (_, outcome, _) = run(Uac2Device(valid = 0, readbacks = listOf(48_000)), noSelector)
        assertEquals(ClockValidPollResult.NOT_VALID, outcome.clockValidPoll)
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a stalled poll is TIMED_OUT_UNKNOWN and still ready to open`() {
        val (_, outcome, _) = run(Uac2Device(valid = null, readbacks = listOf(48_000)), noSelector)
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, outcome.clockValidPoll)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `the whole poll is one claim, with its pauses inside the bracket`() {
        val (port, _, _) = run(Uac2Device(valid = 0, readbacks = listOf(48_000)), noSelector)
        val events = port.events
        val pollStart = events.indexOfLast { it.startsWith("claim") }
        val pollEnd = events.indexOfLast { it.startsWith("release") }
        val inside = events.subList(pollStart, pollEnd + 1)
        assertTrue(inside.count { it.startsWith("xfer(0xa1,0x1,0x200") } > 1)
        assertTrue(inside.any { it == "sleep(25)" })
        assertEquals(1, inside.count { it.startsWith("claim") })
    }

    @Test
    fun `a failed claim for the poll is UNSUPPORTED and leaves readiness alone`() {
        val device = Uac2Device(readbacks = listOf(48_000))
        val port = device.port()
        var claims = 0
        val wrapped = object : io.github.magosvox.libuac.port.UsbControlPort by port {
            override fun claimInterface(number: Int, force: Boolean): Boolean {
                claims++
                return if (claims == 3) false else port.claimInterface(number, force)
            }
        }
        val session = io.github.magosvox.libuac.port.PortSession(wrapped, port.time.sleeper, port.time.clock, io.github.magosvox.libuac.diagnostics.UacLogger.NONE)
        val outcome = Uac2ClockConfigurator.configurePreOpen(session, Uac2ClockPlan(noSelector, 1, 48_000), 0L)
        assertEquals(ClockValidPollResult.UNSUPPORTED, outcome.clockValidPoll)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `an undeclared Clock Validity control skips the poll and is ready`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(),
            Desc.clockSource(10, 0x03, 0x03), Desc.inputTerminal2(1, clock = 10),
            Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
        )
        val (port, outcome, _) = run(Uac2Device(readbacks = listOf(48_000)), Functions.parse(raw))
        assertEquals(ClockValidPollResult.UNSUPPORTED, outcome.clockValidPoll)
        assertFalse(kinds(port).contains("poll"))
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a settle of zero takes no pause before the readback`() {
        val (port, _, _) = run(Uac2Device(readbacks = listOf(48_000)), noSelector, settleMs = 0L)
        assertFalse(port.events.any { it == "sleep(0)" })
    }

    @Test
    fun `the library constants are the stated spec and mainline defaults`() {
        assertEquals(50L, ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS)
        assertEquals(500L, ConfiguratorDefaults.CLOCK_VALID_POLL_BUDGET_MS)
        assertEquals(25L, ConfiguratorDefaults.CLOCK_VALID_POLL_INTERVAL_MS)
        assertEquals(1000, ConfiguratorDefaults.UAC1_TRANSFER_TIMEOUT_MS)
    }
}
