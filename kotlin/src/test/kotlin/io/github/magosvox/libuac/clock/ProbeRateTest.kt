// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.UacConfiguration
import io.github.magosvox.libuac.plan.FidelityPolicy
import io.github.magosvox.libuac.plan.PlaybackPlan
import io.github.magosvox.libuac.plan.PlaybackPlanResult
import io.github.magosvox.libuac.plan.PlaybackRequest
import io.github.magosvox.libuac.plan.RateSwitchMode
import io.github.magosvox.libuac.plan.planPlayback
import io.github.magosvox.libuac.plan.rateSwitchMode
import io.github.magosvox.libuac.plan.scanBaseline
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Functions
import io.github.magosvox.libuac.support.Transfer
import io.github.magosvox.libuac.support.Uac2Device
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pre-session probe of a rate switch: a bare rate SET_CUR to the first-pin clock source, with
 * nothing around it. The wire form is USB Audio 2.0 §5.2.5.1.1 (Clock Source Control, Sampling
 * Frequency Control, selector 1, a four-byte little-endian value). The chain tests run the whole
 * switch decision from descriptor bytes to the wire.
 */
class ProbeRateTest {

    private val function = Functions.parse(Functions.uac2())
    private val clockSource = Functions.CLOCK_A
    private val ranges = RateRange.Ranges(listOf(44_100L, 48_000L, 96_000L, 192_000L).map { RateSubRange(it, it, 0) })

    private fun clockPlan(rate: Int) = Uac2ClockPlan(function, 1, rate)

    // ---- the probe itself ----

