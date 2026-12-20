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
import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.Functions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rate-switch decision and the scan baseline. A refused rate, the baseline itself and an
 * unlisted rate stay at the baseline; a UAC1 device switches; a UAC2
 * device switches only when its rate range was read.
 */
class RateSwitchTest {

    private val usb2 = 0x0200
    private val ranges = RateRange.Ranges(listOf(44_100L, 48_000L, 96_000L, 192_000L).map { RateSubRange(it, it, 0) })

    private fun uac2() = Functions.configuration(Functions.uac2(), usb2)
    private fun uac1(vararg rates: Int, channels: Int = 2) =
        Functions.configuration(Functions.uac1(false, maxPacket = 1000, rates = rates.toList(), channels = channels), usb2)

    private fun mode(
        configuration: UacConfiguration,
        source: Int,
        scan: Int = 48_000,
        refused: Set<Int> = emptySet(),
        range: RateRange? = null,
    ) = rateSwitchMode(configuration, source, scan, refused, range)

    // ---- the rules, in order ----

    @Test
    fun `rule D - a rate in the refused set stays at the baseline, though the device could switch`() {
        val refused = setOf(96_000)
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac2(), 96_000, refused = refused, range = ranges))
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode(uac2(), 96_000, range = ranges))
    }

    @Test
    fun `rule D comes before the UAC1 rule`() {
        val refused = setOf(96_000)
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac1(44_100, 48_000, 96_000), 96_000, refused = refused))
    }

    @Test
    fun `rule E - the source at the scan baseline stays at the baseline`() {
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac2(), 48_000, range = ranges))
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac1(44_100, 48_000), 48_000))
    }

    @Test
    fun `rule F - a rate no alt lists stays at the baseline, for UAC2 and for UAC1`() {
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac2(), 22_050, range = ranges))
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac1(44_100, 48_000, 96_000), 88_200))
    }

    @Test
    fun `rule F - a UAC1 continuous range lists a rate inside it that is not canonical`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Continuous(44_100, 192_000),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 1000, 1), Desc.csEndpoint1(0x01),
        )
        assertEquals(RateSwitchMode.UAC1_PROVISIONAL, mode(Functions.configuration(raw, usb2), 64_000))
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(Functions.configuration(raw, usb2), 384_000))
    }

    @Test
    fun `rule G - a UAC1 device that lists the rate switches, with no rate range needed`() {
        assertEquals(RateSwitchMode.UAC1_PROVISIONAL, mode(uac1(44_100, 48_000, 96_000), 96_000))
        assertEquals(RateSwitchMode.UAC1_PROVISIONAL, mode(uac1(44_100, 48_000, 96_000), 44_100))
    }

    @Test
    fun `rule I - a UAC2 device whose rate range was read and lists the rate switches`() {
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode(uac2(), 96_000, range = ranges))
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode(uac2(), 44_100, range = ranges))
    }

    @Test
    fun `rule J - a UAC2 device whose rate range was not read stays at the baseline`() {
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac2(), 96_000))
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac2(), 96_000, range = RateRange.Unknown(ControlOutcome.TransferFailed(-1))))
    }

    @Test
    fun `a UAC2 alt whose clock does not resolve lists nothing`() {
        val raw = Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x03, 0x07),
            Desc.inputTerminal2(1, clock = 77),
            Desc.asInterface(1, 0, 0, 0x20), Desc.asInterface(1, 1, 1, 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
        )
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(Functions.configuration(raw, usb2), 96_000, range = ranges))
    }

    @Test
    fun `a device with no audio function stays at the baseline`() {
        assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(Functions.configuration(ByteArray(0), usb2), 96_000, range = ranges))
    }

    // ---- the refused set is the caller's, one per connection ----

    @Test
    fun `the refused set is read as given, so a set that keeps a rate keeps the switch off for every later stream`() {
        val refused = mutableSetOf<Int>()
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode(uac2(), 96_000, refused = refused, range = ranges))
        refused.add(96_000)
        repeat(3) { assertEquals(RateSwitchMode.BASELINE_LOCKED, mode(uac2(), 96_000, refused = refused, range = ranges)) }
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode(uac2(), 192_000, refused = refused, range = ranges))
        refused.clear()
        assertEquals(RateSwitchMode.UAC2_PROVISIONAL, mode(uac2(), 96_000, refused = refused, range = ranges))
    }

    // ---- the scan baseline: the probe rate picker; null means the device cannot be planned, so refuse ----

    @Test
    fun `scan baseline - 48000 first, then 44100, then 96000`() {
        assertEquals(48_000, scanBaseline(uac1(44_100, 48_000, 96_000)))
        assertEquals(44_100, scanBaseline(uac1(44_100, 88_200, 96_000)))
        assertEquals(96_000, scanBaseline(uac1(88_200, 96_000, 192_000)))
    }

    @Test
    fun `scan baseline - otherwise the lowest listed rate of at least 32000, then the lowest listed`() {
        assertEquals(32_000, scanBaseline(uac1(88_200, 32_000, 22_050)))
        assertEquals(88_200, scanBaseline(uac1(176_400, 88_200)))
        assertEquals(16_000, scanBaseline(uac1(22_050, 16_000)))
    }

    @Test
    fun `scan baseline - with no listed rate a continuous range gives its start, and 48000 is the last resort`() {
        fun continuous(min: Int, max: Int) = Functions.configuration(
            Desc.blob(
                Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
                Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Continuous(min, max),
                Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 1000, 1), Desc.csEndpoint1(0x01),
            ),
            usb2,
        )
        assertEquals(8_000, scanBaseline(continuous(8_000, 30_000)))
        assertEquals(48_000, scanBaseline(continuous(44_100, 192_000)))
        assertNull("48000 is not listed and no alt can play it", scanBaseline(uac1()))
    }

    @Test
    fun `scan baseline - the alt's channel count is used`() {
        assertEquals(48_000, scanBaseline(uac1(44_100, 48_000, channels = 6)))
    }

    @Test
    fun `scan baseline - a UAC2 alt lists the rate range's rates, or the standard set without one`() {
        assertEquals(48_000, scanBaseline(uac2()))
        assertEquals(48_000, scanBaseline(uac2(), ranges))
        assertEquals(96_000, scanBaseline(uac2(), RateRange.Ranges(listOf(RateSubRange(96_000, 96_000, 0)))))
    }

    @Test
    fun `scan baseline - only the first alt with a playback endpoint and a format picks the probe rate`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(96_000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 1000, 1), Desc.csEndpoint1(0x01),
            Desc.asInterface(1, 2, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(44_100, 48_000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 1000, 1), Desc.csEndpoint1(0x01),
        )
        assertEquals(96_000, scanBaseline(Functions.configuration(raw, usb2)))
    }

    @Test
    fun `scan baseline - a device with no playback alt has none`() {
        assertNull(scanBaseline(Functions.configuration(Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1))), usb2)))
        assertNull(scanBaseline(Functions.configuration(ByteArray(0), usb2)))
    }

    @Test
    fun `a null scan baseline means no request plans, so the caller refuses`() {
        val empty = uac1()
        assertNull(scanBaseline(empty))
        for (rate in listOf(44_100, 48_000, 96_000)) {
            assertTrue(planPlayback(empty, PlaybackRequest(rate, 2), FidelityPolicy.WIDE) is PlaybackPlanResult.Unsupported)
        }
        val noAlt = Functions.configuration(ByteArray(0), usb2)
        assertNull(scanBaseline(noAlt))
        assertEquals(
            PlanRefusal.NO_PLAYBACK_ALT,
            (planPlayback(noAlt, PlaybackRequest(48_000, 2), FidelityPolicy.WIDE) as PlaybackPlanResult.Unsupported).reason,
        )
    }
}
