// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import io.github.magosvox.libuac.descriptor.UacVersion
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Transfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [VolumeController.setLevel]: which channels a unit is written on, with what value, and how the
 * result feeds [StallSuppressor.record]. Values are signed 1/256 dB words, little endian, in a
 * SET_CUR of the Volume Control (USB Audio 2.0 §5.2.5.7.2; wValue (2 shl 8) or channel).
 */
class SetLevelTest {

    private val fu = 5
    private val ac = 1
    private val range = VolumeRange(-60f, 0f, 1f)
    private val flat = VolumeBalance()

    private fun controller(port: FakePort) = VolumeController(port.session(), UacVersion.UAC2, ac)

    private fun accepting() = FakePort(responder = { t, _ -> t.length })

    private fun channels(port: FakePort) = port.transfers.map { it.value and 0xFF }

    private fun word(t: Transfer) = (t.data[0] or (t.data[1] shl 8)).toShort().toInt()

    // ---- which channels ----

    @Test
    fun `MASTER writes channel 0 only, balance does not apply, and reports no per-channel result`() {
        val port = accepting()
        val result = controller(port).setLevel(fu, VolumeCapability.MASTER, -20f, VolumeBalance(-3f, 0f), range)
        assertEquals(listOf(0), channels(port))
        assertEquals(-20 * 256, word(port.transfers.single()))
        assertEquals(VolumeWrite(null, null, true), result)
    }

    @Test
    fun `PER_CHANNEL writes channels 1 and 2 with the balance and never channel 0`() {
        val port = accepting()
        val result = controller(port).setLevel(fu, VolumeCapability.PER_CHANNEL, -20f, VolumeBalance(-3f, 0f), range)
        assertEquals(listOf(1, 2), channels(port))
        assertEquals(listOf(-23 * 256, -20 * 256), port.transfers.map(::word))
        assertEquals(VolumeWrite(true, true, true), result)
    }

    @Test
    fun `BOTH writes channels 1 and 2 and never the master`() {
        val port = accepting()
        val result = controller(port).setLevel(fu, VolumeCapability.BOTH, -10f, VolumeBalance(0f, -4f), range)
        assertEquals(listOf(1, 2), channels(port))
        assertEquals(listOf(-10 * 256, -14 * 256), port.transfers.map(::word))
        assertEquals(VolumeWrite(true, true, true), result)
    }

    @Test
    fun `DEGENERATE and ABSENT send nothing and report success`() {
        for (capability in listOf(VolumeCapability.DEGENERATE, VolumeCapability.ABSENT)) {
            val port = accepting()
            assertEquals(VolumeWrite(null, null, true), controller(port).setLevel(fu, capability, -20f, flat, range))
            assertTrue(port.events.isEmpty())
        }
    }

    // ---- the value ----

    @Test
    fun `the level is clamped and snapped twice - on the level alone, then on each channel with its balance`() {
        // +6 dB on a 0 dB range: the first clamp gives 0, the balance then lowers the left to -3 dB
        val port = accepting()
        controller(port).setLevel(fu, VolumeCapability.PER_CHANNEL, 6f, VolumeBalance(-3f, 0f), range)
        assertEquals(listOf(-3 * 256, 0), port.transfers.map(::word))
        // a step of 0.5 dB: -10.2 snaps to -10.0, and -10.0 with a balance of -0.1 snaps back to -10.0
        val half = VolumeRange(-60f, 0f, 0.5f)
        val stepped = accepting()
        controller(stepped).setLevel(fu, VolumeCapability.PER_CHANNEL, -10.2f, VolumeBalance(-0.1f, 0f), half)
        assertEquals(listOf(-10 * 256, -10 * 256), stepped.transfers.map(::word))
    }

