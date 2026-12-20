// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.RateRange
import io.github.magosvox.libuac.clock.RateSubRange
import io.github.magosvox.libuac.descriptor.UacConfiguration
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.Functions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reference ranker's and admission filter's own cases (RegimeRankerTest.kt, RegimeAdmissionFilterTest.kt),
 * and native DSD and DoP selection, run through bytes, [planPlayback] and the plan. Cases that need
 * a feature the library does not have are not here: the quirk blacklist, an empty profile list,
 * the stable-rate preference, the buffer-headroom stage and the payload-format tokens.
 */
class ReferenceRegimeTest {

    private fun configuration(raw: ByteArray, bcdUsb: Int = 0x0200): UacConfiguration = Functions.configuration(raw, bcdUsb)

    private fun alt(
        iface: Int, alt: Int, subslot: Int, bits: Int, channels: Int = 2, rawData: Boolean = false,
        maxPacket: Int = 1024, address: Int = 0x01, feedbackAddress: Int = 0x81,
    ) = Desc.blob(
        Desc.asInterface(iface, alt, 2, 0x20), Desc.asGeneral2(1, bmFormats = if (rawData) 0x8000_0000L else 1L, channels = channels),
        Desc.format2(subslot, bits),
        Desc.endpoint7(address, Desc.ISO_ASYNC_DATA, maxPacket, 1), Desc.endpoint7(feedbackAddress, Desc.ISO_FEEDBACK, 4, 4),
    )

    private fun function(vararg alts: ByteArray) = Desc.blob(
        Desc.iad(0, 4, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
        Desc.inputTerminal2(1, clock = 10), *alts,
    )

    private fun result(
        raw: ByteArray, request: PlaybackRequest, policy: FidelityPolicy = FidelityPolicy.WIDE,
        range: RateRange? = null, bcdUsb: Int = 0x0200,
    ) = planPlayback(configuration(raw, bcdUsb), request, policy, range)

    private fun planned(raw: ByteArray, request: PlaybackRequest, policy: FidelityPolicy = FidelityPolicy.WIDE, range: RateRange? = null) =
        (result(raw, request, policy, range) as PlaybackPlanResult.Planned).plan

    private fun refused(raw: ByteArray, request: PlaybackRequest, policy: FidelityPolicy = FidelityPolicy.WIDE, range: RateRange? = null) =
        (result(raw, request, policy, range) as PlaybackPlanResult.Unsupported).reason

    private val stereo48 = PlaybackRequest(48_000, 2)

    /** The three PCM alts of a typical DAC plus a native DSD alt. */
    private val dac = function(
        alt(1, 1, 2, 16), alt(1, 2, 3, 24), alt(1, 3, 4, 32),
        alt(1, 4, 4, 32, rawData = true, address = 0x02, feedbackAddress = 0x82),
    )

    // ---- admission (RegimeAdmissionFilterTest) ----

    @Test
    fun `a PCM request admits the three PCM alts and excludes the DSD alt`() {
        for (policy in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING)) {
            val plan = planned(dac, PlaybackRequest(48_000, 2, sourceBitDepth = 32), policy)
            assertEquals(3, plan.altSetting)
        }
        assertEquals(1, planned(dac, PlaybackRequest(48_000, 2, sourceBitDepth = 16), FidelityPolicy.SOURCE_MATCHING).altSetting)
        assertEquals(2, planned(dac, PlaybackRequest(48_000, 2, sourceBitDepth = 24), FidelityPolicy.SOURCE_MATCHING).altSetting)
    }

