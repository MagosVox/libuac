// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.RateRange
import io.github.magosvox.libuac.clock.RateSubRange
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.Functions
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which alt a native DSD or DoP request takes, and which rates a continuous UAC1 alt credits to it.
 * The candidates are taken in (interface number, alt setting) order, whatever order the
 * descriptors list them in, and a continuous range credits only the canonical rates inside it.
 */
class DsdSelectionTest {

    private val roomy = (0b11 shl 11) or 2047

    private fun alt(iface: Int, alt: Int, subslot: Int, bits: Int, rawData: Boolean = false, address: Int = 0x01) = Desc.blob(
        Desc.asInterface(iface, alt, 2, 0x20), Desc.asGeneral2(1, bmFormats = if (rawData) 0x8000_0000L else 1L),
        Desc.format2(subslot, bits),
        Desc.endpoint7(address, Desc.ISO_ASYNC_DATA, roomy, 1), Desc.endpoint7(address or 0x80, Desc.ISO_FEEDBACK, 4, 4),
    )

    private fun function(vararg alts: ByteArray) = Desc.blob(
        Desc.iad(0, 4, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
        Desc.inputTerminal2(1, clock = 10), *alts,
    )

    private fun planned(raw: ByteArray, request: PlaybackRequest, range: RateRange? = null) =
        (planPlayback(Functions.configuration(raw), request, FidelityPolicy.WIDE, range) as PlaybackPlanResult.Planned).plan

    private fun refused(raw: ByteArray, request: PlaybackRequest) =
        (planPlayback(Functions.configuration(raw), request, FidelityPolicy.WIDE) as PlaybackPlanResult.Unsupported).reason

    private val native64 = PlaybackRequest(88_200, 2, rawData = true)
    private val dop64 = PlaybackRequest(176_400, 2, dop = true)

    // ---- the candidate pick ----

    @Test
    fun `native DSD takes the lowest interface and alt, not the first listed`() {
        val raw = function(
            alt(2, 1, 4, 32, rawData = true, address = 0x03),
            alt(1, 3, 4, 32, rawData = true),
            alt(1, 2, 4, 32, rawData = true),
        )
        val plan = planned(raw, native64)
        assertEquals(1 to 2, plan.interfaceNumber to plan.altSetting)
    }

    @Test
    fun `DoP takes the lowest interface and alt, not the first listed`() {
        val raw = function(alt(2, 1, 3, 24, address = 0x03), alt(1, 3, 3, 24), alt(1, 2, 4, 32))
        val plan = planned(raw, dop64)
        assertEquals(1 to 2, plan.interfaceNumber to plan.altSetting)
    }

    @Test
    fun `the pick is over the alts that pass, so a lower alt that fails is skipped`() {
        val native = function(alt(1, 1, 2, 16, rawData = true), alt(1, 2, 4, 32, rawData = true))
        assertEquals(2, planned(native, native64).altSetting)
        val dop = function(alt(1, 1, 2, 16), alt(1, 2, 3, 24))
        assertEquals(2, planned(dop, dop64).altSetting)
    }

    // ---- the rate credit of a continuous UAC1 range ----

    private fun uac1Continuous(formatType: Int, subframe: Int, bits: Int) = Desc.blob(
        Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
        Desc.asInterface(1, 1, 1), Desc.asGeneral1(1),
        Desc.format1Continuous(8_000, 6_000_000, subframe = subframe, bits = bits, formatType = formatType),
        Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, roomy, 1), Desc.csEndpoint1(0x01),
    )

