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
    ).function!!

    private val source10 = Desc.clockSource(10, 0x03, 0x01)
    private val source11 = Desc.clockSource(11, 0x00, 0x00)

    @Test
    fun `a terminal naming a source directly resolves with no selector`() {
        val resolution = ClockResolver.resolve(function(10, source10), 1)
        assertEquals(10, resolution.clockSourceId)
        assertEquals(emptyList<SelectorControl>(), resolution.selectorControls)
    }

    @Test
    fun `one selector resolves through its first pin and lists the selector request`() {
        val resolution = ClockResolver.resolve(function(12, source10, source11, Desc.clockSelector(12, listOf(10, 11), 0x03)), 1)
        assertEquals(10, resolution.clockSourceId)
        assertEquals(listOf(SelectorControl(12, 1)), resolution.selectorControls)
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
        assertEquals(10, resolution.clockSourceId)
        assertEquals(emptyList<SelectorControl>(), resolution.selectorControls)
    }

    @Test
    fun `a multiplier behind a selector keeps the selector request`() {
        val resolution = ClockResolver.resolve(
            function(12, source10, Desc.clockMultiplier(13, 10, 0x05), Desc.clockSelector(12, listOf(13), 0x03)),
            1,
        )
        assertEquals(listOf(SelectorControl(12, 1)), resolution.selectorControls)
    }

    @Test
    fun `two selectors in a row are listed root to leaf`() {
        val resolution = ClockResolver.resolve(
            function(
                12, source10,
                Desc.clockSelector(12, listOf(14), 0x03), Desc.clockSelector(14, listOf(10), 0x03),
            ),
            1,
        )
        assertEquals(listOf(SelectorControl(12, 1), SelectorControl(14, 1)), resolution.selectorControls)
    }

    @Test
    fun `of several sources the one behind the terminal's own link wins, not the first in the descriptors`() {
        val resolution = ClockResolver.resolve(function(11, source10, source11), 1)
        assertEquals(11, resolution.clockSourceId)
    }

    @Test
    fun `a loop between selectors with no way out has no clock source`() {
        val resolution = ClockResolver.resolve(
            function(12, Desc.clockSelector(12, listOf(14), 0x03), Desc.clockSelector(14, listOf(12), 0x03)),
            1,
        )
        assertNull(resolution.clockSourceId)
    }

    @Test
    fun `a link to an entity that is not a clock has no clock source`() {
        val resolution = ClockResolver.resolve(function(77, source10), 1)
        assertNull(resolution.clockSourceId)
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
        assertNull(chain(12).clockSourceId)
    }

    @Test
    fun `a UAC1 terminal has no clock link`() {
        val function = parseConfiguration(
            Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.inputTerminal1(1)),
        ).function!!
        assertNull(ClockResolver.resolve(function, 1).clockSourceId)
    }

    @Test
    fun `an unknown terminal id has no clock link`() {
        assertNull(ClockResolver.resolve(function(10, source10), 42).clockSourceId)
    }

    @Test
    fun `a second AudioControl interface is ignored, so its clock ids never shadow the first function's`() {
        fun uac2Function(first: Int, clockId: Int, selectorId: Int) = Desc.blob(
            Desc.iad(first, 2, 0x20), Desc.acInterface(first, 0x20), Desc.acHeader2(),
            Desc.clockSource(clockId, 0x01, 0x00), Desc.clockSelector(selectorId, listOf(clockId), 0x03),
            Desc.inputTerminal2(1, clock = selectorId),
        )
        val config = parseConfiguration(Desc.blob(uac2Function(0, 10, 12), uac2Function(2, 20, 12)))
        val function = config.function!!
        assertEquals(0, function.controlInterface)
        assertEquals(10, ClockResolver.resolve(function, 1).clockSourceId)
    }
}
