// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Feature Unit bmaControls decoding (UAC1 one bit per control and a variable bControlSize; UAC2
 * two bits per control in a fixed four bytes) and the walk from an alt's bTerminalLink to its
 * Feature Unit, including composite devices whose audio functions reuse entity identifiers.
 */
class FeatureUnitTest {

    // ---- decoding ----

    private fun uac1Unit(controlSize: Int, perChannel: List<Long>): FeatureUnit {
        val raw = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.featureUnit1(2, 1, controlSize, perChannel))
        return parseConfiguration(raw).function!!.entity(2) as FeatureUnit
    }

    private fun uac2Unit(perChannel: List<Long>): FeatureUnit {
        val raw = Desc.blob(Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.featureUnit2(2, 1, perChannel))
        return parseConfiguration(raw).function!!.entity(2) as FeatureUnit
    }

    @Test
    fun `UAC1 bits D0 and D1 are mute and volume, present with no read-only distinction`() {
        val unit = uac1Unit(1, listOf(0x03, 0x02, 0x00))
        assertEquals(
            mapOf(FeatureUnitControl.MUTE to ControlPresence.PRESENT, FeatureUnitControl.VOLUME to ControlPresence.PRESENT),
            unit.channels[0].controls,
        )
        assertEquals(mapOf(FeatureUnitControl.VOLUME to ControlPresence.PRESENT), unit.channels[1].controls)
        assertTrue(unit.channels[2].controls.isEmpty())
        assertEquals(listOf(0, 1, 2), unit.channels.map { it.channelIndex })
    }

    @Test
    fun `UAC1 controls past the first byte need a bControlSize of two`() {
        val twoBytes = uac1Unit(2, listOf(0x0300L, 0x0000L)) // D8 bass boost, D9 loudness
        assertEquals(
            setOf(FeatureUnitControl.BASS_BOOST, FeatureUnitControl.LOUDNESS),
            twoBytes.channels[0].controls.keys,
        )
        val oneByte = uac1Unit(1, listOf(0xFFL, 0x00L))
        assertTrue(FeatureUnitControl.BASS_BOOST !in oneByte.channels[0].controls)
        assertEquals(8, oneByte.channels[0].controls.size)
    }

    @Test
    fun `UAC1 reserved bits above D9 never become UAC2-only controls`() {
        val unit = uac1Unit(2, listOf(0xFC00L, 0x0000L))
        assertTrue(unit.channels[0].controls.isEmpty())
    }

    @Test
    fun `UAC1 channel count follows bLength and bControlSize`() {
        assertEquals(3, uac1Unit(1, listOf(0x03, 0x00, 0x00)).channels.size)
        assertEquals(3, uac1Unit(3, listOf(0x03, 0x00, 0x00)).channels.size)
        assertEquals(7, uac1Unit(1, List(7) { 0x03 }).channels.size)
    }

    @Test
    fun `UAC2 bit pairs 01 and 11 are read-only and programmable, 00 and 10 are absent`() {
        val master = Desc.pair(0, 3) or Desc.pair(1, 1) or Desc.pair(2, 2) // mute 11, volume 01, bass 10
        val unit = uac2Unit(listOf(master, 0, 0))
        assertEquals(
            mapOf(FeatureUnitControl.MUTE to ControlPresence.HOST_PROGRAMMABLE, FeatureUnitControl.VOLUME to ControlPresence.READ_ONLY),
            unit.channels[0].controls,
        )
    }

    @Test
    fun `UAC2 controls beyond the tenth read from the upper bytes`() {
        val unit = uac2Unit(listOf(Desc.pair(10, 3) or Desc.pair(14, 1), 0, 0)) // input gain, overflow
        assertEquals(
            mapOf(FeatureUnitControl.INPUT_GAIN to ControlPresence.HOST_PROGRAMMABLE, FeatureUnitControl.OVERFLOW to ControlPresence.READ_ONLY),
            unit.channels[0].controls,
        )
    }

    @Test
    fun `UAC2 per-channel volume with no master`() {
        val unit = uac2Unit(listOf(0L, Desc.pair(1, 3), Desc.pair(1, 3)))
        assertTrue(unit.channels[0].controls.isEmpty())
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, unit.channels[1].controls[FeatureUnitControl.VOLUME])
        assertEquals(ControlPresence.HOST_PROGRAMMABLE, unit.channels[2].controls[FeatureUnitControl.VOLUME])
    }

    @Test
    fun `a length that does not divide into whole control runs is no Feature Unit`() {
        // reference: FeatureUnitParser.kt:86-90 and 166-168
        val uac1 = Desc.featureUnit1(2, 1, 2, listOf(0x0003L, 0x0002L, 0x0002L))
        val padded1 = (uac1 + Desc.bytes(0)).also { it[0] = (uac1.size + 1).toByte() }
        val head1 = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)))
        assertNull(parseConfiguration(head1 + padded1).function!!.entity(2))
        assertTrue(parseConfiguration(head1 + uac1).function!!.entity(2) is FeatureUnit)
        val uac2 = Desc.featureUnit2(2, 1, listOf(Desc.pair(1, 3), 0L, 0L))
        val padded2 = (uac2 + Desc.bytes(0, 0)).also { it[0] = (uac2.size + 2).toByte() }
        val head2 = Desc.blob(Desc.acInterface(0, 0x20), Desc.acHeader2())
        assertNull(parseConfiguration(head2 + padded2).function!!.entity(2))
        assertTrue(parseConfiguration(head2 + uac2).function!!.entity(2) is FeatureUnit)
    }

    @Test
    fun `a UAC1 Feature Unit needs at least one whole control run, a UAC2 one at least 10 bytes`() {
        val head1 = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)))
        val none = Desc.featureUnit1(2, 1, 1, emptyList())
        assertNull(parseConfiguration(head1 + none).function!!.entity(2))
        val head2 = Desc.blob(Desc.acInterface(0, 0x20), Desc.acHeader2())
        val short = Desc.featureUnit2(2, 1, emptyList())
        assertNull(parseConfiguration(head2 + short).function!!.entity(2))
    }

    @Test
    fun `UAC2 selector values are the position plus one`() {
        assertEquals(1, FeatureUnitControl.MUTE.selector)
        assertEquals(2, FeatureUnitControl.VOLUME.selector)
        assertEquals(0x0B, FeatureUnitControl.INPUT_GAIN.selector)
        assertTrue(FeatureUnitControl.entries.filter { it.inUac1 }.all { it.selector <= 10 })
    }

    // ---- terminal-link walk ----

    /** One UAC1 function: IT it -> FU fu -> OT ot, and a stream alt whose bTerminalLink is [link]. */
    private fun uac1Function(ac: Int, stream: Int, link: Int, fuVolume: Boolean): ByteArray = Desc.blob(
        Desc.acInterface(ac), Desc.acHeader1(listOf(stream)),
        Desc.inputTerminal1(1), Desc.featureUnit1(2, 1, 1, listOf(if (fuVolume) 0x02L else 0x01L, 0, 0)),
        Desc.outputTerminal1(3, 0x0301, 2),
        Desc.asInterface(stream, 0, 0),
        Desc.asInterface(stream, 1, 1), Desc.asGeneral1(link), Desc.format1Discrete(listOf(48000)),
        Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
    )

    @Test
    fun `a composite device is one function, the first AudioControl interface, and its unit is the first function's`() {
        // reference: DescriptorScanner.kt:701-713,736. Both functions reuse the identifiers 1, 2 and 3.
        val raw = Desc.blob(uac1Function(0, 1, 1, fuVolume = true), uac1Function(2, 3, 1, fuVolume = false))
        val function = parseConfiguration(raw).function!!
        assertEquals(0, function.controlInterface)
        assertEquals(listOf(1, 3), function.streams.map { it.interfaceNumber })
        val unit = function.volumeFeatureUnit()!!
        assertEquals(2, unit.id)
        assertTrue(FeatureUnitControl.VOLUME in unit.channels[0].controls)
        assertTrue(FeatureUnitControl.MUTE !in unit.channels[0].controls)
    }

    // ---- the volume unit: the first speaker Output Terminal's Feature Unit ----

    @Test
    fun `the volume unit is the Feature Unit at the source of the first speaker Output Terminal`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1, 2)),
            Desc.inputTerminal1(1), Desc.inputTerminal1(2),
            Desc.featureUnit1(4, 1, 1, listOf(0x02, 0, 0)), Desc.featureUnit1(5, 2, 1, listOf(0x01, 0, 0)),
            Desc.outputTerminal1(7, 0x0605, 5), Desc.outputTerminal1(6, 0x0301, 4),
        )
        assertEquals(4, parseConfiguration(raw).function!!.volumeFeatureUnit()!!.id)
    }

    @Test
    fun `speaker terminal types are 0x03xx, nothing else counts`() {
        for ((type, found) in listOf(0x0300 to true, 0x0301 to true, 0x03FF to true, 0x0201 to false, 0x0101 to false, 0x0402 to false, 0x0605 to false)) {
            val raw = Desc.blob(
                Desc.acInterface(0), Desc.acHeader1(listOf(1)),
                Desc.inputTerminal1(1), Desc.featureUnit1(2, 1, 1, listOf(0x02, 0, 0)), Desc.outputTerminal1(3, type, 2),
            )
            assertEquals("type $type", found, parseConfiguration(raw).function!!.volumeFeatureUnit() != null)
        }
    }

    @Test
    fun `only the unit directly upstream of the terminal counts, never one past a selector or mixer`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)),
            Desc.inputTerminal1(1),
            Desc.featureUnit1(2, 1, 1, listOf(0x02, 0, 0)), Desc.selectorUnit1(3, listOf(2)),
            Desc.outputTerminal1(5, 0x0301, 3),
        )
        assertNull(parseConfiguration(raw).function!!.volumeFeatureUnit())
    }

    @Test
    fun `a Feature Unit that feeds another is not walked through, the one at the terminal is taken`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)),
            Desc.inputTerminal1(1),
            Desc.featureUnit1(2, 1, 1, listOf(0x02, 0, 0)), Desc.featureUnit1(4, 2, 1, listOf(0x01, 0, 0)),
            Desc.outputTerminal1(5, 0x0301, 4),
        )
        assertEquals(4, parseConfiguration(raw).function!!.volumeFeatureUnit()!!.id)
    }

    @Test
    fun `no speaker terminal, or one whose source is not a Feature Unit, gives no volume unit`() {
        val capture = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)),
            Desc.inputTerminal1(1, type = 0x0201), Desc.featureUnit1(2, 1, 1, listOf(0x02, 0, 0)),
            Desc.outputTerminal1(3, 0x0101, 2),
        )
        assertNull(parseConfiguration(capture).function!!.volumeFeatureUnit())
        val direct = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.inputTerminal1(1), Desc.outputTerminal1(3, 0x0301, 1))
        assertNull(parseConfiguration(direct).function!!.volumeFeatureUnit())
        assertNull(parseConfiguration(Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)))).function!!.volumeFeatureUnit())
    }

    @Test(timeout = 5000)
    fun `a source cycle between units terminates`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)),
            Desc.inputTerminal1(1), Desc.featureUnit1(2, 3, 1, listOf(0x02, 0, 0)), Desc.featureUnit1(3, 2, 1, listOf(0x02, 0, 0)),
            Desc.outputTerminal1(4, 0x0301, 2),
        )
        val function = parseConfiguration(raw).function!!
        assertEquals(2, function.volumeFeatureUnit()!!.id)
        assertNull(function.entity(99))
    }

    @Test
    fun `the first AudioControl interface wins for UAC2 too`() {
        fun function(first: Int, fuId: Int, volume: Boolean) = Desc.blob(
            Desc.iad(first, 2, 0x20),
            Desc.acInterface(first, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
            Desc.inputTerminal2(1, 10),
            Desc.featureUnit2(fuId, 1, listOf(if (volume) Desc.pair(1, 3) else Desc.pair(0, 3), 0, 0)),
            Desc.outputTerminal2(3, 0x0301, fuId, 10),
            Desc.asInterface(first + 1, 0, 0, 0x20),
            Desc.asInterface(first + 1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val config = parseConfiguration(Desc.blob(function(0, 2, volume = true), function(2, 5, volume = false)))
        val fn = config.function!!
        assertEquals(listOf(1, 3), fn.streams.map { it.interfaceNumber })
        assertEquals(2, fn.volumeFeatureUnit()!!.id)
        assertTrue(FeatureUnitControl.VOLUME in fn.volumeFeatureUnit()!!.channels[0].controls)
    }
}
