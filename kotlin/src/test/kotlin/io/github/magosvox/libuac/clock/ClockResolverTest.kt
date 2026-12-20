// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.parseConfiguration
import io.github.magosvox.libuac.support.Desc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [ClockResolver] over parsed descriptors: a terminal's clock link followed through selectors and
 * multipliers (USB Audio 2.0 §4.7.2.2 to §4.7.2.4, Tables 4-6 to 4-8, pages 49 to 51).
 */
class ClockResolverTest {

    /** A UAC2 function whose Input Terminal 1 is clocked by [terminalClock], plus [clocks]. */
    private fun function(terminalClock: Int, vararg clocks: ByteArray): AudioFunction = parseConfiguration(
        Desc.blob(
            Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(),
            *clocks,
            Desc.inputTerminal2(1, clock = terminalClock),
        ),
    ).functions.single()

    private val source10 = Desc.clockSource(10, 0x03, 0x01)
    private val source11 = Desc.clockSource(11, 0x00, 0x00)

    @Test
    fun `a terminal naming a source directly resolves DIRECT with no selector`() {
        val resolution = ClockResolver.resolve(function(10, source10), 1)
        assertEquals(ClockResolution(10, ClockResolutionPath.DIRECT, emptyList()), resolution)
    }

    @Test
    fun `one selector resolves through its first pin and lists the selector request`() {
        val resolution = ClockResolver.resolve(function(12, source10, source11, Desc.clockSelector(12, listOf(10, 11), 0x03)), 1)
        assertEquals(ClockResolution(10, ClockResolutionPath.VIA_SELECTOR, listOf(SelectorControl(12, 1))), resolution)
    }

    @Test
    fun `a dead first pin falls through to the next pin, and the request names that pin`() {
        val resolution = ClockResolver.resolve(function(12, source10, Desc.clockSelector(12, listOf(99, 10), 0x03)), 1)
        assertEquals(10, resolution.clockSourceId)
        assertEquals(listOf(SelectorControl(12, 2)), resolution.selectorControls)
    }

    @Test
    fun `a multiplier is followed to its source`() {
        val resolution = ClockResolver.resolve(function(13, source10, Desc.clockMultiplier(13, 10, 0x05)), 1)
        assertEquals(ClockResolution(10, ClockResolutionPath.VIA_MULTIPLIER, emptyList()), resolution)
    }

    @Test
    fun `a multiplier behind a selector counts as via multiplier and keeps the selector request`() {
        val resolution = ClockResolver.resolve(
            function(12, source10, Desc.clockMultiplier(13, 10, 0x05), Desc.clockSelector(12, listOf(13), 0x03)),
            1,
        )
        assertEquals(ClockResolutionPath.VIA_MULTIPLIER, resolution.path)
        assertEquals(listOf(SelectorControl(12, 1)), resolution.selectorControls)
    }

    @Test
    fun `two selectors in a row are a multi-hop path listed root to leaf`() {
        val resolution = ClockResolver.resolve(
            function(
                12, source10,
                Desc.clockSelector(12, listOf(14), 0x03), Desc.clockSelector(14, listOf(10), 0x03),
            ),
            1,
        )
        assertEquals(ClockResolutionPath.MULTI_HOP, resolution.path)
        assertEquals(listOf(SelectorControl(12, 1), SelectorControl(14, 1)), resolution.selectorControls)
    }

    @Test
    fun `of several sources the one behind the terminal's own link wins, not the first in the descriptors`() {
        val resolution = ClockResolver.resolve(function(11, source10, source11), 1)
        assertEquals(11, resolution.clockSourceId)
        assertEquals(ClockResolutionPath.DIRECT, resolution.path)
    }

    @Test
    fun `a loop between selectors with no way out is a cycle`() {
        val resolution = ClockResolver.resolve(
            function(12, Desc.clockSelector(12, listOf(14), 0x03), Desc.clockSelector(14, listOf(12), 0x03)),
            1,
        )
        assertNull(resolution.clockSourceId)
        assertEquals(ClockResolutionPath.CYCLE, resolution.path)
    }

    @Test
    fun `a link to an entity that is not a clock is UNKNOWN_ENTITY`() {
        val resolution = ClockResolver.resolve(function(77, source10), 1)
        assertNull(resolution.clockSourceId)
        assertEquals(ClockResolutionPath.UNKNOWN_ENTITY, resolution.path)
    }

    @Test
    fun `the 8-hop boundary - seven multipliers resolve, eight are too deep, by search and by walk`() {
        fun chain(length: Int): ClockResolution {
            // multipliers 20..: each takes the next; the last takes source 10
            val multipliers = (0 until length).map { i ->
                Desc.clockMultiplier(20 + i, if (i == length - 1) 10 else 21 + i, 0x05)
            }
            return ClockResolver.resolve(function(20, source10, *multipliers.toTypedArray()), 1)
        }
        assertEquals(10, chain(7).clockSourceId)
        val tooDeep = chain(8)
        assertNull(tooDeep.clockSourceId)
        assertEquals(ClockResolutionPath.DEPTH_FAIL, tooDeep.path)
        assertEquals(ClockResolutionPath.DEPTH_FAIL, chain(12).path)

        fun walked(length: Int): ClockResolution {
            val multipliers = (0 until length).map { i ->
                Desc.clockMultiplier(20 + i, if (i == length - 1) 10 else 21 + i, 0x05)
            }
            return ClockResolver.follow(function(20, source10, *multipliers.toTypedArray()), 1) { 1 }
        }
        assertEquals(10, walked(7).clockSourceId)
        assertEquals(ClockResolutionPath.DEPTH_FAIL, walked(8).path)
    }

    @Test
    fun `follow takes the pin the caller names, not the first`() {
        val f = function(12, source10, source11, Desc.clockSelector(12, listOf(10, 11), 0x03))
        assertEquals(ClockResolution(11, ClockResolutionPath.VIA_SELECTOR, listOf(SelectorControl(12, 2))), ClockResolver.follow(f, 1) { 2 })
        assertEquals(ClockResolutionPath.UNKNOWN_ENTITY, ClockResolver.follow(f, 1) { 3 }.path)
    }

    @Test
    fun `a UAC1 terminal has no clock link`() {
        val function = parseConfiguration(
            Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.inputTerminal1(1)),
        ).functions.single()
        assertEquals(ClockResolution(null, ClockResolutionPath.NOT_UAC2, emptyList()), ClockResolver.resolve(function, 1))
    }

    @Test
    fun `an unknown terminal id has no clock link`() {
        assertEquals(ClockResolutionPath.NOT_UAC2, ClockResolver.resolve(function(10, source10), 42).path)
    }

    @Test
    fun `composite functions reusing a clock id each resolve inside their own function`() {
        fun uac2Function(first: Int, clockId: Int, selectorId: Int) = Desc.blob(
            Desc.iad(first, 2, 0x20), Desc.acInterface(first, 0x20), Desc.acHeader2(),
            Desc.clockSource(clockId, 0x01, 0x00), Desc.clockSelector(selectorId, listOf(clockId), 0x03),
            Desc.inputTerminal2(1, clock = selectorId),
        )
        val config = parseConfiguration(Desc.blob(uac2Function(0, 10, 12), uac2Function(2, 20, 12)))
        val (a, b) = config.functions
        assertEquals(10, ClockResolver.resolve(a, 1).clockSourceId)
        assertEquals(20, ClockResolver.resolve(b, 1).clockSourceId)
    }
}
