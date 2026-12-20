// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Transfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Uac1EndpointConfigurator.configurePostOpen] driven through a scripted port and a fake clock that
 * advances only through sleeps and, where a case says so, through slow transfers.
 *
 * Wire layout: USB Audio 1.0 Tables 5-56 and 5-57 (Set and Get Endpoint Control Request Values)
 * and Table 5-58 (the 3-byte Sampling Frequency Control parameter block).
 */
class Uac1EndpointConfiguratorTest {

    private val endpoint = 0x01
    private val requested = 44_100
    private val other = 48_000

    private class Script(
        /** Result of the SET_CUR transfer. */
        val setCurResult: Int = 3,
        /** GET_CUR answers in order, the last repeating; null is an answer of fewer than three bytes. */
        val getCur: List<Int?> = listOf(null),
        val setCurTakes: Long = 0L,
        val getCurTakes: Long = 0L,
        val clockAdvancesOnSleep: Boolean = true,
    )

    private fun portFor(script: Script): FakePort {
        var step = 0
        val port = FakePort(responder = { t, buffer ->
            if (t.requestType == 0x22) {
                script.setCurResult
            } else {
                val answer = script.getCur.getOrElse(step) { script.getCur.last() }
                step++
                if (answer == null) {
                    0
                } else {
                    for (i in 0 until 3) buffer!![i] = ((answer shr (8 * i)) and 0xFF).toByte()
                    3
                }
            }
        })
        port.time.advanceOnSleep = script.clockAdvancesOnSleep
        return port
    }

    /** Wraps the port's responder so each transfer also advances the fake clock. */
    private fun slow(port: FakePort, script: Script): FakePort {
        val inner = port.responder
        port.responder = { t, buffer ->
            port.time.now += if (t.requestType == 0x22) script.setCurTakes else script.getCurTakes
            inner(t, buffer)
        }
        return port
    }

    private fun run(script: Script, d0: Boolean = true, settleMs: Long = 50L): Pair<FakePort, Uac1RateOutcome> {
        val port = slow(portFor(script), script)
        val outcome = Uac1EndpointConfigurator.configurePostOpen(port.session(), Uac1ClockPlan(endpoint, d0, requested), settleMs)
        return port to outcome
    }

    private fun refusedReporting(hz: Int) = RateVerdict.Refused(RefusalKind.REPORTED_DIFFERENT_RATE, hz)

    private val Transfer.isSetCur get() = requestType == 0x22
    private val budgetReads = (ConfiguratorDefaults.READ_SERIES_BUDGET_MS / ConfiguratorDefaults.READ_SERIES_INTERVAL_MS).toInt()

    // ---- the D0 gate ----

    @Test
    fun `D0 clear sends nothing and sleeps nothing`() {
        val (port, outcome) = run(Script(), d0 = false)
        assertTrue(outcome.readyToOpen)
        assertNull(outcome.resultCode)
        assertNull(outcome.acceptedRateHz)
        assertNull(outcome.verification)
        assertTrue(port.events.isEmpty())
    }

    @Test
    fun `D0 set always sends SET_CUR, even for a rate the alt already carries`() {
        for (rate in listOf(44_100, 96_000, 64_000)) {
            val port = portFor(Script(getCur = listOf(rate)))
            Uac1EndpointConfigurator.configurePostOpen(port.session(), Uac1ClockPlan(endpoint, true, rate), 0L)
            assertEquals("rate $rate", 1, port.transfers.count { it.isSetCur })
        }
    }

    // ---- SET_CUR failure ----

    @Test
    fun `a prompt failure is a transfer refusal with no GET_CUR and no settle`() {
        val (port, outcome) = run(Script(setCurResult = -1))
        assertFalse(outcome.readyToOpen)
        assertEquals(-1, outcome.resultCode)
        assertNull(outcome.acceptedRateHz)
        val verification = outcome.verification!!
        assertEquals(RateVerdict.Refused(RefusalKind.TRANSFER_REFUSED, null), verification.verdict)
        assertTrue(verification.reads.isEmpty())
        assertEquals(0L, verification.settleMs)
        assertEquals(1, port.transfers.size)
        assertTrue(port.time.sleeps.isEmpty())
    }

