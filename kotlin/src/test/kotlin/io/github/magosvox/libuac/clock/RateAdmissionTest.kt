// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The set of sampling rates a UAC2 clock admits, from its RANGE answer: the 8000 to 6,000,000 Hz
 * band, the 64-rate cap on a stepped sub-range, the min-and-max reading of a step-less one, and
 * the fallback list when the query failed. Reference: DescriptorScanner.kt lines 1677-1750 and
 * UsbIsoMath.kt lines 159-163 and 188.
 */
class RateAdmissionTest {

    private fun admitted(vararg ranges: Triple<Long, Long, Long>): Set<Int> =
        RateRange.Ranges(ranges.map { RateSubRange(it.first, it.second, it.third) }).admittedRates()

    @Test
    fun `the band is 8000 to 6000000 Hz and the fallback list has the 12 standard rates`() {
        assertEquals(8_000..6_000_000, RATE_ADMISSION_HZ)
        assertEquals(
            listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000, 1411200, 1536000),
            FALLBACK_PROBE_RATES,
        )
    }

    @Test
    fun `a failed query admits the fallback list`() {
        val unknown = RateRange.Unknown(ControlOutcome.TransferFailed(-1))
        assertEquals(FALLBACK_PROBE_RATES.toSet(), unknown.admittedRates())
        assertEquals(FALLBACK_PROBE_RATES.toSet(), RateRange.Unknown(ControlOutcome.ClaimFailed(0)).admittedRates())
    }

    @Test
    fun `a sub-range with no step admits its minimum and its maximum`() {
        assertEquals(setOf(44_100, 192_000), admitted(Triple(44_100L, 192_000L, 0L)))
        assertEquals(setOf(48_000), admitted(Triple(48_000L, 48_000L, 0L)))
    }

    @Test
    fun `a stepped sub-range admits min plus whole steps up to its maximum`() {
        assertEquals(setOf(44_100, 48_000, 51_900), admitted(Triple(44_100L, 52_000L, 3_900L)))
        assertEquals(setOf(44_100, 88_200), admitted(Triple(44_100L, 88_200L, 44_100L)))
    }

    @Test
    fun `a stepped sub-range stops at 64 rates`() {
        val rates = admitted(Triple(8_000L, 6_000_000L, 1L))
        assertEquals(64, rates.size)
        assertEquals(8_000, rates.min())
        assertEquals(8_063, rates.max())
    }

    @Test
    fun `a bound outside the band, or a minimum above the maximum, admits nothing from that sub-range`() {
        assertEquals(emptySet<Int>(), admitted(Triple(7_999L, 48_000L, 0L)))
        assertEquals(emptySet<Int>(), admitted(Triple(44_100L, 6_000_001L, 0L)))
        assertEquals(emptySet<Int>(), admitted(Triple(48_000L, 44_100L, 0L)))
        assertEquals(emptySet<Int>(), admitted(Triple(0L, 0L, 0L)))
        assertEquals(setOf(8_000, 6_000_000), admitted(Triple(8_000L, 6_000_000L, 0L)))
    }

    @Test
    fun `a good sub-range beside a bad one still admits its rates`() {
        assertEquals(setOf(44_100, 48_000), admitted(Triple(96_000L, 48_000L, 0L), Triple(44_100L, 48_000L, 0L)))
    }

    @Test
    fun `an answer whose rates all fall outside the band admits none`() {
        assertTrue(admitted(Triple(1L, 2L, 0L), Triple(7_000_000L, 8_000_000L, 0L)).isEmpty())
    }
}
