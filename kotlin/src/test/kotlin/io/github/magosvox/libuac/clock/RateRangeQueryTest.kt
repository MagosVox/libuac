// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RateRangeQuery]: the RANGE request of the Sampling Frequency Control (USB Audio 2.0 Table 5-7:
 * a 2-byte count then 12 bytes per sub-range, min, max and res as 4-byte little-endian values).
 * The device's answer comes back unchanged; there is no fallback list, no band and no step cap.
 */
class RateRangeQueryTest {

    private fun le(v: Long) = intArrayOf((v and 0xFF).toInt(), ((v shr 8) and 0xFF).toInt(), ((v shr 16) and 0xFF).toInt(), ((v shr 24) and 0xFF).toInt())

    private fun block(vararg ranges: Triple<Long, Long, Long>): IntArray {
        var out = intArrayOf(ranges.size and 0xFF, (ranges.size shr 8) and 0xFF)
        for ((min, max, res) in ranges) out += le(min) + le(max) + le(res)
        return out
    }

    /** A device that answers a RANGE request with [answer], truncated to the requested length. */
    private fun device(answer: IntArray) = FakePort(responder = { t, buffer ->
        reply(buffer, *answer.copyOf(minOf(answer.size, t.length)))
    })

    private fun query(port: FakePort) = RateRangeQuery.query(port.session(), clockSourceId = 5, acInterface = 2)

    @Test
    fun `one sub-range comes back in the first transfer`() {
        val port = device(block(Triple(44_100L, 192_000L, 0L)))
        assertEquals(RateRange.Ranges(listOf(RateSubRange(44_100, 192_000, 0))), query(port))
        assertEquals(1, port.transfers.size)
    }

    @Test
    fun `the request is GET RANGE of the Sampling Frequency Control with a 14 byte probe`() {
        val port = device(block(Triple(48_000L, 48_000L, 0L)))
        query(port)
        val t = port.transfers.single()
        assertEquals(listOf(0xA1, 0x02, 0x0100, (5 shl 8) or 2, 14, 1000), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(listOf(2 to true), port.claims)
        assertEquals(listOf(2), port.releases)
    }

    @Test
    fun `several sub-ranges are fetched with a second, exact-size request and kept in order`() {
        val port = device(block(Triple(44_100L, 44_100L, 0L), Triple(48_000L, 48_000L, 0L), Triple(88_200L, 96_000L, 7_800L)))
        val result = query(port) as RateRange.Ranges
        assertEquals(
            listOf(RateSubRange(44_100, 44_100, 0), RateSubRange(48_000, 48_000, 0), RateSubRange(88_200, 96_000, 7_800)),
            result.subRanges,
        )
        assertEquals(listOf(14, 2 + 3 * 12), port.transfers.map { it.length })
    }

    @Test
    fun `non-canonical bounds and a nonzero resolution are returned raw, never expanded or capped`() {
        val port = device(block(Triple(50_000L, 176_399L, 1L)))
        assertEquals(RateRange.Ranges(listOf(RateSubRange(50_000, 176_399, 1))), query(port))
        assertEquals(1, port.transfers.size)
    }

    @Test
    fun `rates above 32 bits signed are read as unsigned`() {
        val port = device(block(Triple(0L, 0xFFFF_FFF0L, 0L)))
        assertEquals(RateRange.Ranges(listOf(RateSubRange(0, 0xFFFF_FFF0L, 0))), query(port))
    }

    @Test
    fun `a stalled query is Unknown with the port's result and no fallback`() {
        val port = FakePort(responder = { _, _ -> -1 })
        assertEquals(RateRange.Unknown(ControlOutcome.TransferFailed(-1)), query(port))
        assertEquals(1, port.transfers.size)
    }

    @Test
    fun `a one-byte answer is a failed transfer`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 1) })
        assertEquals(RateRange.Unknown(ControlOutcome.TransferFailed(1)), query(port))
    }

    @Test
    fun `a failed claim is Unknown with no transfer`() {
        val port = FakePort(claimResult = false)
        assertEquals(RateRange.Unknown(ControlOutcome.ClaimFailed(2)), query(port))
        assertTrue(port.transfers.isEmpty())
    }

    @Test
    fun `a zero count is a rejected answer`() {
        val port = device(intArrayOf(0, 0) + IntArray(12))
        val result = query(port) as RateRange.Unknown
        assertTrue(result.outcome is ControlOutcome.ResponseRejected)
    }

    @Test
    fun `a count above 255 is a rejected answer`() {
        val port = device(intArrayOf(0x00, 0x01) + IntArray(12))
        assertTrue((query(port) as RateRange.Unknown).outcome is ControlOutcome.ResponseRejected)
    }

    // reference: DescriptorScanner.kt:1677-1687, every sub-range of a complete answer is kept as read

    @Test
    fun `a minimum above its maximum is returned as read`() {
        val port = device(block(Triple(48_000L, 44_100L, 0L)))
        assertEquals(RateRange.Ranges(listOf(RateSubRange(48_000, 44_100, 0))), query(port))
    }

    @Test
    fun `a maximum of zero is returned as read`() {
        val port = device(block(Triple(0L, 0L, 0L)))
        assertEquals(RateRange.Ranges(listOf(RateSubRange(0, 0, 0))), query(port))
    }

    @Test
    fun `a good sub-range beside a bad one keeps both, in order`() {
        val port = device(block(Triple(44_100L, 44_100L, 0L), Triple(96_000L, 48_000L, 0L)))
        assertEquals(
            RateRange.Ranges(listOf(RateSubRange(44_100, 44_100, 0), RateSubRange(96_000, 48_000, 0))),
            query(port),
        )
    }

    @Test
    fun `a short second answer is a failed transfer`() {
        var calls = 0
        val answer = block(Triple(44_100L, 44_100L, 0L), Triple(48_000L, 48_000L, 0L))
        val port = FakePort(responder = { t, buffer ->
            calls++
            if (calls == 1) reply(buffer, *answer.copyOf(t.length)) else reply(buffer, *answer.copyOf(10))
        })
        assertEquals(RateRange.Unknown(ControlOutcome.TransferFailed(10)), query(port))
    }
}