    @Test
    fun `the probe is exactly one SET_CUR of the rate to the first-pin clock source, with its wire bytes`() {
        val device = Uac2Device()
        val port = device.port()
        assertTrue(Uac2ClockConfigurator.probeRate(port.session(), clockPlan(96_000)))
        val t = port.transfers.single()
        assertEquals(
            listOf(0x21, 0x01, 0x0100, (clockSource shl 8) or 0, 4, 1000),
            listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs),
        )
        assertEquals(listOf(0x00, 0x77, 0x01, 0x00), t.data)
        assertEquals(listOf(clockSource to 96_000), device.rateWrites)
    }

    @Test
    fun `the probe sends no selector request, no readback, no poll and takes no pause`() {
        val device = Uac2Device()
        val port = device.port()
        Uac2ClockConfigurator.probeRate(port.session(), clockPlan(96_000))
        assertTrue(device.selectorWrites.isEmpty())
        assertTrue(device.rateReads.isEmpty())
        assertTrue(port.transfers.none { it.isIn })
        assertTrue(port.time.sleeps.isEmpty())
        assertEquals(listOf(0 to true), port.claims)
        assertEquals(listOf(0), port.releases)
    }

    @Test
    fun `a transfer of 0 bytes is accepted, a negative result is a refusal`() {
        for ((result, accepted) in listOf(0 to true, 4 to true, -1 to false, -9 to false)) {
            val port = FakePort(responder = { _, _ -> result })
            assertEquals("result $result", accepted, Uac2ClockConfigurator.probeRate(port.session(), clockPlan(96_000)))
            assertEquals(listOf(0), port.releases)
        }
    }

    @Test
    fun `a failed claim is a failed probe and nothing is sent`() {
        val port = FakePort(claimResult = false)
        assertFalse(Uac2ClockConfigurator.probeRate(port.session(), clockPlan(96_000)))
        assertTrue(port.transfers.isEmpty())
        assertTrue(port.releases.isEmpty())
    }

    @Test
    fun `after an accepted probe configurePreOpen still sends the rate, so the wire carries it twice`() {
        val device = Uac2Device(readbacks = listOf(96_000))
        val port = device.port()
        val session = port.session()
        assertTrue(Uac2ClockConfigurator.probeRate(session, clockPlan(96_000)))
        val outcome = Uac2ClockConfigurator.configurePreOpen(session, clockPlan(96_000), settleMs = 50L, baselineRateHz = 48_000)
        assertTrue(outcome.readyToOpen)
        assertEquals(listOf(clockSource to 96_000, clockSource to 96_000), device.rateWrites)
    }

    // ---- the whole switch, from bytes to the wire ----

    /** A device whose clock refuses [refusedRate] with a stall and takes every other rate. */
    private class Nak(private val refusedRate: Int) {
        val device = Uac2Device(readbacks = listOf(48_000))
        val attempts = mutableListOf<Int>()
        val port: FakePort = FakePort(responder = { t, buffer ->
            val isRateWrite = t.requestType == 0x21 && t.value == 0x0100 && (t.index shr 8) != Functions.SELECTOR
            val rate = if (isRateWrite) t.data[0] or (t.data[1] shl 8) or (t.data[2] shl 16) or (t.data[3] shl 24) else 0
            if (isRateWrite) attempts.add(rate)
            if (isRateWrite && rate == refusedRate) -1 else device.respond(t, buffer)
        })
    }

    /** The caller's rule for a policy other than WIDE: the source rate unless the mode is locked. */
    private fun requestedRate(source: Int, scan: Int, mode: RateSwitchMode) =
        if (mode == RateSwitchMode.BASELINE_LOCKED) scan else source

    private fun planAt(configuration: UacConfiguration, rate: Int, range: RateRange): PlaybackPlan =
        (planPlayback(configuration, PlaybackRequest(rate, 2), FidelityPolicy.SOURCE_MATCHING, range) as PlaybackPlanResult.Planned).plan

    @Test
    fun `a DAC that refuses 96 kHz - the rate is refused, the stream plays at 48 kHz, and the next request hits rule D with no probe`() {
        val configuration = Functions.configuration(Functions.uac2(), 0x0200)
        val nak = Nak(refusedRate = 96_000)
        val session = nak.port.session()
        val refused = mutableSetOf<Int>()
        val scan = scanBaseline(configuration, ranges)!!
        assertEquals(48_000, scan)

        // first request: the source is 96 kHz and the device may switch
        var mode = rateSwitchMode(configuration, 96_000, scan, refused, ranges)
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode)
        var requested = requestedRate(96_000, scan, mode)
        assertEquals(96_000, requested)
        var plan = planAt(configuration, requested, ranges)
        assertFalse(Uac2ClockConfigurator.probeRate(session, plan.clock as Uac2ClockPlan))
        assertEquals(listOf(96_000), nak.attempts)

        // the refusal: remember the rate, plan again at the baseline, locked
        refused.add(96_000)
        mode = rateSwitchMode(configuration, 96_000, scan, refused, ranges)
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode)
        requested = requestedRate(96_000, scan, mode)
        assertEquals(48_000, requested)
        plan = planAt(configuration, requested, ranges)
        assertEquals(48_000, plan.sampleRateHz)
        val outcome = Uac2ClockConfigurator.configurePreOpen(session, plan.clock as Uac2ClockPlan, 50L, baselineRateHz = scan)
        assertTrue(outcome.readyToOpen)
        assertEquals(listOf(96_000, 48_000), nak.attempts)
        assertEquals(listOf(clockSource to 48_000), nak.device.rateWrites)

        // the next request for 96 kHz: rule D, so nothing is probed and nothing is sent
        val sent = nak.port.transfers.size
        val again = rateSwitchMode(configuration, 96_000, scan, refused, ranges)
        assertEquals(RateSwitchMode.BASELINE_LOCKED, again)
        assertEquals(48_000, requestedRate(96_000, scan, again))
        assertEquals(sent, nak.port.transfers.size)
    }

    @Test
    fun `a DAC that takes 96 kHz - the probe is accepted and the stream plays at 96 kHz`() {
        val configuration = Functions.configuration(Functions.uac2(), 0x0200)
        val device = Uac2Device(readbacks = listOf(96_000))
        val port = device.port()
        val session = port.session()
        val refused = mutableSetOf<Int>()
        val scan = scanBaseline(configuration, ranges)!!
        val mode = rateSwitchMode(configuration, 96_000, scan, refused, ranges)
        val rate = requestedRate(96_000, scan, mode)
        val plan = planAt(configuration, rate, ranges)
        assertTrue(Uac2ClockConfigurator.probeRate(session, plan.clock as Uac2ClockPlan))
        val outcome = Uac2ClockConfigurator.configurePreOpen(session, plan.clock as Uac2ClockPlan, 50L, baselineRateHz = scan)
        assertTrue(outcome.readyToOpen)
        assertEquals(96_000, plan.sampleRateHz)
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertTrue(refused.isEmpty())
    }
}
