// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.Functions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reference classifier's BIT_PERFECT cases (RegimeClassifierTest.kt: tight pack, the 24-in-32
 * and 16-in-24/32 containers, multi-alt ranking, mono, the non-BIT_PERFECT policies on the same
 * shapes), run through bytes and [planPlayback]. Cases about the source rate, codec class, mono
 * to stereo fan-out, log lines, stream specs, packers and diagnostics have no counterpart in the
 * library and are not here.
 */
class RegimeBitPerfectFixturesTest {

    private fun alt(iface: Int, alt: Int, subslot: Int, bits: Int, channels: Int = 2, address: Int = 0x01) = Desc.blob(
        Desc.asInterface(iface, alt, 2, 0x20), Desc.asGeneral2(1, channels = channels), Desc.format2(subslot, bits),
        Desc.endpoint7(address, Desc.ISO_ASYNC_DATA, 1024, 1), Desc.endpoint7(address or 0x80, Desc.ISO_FEEDBACK, 4, 4),
    )

    private fun function(vararg alts: ByteArray) = Desc.blob(
        Desc.iad(0, 4, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
        Desc.inputTerminal2(1, clock = 10), *alts,
    )

    private fun result(raw: ByteArray, rate: Int, source: Int?, policy: FidelityPolicy = FidelityPolicy.BIT_PERFECT, channels: Int = 2) =
        planPlayback(Functions.configuration(raw), PlaybackRequest(rate, channels, sourceBitDepth = source), policy)

    private fun plan(raw: ByteArray, rate: Int, source: Int?, policy: FidelityPolicy = FidelityPolicy.BIT_PERFECT, channels: Int = 2) =
        (result(raw, rate, source, policy, channels) as PlaybackPlanResult.Planned).plan

    private fun refusal(raw: ByteArray, rate: Int, source: Int?, policy: FidelityPolicy = FidelityPolicy.BIT_PERFECT) =
        (result(raw, rate, source, policy) as PlaybackPlanResult.Unsupported).reason

    private fun shape(p: PlaybackPlan) = Triple(p.altSetting, p.subslotBytes, p.bitResolution)

    private val weakling = function(alt(1, 1, 2, 16), alt(1, 2, 3, 24), alt(1, 3, 4, 32))

    @Test
    fun `a 24-bit source takes the 3-byte alt, though the 32-bit alt also holds it`() {
        assertEquals(Triple(2, 3, 24), shape(plan(weakling, 48_000, 24)))
    }

    @Test
    fun `a 32-bit source takes the 32-bit alt, the only one that holds it`() {
        assertEquals(Triple(3, 4, 32), shape(plan(weakling, 48_000, 32)))
    }

    @Test
    fun `a 44100 Hz source at 44100 Hz takes the 3-byte alt`() {
        assertEquals(2, plan(weakling, 44_100, 24).altSetting)
    }

    @Test
    fun `no source depth is refused`() {
        assertEquals(PlanRefusal.NO_SOURCE_FORMAT, refusal(weakling, 48_000, null))
    }

    @Test
    fun `a source deeper than every alt is NO_EXACT_REGIME`() {
        assertEquals(PlanRefusal.NO_EXACT_REGIME, refusal(function(alt(1, 1, 2, 16), alt(1, 2, 3, 24)), 48_000, 32))
    }

    @Test
    fun `a rate the alts do not list is refused before the exactness rule`() {
        val uac1 = Functions.uac1(true)
        assertEquals(PlanRefusal.RATE_NOT_LISTED, refusal(uac1, 88_200, 24))
    }

    @Test
    fun `24-bit source on a 4-byte 24-bit alt is admitted, at 44100 and at 96000`() {
        for (rate in listOf(44_100, 96_000)) {
            assertEquals(Triple(5, 4, 24), shape(plan(function(alt(1, 5, 4, 24)), rate, 24)))
        }
    }

    @Test
    fun `24-bit source on a 3-byte 24-bit alt is admitted as before`() {
        assertEquals(Triple(2, 3, 24), shape(plan(function(alt(1, 2, 3, 24)), 44_100, 24)))
    }

    @Test
    fun `24-bit source on a 4-byte alt that reports 32 bits is admitted, at 44100 and at 96000, and keeps 32 bits`() {
        for (rate in listOf(44_100, 96_000)) {
            assertEquals(Triple(6, 4, 32), shape(plan(function(alt(1, 6, 4, 32)), rate, 24)))
        }
    }

    @Test
    fun `24-bit mono source is admitted on a mono 4-byte alt, 24 and 32 bits`() {
        assertEquals(Triple(5, 4, 24), shape(plan(function(alt(1, 5, 4, 24, channels = 1)), 44_100, 24, channels = 1)))
        assertEquals(Triple(6, 4, 32), shape(plan(function(alt(1, 6, 4, 32, channels = 1)), 44_100, 24, channels = 1)))
    }

    @Test
    fun `a 32-bit source on a 4-byte 32-bit alt is admitted as a tight pack`() {
        assertEquals(Triple(6, 4, 32), shape(plan(function(alt(1, 6, 4, 32)), 44_100, 32)))
    }

    @Test
    fun `16-bit source on a 4-byte 16-bit alt is refused, as is a 5-byte 24-bit alt`() {
        assertEquals(PlanRefusal.NO_KNOWN_PACKER, refusal(function(alt(1, 6, 4, 16)), 44_100, 16))
        assertEquals(PlanRefusal.NO_KNOWN_PACKER, refusal(function(alt(1, 8, 5, 24)), 44_100, 24))
    }

    @Test
    fun `16-bit source is admitted on a 3-byte 24-bit alt and on 4-byte 24 and 32-bit alts`() {
        assertEquals(Triple(7, 3, 24), shape(plan(function(alt(1, 7, 3, 24)), 44_100, 16)))
        assertEquals(Triple(7, 4, 24), shape(plan(function(alt(1, 7, 4, 24)), 44_100, 16)))
        assertEquals(Triple(7, 4, 32), shape(plan(function(alt(1, 7, 4, 32)), 44_100, 16)))
    }

    @Test
    fun `a 16-bit tight pack wins over every container that holds 16 bits`() {
        val raw = function(alt(1, 2, 3, 24), alt(1, 3, 4, 24), alt(1, 4, 4, 32), alt(1, 1, 2, 16))
        assertEquals(Triple(1, 2, 16), shape(plan(raw, 48_000, 16)))
    }

    @Test
    fun `a 24-bit tight pack wins over a 4-byte alt, whatever the alt numbers`() {
        assertEquals(Triple(4, 3, 24), shape(plan(function(alt(1, 2, 4, 24), alt(1, 4, 3, 24)), 44_100, 24)))
    }

    @Test
    fun `24-in-32 and 32-reporting alts both qualify and the lower alt number wins`() {
        assertEquals(Triple(5, 4, 24), shape(plan(function(alt(1, 5, 4, 24), alt(1, 6, 4, 32)), 44_100, 24)))
        assertEquals(Triple(5, 4, 32), shape(plan(function(alt(1, 6, 4, 24), alt(1, 5, 4, 32)), 44_100, 24)))
    }

    @Test
    fun `16-bit source on two identical 4-byte 32-bit alts takes the lower alt`() {
        assertEquals(4, plan(function(alt(1, 9, 4, 32), alt(1, 4, 4, 32)), 44_100, 16).altSetting)
    }

    @Test
    fun `the three container shapes are plain descriptor alts under WIDE and SOURCE_MATCHING`() {
        val sixteenIn24 = function(alt(1, 1, 3, 24))
        val twentyFourIn32 = function(alt(1, 1, 4, 24))
        val reporting32 = function(alt(1, 1, 4, 32))
        for (policy in listOf(FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING)) {
            assertEquals(Triple(1, 3, 24), shape(plan(sixteenIn24, 44_100, 16, policy)))
            assertEquals(Triple(1, 4, 24), shape(plan(twentyFourIn32, 44_100, 24, policy)))
            assertEquals(Triple(1, 4, 32), shape(plan(reporting32, 44_100, 24, policy)))
            assertEquals(Triple(1, 4, 24), shape(plan(function(alt(1, 1, 4, 24)), 44_100, 16, policy)))
            assertEquals(Triple(1, 4, 32), shape(plan(function(alt(1, 1, 4, 32)), 44_100, 16, policy)))
        }
    }

    @Test
    fun `a mono source on a mono-only DAC plays mono under every policy`() {
        val raw = function(alt(1, 1, 3, 24, channels = 1))
        for (policy in FidelityPolicy.entries) {
            assertEquals(1, plan(raw, 48_000, 24, policy, channels = 1).channels)
        }
    }

    @Test
    fun `a mono request takes the mono alt on a mono and stereo DAC, and a stereo request takes the stereo alt`() {
        val raw = function(alt(1, 1, 3, 24, channels = 2), alt(2, 1, 3, 24, channels = 1, address = 0x03))
        assertEquals(2, plan(raw, 48_000, 24, channels = 1).interfaceNumber)
        assertEquals(1, plan(raw, 48_000, 24, channels = 2).interfaceNumber)
    }

    @Test
    fun `a mono request on a stereo-only DAC is refused for channels`() {
        assertEquals(PlanRefusal.CHANNELS, (result(function(alt(1, 1, 3, 24)), 48_000, 24, channels = 1) as PlaybackPlanResult.Unsupported).reason)
    }

    @Test
    fun `a six-channel request on a stereo DAC is refused for channels`() {
        assertTrue(result(weakling, 48_000, 24, channels = 6) is PlaybackPlanResult.Unsupported)
        assertEquals(PlanRefusal.CHANNELS, (result(weakling, 48_000, 24, channels = 6) as PlaybackPlanResult.Unsupported).reason)
    }
}