    @Test
    fun `each channel's value is clamped to the range after the balance`() {
        val port = accepting()
        controller(port).setLevel(fu, VolumeCapability.PER_CHANNEL, -58f, VolumeBalance(-10f, 5f), range)
        assertEquals(listOf(-60 * 256, -53 * 256), port.transfers.map(::word))
        val loud = accepting()
        controller(loud).setLevel(fu, VolumeCapability.MASTER, 12f, flat, range)
        assertEquals(0, word(loud.transfers.single()))
    }

    @Test
    fun `each channel's value is snapped to the range's step`() {
        val coarse = VolumeRange(-60f, 0f, 2f)
        val port = accepting()
        controller(port).setLevel(fu, VolumeCapability.PER_CHANNEL, -20.9f, VolumeBalance(0f, 1.2f), coarse)
        assertEquals(listOf(-20 * 256, -18 * 256), port.transfers.map(::word))
    }

    @Test
    fun `the ceiling applies at both clamps`() {
        // first clamp: 0 dB is held to the -10 dB ceiling, so a balance of -3 gives -13 and not -10
        val first = accepting()
        controller(first).setLevel(fu, VolumeCapability.PER_CHANNEL, 0f, VolumeBalance(-3f, 0f), range, ceilingDb = -10f)
        assertEquals(listOf(-13 * 256, -10 * 256), first.transfers.map(::word))
        // second clamp: a balance that lifts a channel above the ceiling is held to it
        val second = accepting()
        controller(second).setLevel(fu, VolumeCapability.PER_CHANNEL, -15f, VolumeBalance(8f, 0f), range, ceilingDb = -10f)
        assertEquals(listOf(-10 * 256, -15 * 256), second.transfers.map(::word))
    }

    @Test
    fun `the ceiling limits every channel and snaps down`() {
        val port = accepting()
        controller(port).setLevel(fu, VolumeCapability.PER_CHANNEL, -5f, VolumeBalance(0f, 3f), range, ceilingDb = -20.5f)
        assertEquals(listOf(-21 * 256, -21 * 256), port.transfers.map(::word))
    }

    @Test
    fun `a null range clamps to -60 to 0 dB and does not snap`() {
        val port = accepting()
        controller(port).setLevel(fu, VolumeCapability.PER_CHANNEL, -70f, VolumeBalance(0f, 80f), null)
        assertEquals(listOf(-60 * 256, 0), port.transfers.map(::word))
        val fractional = accepting()
        controller(fractional).setLevel(fu, VolumeCapability.MASTER, -10.5f, flat, null)
        assertEquals(-2688, word(fractional.transfers.single()))
    }

    // ---- the brackets and the lock ----

    @Test
    fun `each channel is its own claim bracket on the Audio Control interface`() {
        val port = accepting()
        controller(port).setLevel(fu, VolumeCapability.BOTH, -20f, flat, range)
        assertEquals(
            listOf("claim($ac,force=true)", "xfer", "release($ac)", "claim($ac,force=true)", "xfer", "release($ac)"),
            port.events.map { if (it.startsWith("xfer")) "xfer" else it },
        )
        assertEquals(listOf(250, 250), port.transfers.map { it.timeoutMs })
        assertEquals(listOf((fu shl 8) or ac, (fu shl 8) or ac), port.transfers.map { it.index })
    }

    @Test(timeout = 20_000)
    fun `the lock is held across both writes, so another caller cannot get between them`() {
        val insideFirst = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        lateinit var port: FakePort
        port = FakePort(responder = { t, _ ->
            if ((t.value and 0xFF) == 1) {
                insideFirst.countDown()
                letGo.await(10, TimeUnit.SECONDS)
            }
            t.length
        })
        val session = port.session()
        val controller = VolumeController(session, UacVersion.UAC2, ac)
        val writer = Thread { controller.setLevel(fu, VolumeCapability.BOTH, -20f, flat, range) }
        writer.start()
        assertTrue(insideFirst.await(10, TimeUnit.SECONDS))
        val intruder = Thread { session.bracket(9, onClaimFailed = { 0 }) { port.events.add("intruder"); 0 } }
        intruder.start()
        Thread.sleep(200)
        letGo.countDown()
        writer.join(10_000)
        intruder.join(10_000)
        val events = port.events.map { if (it.startsWith("xfer")) "xfer" else it }
        assertEquals(
            listOf(
                "claim($ac,force=true)", "xfer", "release($ac)", "claim($ac,force=true)", "xfer", "release($ac)",
                "claim(9,force=true)", "intruder", "release(9)",
            ),
            events,
        )
    }

