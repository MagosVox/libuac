// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeRangeClampCeilingTest {

    private val range = VolumeRange(usableMinDb = -50f, maxDb = 0f, resDb = 0.7f)

    
    private fun oldClampAndSnap(rawDb: Float, r: VolumeRange?): Float {
        if (r == null) return rawDb.coerceIn(-60f, 0f)
        val clamped = rawDb.coerceIn(r.usableMinDb, r.maxDb)
        if (r.resDb <= 0f) return clamped
        val steps = kotlin.math.round((clamped - r.usableMinDb) / r.resDb).toInt()
        val snapped = r.usableMinDb + steps * r.resDb
        return snapped.coerceIn(r.usableMinDb, r.maxDb)
    }

    @Test
    fun `the grid step does not divide the usable minimum (the premise)`() {
        assertTrue(50f / 0.7f - Math.floor((50f / 0.7f).toDouble()) > 0.1)
    }

    @Test
    fun `a nearest grid point above the ceiling gives way to the point below it`() {
        val noCeiling = VolumeRange.clampAndSnap(-9.5f, range)
        assertEquals("without a ceiling the nearest point stands, above -9.5", -9.4f, noCeiling, 1e-4f)
        val withCeiling = VolumeRange.clampAndSnap(-9.0f, range, ceilingDb = -9.5f)
        assertEquals("the floor snap at the ceiling", -10.1f, withCeiling, 1e-4f)
        assertTrue(withCeiling <= -9.5f)
    }

    @Test
    fun `no snapped value ever exceeds the ceiling on a grid of ceilings and raw values`() {
        var ceiling = -49.9f
        while (ceiling <= 0f) {
            for (raw in listOf(-60f, -33.3f, ceiling - 0.2f, ceiling, ceiling + 0.35f, 5f)) {
                val out = VolumeRange.clampAndSnap(raw, range, ceilingDb = ceiling)
                assertTrue("raw=$raw ceiling=$ceiling out=$out", out <= ceiling + 1e-4f)
                assertTrue(out >= range.usableMinDb - 1e-4f)
                val k = (out - range.usableMinDb) / range.resDb
                assertEquals("on grid: out=$out", 0.0, (k - Math.round(k)).toDouble(), 1e-3)
            }
            ceiling += 0.37f
        }
    }

    @Test
    fun `a ceiling exactly on a grid point keeps that point`() {
        val onGrid = -50f + 50 * 0.7f
        assertEquals(onGrid, VolumeRange.clampAndSnap(-3f, range, ceilingDb = onGrid), 1e-4f)
        assertEquals(onGrid, VolumeRange.clampAndSnap(onGrid, range, ceilingDb = onGrid), 1e-4f)
    }

    @Test
    fun `a ceiling below the usable minimum floors at the usable minimum, above the maximum at the maximum`() {
        assertEquals(-50f, VolumeRange.clampAndSnap(-20f, range, ceilingDb = -80f), 1e-4f)
        val atMax = VolumeRange.clampAndSnap(-0.1f, range, ceilingDb = 25f)
        assertEquals("a loose ceiling is the range's own maximum", VolumeRange.clampAndSnap(-0.1f, range), atMax, 1e-4f)
    }

    @Test
    fun `callers without a ceiling are unchanged against the old algorithm`() {
        for (r in listOf(range, VolumeRange(-37f, 4f, 0.25f), VolumeRange(-60f, 0f, 1f), VolumeRange(-20f, 0f, 0f))) {
            var raw = -80f
            while (raw <= 15f) {
                assertEquals("raw=$raw r=$r", oldClampAndSnap(raw, r).toRawBits(), VolumeRange.clampAndSnap(raw, r).toRawBits())
                raw += 0.31f
            }
        }
    }

    @Test
    fun `a null range ignores the ceiling and keeps the fallback envelope`() {
        assertEquals(-60f, VolumeRange.clampAndSnap(-99f, null, ceilingDb = -10f), 0f)
        assertEquals(0f, VolumeRange.clampAndSnap(7f, null, ceilingDb = -10f), 0f)
        assertEquals(-5f, VolumeRange.clampAndSnap(-5f, null, ceilingDb = -10f), 0f)
    }
}
