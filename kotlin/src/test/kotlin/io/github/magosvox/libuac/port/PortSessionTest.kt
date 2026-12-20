// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.port

import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.support.FakePort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The claim, transfer, release bracket and the lock that serializes it. */
class PortSessionTest {

    @Test
    fun `bracket claims with force, runs the block, then releases`() {
        val port = FakePort()
        val result = port.session().bracket(2, onClaimFailed = { "failed" }) {
            port.events.add("block")
            "done"
        }
        assertEquals("done", result)
        assertEquals(listOf(2 to true), port.claims)
        assertEquals(listOf(2), port.releases)
        assertEquals(listOf("claim(2,force=true)", "block", "release(2)"), port.events)
    }

    @Test
    fun `a failed claim skips the block and the release`() {
        val port = FakePort(claimResult = false)
        var ran = false
        val result = port.session().bracket(2, onClaimFailed = { "failed" }) { ran = true; "done" }
        assertEquals("failed", result)
        assertFalse(ran)
        assertTrue(port.releases.isEmpty())
        assertEquals(1, port.claims.size)
    }

    @Test
    fun `the interface is released when the block throws, and the exception propagates`() {
        val port = FakePort()
        try {
            port.session().bracket(3, onClaimFailed = { 0 }) { throw IllegalStateException("boom") }
            throw AssertionError("expected the block's exception")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        assertEquals(listOf(3), port.releases)
    }

    @Test
    fun `transfer length is the buffer size and the arguments pass through unchanged`() {
        val port = FakePort(responder = { _, _ -> 6 })
        val result = port.session().transfer(0xA1, 0x02, 0x0100, 0x0A02, ByteArray(6), 250)
        assertEquals(6, result)
        val t = port.transfers.single()
        assertEquals(listOf(0xA1, 0x02, 0x0100, 0x0A02, 6, 250), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
    }

    @Test
    fun `the logger sees the claim and release lines`() {
        val lines = mutableListOf<Pair<Int, String>>()
        val port = FakePort()
        port.session(UacLogger { level, message -> lines.add(level to message) }).bracket(1, onClaimFailed = { 0 }) { 1 }
        assertTrue(lines.any { it.second.contains("claimInterface") })
        assertTrue(lines.any { it.second.contains("releaseInterface(1)") })
    }

    @Test(timeout = 20_000)
    fun `two threads on one session never interleave their brackets`() {
        val port = FakePort()
        val session = port.session()
        val firstInside = CountDownLatch(1)
        val letFirstFinish = CountDownLatch(1)
        val first = Thread {
            session.bracket(1, onClaimFailed = { 0 }) {
                firstInside.countDown()
                letFirstFinish.await(10, TimeUnit.SECONDS)
                port.events.add("first-end")
                0
            }
        }
        val second = Thread { session.bracket(2, onClaimFailed = { 0 }) { port.events.add("second-body"); 0 } }
        first.start()
        assertTrue(firstInside.await(10, TimeUnit.SECONDS))
        second.start()
        Thread.sleep(200)
        assertEquals("the second bracket must not have claimed yet", listOf("claim(1,force=true)"), port.events.toList())
        letFirstFinish.countDown()
        first.join(10_000)
        second.join(10_000)
        assertEquals(
            listOf("claim(1,force=true)", "first-end", "release(1)", "claim(2,force=true)", "second-body", "release(2)"),
            port.events.toList(),
        )
    }

    @Test(timeout = 20_000)
    fun `two sessions over one port share one lock, proven by interleaving`() {
        val port = FakePort()
        val a = port.session()
        val b = port.session()
        val firstInside = CountDownLatch(1)
        val letFirstFinish = CountDownLatch(1)
        val first = Thread {
            a.bracket(1, onClaimFailed = { 0 }) {
                firstInside.countDown()
                letFirstFinish.await(10, TimeUnit.SECONDS)
                port.events.add("a-end")
                0
            }
        }
        val second = Thread { b.bracket(2, onClaimFailed = { 0 }) { port.events.add("b-body"); 0 } }
        first.start()
        assertTrue(firstInside.await(10, TimeUnit.SECONDS))
        second.start()
        Thread.sleep(200)
        assertEquals(listOf("claim(1,force=true)"), port.events.toList())
        letFirstFinish.countDown()
        first.join(10_000)
        second.join(10_000)
        assertEquals(
            listOf("claim(1,force=true)", "a-end", "release(1)", "claim(2,force=true)", "b-body", "release(2)"),
            port.events.toList(),
        )
    }

    @Test(timeout = 20_000)
    fun `sessions over different ports do not wait on each other`() {
        val portA = FakePort()
        val portB = FakePort()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            portA.session().bracket(1, onClaimFailed = { 0 }) {
                inside.countDown()
                release.await(10, TimeUnit.SECONDS)
                0
            }
        }
        holder.start()
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        var ran = false
        val other = Thread { portB.session().bracket(1, onClaimFailed = { 0 }) { ran = true; 0 } }
        other.start()
        other.join(5_000)
        assertTrue("a bracket on another port must not wait", ran)
        release.countDown()
        holder.join(10_000)
    }
}
