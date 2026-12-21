// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The capacity rule of the capture alt ([captureAltFor]), a pure function whose whole truth table
 * runs without a stream, and the decoding of the native answering cause code.
 */
class AnsweringArmingTest {

    private fun source(vararg alts: AnsweringWitness.CaptureAlt) =
        AnsweringWitness.Source(captureInterface = 2, inEndpointAddress = 0x81, bInterval = 1, alts = alts.toList())

    // Eight bytes per capture frame (two channels, four-byte slots).
    private val roomy = AnsweringWitness.CaptureAlt(alt = 1, maxPacketBytes = 400, bytesPerFrame = 8)

    private fun alt(alt: Int, maxPacketBytes: Int, bytesPerFrame: Int) = AnsweringWitness.CaptureAlt(alt, maxPacketBytes, bytesPerFrame)

    // ---- the capacity rule: a window of one interval holds ceil(rate / packet rate) + 1 frames ----

    // At 44 100 Hz and 8000 packets a second a window is ceil(5.5125) + 1 = 7 frames; an alt of
    // 8-byte frames qualifies at 56 bytes and not at 55. Fails if the +1 is dropped (56 -> 48), or
    // the ceiling becomes a floor.
    @Test
    fun `capacity needs ceil of rate over packet rate plus one frame`() {
        assertNull(source(alt(1, 55, 8)).captureAltFor(44_100, 8_000))
        assertEquals(1, source(alt(1, 56, 8)).captureAltFor(44_100, 8_000)?.alt)
        // 48 000 / 8000 = 6 exactly: 6 + 1 = 7 frames, not 6.
        assertNull(source(alt(1, 48, 8)).captureAltFor(48_000, 8_000))
        assertEquals(1, source(alt(1, 56, 8)).captureAltFor(48_000, 8_000)?.alt)
        // Full speed: 44 100 / 1000 -> 45 + 1 = 46 frames of 6 bytes.
        assertNull(source(alt(1, 275, 6)).captureAltFor(44_100, 1_000))
        assertEquals(1, source(alt(1, 276, 6)).captureAltFor(44_100, 1_000)?.alt)
        // 384 kHz high speed: 48 + 1 = 49 frames of 8 bytes.
        assertNull(source(alt(1, 391, 8)).captureAltFor(384_000, 8_000))
        assertEquals(1, source(alt(1, 392, 8)).captureAltFor(384_000, 8_000)?.alt)
    }

    // The smallest wMaxPacketSize that holds wins; a tie goes to the lowest alt number; alt 0 and an
    // alt of unknown frame size never qualify.
    @Test
    fun `the smallest holding packet wins and a tie goes to the lowest alt`() {
        val wide = alt(3, 400, 8)
        val narrow = alt(2, 64, 8)
        val tieLow = alt(4, 64, 8)
        assertEquals(2, source(wide, narrow, tieLow).captureAltFor(44_100, 8_000)?.alt)
        assertEquals(2, source(tieLow, narrow, wide).captureAltFor(44_100, 8_000)?.alt)
        assertEquals(3, source(wide, alt(5, 40, 8)).captureAltFor(44_100, 8_000)?.alt)
        assertNull(source(alt(0, 400, 8)).captureAltFor(44_100, 8_000))
        assertNull(source(alt(1, 400, 0)).captureAltFor(44_100, 8_000))
        assertNull(source().captureAltFor(44_100, 8_000))
    }

    @Test
    fun `no rate or packet rate means no alt`() {
        assertNull(source(roomy).captureAltFor(0, 8_000))
        assertNull(source(roomy).captureAltFor(44_100, 0))
        assertNull(source(roomy).captureAltFor(-1, -1))
    }

    // ---- the cause code: why the mode is on or off ----

    // Native's code decodes 0 -> OFF, 1 -> ARMED, 2 -> ALT_REFUSED, 3 -> ALLOC_FAILED,
    // 4 -> SUBMIT_REFUSED; any other value fails closed to OFF. Fails if a code is renumbered, or
    // an unknown code reads as ARMED.
    @Test
    fun `native cause codes decode and anything else reads as off`() {
        assertEquals(AnsweringCause.OFF, AnsweringCause.fromNative(0))
        assertEquals(AnsweringCause.ARMED, AnsweringCause.fromNative(1))
        assertEquals(AnsweringCause.ALT_REFUSED, AnsweringCause.fromNative(2))
        assertEquals(AnsweringCause.ALLOC_FAILED, AnsweringCause.fromNative(3))
        assertEquals(AnsweringCause.SUBMIT_REFUSED, AnsweringCause.fromNative(4))
        for (code in listOf(-1, 5, 6, 7, 37, Int.MAX_VALUE, Int.MIN_VALUE)) {
            assertEquals("code $code", AnsweringCause.OFF, AnsweringCause.fromNative(code))
        }
    }
}