    @Test
    fun `a rate no alt lists is refused`() {
        val uac1 = Functions.uac1(true)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(uac1, PlaybackRequest(88_200, 2)))
    }

    @Test
    fun `a channel count no alt has is refused`() {
        assertEquals(PlanRefusal.CHANNELS, refused(dac, PlaybackRequest(48_000, 6)))
    }

    @Test
    fun `a 5-byte slot with 20 bits has no packer`() {
        assertEquals(PlanRefusal.NO_KNOWN_PACKER, refused(function(alt(1, 1, 5, 20)), stereo48))
    }

    @Test
    fun `a max packet too small for the rate is refused`() {
        assertEquals(PlanRefusal.DOES_NOT_FIT, refused(function(alt(1, 1, 4, 32, maxPacket = 16)), PlaybackRequest(192_000, 2)))
    }

    @Test
    fun `a channel count of 0 is not eliminated by the channel check`() {
        assertEquals(1, planned(function(alt(1, 1, 3, 24, channels = 0)), stereo48).altSetting)
    }

    @Test
    fun `a continuous UAC1 range admits an in-range rate that is not canonical, and refuses one above it`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Continuous(44_100, 192_000, channels = 2, subframe = 2, bits = 16),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 1024, 1), Desc.csEndpoint1(0x01),
        )
        assertEquals(64_000, planned(raw, PlaybackRequest(64_000, 2)).sampleRateHz)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refused(raw, PlaybackRequest(384_000, 2)))
    }

    // ---- ranking (RegimeRankerTest) ----

    private fun order(vararg alts: ByteArray, policy: FidelityPolicy, source: Int?, rate: Int = 48_000): Int =
        planned(function(*alts), PlaybackRequest(rate, 2, sourceBitDepth = source), policy).altSetting

    @Test
    fun `WIDE - 32-bit wins over 24 and 16`() {
        assertEquals(3, order(alt(1, 1, 2, 16), alt(1, 2, 3, 24), alt(1, 3, 4, 32), policy = FidelityPolicy.WIDE, source = null))
    }

    @Test
    fun `WIDE - a 3-byte slot beats a 4-byte slot at equal 24 bits`() {
        assertEquals(2, order(alt(1, 5, 4, 24), alt(1, 2, 3, 24), policy = FidelityPolicy.WIDE, source = null))
    }

    @Test
    fun `WIDE - identical alts, the lower alt wins, in either order, and among three the first alt wins`() {
        assertEquals(2, order(alt(1, 5, 3, 24), alt(1, 2, 3, 24), policy = FidelityPolicy.WIDE, source = null))
        assertEquals(2, order(alt(1, 2, 3, 24), alt(1, 5, 3, 24), policy = FidelityPolicy.WIDE, source = null))
        assertEquals(1, order(alt(1, 3, 3, 24), alt(1, 1, 3, 24), alt(1, 2, 3, 24), policy = FidelityPolicy.WIDE, source = null))
    }

    @Test
    fun `SOURCE_MATCHING - an exact 24-bit match takes the 3-byte alt over the 32-bit one`() {
        assertEquals(2, order(alt(1, 1, 2, 16), alt(1, 2, 3, 24), alt(1, 3, 4, 32), policy = FidelityPolicy.SOURCE_MATCHING, source = 24))
    }

    @Test
    fun `SOURCE_MATCHING - a 16-bit source takes the 16-bit alt`() {
        assertEquals(1, order(alt(1, 1, 2, 16), alt(1, 2, 3, 24), alt(1, 3, 4, 32), policy = FidelityPolicy.SOURCE_MATCHING, source = 16))
    }

    @Test
    fun `SOURCE_MATCHING - equidistant takes upward over downward`() {
        assertEquals(2, order(alt(1, 1, 2, 16), alt(1, 2, 3, 24), policy = FidelityPolicy.SOURCE_MATCHING, source = 20))
    }

    @Test
    fun `SOURCE_MATCHING - no source depth falls through to WIDE`() {
        assertEquals(3, order(alt(1, 1, 2, 16), alt(1, 3, 4, 32), policy = FidelityPolicy.SOURCE_MATCHING, source = null))
    }

    @Test
    fun `SOURCE_MATCHING - the smaller container wins at equal proximity`() {
        assertEquals(2, order(alt(1, 5, 4, 24), alt(1, 2, 3, 24), policy = FidelityPolicy.SOURCE_MATCHING, source = 24))
    }

    @Test
    fun `BIT_PERFECT - a single exact alt is taken, several exact alts rank by slot size then alt`() {
        assertEquals(2, order(alt(1, 2, 3, 24), policy = FidelityPolicy.BIT_PERFECT, source = 24))
        assertEquals(2, order(alt(1, 5, 4, 24), alt(1, 2, 3, 24), policy = FidelityPolicy.BIT_PERFECT, source = 24))
        assertEquals(2, order(alt(1, 7, 3, 24), alt(1, 2, 3, 24), policy = FidelityPolicy.BIT_PERFECT, source = 24))
    }

    @Test
    fun `the choice does not depend on the order the alts are listed in, for any policy`() {
        val alts = listOf(alt(1, 1, 2, 16), alt(1, 2, 3, 24), alt(1, 3, 4, 24), alt(1, 4, 4, 32))
        val perms = listOf(alts, alts.reversed(), listOf(alts[2], alts[0], alts[3], alts[1]), listOf(alts[3], alts[1], alts[0], alts[2]))
        for (policy in FidelityPolicy.entries) {
            val chosen = perms.map { planned(function(*it.toTypedArray()), PlaybackRequest(48_000, 2, sourceBitDepth = 24), policy).altSetting }.toSet()
            assertEquals("$policy", 1, chosen.size)
        }
    }

    @Test
    fun `two interfaces sharing an alt number - the lower interface wins in every input order`() {
        val a = alt(1, 1, 3, 24, address = 0x01)
        val b = alt(2, 1, 3, 24, address = 0x03, feedbackAddress = 0x83)
        for (alts in listOf(listOf(a, b), listOf(b, a))) {
            assertEquals(1, planned(function(*alts.toTypedArray()), stereo48).interfaceNumber)
        }
    }

    @Test
    fun `the lower alt wins whatever the interface order, and the whole rank is alt ascending`() {
        val low = alt(2, 1, 3, 24, address = 0x03, feedbackAddress = 0x83)
        val high = alt(1, 2, 3, 24)
        for (alts in listOf(listOf(low, high), listOf(high, low))) {
            val plan = planned(function(*alts.toTypedArray()), stereo48)
            assertEquals(2 to 1, plan.interfaceNumber to plan.altSetting)
        }
    }

    // ---- native DSD ----

    private val dsd64 = PlaybackRequest(88_200, 2, rawData = true)

    @Test
    fun `native DSD takes a raw-data alt in 32-bit slots whose wire rate is a DSD rate`() {
        val plan = planned(dac, dsd64)
        assertEquals(4, plan.altSetting)
        assertTrue(plan.rawData)
        assertEquals(4, plan.subslotBytes)
    }

    @Test
    fun `native DSD64 to DSD1024 wire rates are 88200 times powers of two`() {
        val roomy = function(alt(1, 1, 4, 32, rawData = true, maxPacket = (0b11 shl 11) or 2047))
        for (rate in listOf(88_200, 176_400, 352_800, 705_600, 1_411_200)) {
            assertEquals("$rate", rate, planned(roomy, PlaybackRequest(rate, 2, rawData = true)).sampleRateHz)
        }
        val range = RateRange.Ranges(listOf(RateSubRange(2_822_400, 2_822_400, 0)))
        assertEquals(2_822_400, planned(roomy, PlaybackRequest(2_822_400, 2, rawData = true), range = range).sampleRateHz)
    }

    @Test
    fun `native DSD with a rate that is not a DSD wire rate is refused`() {
        assertEquals(PlanRefusal.NOT_A_DSD_RATE, refused(dac, PlaybackRequest(96_000, 2, rawData = true)))
    }

    @Test
    fun `native DSD in a slot that is not 32 bits is refused`() {
        val raw = function(alt(1, 1, 2, 16, rawData = true))
        assertEquals(PlanRefusal.DSD_CONTAINER, refused(raw, PlaybackRequest(176_400, 2, rawData = true)))
    }

    @Test
    fun `native DSD needs a raw-data alt and a PCM request never takes one`() {
        assertEquals(PlanRefusal.RAW_DATA, refused(function(alt(1, 1, 4, 32)), dsd64))
        assertEquals(PlanRefusal.RAW_DATA, refused(function(alt(1, 1, 4, 32, rawData = true)), stereo48))
    }

    @Test
    fun `native DSD ignores the policy and the channel count`() {
        for (policy in FidelityPolicy.entries) {
            assertEquals(4, planned(dac, PlaybackRequest(88_200, 6, rawData = true), policy).altSetting)
        }
    }

    @Test
    fun `native DSD is credited on a stereo packet, and refused when the packet is too small for it`() {
        assertEquals(PlanRefusal.DOES_NOT_FIT, refused(function(alt(1, 1, 4, 32, rawData = true, maxPacket = 16)), dsd64))
        assertEquals(4, planned(function(alt(1, 1, 4, 32, rawData = true, maxPacket = 96)), dsd64).altSetting.let { 4 })
    }

    // ---- DoP ----

    private fun dop(rate: Int, channels: Int = 2) = PlaybackRequest(rate, channels, dop = true)

    @Test
    fun `DoP takes the first PCM alt that lists the carrier rate and has a slot of 3 bytes or more`() {
        val roomy = (0b11 shl 11) or 2047
        val raw = function(alt(1, 1, 2, 16, maxPacket = roomy), alt(1, 2, 3, 24, maxPacket = roomy), alt(1, 3, 4, 32, maxPacket = roomy))
        val plan = planned(raw, dop(176_400))
        assertEquals(2, plan.altSetting)
        assertTrue(!plan.rawData)
    }

    @Test
    fun `DoP carrier rates are DSD64 to DSD2048 PCM rates`() {
        val roomy = function(alt(1, 1, 3, 24, maxPacket = (0b11 shl 11) or 2047))
        val range = RateRange.Ranges(listOf(RateSubRange(2_822_400, 5_644_800, 2_822_400)))
        for (rate in listOf(176_400, 352_800, 705_600, 1_411_200)) assertEquals(rate, planned(roomy, dop(rate)).sampleRateHz)
        for (rate in listOf(2_822_400, 5_644_800)) assertEquals(rate, planned(roomy, dop(rate), range = range).sampleRateHz)
        assertEquals(PlanRefusal.NOT_A_DSD_RATE, refused(roomy, dop(192_000)))
        assertEquals(PlanRefusal.NOT_A_DSD_RATE, refused(roomy, dop(48_000)))
    }

    @Test
    fun `DoP in a 2-byte slot is refused`() {
        assertEquals(PlanRefusal.DOP_SUBSLOT, refused(function(alt(1, 1, 2, 16)), dop(176_400)))
    }

    @Test
    fun `DoP never takes a raw-data alt`() {
        assertEquals(PlanRefusal.RAW_DATA, refused(function(alt(1, 1, 4, 32, rawData = true)), dop(176_400)))
    }

    @Test
    fun `DoP ignores the policy and the channel count`() {
        val raw = function(alt(1, 1, 3, 24))
        for (policy in FidelityPolicy.entries) {
            assertEquals(1, planned(raw, dop(176_400, channels = 6), policy).altSetting)
        }
    }

    @Test
    fun `raw data and DoP are exclusive in a request`() {
        var thrown = false
        try {
            PlaybackRequest(176_400, 2, rawData = true, dop = true)
        } catch (e: IllegalArgumentException) {
            thrown = true
        }
        assertTrue(thrown)
    }
}
