// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [VolumeRange] arithmetic. Raw words are 1/256 dB. */
class VolumeRangeTest {

    // ---- fromRaw ----

    @Test
    fun `a span narrower than one step is rejected`() {
        assertNull(VolumeRange.fromRaw(0, 1, 200))
    }

    @Test
    fun `a span of exactly one step is accepted`() {
        assertEquals(VolumeRange(0f, 1f, 1f), VolumeRange.fromRaw(0, 256, 256))
    }

    @Test
    fun `a wide range is accepted`() {
        val r = VolumeRange.fromRaw(-15360, 0, 256)!!
        assertEquals(-60f, r.usableMinDb, 1e-6f)
        assertEquals(0f, r.maxDb, 1e-6f)
    }

    @Test
    fun `a zero resolution is rejected, with no substitute of one step`() {
        // res = rawRes.toShort(), rejected when <= 0
        assertNull(VolumeRange.fromRaw(-15360, 0, 0))
    }

    @Test
    fun `a resolution word with the sign bit set reads negative and is rejected`() {
        assertNull(VolumeRange.fromRaw(-15360, 0, 0x8000))
        assertNull(VolumeRange.fromRaw(-15360, 0, 0xFF00))
        assertEquals(1f / 256f, VolumeRange.fromRaw(-15360, 0, 1)!!.resDb, 1e-7f)
    }

    @Test
    fun `negative resolution, inverted and zero-width ranges are rejected`() {
        assertNull(VolumeRange.fromRaw(-15360, 0, -256))
        assertNull(VolumeRange.fromRaw(0, -256, 256))
        assertNull(VolumeRange.fromRaw(-256, -256, 256))
    }

    @Test
    fun `words are signed, so an unsigned 16-bit minimum reads negative`() {
        assertEquals(-60f, VolumeRange.fromRaw(0xC400, 0, 256)!!.usableMinDb, 1e-6f)
    }

    @Test
    fun `the silence word starts the usable range one step higher`() {
        assertEquals(-127f, VolumeRange.fromRaw(VolumeRange.SILENCE_SENTINEL, 0, 256)!!.usableMinDb, 1e-6f)
    }

    @Test
    fun `a silence-word range with nothing above it is rejected`() {
        assertNull(VolumeRange.fromRaw(VolumeRange.SILENCE_SENTINEL, VolumeRange.SILENCE_SENTINEL + 256, 256))
    }

    // ---- clampAndSnap ----

    @Test
    fun `values clamp into the range`() {
        val r = VolumeRange(-40f, 0f, 1f)
        assertEquals(-40f, r.clampAndSnap(-200f), 1e-5f)
        assertTrue(r.clampAndSnap(50f) <= 0f)
    }

    @Test
    fun `headroom and sub-range devices clamp to their own maximum`() {
        assertEquals(3f, VolumeRange(-30f, 6f, 1f).clampAndSnap(3f), 1e-5f)
        assertEquals(-3f, VolumeRange(-30f, -3f, 1f).clampAndSnap(0f), 1e-5f)
    }

    @Test
    fun `values snap to the grid anchored at the usable minimum`() {
        assertEquals(-54f, VolumeRange(-60f, 0f, 6f).clampAndSnap(-56f), 1e-5f)
        assertEquals(-54f, VolumeRange(-60f, 0f, 6f).clampAndSnap(-53f), 1e-5f)
        assertEquals(-20.5f, VolumeRange(-60f, 0f, 0.5f).clampAndSnap(-20.3f), 1e-5f)
        assertEquals(-18f, VolumeRange(-60f, 0f, 0.6f).clampAndSnap(-18f), 1e-4f)
    }

    @Test
    fun `a zero resolution clamps without snapping`() {
        assertEquals(-20f, VolumeRange(-40f, 0f, 0f).clampAndSnap(-20f), 1e-5f)
    }

    @Test
    fun `a snap that rounds past the maximum is re-clamped`() {
        val r = VolumeRange(-10f, -0.1f, 1f)
        val v = r.clampAndSnap(-0.05f)
        assertTrue(v <= -0.1f + 1e-5f)
        assertTrue(v >= -10f - 1e-5f)
    }

    @Test
    fun `a range from the silence word snaps at its usable minimum`() {
        val r = VolumeRange.fromRaw(VolumeRange.SILENCE_SENTINEL, 0, 256)!!
        assertEquals(-127f, r.clampAndSnap(-127f), 1e-3f)
        assertEquals(-127f, r.clampAndSnap(-130f), 1e-3f)
    }

    @Test
    fun `repeated steps on a coarse grid stay on the grid`() {
        val r = VolumeRange(-60f, 0f, 6f)
        var db = -30f
        repeat(5) {
            db = r.clampAndSnap(db + 1.2f)
            val steps = (db - r.usableMinDb) / r.resDb
            assertEquals(steps.toInt().toFloat(), steps, 1e-4f)
        }
    }

    @Test
    fun `output is finite for any finite input`() {
        val r = VolumeRange(-40f, 0f, 1f)
        for (db in listOf(-1000f, -40f, -0.0001f, 0f, 0.0001f, 1000f)) assertTrue(r.clampAndSnap(db).isFinite())
    }
}
