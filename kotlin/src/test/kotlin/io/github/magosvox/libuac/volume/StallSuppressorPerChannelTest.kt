// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StallSuppressorPerChannelTest {

    
    @Test
    fun `transient right-channel miss - no signal and isSuppressed stays false`() {
        val suppressor = StallSuppressor(threshold = 3)
        val signal1 = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertNull("transient miss must not signal", signal1)
        assertFalse("session suppressor must not latch on single miss", suppressor.isSuppressed)
        val signal2 = suppressor.recordPerChannelOutcome(okL = true, okR = true)
        assertNull(signal2)
        assertFalse(suppressor.isSuppressed)
    }

    
    @Test
    fun `threshold consecutive right failures while left succeeds - RIGHT_DEAD signal and isSuppressed false`() {
        val suppressor = StallSuppressor(threshold = 3)
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertFalse(suppressor.isSuppressed)
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(StallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse("isSuppressed must stay false - dead single channel must not suppress session",
            suppressor.isSuppressed)
    }

    
    @Test
    fun `threshold consecutive left failures while right succeeds - LEFT_DEAD signal and isSuppressed false`() {
        val suppressor = StallSuppressor(threshold = 3)

        assertNull(suppressor.recordPerChannelOutcome(okL = false, okR = true))
        assertNull(suppressor.recordPerChannelOutcome(okL = false, okR = true))

        val signal = suppressor.recordPerChannelOutcome(okL = false, okR = true)
        assertEquals(StallSuppressor.DeadChannelSignal.LEFT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
    }

    
    @Test
    fun `dead-channel signal is one-shot - subsequent calls with same dead channel return null`() {
        val suppressor = StallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }
        val signal4 = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertNull("one-shot guard: signal must not re-emit", signal4)

        val signal5 = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertNull(signal5)
    }

    
    @Test
    fun `both channels failing simultaneously - no dead-channel signal`() {
        val suppressor = StallSuppressor(threshold = 3)

        repeat(3) {
            val signal = suppressor.recordPerChannelOutcome(okL = false, okR = false)
            assertNull("both-fail must not trigger dead-channel signal", signal)
        }
    }

    
    @Test
    fun `reset clears per-channel state - detection re-arms after reset`() {
        val suppressor = StallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))

        suppressor.reset()
        assertFalse(suppressor.isSuppressed)
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(StallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
    }

    
    @Test
    fun `channel recovery then re-failure re-emits dead-channel signal`() {
        val suppressor = StallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }
        suppressor.recordPerChannelOutcome(okL = true, okR = true)
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(StallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
    }

    
    @Test
    fun `recordPerChannelOutcome and recordOutcome are independent`() {
        val suppressor = StallSuppressor(threshold = 3)
        repeat(2) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(StallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
        repeat(3) { suppressor.recordOutcome(succeeded = false) }
        assertTrue("session suppressor can still latch independently", suppressor.isSuppressed)
    }
}
