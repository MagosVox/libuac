// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.ClockValidPollResult
import io.github.magosvox.libuac.clock.RateRange
import io.github.magosvox.libuac.clock.RateSubRange
import io.github.magosvox.libuac.clock.RateVerdict
import io.github.magosvox.libuac.clock.Uac1ClockPlan
import io.github.magosvox.libuac.clock.Uac1EndpointConfigurator
import io.github.magosvox.libuac.clock.Uac2ClockConfigurator
import io.github.magosvox.libuac.clock.Uac2ClockPlan
import io.github.magosvox.libuac.descriptor.AltFlag
import io.github.magosvox.libuac.descriptor.EndpointPath
import io.github.magosvox.libuac.descriptor.Feedback
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.descriptor.UacConfiguration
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
 * marked in the port's event log, so the call order (UAC2: clock before the alt is opened; UAC1: alt first, then the endpoint rate) shows in one sequence. The bus speed
 * is never an input: it is inferred from the device descriptor's bcdUSB and the data endpoint.
 */
class PlaybackPathTest {

    private val full = 0x0110
    private val usb2 = 0x0200
    private val usb3 = 0x0300

    private fun configuration(raw: ByteArray, bcdUsb: Int = usb2): UacConfiguration = Functions.configuration(raw, bcdUsb)

    private fun plan(
        raw: ByteArray,
        request: PlaybackRequest,
        bcdUsb: Int = usb2,
        policy: FidelityPolicy = FidelityPolicy.WIDE,
        range: RateRange? = null,
    ): PlaybackPlan = (planPlayback(configuration(raw, bcdUsb), request, policy, range) as PlaybackPlanResult.Planned).plan

    private fun refusal(
        raw: ByteArray,
        request: PlaybackRequest,
        bcdUsb: Int = usb2,
        policy: FidelityPolicy = FidelityPolicy.WIDE,
        range: RateRange? = null,
    ): PlanRefusal = (planPlayback(configuration(raw, bcdUsb), request, policy, range) as PlaybackPlanResult.Unsupported).reason

    private val pcm48 = PlaybackRequest(rateHz = 48_000, channels = 2, subslotBytes = 4)

    // ---- UAC2 with a selector ----

