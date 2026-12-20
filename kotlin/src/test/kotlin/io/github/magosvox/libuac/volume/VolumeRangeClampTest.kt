// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeRangeClampTest {

    @Test
    fun `null range - db well above 0 clamps to 0`() {
        assertEquals(0f, VolumeRange.clampAndSnap(5f, null), 1e-6f)
    }

    @Test
    fun `null range - db well below -60 clamps to -60`() {
        assertEquals(-60f, VolumeRange.clampAndSnap(-200f, null), 1e-6f)
    }

    @Test
    fun `null range - db in envelope passes through unchanged`() {
        assertEquals(-20f, VolumeRange.clampAndSnap(-20f, null), 1e-6f)
    }

    @Test
    fun `null range - exactly at floor and ceiling preserved`() {
        assertEquals(-60f, VolumeRange.clampAndSnap(-60f, null), 1e-6f)
        assertEquals(0f, VolumeRange.clampAndSnap(0f, null), 1e-6f)
    }

    @Test
    fun `db far above maxDb is clamped to a grid-aligned value at-or-below maxDb`() {
        val range = VolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 1f)
        val result = VolumeRange.clampAndSnap(50f, range)
        assertTrue("result ($result) must be ≤ maxDb (0f)", result <= 0f)
        assertTrue("result ($result) must be ≥ usableMinDb (-40f)", result >= -40f)
    }

    @Test
    fun `db far below usableMinDb is clamped up to usableMinDb`() {
        val range = VolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 1f)
        val result = VolumeRange.clampAndSnap(-200f, range)
        assertEquals(-40f, result, 1e-5f)
    }

    @Test
    fun `headroom DAC - db = 3 with maxDb = 6 returns 3 on grid`() {
        val range = VolumeRange(usableMinDb = -30f, maxDb = 6f, resDb = 1f)
        val result = VolumeRange.clampAndSnap(3f, range)
        assertEquals(3f, result, 1e-5f)
    }

    @Test
    fun `sub-range DAC - input dB above wMAX clamps to wMAX on grid`() {
        val range = VolumeRange(usableMinDb = -30f, maxDb = -3f, resDb = 1f)
        val result = VolumeRange.clampAndSnap(0f, range)
        assertEquals(-3f, result, 1e-5f)
    }

    @Test
    fun `coarse step DAC - db halfway between grid points rounds to nearest`() {
        val range = VolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 6f)
        val result = VolumeRange.clampAndSnap(-56f, range)
        assertEquals(-54f, result, 1e-5f)
    }

    @Test
    fun `coarse step DAC - db just above a grid point snaps down`() {
        val range = VolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 6f)
        assertEquals(-54f, VolumeRange.clampAndSnap(-53f, range), 1e-5f)
    }

    @Test
    fun `fine step DAC - half-dB resolution preserved`() {
        val range = VolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.5f)
        assertEquals(-20.5f, VolumeRange.clampAndSnap(-20.3f, range), 1e-5f)
    }

    @Test
    fun `1_2 dB step - rocker increment lands on grid`() {
        val range = VolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.6f)
        assertEquals(-18.0f, VolumeRange.clampAndSnap(-18.0f, range), 1e-4f)
    }

    @Test
    fun `resDb == 0 returns clamped value without snapping`() {
        val range = VolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 0f)
        assertEquals(-20f, VolumeRange.clampAndSnap(-20f, range), 1e-5f)
    }

    @Test
    fun `snap that rounds up past maxDb is re-clamped to maxDb`() {
        val range = VolumeRange(usableMinDb = -10f, maxDb = -0.1f, resDb = 1f)
        val result = VolumeRange.clampAndSnap(-0.05f, range)
        assertTrue("result ($result) must be ≤ maxDb (-0.1)", result <= -0.1f + 1e-5f)
        assertTrue("result ($result) must be ≥ usableMinDb (-10)", result >= -10f - 1e-5f)
    }

    @Test
    fun `sentinel-clamp range - input at usableMinDb is on grid`() {
        val range = VolumeRange.fromRaw(
            rawMin = VolumeRange.SILENCE_SENTINEL,
            rawMax = 0,
            rawRes = 256,
        )!!
        assertEquals(-127f, range.usableMinDb, 0.001f)
        assertEquals(-127f, VolumeRange.clampAndSnap(-127f, range), 1e-3f)
    }

    @Test
    fun `sentinel-clamp range - db below usableMinDb clamps up to usableMinDb`() {
        val range = VolumeRange.fromRaw(
            rawMin = VolumeRange.SILENCE_SENTINEL,
            rawMax = 0,
            rawRes = 256,
        )!!
        assertEquals(-127f, VolumeRange.clampAndSnap(-130f, range), 1e-3f)
    }

    @Test
    fun `rocker path simulation - repeated coarse-step DAC stays on grid`() {
        val range = VolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 6f)
        var db = -30f
        for (i in 0 until 5) {
            db = VolumeRange.clampAndSnap(db + 1.2f, range)
            val stepsFloat = (db - range.usableMinDb) / range.resDb
            val stepsInt = stepsFloat.toInt()
            assertEquals("iteration $i: db=$db must be on 6-dB grid",
                stepsInt.toFloat(), stepsFloat, 1e-4f)
        }
    }

    @Test
    fun `output is always finite for any finite input`() {
        val range = VolumeRange(usableMinDb = -40f, maxDb = 0f, resDb = 1f)
        for (db in listOf(-1000f, -100f, -40f, -0.0001f, 0f, 0.0001f, 100f, 1000f)) {
            val result = VolumeRange.clampAndSnap(db, range)
            assertTrue("result for input $db is finite", result.isFinite())
        }
    }
}
