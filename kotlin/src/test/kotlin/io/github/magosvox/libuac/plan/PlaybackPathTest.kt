// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.ClockValidPollResult
import io.github.magosvox.libuac.clock.RateVerdict
import io.github.magosvox.libuac.clock.Uac1ClockPlan
import io.github.magosvox.libuac.clock.Uac1EndpointConfigurator
import io.github.magosvox.libuac.clock.Uac2ClockConfigurator
import io.github.magosvox.libuac.clock.Uac2ClockPlan
import io.github.magosvox.libuac.descriptor.AltFlag
import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.parseConfiguration
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.geometry.UsbSpeed
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Functions
import io.github.magosvox.libuac.support.Uac2Device
import io.github.magosvox.libuac.support.reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Path-level: descriptor bytes, then [planPlayback], then the configurator the plan names, then a
 * scripted port. The caller's own steps (claim the stream interface, select the alt, start) are
 * marked in the port's event log, so the order contract (W1) shows in one sequence.
 */
class PlaybackPathTest {

    private fun plan(function: AudioFunction, speed: UsbSpeed, request: PlaybackRequest): PlaybackPlan =
        (planPlayback(function, speed, request) as PlaybackPlanResult.Planned).plan

    private fun refusal(raw: ByteArray, speed: UsbSpeed, request: PlaybackRequest): PlanRefusal =
        (planPlayback(Functions.parse(raw), speed, request) as PlaybackPlanResult.Unsupported).reason

    private val pcm48 = PlaybackRequest(rateHz = 48_000, channels = 2, subslotBytes = 4)

    // ---- UAC2 with a selector ----

    @Test
    fun `UAC2 with a selector - bytes to plan to configurator to the wire, in the W1 order`() {
        val function = Functions.parse(Functions.uac2(selector = true))
        val plan = plan(function, UsbSpeed.HIGH, pcm48)

        assertEquals(1, plan.interfaceNumber)
        assertEquals(1, plan.altSetting)
        assertEquals(0x01, plan.endpointAddress)
        assertEquals(SyncType.ASYNCHRONOUS, plan.sync)
        assertEquals(PlannedFeedback(endpointAddress = 0x81, packetSize = 4, maxPacketBytes = 4, bInterval = 4), plan.feedback)
        assertEquals(0, plan.datainterval)
        assertEquals(8000, plan.packetRateHz)
        assertEquals(392, plan.bytesPerInterval)
        assertEquals(8, plan.frameBytes)
        assertEquals(48_000, plan.sampleRateHz)
        assertTrue(plan.flags.isEmpty())
        assertEquals(Uac2ClockPlan(function, 1, 48_000), plan.clock)

        val device = Uac2Device(activePin = 2, readbacks = listOf(44_100, 48_000))
        val port = device.port()
        val session = port.session()
        val outcome = Uac2ClockConfigurator.configurePreOpen(session, plan.clock as Uac2ClockPlan)
        port.events.add("open(alt ${plan.altSetting})")
        port.events.add("start")

        assertTrue(outcome.readyToOpen)
        assertEquals(RateVerdict.Verified, outcome.verdict)
        assertEquals(ClockValidPollResult.VALID, outcome.clockValidPoll)
        assertEquals(listOf(1), device.selectorWrites)
        assertEquals(listOf(10 to 48_000), device.rateWrites)
        val open = port.events.indexOf("open(alt 1)")
        assertEquals("every clock request precedes the alt selection", port.transfers.size, port.events.take(open).count { it.startsWith("xfer") })
        assertTrue(port.claims.none { it.first == plan.interfaceNumber })
        assertEquals(listOf("open(alt 1)", "start"), port.events.drop(open))
    }

    @Test
    fun `the same function planned at full speed has a 3-byte feedback packet and 1000 packets a second`() {
        val plan = plan(Functions.parse(Functions.uac2()), UsbSpeed.FULL, pcm48)
        assertEquals(3, plan.feedback!!.packetSize)
        assertEquals(1000, plan.packetRateHz)
        assertEquals(392, plan.bytesPerInterval)
    }