    // ---- the result ----

    @Test
    fun `the result carries each side's outcome, and any is true when one side was written`() {
        val leftFails = FakePort(responder = { t, _ -> if ((t.value and 0xFF) == 1) -1 else t.length })
        assertEquals(VolumeWrite(false, true, true), controller(leftFails).setLevel(fu, VolumeCapability.BOTH, -20f, flat, range))
        val rightFails = FakePort(responder = { t, _ -> if ((t.value and 0xFF) == 2) -1 else t.length })
        assertEquals(VolumeWrite(true, false, true), controller(rightFails).setLevel(fu, VolumeCapability.PER_CHANNEL, -20f, flat, range))
        val bothFail = FakePort(responder = { _, _ -> -1 })
        assertEquals(VolumeWrite(false, false, false), controller(bothFail).setLevel(fu, VolumeCapability.BOTH, -20f, flat, range))
        val masterFails = FakePort(responder = { _, _ -> -1 })
        assertEquals(VolumeWrite(null, null, false), controller(masterFails).setLevel(fu, VolumeCapability.MASTER, -20f, flat, range))
    }

    @Test
    fun `a failed claim fails the write, and the second channel is still attempted`() {
        val port = FakePort(claimResult = false)
        assertEquals(VolumeWrite(false, false, false), controller(port).setLevel(fu, VolumeCapability.BOTH, -20f, flat, range))
        assertTrue(port.transfers.isEmpty())
        assertEquals(2, port.claims.size)
    }

    // ---- StallSuppressor.record ----

    @Test
    fun `record - three failures on one channel give the dead-channel signal, and the unit stays live`() {
        val suppressor = StallSuppressor()
        val left = VolumeWrite(false, true, true)
        assertNull(suppressor.record(left))
        assertNull(suppressor.record(left))
        assertEquals(StallSuppressor.DeadChannelSignal.LEFT_DEAD, suppressor.record(left))
        assertNull("the signal is given once", suppressor.record(left))
        assertFalse(suppressor.isSuppressed)
        val right = StallSuppressor()
        repeat(2) { assertNull(right.record(VolumeWrite(true, false, true))) }
        assertEquals(StallSuppressor.DeadChannelSignal.RIGHT_DEAD, right.record(VolumeWrite(true, false, true)))
    }

    @Test
    fun `record - three failures of both channels suppress the unit with no dead-channel signal`() {
        val suppressor = StallSuppressor()
        repeat(3) { assertNull(suppressor.record(VolumeWrite(false, false, false))) }
        assertTrue(suppressor.isSuppressed)
    }

    @Test
    fun `record - a master write counts at the unit level only`() {
        val suppressor = StallSuppressor()
        repeat(2) { assertNull(suppressor.record(VolumeWrite(null, null, false))) }
        assertFalse(suppressor.isSuppressed)
        assertNull(suppressor.record(VolumeWrite(null, null, false)))
        assertTrue(suppressor.isSuppressed)
    }

    @Test
    fun `record - one good write resets the counts`() {
        val suppressor = StallSuppressor()
        repeat(2) { suppressor.record(VolumeWrite(false, true, true)) }
        suppressor.record(VolumeWrite(true, true, true))
        repeat(2) { assertNull(suppressor.record(VolumeWrite(false, true, true))) }
        assertEquals(StallSuppressor.DeadChannelSignal.LEFT_DEAD, suppressor.record(VolumeWrite(false, true, true)))
    }
}
