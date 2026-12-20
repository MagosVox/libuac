// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StallSuppressorTest {

    
    @Test
    fun `three consecutive failures - isSuppressed becomes true`() {
        val suppressor = StallSuppressor(threshold = 3)
        assertFalse(suppressor.isSuppressed)

        suppressor.recordOutcome(succeeded = false)
        assertFalse(suppressor.isSuppressed)

        suppressor.recordOutcome(succeeded = false)
        assertFalse(suppressor.isSuppressed)

        suppressor.recordOutcome(succeeded = false)
        assertTrue(suppressor.isSuppressed)
    }

    
    @Test
    fun `fourth failure after suppression - stays suppressed`() {
        val suppressor = StallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordOutcome(succeeded = false) }
        assertTrue(suppressor.isSuppressed)
        suppressor.recordOutcome(succeeded = false)
        assertTrue(suppressor.isSuppressed)
    }

    
    @Test
    fun `success resets consecutive counter - two failures after success do not suppress`() {
        val suppressor = StallSuppressor(threshold = 3)
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = true)
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = false)

        assertFalse(suppressor.isSuppressed)
    }

    
    @Test
    fun `reset clears suppression and counter - three failures after reset re-suppress`() {
        val suppressor = StallSuppressor(threshold = 3)
        repeat(3) { suppressor.recordOutcome(succeeded = false) }
        assertTrue(suppressor.isSuppressed)

        suppressor.reset()
        assertFalse(suppressor.isSuppressed)
        suppressor.recordOutcome(succeeded = false)
        suppressor.recordOutcome(succeeded = false)
        assertFalse(suppressor.isSuppressed)
        suppressor.recordOutcome(succeeded = false)
        assertTrue(suppressor.isSuppressed)
    }

    
    @Test
    fun `DEFAULT_THRESHOLD is 3`() {
        assertTrue(StallSuppressor.DEFAULT_THRESHOLD == 3)
    }
}