    @Test
    fun `a raw-data request picks only the raw-data alt`() {
        val dsd = PlaybackRequest(rateHz = 48_000, channels = 2, subslotBytes = 4, rawData = true)
        assertEquals(PlanRefusal.RAW_DATA, refusal(Functions.uac2(rawData = false), UsbSpeed.HIGH, dsd))
        assertTrue(plan(Functions.parse(Functions.uac2(rawData = true)), UsbSpeed.HIGH, dsd).rawData)
        assertEquals(PlanRefusal.RAW_DATA, refusal(Functions.uac2(rawData = true), UsbSpeed.HIGH, pcm48))
    }

    // ---- UAC1 with D0 ----

    private class Uac1Device(var rate: Int = 48_000) {
        fun port() = FakePort(responder = { t, buffer ->
            if (t.requestType == 0x22) {
                rate = t.data[0] or (t.data[1] shl 8) or (t.data[2] shl 16)
                3
            } else {
                reply(buffer, rate and 0xFF, (rate shr 8) and 0xFF, (rate shr 16) and 0xFF)
            }
        })
    }

    @Test
    fun `UAC1 with D0 - bytes to plan to the endpoint SET_CUR after the alt is selected`() {
        val function = Functions.parse(Functions.uac1(samplingControl = true))
        val plan = plan(function, UsbSpeed.FULL, PlaybackRequest(48_000, 2, 2))
        assertEquals(Uac1ClockPlan(endpointAddress = 0x01, samplingFrequencyControl = true, requestedRateHz = 48_000), plan.clock)
        assertEquals(SyncType.ADAPTIVE, plan.sync)
        assertNull(plan.feedback)
        assertEquals(1000, plan.packetRateHz)
        assertEquals(200, plan.bytesPerInterval)
        assertEquals(4, plan.frameBytes)

        val port = Uac1Device().port()
        port.events.add("open(alt ${plan.altSetting})")
        val outcome = Uac1EndpointConfigurator.configurePostOpen(port.session(), plan.clock as Uac1ClockPlan)
        port.events.add("start")

        assertTrue(outcome.readyToOpen)
        assertEquals(48_000, outcome.acceptedRateHz)
        assertEquals(RateVerdict.Verified, outcome.verification!!.verdict)
        assertEquals("open(alt 1)", port.events.first())
        assertTrue(port.events[1].startsWith("xfer(0x22,0x1,0x100,0x1)"))
        assertEquals("start", port.events.last())
        assertTrue(port.claims.isEmpty())
    }

    @Test
    fun `UAC1 with D0 clear - the plan carries the flag and the configurator sends nothing`() {
        val plan = plan(Functions.parse(Functions.uac1(samplingControl = false)), UsbSpeed.FULL, PlaybackRequest(44_100, 2, 2))
        assertEquals(Uac1ClockPlan(0x01, false, 44_100), plan.clock)
        val port = Uac1Device().port()
        val outcome = Uac1EndpointConfigurator.configurePostOpen(port.session(), plan.clock as Uac1ClockPlan)
        assertTrue(outcome.readyToOpen)
        assertNull(outcome.acceptedRateHz)
        assertTrue(port.events.isEmpty())
    }

    // ---- refusals ----

