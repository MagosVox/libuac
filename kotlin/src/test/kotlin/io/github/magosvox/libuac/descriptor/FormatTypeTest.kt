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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FORMAT_TYPE II and IV report `Unsupported(FORMAT_TYPE_n)`; Type I and III are read; fields
 * outside the specification's range and descriptors shorter than their own counts are reported,
 * never read with a guessed layout.
 */
class FormatTypeTest {

    private val uac1Head = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
    private val uac2Head = Desc.blob(
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
    )

    private fun uac1Format(format: ByteArray): AltFormat? {
        val alt = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), format, Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        return parseConfiguration(uac1Head + alt).functions.single().alt(1, 1)!!.format
    }

    private fun uac2Format(format: ByteArray, bmFormats: Long = 1L): AltFormat? {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, 1, protocol = 0x20), Desc.asGeneral2(1, bmFormats = bmFormats), format,
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        return parseConfiguration(uac2Head + alt).functions.single().alt(1, 1)!!.format
    }

    @Test
    fun `UAC1 Type II is unsupported with its type in the code`() {
        assertEquals(AltFormat.Unsupported("FORMAT_TYPE_2"), uac1Format(Desc.format1TypeII()))
    }

    @Test
    fun `UAC2 Type II is unsupported with its type in the code`() {
        assertEquals(AltFormat.Unsupported("FORMAT_TYPE_2"), uac2Format(Desc.format2TypeII()))
    }

    @Test
    fun `UAC2 Type IV is unsupported with its type in the code`() {
        assertEquals(AltFormat.Unsupported("FORMAT_TYPE_4"), uac2Format(Desc.format2TypeIV()))
        assertEquals("FORMAT_TYPE_4", UnsupportedCodes.formatType(4))
    }

    @Test
    fun `UAC2 Type III is read with the Type I layout`() {
        val format = uac2Format(Desc.format2(subslot = 2, bits = 16, formatType = 3)) as AltFormat.Typed
        assertEquals(FormatKind.TYPE_III, format.kind)
        assertEquals(2, format.subslotBytes)
    }

    @Test
    fun `an unsupported format leaves the alt's endpoint path readable`() {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, 1, protocol = 0x20), Desc.asGeneral2(1), Desc.format2TypeII(),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val parsed = parseConfiguration(uac2Head + alt).functions.single().alt(1, 1)!!
        assertTrue(parsed.path is EndpointPath.Streaming)
        assertNotNull(parsed.general)
    }

    @Test
    fun `UAC2 raw data comes from bmFormats bit 31 and not from the Type I descriptor`() {
        val raw = uac2Format(Desc.format2(4, 32), bmFormats = 0x8000_0000L) as AltFormat.Typed
        val pcm = uac2Format(Desc.format2(4, 32), bmFormats = 0x0000_0001L) as AltFormat.Typed
        assertTrue(raw.rawData)
        assertFalse(pcm.rawData)
    }

    @Test
    fun `a UAC2 subslot size of zero is out of range`() {
        assertEquals(AltFormat.Unsupported(UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE), uac2Format(Desc.format2(0, 24)))
    }

    @Test
    fun `a UAC1 format listing more rates than its length holds is truncated`() {
        val format = Desc.format1Discrete(listOf(44100, 48000, 96000))
        format[7] = 5 // bSamFreqType claims five rates; the bytes hold three
        assertEquals(AltFormat.Unsupported(UnsupportedCodes.FORMAT_TRUNCATED), uac1Format(format))
    }

    @Test
    fun `a UAC1 channel count of zero is out of range`() {
        assertEquals(
            AltFormat.Unsupported(UnsupportedCodes.FORMAT_FIELD_OUT_OF_RANGE),
            uac1Format(Desc.format1Discrete(listOf(48000), channels = 0)),
        )
    }

    @Test
    fun `an alt with no Format Type descriptor has a null format`() {
        val alt = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        assertEquals(null, parseConfiguration(uac1Head + alt).functions.single().alt(1, 1)!!.format)
    }
}
