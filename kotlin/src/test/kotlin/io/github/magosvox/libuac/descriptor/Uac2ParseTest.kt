// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.altOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UAC2 descriptor layouts, built from USB Audio 2.0 Tables 4-4 to 4-13 and 4-26 to 4-35
 * (page numbers in [Desc]), read through [parseConfiguration].
 */
class Uac2ParseTest {

    /** Clock 10 (internal programmable, SOF-synced) -> IT 1 -> FU 2 -> OT 3 -> OT clocked by 10. */
    private fun function(
        clockAttributes: Int = 0x07,
        clockControls: Int = 0x07,
        stream: ByteArray,
    ): ByteArray = Desc.blob(
        Desc.iad(0, 2, 0x20),
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(),
        Desc.clockSource(10, clockAttributes, clockControls),
        Desc.inputTerminal2(1, clock = 10),
        Desc.featureUnit2(2, 1, listOf(Desc.pair(0, 3) or Desc.pair(1, 3), 0, 0)),
        Desc.outputTerminal2(3, 0x0301, source = 2, clock = 10),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
        stream,
    )

    private fun stream(
        alt: Int = 1,
        bmFormats: Long = 0x1,
        csAttributes: Int = 0,
        csControls: Int = 0,
        maxPacket: Int = 392,
        interval: Int = 1,
    ) = Desc.blob(
        Desc.asInterface(1, alt, 2, protocol = 0x20),
        Desc.asGeneral2(terminalLink = 1, bmFormats = bmFormats),
        Desc.format2(subslot = 4, bits = 24),
        Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, maxPacket, interval),
        Desc.csEndpoint2(csAttributes, csControls, lockDelayUnits = 2, lockDelay = 0x0040),
        Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
    )

    private fun parse(stream: ByteArray = stream()) = parseConfiguration(function(stream = stream)).function!!

    @Test
    fun `the function is UAC2 with its bcdADC and AudioControl interface`() {
        val function = parse()
        assertEquals(UacVersion.UAC2, function.version)
        assertEquals(0x0200, function.bcdAdc)
        assertEquals(0, function.controlInterface)
    }

    @Test
    fun `clock source type SOF flag and control pairs come from Table 4-6`() {
        val clock = parse().entity(10) as ClockSource
        assertEquals(ClockType.INTERNAL_PROGRAMMABLE, clock.type)
        assertTrue(clock.syncedToSof)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, clock.frequencyControl)
        assertEquals(ControlPresence.READ_ONLY, clock.validityControl)
    }

    @Test
    fun `each clock type value maps to its type`() {
        val types = (0..3).map { attributes ->
            val raw = function(clockAttributes = attributes, clockControls = 0x00, stream = stream())
            (parseConfiguration(raw).function!!.entity(10) as ClockSource).type
        }
        assertEquals(
            listOf(ClockType.EXTERNAL, ClockType.INTERNAL_FIXED, ClockType.INTERNAL_VARIABLE, ClockType.INTERNAL_PROGRAMMABLE),
            types,
        )
    }

    @Test
    fun `fixed clock with the SOF bit clear and absent controls`() {
        val raw = function(clockAttributes = 0x01, clockControls = 0x00, stream = stream())
        val clock = parseConfiguration(raw).function!!.entity(10) as ClockSource
        assertEquals(ClockType.INTERNAL_FIXED, clock.type)
        assertFalse(clock.syncedToSof)
        assertEquals(ControlPresence.ABSENT, clock.frequencyControl)
        assertEquals(ControlPresence.ABSENT, clock.validityControl)
    }

    @Test
    fun `clock selector lists its pins in order with its control presence`() {
        val raw = Desc.blob(
            Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(),
            Desc.clockSource(10, 0x01, 0x01), Desc.clockSource(11, 0x00, 0x00),
            Desc.clockSelector(12, listOf(11, 10), bmControls = 0x03),
        )
        val selector = parseConfiguration(raw).function!!.entity(12) as ClockSelector
        assertEquals(listOf(11, 10), selector.sourceIds)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, selector.selectorControl)
    }

    @Test
    fun `clock multiplier reports numerator and denominator control presence separately`() {
        val raw = Desc.blob(
            Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(),
            Desc.clockSource(10, 0x01, 0x00),
            Desc.clockMultiplier(13, source = 10, bmControls = 0b0111), // numerator 11, denominator 01
        )
        val multiplier = parseConfiguration(raw).function!!.entity(13) as ClockMultiplier
        assertEquals(10, multiplier.sourceId)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, multiplier.numeratorControl)
        assertEquals(ControlPresence.READ_ONLY, multiplier.denominatorControl)
    }

    @Test
    fun `terminals carry their clock entity`() {
        val function = parse()
        assertEquals(10, (function.entity(1) as InputTerminal).clockSourceId)
        val output = function.entity(3) as OutputTerminal
        assertEquals(10, output.clockSourceId)
        assertEquals(2, output.sourceId)
    }

    @Test
    fun `AS_GENERAL fields come from Table 4-27`() {
        val general = parse().altOf(1, 1)!!.general as AsGeneral.Uac2
        assertEquals(1, general.terminalLink)
        assertEquals(1, general.formatType)
        assertEquals(1L, general.bmFormats)
        assertEquals(2, general.channels)
        assertEquals(3L, general.channelConfig)
        assertFalse(general.rawData)
    }

    @Test
    fun `bmFormats bit 31 is the raw data flag`() {
        val alt = parse(stream(bmFormats = 0x8000_0000L)).altOf(1, 1)!!
        assertTrue((alt.general as AsGeneral.Uac2).rawData)
        assertTrue((alt.format as AltFormat.Typed).rawData)
    }

    @Test
    fun `bmFormats with bit 31 clear and PCM bit set is not raw data`() {
        val alt = parse(stream(bmFormats = 0x7FFF_FFFFL)).altOf(1, 1)!!
        assertFalse((alt.format as AltFormat.Typed).rawData)
    }

    @Test
    fun `Type I gives subslot bytes bit resolution and channels from AS_GENERAL, with no rates`() {
        val format = parse().altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(1, format.formatType)
        assertEquals(4, format.subslotBytes)
        assertEquals(24, format.bitResolution)
        assertEquals(2, format.channels)
        assertNull(format.rates)
    }

    @Test
    fun `class-specific endpoint controls are bit pairs in bmControls and have no sampling control`() {
        val cs = parse(stream(csAttributes = 0x80, csControls = 0b00_11_01_11)).altOf(1, 1)!!.endpoints[0].classSpecific!!
        assertTrue(cs.maxPacketsOnly)
        assertFalse(cs.samplingFrequencyControl)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, cs.pitchControl)
        assertEquals(ControlPresence.READ_ONLY, cs.dataOverrunControl)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, cs.dataUnderrunControl)
    }

    @Test
    fun `lock delay units and value come from Table 4-34`() {
        val cs = parse().altOf(1, 1)!!.endpoints[0].classSpecific!!
        assertEquals(2, cs.lockDelayUnits)
        assertEquals(0x0040, cs.lockDelay)
    }

    @Test
    fun `the feedback endpoint has no class-specific descriptor`() {
        assertNull(parse().altOf(1, 1)!!.endpoints[1].classSpecific)
    }

    @Test
    fun `an interface association grouping the AudioControl and stream interfaces gives the one function`() {
        val config = parseConfiguration(function(stream = stream()))
        assertEquals(listOf(1), config.function!!.streams.map { it.interfaceNumber })
    }

    // ---- AS_GENERAL length and the raw-data flag ----

    private fun altOf(vararg parts: ByteArray) = parseConfiguration(
        Desc.blob(Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00), Desc.asInterface(1, 1, 1, protocol = 0x20), *parts),
    ).function!!.streams.single().alts.single()

    private fun asGeneralOfLength(length: Int): ByteArray =
        Desc.asGeneral2(1).copyOf(length).also { it[0] = length.toByte() }

    @Test
    fun `an AS_GENERAL of 9 bytes keeps its terminal link and has no bmFormats, 10 has bmFormats, 11 the channel count`() {
        val ep = Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1)
        val nine = altOf(asGeneralOfLength(9), Desc.format2(4, 24), ep)
        assertEquals(1, nine.terminalLink)
        assertTrue(nine.format is AltFormat.Typed)
        val ten = altOf(asGeneralOfLength(10), Desc.format2(4, 24), ep)
        assertEquals(0x1L, (ten.general as AsGeneral.Uac2).bmFormats)
        assertNull((ten.general as AsGeneral.Uac2).channels)
        val eleven = altOf(asGeneralOfLength(11), Desc.format2(4, 24), ep)
        assertEquals(2, (eleven.general as AsGeneral.Uac2).channels)
    }

    @Test
    fun `the raw-data flag does not depend on the order of the Format Type and AS_GENERAL descriptors`() {
        val general = Desc.asGeneral2(1, bmFormats = 0x8000_0000L)
        val ep = Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1)
        for (alt in listOf(altOf(general, Desc.format2(4, 24), ep), altOf(Desc.format2(4, 24), general, ep))) {
            val format = alt.format as AltFormat.Typed
            assertTrue(format.rawData)
        }
    }

    // ---- entity lengths as the reference scanner registers them (DescriptorScanner.kt:907-985) ----

    private fun cut(bytes: ByteArray, length: Int) = bytes.copyOf(length).also { it[0] = length.toByte() }

    private fun entitiesOf(vararg entities: ByteArray, header: ByteArray = Desc.acHeader2()) =
        parseConfiguration(Desc.blob(Desc.acInterface(0, protocol = 0x20), header, *entities)).function!!

    @Test
    fun `a Clock Source is registered from 4 bytes, its validity control from 6, else absent`() {
        val full = Desc.clockSource(10, 0x07, 0x07)
        for (length in 4..5) {
            val source = entitiesOf(cut(full, length)).entity(10) as ClockSource
            assertEquals("length $length", ControlPresence.ABSENT, source.validityControl)
        }
        assertNull(entitiesOf(cut(full, 3)).entity(10))
        val six = entitiesOf(cut(full, 6)).entity(10) as ClockSource
        assertEquals(ControlPresence.READ_ONLY, six.validityControl)
    }

    @Test
    fun `a Clock Source is registered under a UAC1 header too`() {
        val function = entitiesOf(Desc.clockSource(10, 0x07, 0x07), header = Desc.acHeader1(listOf(1)))
        assertEquals(UacVersion.UAC1, function.version)
        assertTrue(function.entity(10) is ClockSource)
    }

    @Test
    fun `a Clock Multiplier is registered from 5 bytes, under either release`() {
        val full = Desc.clockMultiplier(20, 10, 0x05)
        assertEquals(10, (entitiesOf(cut(full, 5)).entity(20) as ClockMultiplier).sourceId)
        assertNull(entitiesOf(cut(full, 4)).entity(20))
        val uac1 = entitiesOf(cut(full, 5), header = Desc.acHeader1(listOf(1)))
        assertEquals(10, (uac1.entity(20) as ClockMultiplier).sourceId)
    }

    @Test
    fun `a UAC2 Output Terminal is accepted from 8 bytes and names its clock from 9`() {
        val full = Desc.outputTerminal2(3, 0x0301, source = 2, clock = 10)
        val eight = entitiesOf(cut(full, 8)).entity(3) as OutputTerminal
        assertEquals(2, eight.sourceId)
        assertNull(eight.clockSourceId)
        assertEquals(10, (entitiesOf(cut(full, 9)).entity(3) as OutputTerminal).clockSourceId)
        assertNull(entitiesOf(cut(full, 7)).entity(3))
    }

    // ---- one function per device: the first AudioControl interface wins (DescriptorScanner.kt:701-713,736) ----

    @Test
    fun `the first AudioControl interface owns every stream and later control descriptors are ignored`() {
        val raw = Desc.blob(
            Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x07, 0x07),
            Desc.inputTerminal2(1, clock = 10),
            Desc.acInterface(5, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(11, 0x07, 0x07),
            Desc.asInterface(1, 1, 1, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
            Desc.asInterface(6, 1, 1, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x02, Desc.ISO_ADAPTIVE_DATA, 392, 1),
        )
        val config = parseConfiguration(raw)
        val function = config.function!!
        assertEquals(0, function.controlInterface)
        assertEquals(listOf(1, 6), function.streams.map { it.interfaceNumber })
        assertTrue(function.entity(10) is ClockSource)
        assertNull(function.entity(11))
    }
}
