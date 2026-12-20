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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Descriptors that repeat inside one alt or one function: the format fields of an alt accumulate across its FORMAT_TYPE descriptors, a later
 * AS_GENERAL fills only what it carries, and a repeated entity identifier is replaced by the last
 * one. A Format Type with `bFormatType` 6 is raw data.
 */
class DuplicateDescriptorTest {

    private val uac1Head = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
    private val uac2Head = Desc.blob(
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
    )

    private fun uac1Format(vararg parts: ByteArray): AltFormat? {
        val alt = Desc.blob(Desc.asInterface(1, 1, 0), Desc.asGeneral1(1), *parts)
        return parseConfiguration(uac1Head + alt).function!!.altOf(1, 1)!!.format
    }

    private fun uac2Format(vararg parts: ByteArray): AltFormat? {
        val alt = Desc.blob(Desc.asInterface(1, 1, 0, protocol = 0x20), Desc.asGeneral2(1), *parts)
        return parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!.format
    }

    private fun shortened(descriptor: ByteArray, length: Int): ByteArray =
        descriptor.copyOf(length).also { it[0] = length.toByte() }

    // ---- raw data by bFormatType 6 ----

    @Test
    fun `bFormatType 6 is raw data in UAC1 and in UAC2, whatever bmFormats says`() {
        val uac1 = uac1Format(Desc.format1Discrete(listOf(88_200), formatType = 6, subframe = 4, bits = 32)) as AltFormat.Typed
        assertTrue(uac1.rawData)
        assertEquals(6, uac1.formatType)
        val uac2 = uac2Format(Desc.format2(4, 32, formatType = 6)) as AltFormat.Typed
        assertTrue(uac2.rawData)
        assertEquals(6, uac2.formatType)
    }

    @Test
    fun `bFormatType 1 without bmFormats bit 31 is not raw data, and bit 31 alone still is`() {
        assertFalse((uac2Format(Desc.format2(4, 32)) as AltFormat.Typed).rawData)
        val alt = Desc.blob(Desc.asInterface(1, 1, 0, protocol = 0x20), Desc.asGeneral2(1, bmFormats = 0x8000_0000L), Desc.format2(4, 32))
        val format = parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertTrue(format.rawData)
    }

    // ---- accumulation across FORMAT_TYPE descriptors ----

    @Test
    fun `UAC1 discrete rates accumulate across descriptors, without repeats, and a later valid descriptor sets the layout`() {
        val format = uac1Format(
            Desc.format1Discrete(listOf(44_100)),
            Desc.format1Discrete(listOf(48_000, 44_100), channels = 2, subframe = 3, bits = 24),
        ) as AltFormat.Typed
        assertEquals(SampleRates(listOf(44_100, 48_000), null), format.rates)
        assertEquals(3, format.subslotBytes)
        assertEquals(24, format.bitResolution)
    }

    @Test
    fun `a later UAC1 descriptor with an out-of-range field keeps the earlier layout and rates, and its bFormatType`() {
        val format = uac1Format(
            Desc.format1Discrete(listOf(44_100), subframe = 3, bits = 24),
            Desc.format1Discrete(listOf(96_000), formatType = 6, channels = 0, subframe = 4, bits = 32),
        ) as AltFormat.Typed
        assertEquals(SampleRates(listOf(44_100), null), format.rates)
        assertEquals(3, format.subslotBytes)
        assertEquals(24, format.bitResolution)
        assertEquals(6, format.formatType)
        assertTrue(format.rawData)
    }

    @Test
    fun `a later UAC2 descriptor replaces the layout, and a truncated one changes nothing`() {
        val replaced = uac2Format(Desc.format2(4, 24), Desc.format2(3, 24)) as AltFormat.Typed
        assertEquals(3, replaced.subslotBytes)
        val kept = uac2Format(Desc.format2(4, 24), shortened(Desc.format2(2, 16), 5)) as AltFormat.Typed
        assertEquals(4, kept.subslotBytes)
        assertEquals(24, kept.bitResolution)
    }

    // ---- AS_GENERAL ----

    @Test
    fun `a later UAC1 AS_GENERAL of 4 bytes keeps the delay and format tag, and sets the terminal link`() {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, 0), Desc.asGeneral1(1, formatTag = 0x0001, delay = 3),
            shortened(Desc.asGeneral1(7), 4), Desc.format1Discrete(listOf(48_000)),
        )
        val general = parseConfiguration(uac1Head + alt).function!!.altOf(1, 1)!!.general as AsGeneral.Uac1
        assertEquals(7, general.terminalLink)
        assertEquals(3, general.delay)
        assertEquals(1, general.formatTag)
    }

    @Test
    fun `a later UAC2 AS_GENERAL of 4 bytes keeps bmFormats and the channel count`() {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, 0, protocol = 0x20), Desc.asGeneral2(1, bmFormats = 0x8000_0000L, channels = 6),
            shortened(Desc.asGeneral2(9), 4), Desc.format2(4, 32),
        )
        val parsed = parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!
        val general = parsed.general as AsGeneral.Uac2
        assertEquals(9, general.terminalLink)
        assertTrue(general.rawData)
        assertEquals(6, general.channels)
        assertEquals(6, (parsed.format as AltFormat.Typed).channels)
    }

    // ---- entity identifiers ----

    @Test
    fun `a repeated Clock Source identifier is replaced by the last descriptor`() {
        val raw = Desc.blob(
            Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(),
            Desc.clockSource(10, 0x01, 0x00), Desc.clockSource(10, 0x03, 0x07),
        )
        val sources = parseConfiguration(raw).function!!.entities.filterIsInstance<ClockSource>()
        assertEquals(1, sources.size)
        assertEquals(ClockType.INTERNAL_PROGRAMMABLE, sources.single().type)
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, sources.single().frequencyControl)
        assertEquals(ControlPresence.READ_ONLY, sources.single().validityControl)
    }
}