    @Test
    fun `UAC2 with a selector - bytes to plan to configurator to the wire, in clock-then-open order`() {
        val raw = Functions.uac2(selector = true)
        val config = configuration(raw)
        val plan = plan(raw, pcm48)

        assertEquals(UsbSpeed.HIGH, plan.speed)
        assertEquals(1, plan.interfaceNumber)
        assertEquals(1, plan.altSetting)
        assertEquals(0x01, plan.endpointAddress)
        assertEquals(SyncType.ASYNCHRONOUS, plan.sync)
        assertEquals(PlannedFeedback(endpointAddress = 0x81, packetSize = 4, maxPacketBytes = 4, bInterval = 4), plan.feedback)
        assertEquals(1, plan.bInterval)
        assertEquals(8000, plan.packetRateHz)
        assertEquals(392, plan.maxPacketBytes)
        assertEquals(8, plan.frameBytes)
        assertEquals(24, plan.bitResolution)
        assertEquals(48_000, plan.sampleRateHz)
        assertTrue(plan.flags.isEmpty())
        assertEquals(Uac2ClockPlan(config.function!!, 1, 48_000), plan.clock)

        val device = Uac2Device(activePin = 2, readbacks = listOf(48_000))
        val port = device.port()
        val outcome = Uac2ClockConfigurator.configurePreOpen(port.session(), plan.clock as Uac2ClockPlan)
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

    // ---- bus speed is inferred (reference DescriptorScanner.kt:1757-1782; fixtures of its own tests) ----

    @Test
    fun `bcdUSB below 2_00 is full speed and 3_00 or more is high speed, whatever the endpoint says`() {
        val uac2 = Functions.uac2()
        assertEquals(UsbSpeed.FULL, plan(uac2, pcm48, bcdUsb = full).speed)
        assertEquals(1000, plan(uac2, pcm48, bcdUsb = full).packetRateHz)
        assertEquals(UsbSpeed.HIGH, plan(uac2, pcm48, bcdUsb = usb3).speed)
        assertEquals(8000, plan(uac2, pcm48, bcdUsb = usb3).packetRateHz)
        val slowInterval = Functions.uac2(dataInterval = 8, maxPacket = (0b01 shl 11) or 1023)
        val request = PlaybackRequest(8_000, 2, subslotBytes = 4)
        val range = RateRange.Ranges(listOf(RateSubRange(8_000, 8_000, 0)))
        assertEquals(UsbSpeed.HIGH, plan(slowInterval, request, bcdUsb = usb3, range = range).speed)
        assertEquals(UsbSpeed.FULL, plan(slowInterval, request, bcdUsb = full, range = range).speed)
    }

    @Test
    fun `a device with no device descriptor reads as bcdUSB 0 and so as full speed`() {
        val config = io.github.magosvox.libuac.descriptor.parseConfiguration(Functions.uac2())
        val plan = (planPlayback(config, pcm48, FidelityPolicy.WIDE) as PlaybackPlanResult.Planned).plan
        assertEquals(UsbSpeed.FULL, plan.speed)
    }

    @Test
    fun `UAC2 at bcdUSB 2_00 is high speed for a data bInterval of 1 to 4 and full speed above`() {
        for (interval in 1..4) assertEquals("bInterval $interval", UsbSpeed.HIGH, plan(Functions.uac2(dataInterval = interval), pcm48).speed)
        val wide = (0b10 shl 11) or 1023
        val request = PlaybackRequest(8_000, 2, subslotBytes = 4)
        val range = RateRange.Ranges(listOf(RateSubRange(8_000, 8_000, 0)))
        for (interval in listOf(5, 8)) {
            val planned = plan(Functions.uac2(dataInterval = interval, maxPacket = wide), request, range = range)
            assertEquals("bInterval $interval", UsbSpeed.FULL, planned.speed)
            assertEquals(1000 / interval, planned.packetRateHz)
        }
    }

    private fun uac1Speed(
        bcdUsb: Int, maxPacket: Int, rates: List<Int>, subframe: Int, bits: Int, rate: Int,
    ): UsbSpeed? {
        val result = planPlayback(
            configuration(Functions.uac1(samplingControl = true, maxPacket = maxPacket, rates = rates, subframe = subframe, bits = bits), bcdUsb),
            PlaybackRequest(rate, 2), FidelityPolicy.WIDE,
        )
        return (result as? PlaybackPlanResult.Planned)?.plan?.speed
    }

    @Test
    fun `UAC1 speed - a stereo 16-bit 48 kHz alt that fits a 196-byte packet is full speed`() {
        assertEquals(UsbSpeed.FULL, uac1Speed(usb2, 196, listOf(48_000), 2, 16, 48_000))
    }

    @Test
    fun `UAC1 speed - bytes per millisecond above the packet make it high speed`() {
        // 192 kHz, 2 channels, 3-byte subslot: 1152 bytes a millisecond against a 196-byte packet
        assertEquals(UsbSpeed.HIGH, uac1Speed(usb2, 196, listOf(192_000), 3, 24, 192_000))
    }

    @Test
    fun `UAC1 speed - a packet above 1023 bytes is high speed`() {
        assertEquals(UsbSpeed.HIGH, uac1Speed(usb2, 1024, listOf(48_000), 2, 16, 48_000))
    }

    @Test
    fun `UAC1 speed - bcdUSB below 2_00 is full speed whatever the packet and rates`() {
        assertEquals(UsbSpeed.FULL, uac1Speed(0x0110, 1152, listOf(192_000), 3, 24, 192_000))
    }

    @Test
    fun `UAC1 speed - an exact fit at the packet boundary is full speed`() {
        assertEquals(UsbSpeed.FULL, uac1Speed(usb2, 192, listOf(48_000), 2, 16, 48_000))
        assertEquals(UsbSpeed.HIGH, uac1Speed(usb2, 191, listOf(48_000), 2, 16, 48_000))
    }

    // ---- feedback ----

    @Test
    fun `the feedback packet is the decoded descriptor size if above zero, else 3 at full and 4 at high speed, then at most 4`() {
        // reference: UsbIsoMath.kt:264-285 and the transport's feedback request
        val cases = listOf(
            Triple(3, full, 3), Triple(3, usb3, 3), Triple(4, usb3, 4), Triple(4, full, 4),
            Triple(8, usb3, 4), Triple(0, full, 3), Triple(0, usb3, 4),
            Triple((0b01 shl 11) or 2, usb3, 4), Triple((0b01 shl 11) or 1, full, 2),
        )
        for ((raw, bcd, want) in cases) {
            val planned = plan(Functions.uac2(feedbackMaxPacket = raw), pcm48, bcdUsb = bcd)
            assertEquals("raw $raw bcd $bcd", want, planned.feedback!!.packetSize)
        }
    }

    @Test
    fun `a feedback bInterval is kept, read as at least 1, with no range rule`() {
        for ((interval, want) in listOf(0 to 1, 1 to 1, 4 to 4, 16 to 16, 17 to 17, 255 to 255)) {
            assertEquals("bInterval $interval", want, plan(Functions.uac2(feedbackInterval = interval), pcm48).feedback!!.bInterval)
        }
    }

    @Test
    fun `a feedback endpoint beside a non-asynchronous data endpoint gives the plan no feedback`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
            Desc.inputTerminal2(1, clock = 10),
            Desc.asInterface(1, 1, 2, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1), Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
        )
        assertNull(plan(raw, pcm48).feedback)
    }

    @Test
    fun `an async alt with no feedback endpoint plans nominally and carries the flag`() {
        val planned = plan(Functions.uac2(feedback = false), pcm48)
        assertNull(planned.feedback)
        assertTrue(AltFlag.AsyncWithoutFeedback in planned.flags)
    }

    @Test
    fun `an IN endpoint of a sibling stream interface is not this alt's feedback`() {
        val raw = Desc.blob(
            Desc.iad(0, 3, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
            Desc.inputTerminal2(1, clock = 10), Desc.outputTerminal2(3, 0x0301, 1, 10),
            Desc.asInterface(1, 0, 0, 0x20),
            Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
            Desc.asInterface(2, 1, 1, 0x20), Desc.asGeneral2(3), Desc.format2(4, 24), Desc.endpoint7(0x81, Desc.ISO_ASYNC_IMPLICIT, 392, 1),
        )
        val config = configuration(raw)
        val path = config.function!!.streams.first { it.interfaceNumber == 1 }.alts.first { it.altSetting == 1 }.path as EndpointPath.Streaming
        assertEquals(Feedback.None, path.feedback)
        val planned = plan(raw, pcm48)
        assertEquals(1, planned.interfaceNumber)
        assertNull(planned.feedback)
    }

    @Test
    fun `a raw-data request picks only the raw-data alt`() {
        val dsd = PlaybackRequest(rateHz = 88_200, channels = 2, subslotBytes = 4, rawData = true)
        assertEquals(PlanRefusal.RAW_DATA, refusal(Functions.uac2(rawData = false), dsd))
        assertTrue(plan(Functions.uac2(rawData = true), dsd).rawData)
        assertEquals(PlanRefusal.RAW_DATA, refusal(Functions.uac2(rawData = true), pcm48))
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
        val plan = plan(Functions.uac1(samplingControl = true), PlaybackRequest(48_000, 2, subslotBytes = 2))
        assertEquals(Uac1ClockPlan(endpointAddress = 0x01, samplingFrequencyControl = true, requestedRateHz = 48_000), plan.clock)
        assertEquals(UsbSpeed.FULL, plan.speed)
        assertEquals(SyncType.ADAPTIVE, plan.sync)
        assertNull(plan.feedback)
        assertEquals(1000, plan.packetRateHz)
        assertEquals(200, plan.maxPacketBytes)
        assertEquals(4, plan.frameBytes)
        assertEquals(16, plan.bitResolution)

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
        val plan = plan(Functions.uac1(samplingControl = false), PlaybackRequest(44_100, 2, subslotBytes = 2))
        assertEquals(Uac1ClockPlan(0x01, false, 44_100), plan.clock)
        val port = Uac1Device().port()
        val outcome = Uac1EndpointConfigurator.configurePostOpen(port.session(), plan.clock as Uac1ClockPlan)
        assertTrue(outcome.readyToOpen)
        assertNull(outcome.acceptedRateHz)
        assertTrue(port.events.isEmpty())
    }

    // ---- refusals name the failed check ----

    @Test
    fun `refusals name the failed check`() {
        val uac1 = Functions.uac1(true)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(uac1, PlaybackRequest(96_000, 2)))
        assertEquals(PlanRefusal.CHANNELS, refusal(uac1, PlaybackRequest(48_000, 6)))
        assertEquals(PlanRefusal.SUBSLOT_BYTES, refusal(uac1, PlaybackRequest(48_000, 2, subslotBytes = 3)))
        // 48 kHz stereo 2-byte frames need 192 bytes a millisecond; an endpoint of 100 cannot carry them
        assertEquals(PlanRefusal.DOES_NOT_FIT, refusal(Functions.uac1(true, maxPacket = 100), PlaybackRequest(48_000, 2), bcdUsb = full))
    }

    @Test
    fun `a device with no audio function or only idle alts has no playback alt`() {
        assertEquals(
            PlanRefusal.NO_PLAYBACK_ALT,
            (planPlayback(io.github.magosvox.libuac.descriptor.parseConfiguration(ByteArray(0)), pcm48, FidelityPolicy.WIDE) as PlaybackPlanResult.Unsupported).reason,
        )
        val idle = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
        assertEquals(PlanRefusal.NO_PLAYBACK_ALT, refusal(idle, PlaybackRequest(48_000, 2)))
    }

    @Test
    fun `a terminal whose clock path reaches no source is refused`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
            Desc.inputTerminal2(1, clock = 77),
            Desc.asInterface(1, 0, 0, 0x20), Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
        )
        assertEquals(PlanRefusal.CLOCK_NOT_RESOLVED, refusal(raw, pcm48))
    }

    @Test
    fun `a channel count of 0 in the format passes the channel check`() {
        val raw = Functions.uac1(samplingControl = true, channels = 0)
        val result = planPlayback(configuration(raw), PlaybackRequest(48_000, 2), FidelityPolicy.WIDE)
        assertTrue(result is PlaybackPlanResult.Planned || (result as PlaybackPlanResult.Unsupported).reason != PlanRefusal.CHANNELS)
    }

    // ---- geometry: no caps beyond fits ----

    @Test
    fun `nothing is refused for bytes in one interval, the data bInterval or the rate floor, only the fit`() {
        val four = (0b11 shl 11) or 1024
        assertEquals(4096, plan(Functions.uac2(maxPacket = four), pcm48).maxPacketBytes)
        val roomy = (0b11 shl 11) or 2047
        for (interval in listOf(5, 8)) {
            val planned = plan(Functions.uac2(dataInterval = interval, maxPacket = roomy), PlaybackRequest(8_000, 2, subslotBytes = 4), bcdUsb = usb3,
                range = RateRange.Ranges(listOf(RateSubRange(8_000, 8_000, 0))))
            assertEquals(8000 / (1 shl (interval - 1)), planned.packetRateHz)
        }
        assertEquals(500, plan(Functions.uac2(dataInterval = 2, maxPacket = roomy), pcm48, bcdUsb = full).packetRateHz)
        val range = RateRange.Ranges(listOf(RateSubRange(8_000, 8_000, 0)))
        assertEquals(8_000, plan(Functions.uac2(), PlaybackRequest(8_000, 2, subslotBytes = 4), range = range).sampleRateHz)
    }

    @Test
    fun `a data bInterval of zero is read as one, one outside 1 to 16 or flooring to no packet rate does not fit`() {
        assertEquals(8000, plan(Functions.uac2(dataInterval = 0), pcm48).packetRateHz)
        assertEquals(1, plan(Functions.uac2(dataInterval = 0), pcm48).bInterval)
        for (interval in listOf(17, 255)) {
            assertEquals(PlanRefusal.DOES_NOT_FIT, refusal(Functions.uac2(dataInterval = interval), pcm48, bcdUsb = usb3))
            assertEquals(PlanRefusal.DOES_NOT_FIT, refusal(Functions.uac2(dataInterval = interval), pcm48, bcdUsb = full))
        }
        for (interval in 14..16) {
            assertEquals(PlanRefusal.DOES_NOT_FIT, refusal(Functions.uac2(dataInterval = interval), pcm48, bcdUsb = usb3))
        }
    }

    // ---- alt choice ----

    @Test
    fun `alt 0 is a candidate when it has an OUT isochronous data endpoint`() {
        assertEquals(0, plan(Functions.uac2(dataAltSetting = 0), pcm48).altSetting)
    }

    private fun stream(iface: Int, alt: Int, subslot: Int = 4, bits: Int = 24, address: Int = 0x01 + iface, rawData: Boolean = false) = Desc.blob(
        Desc.asInterface(iface, alt, 1, 0x20), Desc.asGeneral2(1, bmFormats = if (rawData) 0x8000_0000L else 1L), Desc.format2(subslot, bits),
        Desc.endpoint7(address, Desc.ISO_ADAPTIVE_DATA, 392, 1),
    )

    private fun function(vararg streams: ByteArray) = Desc.blob(
        Desc.iad(0, 4, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
        Desc.inputTerminal2(1, clock = 10), *streams,
    )

    @Test
    fun `among equal alts the lowest alt setting wins, then the lowest interface number`() {
        val lowAlt = plan(function(stream(1, 3), stream(2, 2), stream(2, 1), stream(1, 2)), PlaybackRequest(48_000, 2))
        assertEquals(2 to 1, lowAlt.interfaceNumber to lowAlt.altSetting)
        val tie = plan(function(stream(2, 1), stream(1, 1), stream(1, 2)), PlaybackRequest(48_000, 2))
        assertEquals(1 to 1, tie.interfaceNumber to tie.altSetting)
    }

    // ---- the packer table (reference RegimeAdmissionFilter.kt:213-220) ----

    @Test
    fun `the packer table is 2 with 16 bits or fewer, 3 with 24, 4 with 24 and 4 with 32`() {
        val known = listOf(2 to 8, 2 to 16, 3 to 24, 4 to 24, 4 to 32)
        val unknown = listOf(2 to 24, 3 to 16, 3 to 32, 4 to 16, 4 to 8, 1 to 8, 8 to 32)
        for ((subslot, bits) in known) {
            assertEquals("$subslot/$bits", subslot, plan(function(stream(1, 1, subslot, bits)), PlaybackRequest(48_000, 2)).subslotBytes)
        }
        for ((subslot, bits) in unknown) {
            assertEquals("$subslot/$bits", PlanRefusal.NO_KNOWN_PACKER, refusal(function(stream(1, 1, subslot, bits)), PlaybackRequest(48_000, 2)))
        }
    }

    @Test
    fun `a raw-data alt needs no packer`() {
        val request = PlaybackRequest(88_200, 2, rawData = true)
        assertTrue(plan(function(stream(1, 1, 4, 8, rawData = true)), request).rawData)
    }

    // ---- ranking under the fidelity policy (reference RegimeRanker.kt) ----

    private val mixed = function(stream(1, 1, 2, 16), stream(1, 2, 3, 24), stream(1, 3, 4, 24), stream(1, 4, 4, 32))

    private fun chosen(policy: FidelityPolicy, source: Int?, subslot: Int? = null): Pair<Int, Int> {
        val planned = plan(mixed, PlaybackRequest(48_000, 2, sourceBitDepth = source, subslotBytes = subslot), policy = policy)
        return planned.subslotBytes to planned.bitResolution
    }

    @Test
    fun `WIDE takes the highest bit resolution, then the smallest subslot`() {
        assertEquals(4 to 32, chosen(FidelityPolicy.WIDE, null))
        assertEquals(4 to 32, chosen(FidelityPolicy.WIDE, 16))
        assertEquals(3, plan(function(stream(1, 1, 4, 24), stream(1, 2, 3, 24)), PlaybackRequest(48_000, 2), policy = FidelityPolicy.WIDE).subslotBytes)
    }

    @Test
    fun `BIT_PERFECT keeps only alts that carry the source exactly, then takes the smallest subslot`() {
        // source 24: (3,24) tight, (4,24) and (4,32) hold it MSB-justified; (2,16) cannot
        assertEquals(3 to 24, chosen(FidelityPolicy.BIT_PERFECT, 24))
        // source 32: only the tight (4,32)
        assertEquals(4 to 32, chosen(FidelityPolicy.BIT_PERFECT, 32))
        // source 16: tight (2,16) first, though (3,24), (4,24) and (4,32) also hold it
        assertEquals(2 to 16, chosen(FidelityPolicy.BIT_PERFECT, 16))
        assertEquals(4 to 24, chosen(FidelityPolicy.BIT_PERFECT, 24, subslot = 4))
    }

    @Test
    fun `BIT_PERFECT with no source depth is refused, even with a single alt`() {
        assertEquals(PlanRefusal.NO_SOURCE_FORMAT, refusal(mixed, PlaybackRequest(48_000, 2), policy = FidelityPolicy.BIT_PERFECT))
        assertEquals(
            PlanRefusal.NO_SOURCE_FORMAT,
            refusal(function(stream(1, 1, 4, 32)), PlaybackRequest(48_000, 2), policy = FidelityPolicy.BIT_PERFECT),
        )
    }

    @Test
    fun `BIT_PERFECT with no alt that carries the source exactly is NO_EXACT_REGIME`() {
        assertEquals(PlanRefusal.NO_EXACT_REGIME, refusal(mixed, PlaybackRequest(48_000, 2, sourceBitDepth = 20), policy = FidelityPolicy.BIT_PERFECT))
        assertEquals(PlanRefusal.NO_EXACT_REGIME, refusal(function(stream(1, 1, 2, 16)), PlaybackRequest(48_000, 2, sourceBitDepth = 24), policy = FidelityPolicy.BIT_PERFECT))
        assertEquals(PlanRefusal.NO_EXACT_REGIME, refusal(function(stream(1, 1, 4, 32)), PlaybackRequest(48_000, 2, sourceBitDepth = 8), policy = FidelityPolicy.BIT_PERFECT))
    }

    @Test
    fun `the exactness rule is tight pack, 24 in 32, or 16 in 24 or 32`() {
        fun exact(subslot: Int, bits: Int, source: Int): Boolean =
            planPlayback(configuration(function(stream(1, 1, subslot, bits))), PlaybackRequest(48_000, 2, sourceBitDepth = source), FidelityPolicy.BIT_PERFECT) is PlaybackPlanResult.Planned
        val yes = listOf(Triple(2, 16, 16), Triple(3, 24, 24), Triple(4, 32, 32), Triple(4, 24, 24), Triple(4, 32, 24), Triple(3, 24, 16), Triple(4, 24, 16), Triple(4, 32, 16))
        val no = listOf(Triple(2, 16, 24), Triple(3, 24, 32), Triple(4, 24, 32), Triple(2, 16, 32), Triple(3, 24, 20), Triple(4, 32, 20), Triple(2, 8, 16))
        for ((sub, bits, src) in yes) assertTrue("$sub/$bits holds $src", exact(sub, bits, src))
        for ((sub, bits, src) in no) assertTrue("$sub/$bits does not hold $src", !exact(sub, bits, src))
    }

    @Test
    fun `SOURCE_MATCHING takes the bit resolution closest to the source, at or above before below, then the smallest subslot`() {
        assertEquals(2 to 16, chosen(FidelityPolicy.SOURCE_MATCHING, 16))
        assertEquals(3 to 24, chosen(FidelityPolicy.SOURCE_MATCHING, 24))
        assertEquals(4 to 32, chosen(FidelityPolicy.SOURCE_MATCHING, 32))
        assertEquals(3 to 24, chosen(FidelityPolicy.SOURCE_MATCHING, 20))
        assertEquals(4 to 32, chosen(FidelityPolicy.SOURCE_MATCHING, 28))
        assertEquals(4 to 32, chosen(FidelityPolicy.SOURCE_MATCHING, 64))
    }

    @Test
    fun `SOURCE_MATCHING without a source depth ranks as WIDE`() {
        assertEquals(chosen(FidelityPolicy.WIDE, null), chosen(FidelityPolicy.SOURCE_MATCHING, null))
    }

    @Test
    fun `a request subslot narrows the candidates before ranking`() {
        assertEquals(4 to 32, chosen(FidelityPolicy.WIDE, null, subslot = 4))
        assertEquals(4 to 24, chosen(FidelityPolicy.SOURCE_MATCHING, 24, subslot = 4))
        assertEquals(3 to 24, chosen(FidelityPolicy.BIT_PERFECT, 24, subslot = 3))
    }

    @Test
    fun `equal candidates under every policy break on alt setting then interface number`() {
        val twin = function(stream(2, 1, 4, 24), stream(1, 2, 4, 24), stream(1, 1, 4, 24))
        for (policy in FidelityPolicy.entries) {
            val planned = plan(twin, PlaybackRequest(48_000, 2, sourceBitDepth = 24), policy = policy)
            assertEquals("$policy", 1 to 1, planned.interfaceNumber to planned.altSetting)
        }
    }

    // ---- UAC2 rate admission reaches the plan (reference RegimeAdmissionFilter.kt:120-123) ----

    @Test
    fun `a UAC2 rate is admitted only inside the range the device reported`() {
        val range = RateRange.Ranges(listOf(RateSubRange(44_100, 48_000, 3_900)))
        val raw = Functions.uac2()
        assertEquals(44_100, plan(raw, PlaybackRequest(44_100, 2, subslotBytes = 4), range = range).sampleRateHz)
        assertEquals(48_000, plan(raw, PlaybackRequest(48_000, 2, subslotBytes = 4), range = range).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(raw, PlaybackRequest(46_000, 2, subslotBytes = 4), range = range))
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(raw, PlaybackRequest(96_000, 2, subslotBytes = 4), range = range))
    }

    @Test
    fun `with no range or an unknown range a UAC2 rate is admitted only from the fallback list`() {
        val raw = Functions.uac2()
        assertEquals(96_000, plan(raw, PlaybackRequest(96_000, 2, subslotBytes = 4)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(raw, PlaybackRequest(8_000, 2, subslotBytes = 4)))
        val unknown = RateRange.Unknown(io.github.magosvox.libuac.diagnostics.ControlOutcome.TransferFailed(-1))
        val roomy = Functions.uac2(maxPacket = (0b11 shl 11) or 2047)
        assertEquals(1_536_000, plan(roomy, PlaybackRequest(1_536_000, 2, subslotBytes = 4), range = unknown).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(raw, PlaybackRequest(50_000, 2, subslotBytes = 4), range = unknown))
    }
}
