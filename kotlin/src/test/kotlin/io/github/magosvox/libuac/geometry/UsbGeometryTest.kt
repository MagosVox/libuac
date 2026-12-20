// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.geometry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geometry at both supported speeds. The expected numbers are worked by hand from the rules in
 * `sound/usb/helper.c` (datainterval) and `sound/usb/endpoint.c` (packets per second, packet
 * sizes) at Linux v7.3-rc7, and USB 2.0 Table 9-13 for the wMaxPacketSize bit fields.
 */
class UsbGeometryTest {

    // ---- packets per second (reference UsbIsoMath.kt:45-55, 110-119) ----

    @Test
    fun `high speed packet rate is 8000 over 2 to the bInterval minus 1, for bInterval 1 to 16`() {
        val expected = mapOf(1 to 8000, 2 to 4000, 3 to 2000, 4 to 1000, 5 to 500, 6 to 250, 7 to 125, 8 to 62, 9 to 31, 10 to 15, 11 to 7, 12 to 3, 13 to 1)
        for ((bInterval, want) in expected) {
            assertEquals("bInterval $bInterval", want, UsbGeometry.of(UsbSpeed.HIGH, bInterval, 200).packetRateHz)
        }
    }

    @Test
    fun `full speed packet rate is 1000 over bInterval, for bInterval 1 to 16`() {
        val expected = mapOf(1 to 1000, 2 to 500, 3 to 333, 4 to 250, 5 to 200, 8 to 125, 10 to 100, 16 to 62)
        for ((bInterval, want) in expected) {
            assertEquals("bInterval $bInterval", want, UsbGeometry.of(UsbSpeed.FULL, bInterval, 200).packetRateHz)
        }
    }

    @Test
    fun `a bInterval outside 1 to 16 never fits, at either speed`() {
        for (speed in UsbSpeed.entries) {
            for (bInterval in listOf(17, 255)) {
                assertFalse("$speed bInterval $bInterval", UsbGeometry.of(speed, bInterval, 0x07FF).fits(8_000, 4))
            }
        }
    }

    @Test
    fun `a bInterval of zero is read as one`() {
        for (speed in UsbSpeed.entries) assertEquals(UsbGeometry.of(speed, 1, 192).packetRateHz, UsbGeometry.of(speed, 0, 192).packetRateHz)
    }

    @Test
    fun `a high speed bInterval of 14 to 16 floors the packet rate to zero and never fits`() {
        for (bInterval in 14..16) {
            assertFalse("bInterval $bInterval", UsbGeometry.of(UsbSpeed.HIGH, bInterval, 0x07FF).fits(8_000, 4))
        }
    }

    // ---- wMaxPacketSize decoding (reference DescriptorScanner.kt:1201-1205) ----

    @Test
    fun `payload times bits 12 to 11 plus one at every speed`() {
        val raw = (0b10 shl 11) or 200
        for (speed in UsbSpeed.entries) {
            val g = UsbGeometry.of(speed, 1, raw)
            assertEquals("$speed", 600, g.maxPacketBytes)
            assertEquals(raw, g.wMaxPacketSizeRaw)
        }
    }

    @Test
    fun `bits 12 to 11 give one to four transactions`() {
        assertEquals(1024, UsbGeometry.decodeMaxPacketBytes(0x0400))
        assertEquals(2048, UsbGeometry.decodeMaxPacketBytes((0b01 shl 11) or 0x0400))
        assertEquals(3072, UsbGeometry.decodeMaxPacketBytes((0b10 shl 11) or 0x0400))
        assertEquals(4096, UsbGeometry.decodeMaxPacketBytes((0b11 shl 11) or 0x0400))
    }

    @Test
    fun `payload is bits 10 to 0 only`() {
        assertEquals(0x07FF * 4, UsbGeometry.decodeMaxPacketBytes(0xFFFF))
        assertEquals(0, UsbGeometry.decodeMaxPacketBytes(0x0800))
    }

    // ---- packet sizes (reference UsbIsoMath.kt:73-100) ----

    @Test
    fun `full speed 44100 Hz stereo 16-bit has a 45-frame larger packet and fits 180 bytes`() {
        val g = UsbGeometry.of(UsbSpeed.FULL, 1, 192)
        assertEquals(45 * 4, g.ceilPacketBytes(44100, 4))
        assertTrue(g.fits(44100, 4))
        assertFalse(UsbGeometry.of(UsbSpeed.FULL, 1, 179).fits(44100, 4))
    }

    @Test
    fun `full speed 48000 Hz stereo 24-bit needs exactly 288 bytes`() {
        assertEquals(288, UsbGeometry.of(UsbSpeed.FULL, 1, 288).ceilPacketBytes(48000, 6))
        assertTrue(UsbGeometry.of(UsbSpeed.FULL, 1, 288).fits(48000, 6))
        assertFalse(UsbGeometry.of(UsbSpeed.FULL, 1, 287).fits(48000, 6))
    }

    @Test
    fun `high speed 44100 Hz has a 6-frame larger packet`() {
        assertEquals(6 * 8, UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0100).ceilPacketBytes(44100, 8))
    }

    @Test
    fun `an exact multiple has no extra frame in its larger packet`() {
        assertEquals(12 * 8, UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0100).ceilPacketBytes(96000, 8))
    }

    @Test
    fun `a larger service interval carries more frames per packet`() {
        val fast = UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0400)
        val slow = UsbGeometry.of(UsbSpeed.HIGH, 4, 0x0400)
        assertEquals(8000, fast.packetRateHz)
        assertEquals(1000, slow.packetRateHz)
        assertEquals(6 * 8, fast.ceilPacketBytes(48000, 8))
        assertEquals(48 * 8, slow.ceilPacketBytes(48000, 8))
    }

    @Test
    fun `fits compares the larger packet with the decoded maximum, extra transactions included`() {
        // 192 kHz, 8-byte frames: 24 frames = 192 bytes per 125 us packet
        assertTrue(UsbGeometry.of(UsbSpeed.HIGH, 1, 192).fits(192000, 8))
        assertFalse(UsbGeometry.of(UsbSpeed.HIGH, 1, 191).fits(192000, 8))
        assertTrue(UsbGeometry.of(UsbSpeed.HIGH, 1, (0b01 shl 11) or 100).fits(192000, 8))
        assertTrue(UsbGeometry.of(UsbSpeed.FULL, 1, (0b01 shl 11) or 100).fits(48000, 4))
    }

    @Test
    fun `a rate or frame size at or below zero never fits`() {
        assertFalse(UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0400).fits(0, 4))
        assertFalse(UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0400).fits(48000, 0))
        assertFalse(UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0400).fits(-1, 4))
    }

    // ---- inputs ----

    @Test
    fun `speed is an input and the same descriptor values give different geometry per speed`() {
        val full = UsbGeometry.of(UsbSpeed.FULL, 4, 0x0200)
        val high = UsbGeometry.of(UsbSpeed.HIGH, 4, 0x0200)
        assertEquals(250, full.packetRateHz)
        assertEquals(1000, high.packetRateHz)
        assertEquals(UsbSpeed.FULL, full.speed)
        assertEquals(UsbSpeed.HIGH, high.speed)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wMaxPacketSize above 16 bits is rejected`() {
        UsbGeometry.of(UsbSpeed.HIGH, 1, 0x1_0000)
    }
}