    @Test
    fun `a continuous range credits DoP only at the canonical carrier rates inside it`() {
        val raw = uac1Continuous(formatType = 1, subframe = 3, bits = 24)
        assertEquals(176_400, planned(raw, dop64).sampleRateHz)
        assertEquals(1_411_200, planned(raw, PlaybackRequest(1_411_200, 2, dop = true)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(2_822_400, 2, dop = true)))
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(5_644_800, 2, dop = true)))
    }

    @Test
    fun `a continuous range credits native DSD only at the canonical wire rates inside it`() {
        val raw = uac1Continuous(formatType = 6, subframe = 4, bits = 32)
        assertEquals(88_200, planned(raw, native64).sampleRateHz)
        assertEquals(1_411_200, planned(raw, PlaybackRequest(1_411_200, 2, rawData = true)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(2_822_400, 2, rawData = true)))
    }

    @Test
    fun `a continuous range still admits any in-range PCM rate`() {
        val raw = uac1Continuous(formatType = 1, subframe = 3, bits = 24)
        assertEquals(64_000, planned(raw, PlaybackRequest(64_000, 2)).sampleRateHz)
    }

    @Test
    fun `a UAC2 rate range supplies DSD rates beyond the canonical list as before`() {
        val range = RateRange.Ranges(listOf(RateSubRange(2_822_400, 5_644_800, 2_822_400)))
        val raw = function(alt(1, 1, 3, 24))
        assertEquals(2_822_400, planned(raw, PlaybackRequest(2_822_400, 2, dop = true), range).sampleRateHz)
    }

    // ---- raw data by bFormatType 6 reaches the plan ----

    @Test
    fun `an alt whose Format Type is 6 is the native DSD alt and is refused for PCM`() {
        val formatSix = Desc.blob(
            Desc.asInterface(1, 1, 2, 0x20), Desc.asGeneral2(1, bmFormats = 1L), Desc.format2(4, 32, formatType = 6),
            Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, roomy, 1), Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
        )
        val raw = function(formatSix)
        assertEquals(1, planned(raw, native64).altSetting)
        assertEquals(PlanRefusal.RAW_DATA, refused(raw, PlaybackRequest(88_200, 2)))
        assertEquals(PlanRefusal.RAW_DATA, refused(raw, dop64))
    }

    // ---- an alt with a discrete list and a continuous range declares the union ----

    private fun uac1Union(formatType: Int, subframe: Int, bits: Int, discrete: List<Int>) = Desc.blob(
        Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
        Desc.asInterface(1, 1, 1), Desc.asGeneral1(1),
        Desc.format1Discrete(discrete, formatType = formatType, subframe = subframe, bits = bits),
        Desc.format1Continuous(44_100, 48_000, subframe = subframe, bits = bits, formatType = formatType),
        Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, roomy, 1), Desc.csEndpoint1(0x01),
    )

    @Test
    fun `PCM admits a listed rate outside the range and an unlisted rate inside it`() {
        val raw = uac1Union(formatType = 1, subframe = 3, bits = 24, discrete = listOf(192_000))
        assertEquals(192_000, planned(raw, PlaybackRequest(192_000, 2)).sampleRateHz)
        assertEquals(46_000, planned(raw, PlaybackRequest(46_000, 2)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(100_000, 2)))
    }

    @Test
    fun `DoP counts the listed rates and the canonical rates inside the range, nothing else`() {
        val raw = uac1Union(formatType = 1, subframe = 3, bits = 24, discrete = listOf(176_400, 2_822_400))
        assertEquals(176_400, planned(raw, dop64).sampleRateHz)
        assertEquals(2_822_400, planned(raw, PlaybackRequest(2_822_400, 2, dop = true)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(352_800, 2, dop = true)))
        val rangeOnly = uac1Union(formatType = 1, subframe = 3, bits = 24, discrete = emptyList())
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(rangeOnly, dop64))
    }

    @Test
    fun `native DSD counts the listed rates and the canonical rates inside the range, nothing else`() {
        val raw = uac1Union(formatType = 6, subframe = 4, bits = 32, discrete = listOf(88_200, 2_822_400))
        assertEquals(88_200, planned(raw, native64).sampleRateHz)
        assertEquals(2_822_400, planned(raw, PlaybackRequest(2_822_400, 2, rawData = true)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(176_400, 2, rawData = true)))
    }
}
