// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeStepsTest {

    private fun range(usableMinDb: Float, maxDb: Float, resDb: Float) =
        VolumeRange(usableMinDb = usableMinDb, maxDb = maxDb, resDb = resDb)

    @Test
    fun `defaultN targets the multiple of resDb closest to 1_2 dB`() {
        assertEquals(1, VolumeSteps.defaultN(range(-60f, 0f, 1.0f)))
        assertEquals(2, VolumeSteps.defaultN(range(-60f, 0f, 0.5f)))
        assertEquals(5, VolumeSteps.defaultN(range(-60f, 0f, 0.25f)))
        assertEquals(24, VolumeSteps.defaultN(range(-127f, 0f, 0.05f)))
    }

    @Test
    fun `defaultN floors at 1 on coarse DACs - dead-band abolished (INV-3)`() {
        assertEquals(1, VolumeSteps.defaultN(range(-30f, 0f, 3.0f)))
        assertEquals(1, VolumeSteps.defaultN(range(-24f, 0f, 2.4f)))
    }

    @Test
    fun `defaultN never exceeds nMax - the narrow-range counterexample`() {
        val r = range(-0.75f, 0f, 0.34f)
        assertEquals(2, VolumeSteps.nMax(r))
        assertEquals(2, VolumeSteps.defaultN(r))
        assertFalse("slider must not be collapsed for this case", VolumeSteps.collapsed(r))
    }

    @Test
    fun `defaultN in 1_nMax across a broad resDb and span spread (INV-9)`() {
        val resDbs = listOf(0.05f, 0.1f, 0.25f, 0.34f, 0.5f, 0.7f, 1.0f, 1.5f, 2.4f, 3.0f, 6.0f)
        val spans = listOf(0.5f, 0.75f, 1.0f, 1.6f, 6.0f, 24f, 60f, 127f)
        for (res in resDbs) {
            for (span in spans) {
                if (span < res) continue
                val r = range(-span, 0f, res)
                val n = VolumeSteps.defaultN(r)
                val max = VolumeSteps.nMax(r)
                assertTrue(
                    "defaultN=$n out of [1,$max] for resDb=$res span=$span",
                    n in 1..max,
                )
            }
        }
    }

    @Test
    fun `nMax bounded by coarse cap on wide fine DACs`() {
        assertEquals(12, VolumeSteps.nMax(range(-127f, 0f, 0.5f)))
    }

    @Test
    fun `nMax bounded by span on narrow DACs`() {
        assertEquals(3, VolumeSteps.nMax(range(-1.6f, 0f, 0.5f)))
    }

    @Test
    fun `collapsed when only one realizable step`() {
        val r = range(-0.7f, 0f, 0.5f)
        assertEquals(1, VolumeSteps.nMax(r))
        assertTrue(VolumeSteps.collapsed(r))
    }

    @Test
    fun `panel maxVolume floors at 2 even when raw round is 1`() {
        val r = range(-1.5f, 0f, 0.5f)
        assertEquals(3, VolumeSteps.nMax(r))
        assertFalse(VolumeSteps.collapsed(r))
        assertEquals(2, VolumeSteps.panelMaxVolume(r, 3))
    }

    @Test
    fun `panel maxVolume tracks step count at the default granularity`() {
        assertEquals(60, VolumeSteps.panelMaxVolume(range(-60f, 0f, 0.5f), 2))
    }

    @Test
    fun `panelCurrentVolume projects on-grid dB to the N-sub-grid index`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 2
        assertEquals(0, VolumeSteps.panelCurrentVolume(-60f, r, n))
        assertEquals(60, VolumeSteps.panelCurrentVolume(0f, r, n))
        assertEquals(54, VolumeSteps.panelCurrentVolume(-6f, r, n))
    }

    @Test
    fun `stepIndexToDb is the exact inverse at on-grid indices`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 2
        for (idx in listOf(0, 1, 30, 59, 60)) {
            val db = VolumeSteps.stepIndexToDb(idx, r, n)
            assertEquals(idx, VolumeSteps.panelCurrentVolume(db, r, n))
        }
    }

    @Test
    fun `stepIndexToDb lands on a native resDb node - clampAndSnap is a no-op`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 3
        val db = VolumeSteps.stepIndexToDb(10, r, n)
        assertEquals(-45f, db, 1e-4f)
        assertEquals(db, VolumeRange.clampAndSnap(db, r), 1e-4f)
    }

    @Test
    fun `stepDb is N times the native quantum`() {
        val r = range(-60f, 0f, 0.5f)
        assertEquals(0.5f, VolumeSteps.stepDb(r, 1), 1e-6f)
        assertEquals(1.5f, VolumeSteps.stepDb(r, 3), 1e-6f)
    }

    @Test
    fun `rocker delta re-snapped through clampAndSnap does not double-quantize (Forge World D)`() {
        val r = range(-60f, 0f, 0.5f)
        val n = 3
        var db = -30f
        repeat(5) {
            val stepped = db + VolumeSteps.stepDb(r, n)
            val snapped = VolumeRange.clampAndSnap(stepped, r)
            assertEquals(stepped, snapped, 1e-4f)
            db = snapped
        }
    }

    @Test
    fun `resolveN uses defaultN when nothing persisted`() {
        val r = range(-60f, 0f, 0.5f)
        assertEquals(VolumeSteps.defaultN(r), VolumeSteps.resolveN(null, r))
    }

    @Test
    fun `resolveN honors a persisted value clamped to 1_nMax`() {
        val r = range(-1.6f, 0f, 0.5f)
        assertEquals(3, VolumeSteps.resolveN(3, r))
        assertEquals(3, VolumeSteps.resolveN(9, r))
        assertEquals(1, VolumeSteps.resolveN(0, r))
    }

    @Test
    fun `resolveN on null range holds the persisted value or 1`() {
        assertEquals(4, VolumeSteps.resolveN(4, null))
        assertEquals(1, VolumeSteps.resolveN(null, null))
        assertEquals(1, VolumeSteps.resolveN(0, null))
    }

    @Test
    fun `resolveN is idempotent on identical inputs (distinctUntilChanged contract)`() {
        val r = range(-60f, 0f, 0.5f)
        val a = VolumeSteps.resolveN(2, r)
        val b = VolumeSteps.resolveN(2, r)
        assertEquals(a, b)
    }

    @Test
    fun `nMin is 1 for coarse DACs at or above the fine floor`() {
        assertEquals(1, VolumeSteps.nMin(range(-60f, 0f, 0.5f)))
    }

    @Test
    fun `nMin is 1 at the exact floor boundary`() {
        assertEquals(1, VolumeSteps.nMin(range(-60f, 0f, 0.1f)))
    }

    @Test
    fun `nMin selects the first native multiple past the floor on a fine DAC`() {
        assertEquals(2, VolumeSteps.nMin(range(-60f, 0f, 0.0625f)))
    }

    @Test
    fun `nMin on an ultra-fine DAC (1_256 dB native step)`() {
        val resDb = 1f / 256f
        assertEquals(26, VolumeSteps.nMin(range(-60f, 0f, resDb)))
    }

    @Test
    fun `resolveN floors a persisted N=1 on an ultra-fine range up to nMin`() {
        val resDb = 1f / 256f
        val r = range(-60f, 0f, resDb)
        val floor = VolumeSteps.nMin(r)
        assertEquals(26, floor)
        assertEquals(floor, VolumeSteps.resolveN(1, r))
    }

    @Test
    fun `resolveN unchanged for coarse DACs - persisted N respected when above nMin (regression pin)`() {
        val r = range(-1.6f, 0f, 0.5f)
        assertEquals(1, VolumeSteps.nMin(r))
        assertEquals(3, VolumeSteps.resolveN(3, r))
        assertEquals(1, VolumeSteps.resolveN(1, r))
        assertEquals(3, VolumeSteps.resolveN(9, r))
        assertEquals(1, VolumeSteps.resolveN(0, r))
    }

    @Test
    fun `defaultN stays within nMin_nMax across the resDb spread including fine floors (INV-9+INV-18)`() {
        val resDbs = listOf(
            0.00390625f, 0.0625f, 0.05f, 0.1f, 0.25f, 0.34f, 0.5f, 0.7f, 1.0f, 1.5f, 2.4f, 3.0f, 6.0f,
        )
        val spans = listOf(0.5f, 0.75f, 1.0f, 1.6f, 6.0f, 24f, 60f, 127f)
        for (res in resDbs) {
            for (span in spans) {
                if (span < res) continue
                val r = range(-span, 0f, res)
                val n = VolumeSteps.defaultN(r)
                val lo = VolumeSteps.nMin(r)
                val hi = VolumeSteps.nMax(r)
                val effectiveLo = minOf(lo, hi)
                assertTrue(
                    "defaultN=$n out of [$effectiveLo,$hi] for resDb=$res span=$span",
                    n in effectiveLo..hi,
                )
            }
        }
    }

    @Test
    fun `collapsed generalizes to nMax less than or equal to nMin`() {
        val resDb = 1f / 256f
        val r = range(-0.05f, 0f, resDb)
        val nMax = VolumeSteps.nMax(r)
        val nMin = VolumeSteps.nMin(r)
        assertTrue("expected nMax ($nMax) <= nMin ($nMin) for this counterexample", nMax <= nMin)
        assertTrue(VolumeSteps.collapsed(r))
    }

    @Test
    fun `collapsed false when nMax exceeds nMin`() {
        val r = range(-60f, 0f, 0.5f)
        assertTrue(VolumeSteps.nMax(r) > VolumeSteps.nMin(r))
        assertFalse(VolumeSteps.collapsed(r))
    }

    @Test
    fun `nMin greater than nMax pathological range does not throw`() {
        val resDb = 1f / 256f
        val r = range(-0.01f, 0f, resDb)
        val nMax = VolumeSteps.nMax(r)
        val nMin = VolumeSteps.nMin(r)
        assertTrue("expected nMin ($nMin) > nMax ($nMax) for this pathological counterexample", nMin > nMax)
        assertTrue(VolumeSteps.collapsed(r))
        assertEquals(nMax, VolumeSteps.defaultN(r))
        assertEquals(nMax, VolumeSteps.resolveN(null, r))
        assertEquals(nMax, VolumeSteps.resolveN(1, r))
        assertEquals(nMax, VolumeSteps.resolveN(999, r))
    }

    @Test
    fun `labelDecimals is 1 for coarse and typical DACs at or above 0_1 dB`() {
        assertEquals(1, VolumeSteps.labelDecimals(0.5f))
        assertEquals(1, VolumeSteps.labelDecimals(1.0f))
    }

    @Test
    fun `labelDecimals is 1 at the exact 0_1 boundary`() {
        assertEquals(1, VolumeSteps.labelDecimals(0.1f))
    }

    @Test
    fun `labelDecimals is 2 below 0_1 dB - the true collision boundary`() {
        assertEquals(2, VolumeSteps.labelDecimals(0.09f))
        assertEquals(2, VolumeSteps.labelDecimals(0.0625f))
        assertEquals(2, VolumeSteps.labelDecimals(0.06f))
        assertEquals(2, VolumeSteps.labelDecimals(0.04f))
    }

    
    private fun formatLabel(effectiveDb: Float, decimals: Int): String =
        if (decimals == 2) "%.2f".format(effectiveDb) else "%.1f".format(effectiveDb)

    @Test
    fun `labelDecimals produces pairwise-distinct labels for adjacent N across a resDb sweep (INV-21)`() {
        val resDbs = listOf(0.04f, 0.06f, 0.0625f, 0.09f, 0.1f, 0.5f)
        for (resDb in resDbs) {
            val decimals = VolumeSteps.labelDecimals(resDb)
            val labels = (1..20).map { n -> formatLabel(n * resDb, decimals) }
            for (i in 0 until labels.size - 1) {
                assertTrue(
                    "resDb=$resDb decimals=$decimals: N=${i + 1} (\"${labels[i]}\") and " +
                        "N=${i + 2} (\"${labels[i + 1]}\") must render distinct labels",
                    labels[i] != labels[i + 1],
                )
            }
        }
    }

    @Test
    fun `one-decimal formatting at resDb below 0_1 would have collided - regression proof`() {
        val resDb = 0.06f
        val oneDecimalN3 = formatLabel(3 * resDb, 1)
        val oneDecimalN4 = formatLabel(4 * resDb, 1)
        assertEquals("0.2", oneDecimalN3)
        assertEquals("0.2", oneDecimalN4)
        assertEquals(oneDecimalN3, oneDecimalN4)

        val decimals = VolumeSteps.labelDecimals(resDb)
        assertEquals(2, decimals)
        val fixedN3 = formatLabel(3 * resDb, decimals)
        val fixedN4 = formatLabel(4 * resDb, decimals)
        assertTrue("expected distinct labels once labelDecimals is applied", fixedN3 != fixedN4)
    }
}
