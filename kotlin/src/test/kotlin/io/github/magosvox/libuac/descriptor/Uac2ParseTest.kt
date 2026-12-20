// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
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

    private fun parse(stream: ByteArray = stream()) = parseConfiguration(function(stream = stream)).functions.single()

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
            (parseConfiguration(raw).functions.single().entity(10) as ClockSource).type
        }
        assertEquals(
            listOf(ClockType.EXTERNAL, ClockType.INTERNAL_FIXED, ClockType.INTERNAL_VARIABLE, ClockType.INTERNAL_PROGRAMMABLE),
            types,
        )
    }

    @Test
    fun `fixed clock with the SOF bit clear and absent controls`() {
        val raw = function(clockAttributes = 0x01, clockControls = 0x00, stream = stream())
        val clock = parseConfiguration(raw).functions.single().entity(10) as ClockSource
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
        val selector = parseConfiguration(raw).functions.single().entity(12) as ClockSelector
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
        val multiplier = parseConfiguration(raw).functions.single().entity(13) as ClockMultiplier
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
        val general = parse().alt(1, 1)!!.general as AsGeneral.Uac2
        assertEquals(1, general.terminalLink)
        assertEquals(1, general.formatType)
        assertEquals(1L, general.bmFormats)
        assertEquals(2, general.channels)
        assertEquals(3L, general.channelConfig)
        assertFalse(general.rawData)
    }

    @Test
    fun `bmFormats bit 31 is the raw data flag`() {
        val alt = parse(stream(bmFormats = 0x8000_0000L)).alt(1, 1)!!
        assertTrue((alt.general as AsGeneral.Uac2).rawData)
        assertTrue((alt.format as AltFormat.Typed).rawData)
    }

    @Test
    fun `bmFormats with bit 31 clear and PCM bit set is not raw data`() {
        val alt = parse(stream(bmFormats = 0x7FFF_FFFFL)).alt(1, 1)!!
        assertFalse((alt.format as AltFormat.Typed).rawData)
    }

    @Test
    fun `Type I gives subslot bytes bit resolution and channels from AS_GENERAL, with no rates`() {
        val format = parse().alt(1, 1)!!.format as AltFormat.Typed
        assertEquals(FormatKind.TYPE_I, format.kind)
        assertEquals(4, format.subslotBytes)
        assertEquals(24, format.bitResolution)
        assertEquals(2, format.channels)
        assertNull(format.rates)
    }

    @Test
    fun `class-specific endpoint controls are bit pairs in bmControls and have no sampling control`() {
        val cs = parse(stream(csAttributes = 0x80, csControls = 0b00_11_01_11)).alt(1, 1)!!.endpoints[0].classSpecific!!
        assertTrue(cs.maxPacketsOnly)
        assertFalse(cs.samplingFrequencyControl)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, cs.pitchControl)
        assertEquals(ControlPresence.READ_ONLY, cs.dataOverrunControl)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, cs.dataUnderrunControl)
    }

    @Test
    fun `lock delay units and value come from Table 4-34`() {
        val cs = parse().alt(1, 1)!!.endpoints[0].classSpecific!!
        assertEquals(2, cs.lockDelayUnits)
        assertEquals(0x0040, cs.lockDelay)
    }

    @Test
    fun `the feedback endpoint has no class-specific descriptor`() {
        assertNull(parse().alt(1, 1)!!.endpoints[1].classSpecific)
    }

    @Test
    fun `an interface association grouping the AudioControl and stream interfaces gives one function`() {
        val config = parseConfiguration(function(stream = stream()))
        assertEquals(1, config.functions.size)
        assertEquals(listOf(1), config.functions.single().streams.map { it.interfaceNumber })
    }

    // ---- AS_GENERAL length and the raw-data flag ----

    private fun altOf(vararg parts: ByteArray) = parseConfiguration(
        Desc.blob(Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00), Desc.asInterface(1, 1, 1, protocol = 0x20), *parts),
    ).functions.single().streams.single().alts.single()

    private fun asGeneralOfLength(length: Int): ByteArray =
        Desc.asGeneral2(1).copyOf(length).also { it[0] = length.toByte() }

    @Test
    fun `an AS_GENERAL shorter than 10 bytes is truncated`() {
        val alt = altOf(asGeneralOfLength(9), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1))
        assertEquals(AltFormat.Unsupported(UnsupportedCodes.AS_GENERAL_TRUNCATED), alt.format)
    }

    @Test
    fun `an AS_GENERAL of 10 bytes has bmFormats but no channel count, 11 has the count`() {
        val ten = altOf(asGeneralOfLength(10), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1))
        assertEquals(null, (ten.general as AsGeneral.Uac2).channels)
        assertEquals(0x1L, (ten.general as AsGeneral.Uac2).bmFormats)
        val eleven = altOf(asGeneralOfLength(11), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1))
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
}