    @Test
    fun `a failure after blocking to the timeout is no response, inferred from elapsed time`() {
        val (_, outcome) = run(Script(setCurResult = -1, setCurTakes = 1000L))
        val verification = outcome.verification!!
        assertEquals(RateVerdict.Refused(RefusalKind.NO_RESPONSE, null), verification.verdict)
        assertEquals(1000L, verification.setCurElapsedMs)
        assertEquals(-1, verification.setCurResult)
    }

    @Test
    fun `a failure just under the no-response floor is still a refusal`() {
        val (_, outcome) = run(Script(setCurResult = -1, setCurTakes = ConfiguratorDefaults.NO_RESPONSE_ELAPSED_FLOOR_MS - 1))
        assertEquals(RateVerdict.Refused(RefusalKind.TRANSFER_REFUSED, null), outcome.verification!!.verdict)
    }

    @Test
    fun `a transfer that moved fewer than three bytes is refused`() {
        val (port, outcome) = run(Script(setCurResult = 2))
        assertFalse(outcome.readyToOpen)
        assertEquals(2, outcome.resultCode)
        assertEquals(1, port.transfers.size)
    }

    // ---- the series ----

    @Test
    fun `a healthy device verifies at the second read after the settle and one interval`() {
        val (port, outcome) = run(Script(getCur = listOf(requested)))
        assertTrue(outcome.readyToOpen)
        assertEquals(3, outcome.resultCode)
        assertEquals(requested, outcome.acceptedRateHz)
        val verification = outcome.verification!!
        assertEquals(RateVerdict.Verified, verification.verdict)
        assertEquals(2, verification.reads.size)
        assertEquals(listOf(50L, 25L), port.time.sleeps)
        assertEquals(listOf(0L, 25L), verification.reads.map { it.atMs })
        assertEquals(50L, verification.settleMs)
        assertEquals(requested, verification.finalInformativeHz)
        assertEquals(1, port.transfers.count { it.isSetCur })
    }

    @Test
    fun `a settle of zero takes no pause but still reads`() {
        val (port, outcome) = run(Script(getCur = listOf(requested)), settleMs = 0L)
        assertEquals(RateVerdict.Verified, outcome.verification!!.verdict)
        assertTrue(port.time.sleeps.none { it == 0L })
        assertTrue(port.transfers.count { !it.isSetCur } >= 1)
    }

    @Test
    fun `silence throughout is accepted unverified after exactly the read budget`() {
        val (port, outcome) = run(Script(getCur = listOf(null)))
        assertTrue(outcome.readyToOpen)
        assertEquals(requested, outcome.acceptedRateHz)
        val verification = outcome.verification!!
        assertEquals(RateVerdict.UnverifiedAccept, verification.verdict)
        assertNull(verification.finalInformativeHz)
        assertEquals(budgetReads, verification.reads.size)
        assertTrue(verification.reads.all { it.atMs < ConfiguratorDefaults.READ_SERIES_BUDGET_MS })
        assertEquals(ConfiguratorDefaults.READ_SERIES_BUDGET_MS - ConfiguratorDefaults.READ_SERIES_INTERVAL_MS, verification.reads.last().atMs)
        assertTrue(verification.reads.size < ConfiguratorDefaults.READ_SERIES_MAX_READS)
        assertEquals(50L + ConfiguratorDefaults.READ_SERIES_BUDGET_MS, port.time.now)
    }

    @Test
    fun `one read that blocks past the deadline is the only read`() {
        val (port, outcome) = run(Script(getCur = listOf(null), getCurTakes = 1000L))
        val verification = outcome.verification!!
        assertEquals(1, verification.reads.size)
        assertEquals(1000L, verification.reads[0].elapsedMs)
        assertEquals(RateVerdict.UnverifiedAccept, verification.verdict)
        assertEquals(listOf(50L, 25L), port.time.sleeps)
    }