    @Test
    fun `refusals name the failed check`() {
        val uac1 = Functions.uac1(true)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(uac1, UsbSpeed.FULL, PlaybackRequest(96_000, 2, 2)))
        assertEquals(PlanRefusal.CHANNELS, refusal(uac1, UsbSpeed.FULL, PlaybackRequest(48_000, 6, 2)))
        assertEquals(PlanRefusal.SUBSLOT_BYTES, refusal(uac1, UsbSpeed.FULL, PlaybackRequest(48_000, 2, 3)))
        // 48 kHz stereo 4-byte frames need 192 bytes a millisecond; an endpoint of 100 cannot carry them
        assertEquals(PlanRefusal.DOES_NOT_FIT, refusal(Functions.uac1(true, maxPacket = 100), UsbSpeed.FULL, PlaybackRequest(48_000, 2, 2)))
    }

    @Test
    fun `an alt with only the idle setting has no playback alt`() {
        val raw = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
        assertEquals(PlanRefusal.NO_PLAYBACK_ALT, refusal(raw, UsbSpeed.FULL, PlaybackRequest(48_000, 2, 2)))
    }

    @Test
    fun `more than 3072 bytes in one interval is refused, exactly 3072 is not`() {
        val three = (0b10 shl 11) or 1024
        val four = (0b11 shl 11) or 1024
        assertEquals(3072, plan(Functions.parse(Functions.uac2(maxPacket = three)), UsbSpeed.HIGH, pcm48).bytesPerInterval)
        assertEquals(PlanRefusal.BYTES_PER_INTERVAL, refusal(Functions.uac2(maxPacket = four), UsbSpeed.HIGH, pcm48))
    }

    @Test
    fun `the data endpoint interval must be 1 to 4 at high speed and exactly 1 at full speed`() {
        for (interval in 1..4) assertEquals(interval, plan(Functions.parse(Functions.uac2(dataInterval = interval)), UsbSpeed.HIGH, pcm48).datainterval + 1)
        assertEquals(PlanRefusal.DATA_INTERVAL, refusal(Functions.uac2(dataInterval = 5), UsbSpeed.HIGH, pcm48))
        assertEquals(PlanRefusal.DATA_INTERVAL, refusal(Functions.uac2(dataInterval = 0), UsbSpeed.HIGH, pcm48))
        assertEquals(1000, plan(Functions.parse(Functions.uac2(dataInterval = 1)), UsbSpeed.FULL, pcm48).packetRateHz)
        assertEquals(PlanRefusal.DATA_INTERVAL, refusal(Functions.uac2(dataInterval = 2), UsbSpeed.FULL, pcm48))
        assertEquals(PlanRefusal.DATA_INTERVAL, refusal(Functions.uac2(dataInterval = 0), UsbSpeed.FULL, pcm48))
    }

    @Test
    fun `a rate below the packet rate is refused, a rate at it is not`() {
        val raw = Functions.uac2()
        assertEquals(PlanRefusal.RATE_BELOW_PACKET_RATE, refusal(raw, UsbSpeed.HIGH, PlaybackRequest(7_350, 2, 4)))
        assertEquals(PlanRefusal.RATE_BELOW_PACKET_RATE, refusal(raw, UsbSpeed.HIGH, PlaybackRequest(7_999, 2, 4)))
        assertEquals(8000, plan(Functions.parse(raw), UsbSpeed.HIGH, PlaybackRequest(8_000, 2, 4)).packetRateHz)
        assertEquals(PlanRefusal.RATE_BELOW_PACKET_RATE, refusal(raw, UsbSpeed.FULL, PlaybackRequest(999, 2, 4)))
        assertEquals(1000, plan(Functions.parse(raw), UsbSpeed.FULL, PlaybackRequest(1_000, 2, 4)).packetRateHz)
    }

    @Test
    fun `a feedback bInterval outside 1 to 16 is refused`() {
        assertEquals(PlanRefusal.FEEDBACK_INTERVAL, refusal(Functions.uac2(feedbackInterval = 17), UsbSpeed.HIGH, pcm48))
        assertEquals(PlanRefusal.FEEDBACK_INTERVAL, refusal(Functions.uac2(feedbackInterval = 0), UsbSpeed.HIGH, pcm48))
        assertEquals(16, plan(Functions.parse(Functions.uac2(feedbackInterval = 16)), UsbSpeed.HIGH, pcm48).feedback!!.bInterval)
    }

    @Test
    fun `a terminal whose clock path reaches no source is refused`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
            Desc.inputTerminal2(1, clock = 77),
            Desc.asInterface(1, 0, 0, 0x20), Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
        )
        assertEquals(PlanRefusal.CLOCK_NOT_RESOLVED, refusal(raw, UsbSpeed.HIGH, pcm48))
    }

    @Test
    fun `the first alt that qualifies is taken, and never alt 0`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
            Desc.inputTerminal2(1, clock = 10),
            Desc.asInterface(1, 0, 0, 0x20),
            Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(2, 16), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
            Desc.asInterface(1, 2, 1, 0x20), Desc.asGeneral2(1), Desc.format2(3, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
        )
        val function = Functions.parse(raw)
        assertEquals(1, plan(function, UsbSpeed.HIGH, PlaybackRequest(48_000, 2, 2)).altSetting)
        assertEquals(2, plan(function, UsbSpeed.HIGH, PlaybackRequest(48_000, 2, 3)).altSetting)
    }

    // ---- implicit feedback through a sibling interface ----

    private fun siblingFunction(siblingAttributes: Int, siblingAlt: Int = 1): ByteArray = Desc.blob(
        Desc.iad(0, 3, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
        Desc.inputTerminal2(1, clock = 10), Desc.outputTerminal2(3, 0x0301, 1, 10),
        Desc.asInterface(1, 0, 0, 0x20),
        Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
        Desc.asInterface(2, 0, 0, 0x20),
        Desc.asInterface(2, siblingAlt, 1, 0x20), Desc.asGeneral2(3), Desc.format2(4, 24), Desc.endpoint7(0x81, siblingAttributes, 392, 1),
    )

    @Test
    fun `an async OUT alt whose sibling interface has a usage-10 IN endpoint is unsupported implicit feedback`() {
        val raw = siblingFunction(Desc.ISO_ASYNC_IMPLICIT)
        val alt = Functions.parse(raw).alt(1, 1)
        val path = alt.path as io.github.magosvox.libuac.descriptor.EndpointPath.Streaming
        assertEquals(io.github.magosvox.libuac.descriptor.Feedback.Unsupported(io.github.magosvox.libuac.descriptor.UnsupportedCodes.IMPLICIT_FEEDBACK), path.feedback)
        assertTrue(AltFlag.AsyncWithoutFeedback !in path.flags)
        assertEquals(PlanRefusal.IMPLICIT_FEEDBACK, refusal(raw, UsbSpeed.HIGH, pcm48))
    }

    @Test
    fun `a sibling IN endpoint without usage 10, or on another alt number, leaves the alt asynchronous without feedback`() {
        for (raw in listOf(siblingFunction(Desc.ISO_ASYNC_DATA), siblingFunction(Desc.ISO_ASYNC_IMPLICIT, siblingAlt = 2))) {
            val path = Functions.parse(raw).alt(1, 1).path as io.github.magosvox.libuac.descriptor.EndpointPath.Streaming
            assertEquals(io.github.magosvox.libuac.descriptor.Feedback.None, path.feedback)
            assertTrue(AltFlag.AsyncWithoutFeedback in path.flags)
        }
    }

    private fun AudioFunction.alt(iface: Int, alt: Int) =
        streams.first { it.interfaceNumber == iface }.alts.first { it.altSetting == alt }

    @Test
    fun `the plan of a parsed whole configuration needs no device identity`() {
        val config = parseConfiguration(Desc.config(Functions.uac2(), device = Desc.device(vid = 0x1111, pid = 0x2222)))
        val a = plan(config.functions.single(), UsbSpeed.HIGH, pcm48)
        val b = plan(Functions.parse(Functions.uac2()), UsbSpeed.HIGH, pcm48)
        assertEquals(a.copy(clock = b.clock), b)
    }
}
