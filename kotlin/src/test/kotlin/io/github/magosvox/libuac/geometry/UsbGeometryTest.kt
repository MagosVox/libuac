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

    // ---- datainterval and packets per second ----

    @Test
    fun `full speed is always one packet per millisecond whatever bInterval says`() {
        for (bInterval in listOf(0, 1, 2, 3, 4, 5, 8, 255)) {
            val g = UsbGeometry.of(UsbSpeed.FULL, bInterval, 200)
            assertEquals("bInterval $bInterval", 0, g.datainterval)
            assertEquals("bInterval $bInterval", 1000, g.packetRateHz)
        }
    }

    @Test
    fun `high speed bInterval 1 to 4 gives datainterval bInterval minus 1`() {
        val expected = mapOf(1 to (0 to 8000), 2 to (1 to 4000), 3 to (2 to 2000), 4 to (3 to 1000))
        for ((bInterval, want) in expected) {
            val g = UsbGeometry.of(UsbSpeed.HIGH, bInterval, 200)
            assertEquals("bInterval $bInterval datainterval", want.first, g.datainterval)
            assertEquals("bInterval $bInterval packets/s", want.second, g.packetRateHz)
        }
    }

    @Test
    fun `high speed bInterval outside 1 to 4 gives datainterval 0`() {
        for (bInterval in listOf(0, 5, 6, 16, 255)) {
            val g = UsbGeometry.of(UsbSpeed.HIGH, bInterval, 200)
            assertEquals("bInterval $bInterval", 0, g.datainterval)
            assertEquals("bInterval $bInterval", 8000, g.packetRateHz)
        }
    }

    // ---- wMaxPacketSize decoding ----

    @Test
    fun `at full speed the multiplier bits are not read as extra transactions`() {
        val raw = (0b10 shl 11) or 200
        val g = UsbGeometry.of(UsbSpeed.FULL, 1, raw)
        assertEquals(200, g.payloadBytes)
        assertEquals(1, g.transactionsPerInterval)
        assertEquals(200, g.bytesPerInterval)
        assertEquals(raw, g.wMaxPacketSizeRaw)
    }

    @Test
    fun `at high speed bits 12 to 11 add transactions per microframe`() {
        val none = UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0400)
        val one = UsbGeometry.of(UsbSpeed.HIGH, 1, (0b01 shl 11) or 0x0400)
        val two = UsbGeometry.of(UsbSpeed.HIGH, 1, (0b10 shl 11) or 0x0400)
        assertEquals(1, none.transactionsPerInterval)
        assertEquals(2, one.transactionsPerInterval)
        assertEquals(3, two.transactionsPerInterval)
        assertEquals(1024, none.payloadBytes)
        assertEquals(1024, none.bytesPerInterval)
        assertEquals(2048, one.bytesPerInterval)
        assertEquals(3072, two.bytesPerInterval)
    }

    @Test
    fun `payload is bits 10 to 0 only`() {
        val g = UsbGeometry.of(UsbSpeed.HIGH, 1, 0xFFFF)
        assertEquals(0x07FF, g.payloadBytes)
    }

    // ---- bytes per service interval ----

    @Test
    fun `full speed 44100 Hz stereo 16-bit alternates 176 and 180 byte packets`() {
        val g = UsbGeometry.of(UsbSpeed.FULL, 1, 192)
        assertEquals(44 * 4, g.floorPacketBytes(44100, 4))
        assertEquals(45 * 4, g.ceilPacketBytes(44100, 4))
        assertTrue(g.fits(44100, 4))
    }

    @Test
    fun `full speed 48000 Hz stereo 24-bit needs exactly 288 bytes`() {
        assertEquals(288, UsbGeometry.of(UsbSpeed.FULL, 1, 288).floorPacketBytes(48000, 6))
        assertEquals(288, UsbGeometry.of(UsbSpeed.FULL, 1, 288).ceilPacketBytes(48000, 6))
        assertTrue(UsbGeometry.of(UsbSpeed.FULL, 1, 288).fits(48000, 6))
        assertFalse(UsbGeometry.of(UsbSpeed.FULL, 1, 287).fits(48000, 6))
    }

    @Test
    fun `high speed 44100 Hz at eight packets per second thousand uses 5 or 6 frames`() {
        val g = UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0100)
        assertEquals(5 * 8, g.floorPacketBytes(44100, 8))
        assertEquals(6 * 8, g.ceilPacketBytes(44100, 8))
    }

    @Test
    fun `an exact multiple has equal floor and ceiling`() {
        val g = UsbGeometry.of(UsbSpeed.HIGH, 1, 0x0100)
        assertEquals(g.floorPacketBytes(96000, 8), g.ceilPacketBytes(96000, 8))
        assertEquals(12 * 8, g.ceilPacketBytes(96000, 8))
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
    fun `fits compares the ceiling with the whole service interval at high speed`() {
        // 192 kHz, 8-byte frames: 24 frames = 192 bytes per 125 us packet
        assertTrue(UsbGeometry.of(UsbSpeed.HIGH, 1, 192).fits(192000, 8))
        assertFalse(UsbGeometry.of(UsbSpeed.HIGH, 1, 191).fits(192000, 8))
        // The same endpoint advertising one extra transaction doubles the room.
        assertTrue(UsbGeometry.of(UsbSpeed.HIGH, 1, (0b01 shl 11) or 100).fits(192000, 8))
    }

    // ---- inputs ----

    @Test
    fun `speed is an input and the same descriptor values give different geometry per speed`() {
        val full = UsbGeometry.of(UsbSpeed.FULL, 4, 0x0200)
        val high = UsbGeometry.of(UsbSpeed.HIGH, 4, 0x0200)
        assertEquals(1000, full.packetRateHz)
        assertEquals(1000, high.packetRateHz)
        assertEquals(0, full.datainterval)
        assertEquals(3, high.datainterval)
        assertEquals(UsbSpeed.FULL, full.speed)
        assertEquals(UsbSpeed.HIGH, high.speed)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `bInterval above 255 is rejected`() {
        UsbGeometry.of(UsbSpeed.HIGH, 256, 100)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a negative bInterval is rejected`() {
        UsbGeometry.of(UsbSpeed.HIGH, -1, 100)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wMaxPacketSize above 16 bits is rejected`() {
        UsbGeometry.of(UsbSpeed.HIGH, 1, 0x1_0000)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a zero rate is rejected`() {
        UsbGeometry.of(UsbSpeed.HIGH, 1, 100).floorPacketBytes(0, 4)
    }
}