    @Test
    fun `a wrong rate then the right rate twice verifies at the third read`() {
        val (_, outcome) = run(Script(getCur = listOf(other, requested)))
        assertEquals(RateVerdict.Verified, outcome.verification!!.verdict)
        assertEquals(3, outcome.verification!!.reads.size)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `a match then absence then a different rate is refused at once`() {
        val (_, outcome) = run(Script(getCur = listOf(requested, null, other)))
        assertFalse(outcome.readyToOpen)
        assertEquals(3, outcome.resultCode)
        assertNull(outcome.acceptedRateHz)
        val verification = outcome.verification!!
        assertEquals(refusedReporting(other), verification.verdict)
        assertEquals(3, verification.reads.size)
        assertEquals(other, verification.finalInformativeHz)
    }

    @Test
    fun `a device stuck on another rate is refused at the deadline, reporting it`() {
        val (_, outcome) = run(Script(getCur = listOf(other)))
        assertFalse(outcome.readyToOpen)
        assertEquals(refusedReporting(other), outcome.verification!!.verdict)
        assertEquals(budgetReads, outcome.verification!!.reads.size)
    }

    @Test
    fun `the last plausible read decides at the deadline`() {
        val (_, outcome) = run(Script(getCur = listOf(other, requested, null)))
        assertEquals(RateVerdict.Verified, outcome.verification!!.verdict)
        assertEquals(requested, outcome.verification!!.finalInformativeHz)
        assertTrue(outcome.readyToOpen)
    }

    @Test
    fun `an implausible reading is kept raw, marked not informative, and does not verify`() {
        // A byte-reversed 48 000 reads as 0x80BB00 = 8 436 480, above the ceiling.
        val (_, outcome) = run(Script(getCur = listOf(0x80BB00, 0)))
        val verification = outcome.verification!!
        assertEquals(RateVerdict.UnverifiedAccept, verification.verdict)
        assertEquals(0x80BB00, verification.reads[0].rawHz)
        assertFalse(verification.reads[0].informative)
        assertNull(verification.finalInformativeHz)
    }

    @Test
    fun `a usable but different reading is refused, even a byte-reversed one`() {
        val (_, outcome) = run(Script(getCur = listOf(0x44AC00)))
        assertFalse(outcome.readyToOpen)
        assertEquals(refusedReporting(0x44AC00), outcome.verification!!.verdict)
        assertEquals(4_500_480, outcome.verification!!.finalInformativeHz)
    }

    @Test
    fun `a clock that never advances ends at the read cap with the deadline's verdict`() {
        val (_, stuck) = run(Script(getCur = listOf(other), clockAdvancesOnSleep = false))
        assertEquals(ConfiguratorDefaults.READ_SERIES_MAX_READS, stuck.verification!!.reads.size)
        assertEquals(refusedReporting(other), stuck.verification!!.verdict)

        val (_, silent) = run(Script(getCur = listOf(null), clockAdvancesOnSleep = false))
        assertEquals(ConfiguratorDefaults.READ_SERIES_MAX_READS, silent.verification!!.reads.size)
        assertEquals(RateVerdict.UnverifiedAccept, silent.verification!!.verdict)
        assertTrue(silent.readyToOpen)
    }

    // ---- the wire ----

    @Test
    fun `SET_CUR and GET_CUR carry the Table 5-56 and 5-57 request shape to the endpoint`() {
        val (port, _) = run(Script(getCur = listOf(requested)))
        val set = port.transfers[0]
        assertEquals(listOf(0x22, 0x01, 0x0100, endpoint, 3, 1000), listOf(set.requestType, set.request, set.value, set.index, set.length, set.timeoutMs))
        assertEquals(listOf(0x44, 0xAC, 0x00), set.data)
        val get = port.transfers[1]
        assertEquals(listOf(0xA2, 0x81, 0x0100, endpoint, 3, 1000), listOf(get.requestType, get.request, get.value, get.index, get.length, get.timeoutMs))
    }

    @Test
    fun `no interface is claimed or released by the endpoint rate sequence`() {
        val (port, _) = run(Script(getCur = listOf(requested)))
        assertTrue(port.claims.isEmpty())
        assertTrue(port.releases.isEmpty())
    }

    @Test
    fun `every refusal shape returns in-band with its record`() {
        assertNotNull(run(Script(setCurResult = -1)).second.verification)
        assertNotNull(run(Script(getCur = listOf(requested, other))).second.verification)
        assertNotNull(run(Script(getCur = listOf(other))).second.verification)
    }

    // ---- the readback rule ----

    @Test
    fun `a readback is informative only above zero and up to the ceiling`() {
        assertFalse(RateReadback.isInformative(null))
        assertFalse(RateReadback.isInformative(0))
        assertFalse(RateReadback.isInformative(-1))
        assertTrue(RateReadback.isInformative(1))
        assertTrue(RateReadback.isInformative(ConfiguratorDefaults.READBACK_CEILING_HZ))
        assertFalse(RateReadback.isInformative(ConfiguratorDefaults.READBACK_CEILING_HZ + 1))
    }
}
