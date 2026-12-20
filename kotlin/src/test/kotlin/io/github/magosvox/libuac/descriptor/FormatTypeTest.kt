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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every Format Type is read with the Type I layout; fields outside the range the library accepts are reported and descriptors shorter than their fixed part are truncated.
 */
class FormatTypeTest {

    private val uac1Head = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
    private val uac2Head = Desc.blob(
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
    )

    private fun uac1Format(format: ByteArray): AltFormat? {
        val alt = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), format, Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        return parseConfiguration(uac1Head + alt).function!!.altOf(1, 1)!!.format
    }

    private fun uac2Format(format: ByteArray, bmFormats: Long = 1L): AltFormat? {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, 1, protocol = 0x20), Desc.asGeneral2(1, bmFormats = bmFormats), format,
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        return parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!.format
    }

    // reference: DescriptorScanner.kt:1042,1096,1368, every bFormatType is read with the Type I layout

    @Test
    fun `UAC1 Type II bytes are read with the Type I layout and keep their type`() {
        // wMaxBitRate 448 reads as channels 0xC0 (out of 1..16), so the fixed fields are not taken
        val format = uac1Format(Desc.format1TypeII()) as AltFormat.Typed
        assertEquals(2, format.formatType)
        assertEquals(0, format.channels)
        assertEquals(0, format.subslotBytes)
        assertEquals(0, format.bitResolution)
    }

    @Test
    fun `UAC1 Type II laid out with in-range Type I fields reads them`() {
        val format = uac1Format(Desc.format1Discrete(listOf(48000), formatType = 2)) as AltFormat.Typed
        assertEquals(2, format.formatType)
        assertEquals(SampleRates(listOf(48000), null), format.rates)
    }

    @Test
    fun `UAC2 Type II and Type IV are read with the Type I layout`() {
        for (type in listOf(2, 4)) {
            val format = uac2Format(Desc.format2(subslot = 4, bits = 24, formatType = type)) as AltFormat.Typed
            assertEquals(type, format.formatType)
            assertEquals(4, format.subslotBytes)
            assertEquals(24, format.bitResolution)
            assertFalse(format.rawData)
        }
    }

    @Test
    fun `UAC2 Type III is read with the Type I layout`() {
        val format = uac2Format(Desc.format2(subslot = 2, bits = 16, formatType = 3)) as AltFormat.Typed
        assertEquals(3, format.formatType)
        assertEquals(2, format.subslotBytes)
    }

    @Test
    fun `only bmFormats bit 31 makes an alt raw, whatever the format type`() {
        for (type in 1..4) {
            assertTrue((uac2Format(Desc.format2(4, 32, type), bmFormats = 0x8000_0000L) as AltFormat.Typed).rawData)
            assertFalse((uac2Format(Desc.format2(4, 32, type), bmFormats = 0x0000_0001L) as AltFormat.Typed).rawData)
        }
    }

    @Test
    fun `an unsupported format leaves the alt's endpoint path readable`() {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, 1, protocol = 0x20), Desc.asGeneral2(1), Desc.format2TypeII(),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val parsed = parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!
        assertTrue(parsed.path is EndpointPath.Streaming)
        assertNotNull(parsed.general)
    }

    @Test
    fun `a UAC2 subslot size of zero is out of range, and the fields never read stay zero`() {
        assertEquals(AltFormat.Typed(1, 0, false, 0, 24, null, false), uac2Format(Desc.format2(0, 24)))
    }

    @Test
    fun `a UAC1 format listing more rates than its length holds keeps the complete ones`() {
        val format = Desc.format1Discrete(listOf(44100, 48000, 96000))
        format[7] = 5 // bSamFreqType claims five rates; the bytes hold three
        val typed = uac1Format(format) as AltFormat.Typed
        assertEquals(SampleRates(listOf(44100, 48000, 96000), null), typed.rates)
    }

    // ---- UAC2 channel count: the AS_GENERAL byte read before the Format Type, else assumed 2 ----

    private fun uac2Alt(vararg parts: ByteArray): AltFormat.Typed {
        val alt = Desc.blob(Desc.asInterface(1, 1, 1, protocol = 0x20), *parts, Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        return parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!.format as AltFormat.Typed
    }

    @Test
    fun `a channel count of 1 to 16 in AS_GENERAL is taken`() {
        for (channels in listOf(1, 6, 16)) {
            val format = uac2Alt(Desc.asGeneral2(1, channels = channels), Desc.format2(4, 24))
            assertEquals(channels, format.channels)
            assertFalse(format.channelsAssumed)
        }
    }

    @Test
    fun `a channel count of 0 or above 16 is assumed to be 2 and flagged`() {
        for (channels in listOf(0, 17, 255)) {
            val format = uac2Alt(Desc.asGeneral2(1, channels = channels), Desc.format2(4, 24))
            assertEquals(2, format.channels)
            assertTrue(format.channelsAssumed)
        }
    }

    @Test
    fun `an AS_GENERAL read after the Format Type gives no channel hint`() {
        val format = uac2Alt(Desc.format2(4, 24), Desc.asGeneral2(1, channels = 6))
        assertEquals(2, format.channels)
        assertTrue(format.channelsAssumed)
    }

    @Test
    fun `an AS_GENERAL shorter than 10 or 11 bytes is read as far as it goes, never rejected`() {
        fun general(length: Int) = Desc.asGeneral2(7, channels = 6).copyOf(length).also { it[0] = length.toByte() }
        // reference: DescriptorScanner.kt:1005-1019, terminalLink at 4, bmFormats at 10, channels at 11
        val nine = uac2Alt(general(9), Desc.format2(4, 24))
        assertEquals(2, nine.channels)
        assertTrue(nine.channelsAssumed)
        assertFalse(nine.rawData)
        val ten = uac2Alt(general(10), Desc.format2(4, 24))
        assertTrue(ten.channelsAssumed)
        val eleven = uac2Alt(general(11), Desc.format2(4, 24))
        assertEquals(6, eleven.channels)
        val four = Desc.blob(Desc.asInterface(1, 1, 1, protocol = 0x20), general(4), Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        assertEquals(7, parseConfiguration(uac2Head + four).function!!.altOf(1, 1)!!.terminalLink)
    }

    @Test
    fun `a UAC1 channel count of zero is out of range, and the fields never read stay zero`() {
        assertEquals(
            AltFormat.Typed(1, 0, false, 0, 0, SampleRates(emptyList(), null), false),
            uac1Format(Desc.format1Discrete(listOf(48000), channels = 0)),
        )
    }

    @Test
    fun `an alt with no Format Type descriptor has a null format`() {
        val alt = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        assertEquals(null, parseConfiguration(uac1Head + alt).function!!.altOf(1, 1)!!.format)
    }
}
