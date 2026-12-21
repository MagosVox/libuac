// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [UacStream] against the recording stand-in for the native entry points. */
class UacStreamOrderTest {
    @Before
    fun clean() = UacNative.reset()

    private fun open(domain: SilenceDomain, ringFrames: Int = 100): UacStream {
        val dop = domain == SilenceDomain.DOP_MSB || domain == SilenceDomain.DOP_LSB
        val plan = TestPlans.plan(rawData = domain == SilenceDomain.DSD_MSB || domain == SilenceDomain.DSD_LSB, subslotBytes = if (dop) 3 else 4)
        val stream = UacStream.open(3, plan, StreamPolicy(domain, ringFrames))
        UacNative.calls.clear()
        return stream
    }

    @Test
    fun pauseSetsThePauseStateBeforeItPausesTheDrain() {
        val stream = open(SilenceDomain.PCM)
        stream.pause()
        assertEquals(listOf("setPauseState(1)", "pause"), UacNative.calls)
    }

    @Test
    fun resumeResumesTheDrainBeforeItClearsThePauseState() {
        val stream = open(SilenceDomain.PCM)
        stream.resume()
        assertEquals(listOf("resume", "setPauseState(0)"), UacNative.calls)
    }

    @Test
    fun aDopWriteGoesThroughTheDopRingCallAndTheReturnedFramesAreProduced() {
        val stream = open(SilenceDomain.DOP_MSB)
        val src = ByteArray(4 * 10)
        assertEquals(10, stream.write(src, 0, 10))
        assertEquals(10, stream.queuedFrames())
        assertEquals(listOf("writeDop(0,10,false)"), UacNative.calls.filter { it.startsWith("writeDop") })
        assertTrue(UacNative.calls.none { it.startsWith("publish") }, "the DoP call publishes by itself")
        // A second write adds to the same count.
        assertEquals(5, stream.write(src, 8, 5))
        assertEquals(15, stream.queuedFrames())
    }

    @Test
    fun aDopWriteCountsOnlyTheFramesTheNativeCallTook() {
        val stream = open(SilenceDomain.DOP_MSB)
        UacNative.dopWriteLimit = 3
        assertEquals(3, stream.write(ByteArray(40), 0, 10))
        assertEquals(3, stream.queuedFrames())
        UacNative.dopWriteResult = 0
        assertEquals(0, stream.write(ByteArray(40), 0, 10))
        assertEquals(3, stream.queuedFrames())
    }

    @Test
    fun aDopWriteIsNotOfferedMoreThanTheRingHasRoomFor() {
        val stream = open(SilenceDomain.DOP_MSB, ringFrames = 8)
        assertEquals(8, stream.write(ByteArray(4 * 20), 0, 20))
        assertEquals("writeDop(0,8,false)", UacNative.calls.single { it.startsWith("writeDop") })
        assertEquals(0, stream.write(ByteArray(40), 0, 10))
        assertEquals(8, stream.queuedFrames())
        UacNative.ringTail = 6  // the worker consumed 6 frames
        assertEquals(6, stream.write(ByteArray(40), 0, 10))
    }

    @Test
    fun theReverseFlagTravelsPerCallAndDefaultsFromTheDomain() {
        val lsb = open(SilenceDomain.DOP_LSB)
        val msb = open(SilenceDomain.DOP_MSB)
        UacNative.calls.clear()
        lsb.write(ByteArray(4), 0, 1)
        lsb.write(ByteArray(4), 0, 1, reverseBits = false)
        msb.write(ByteArray(4), 0, 1)
        msb.write(ByteArray(4), 0, 1, reverseBits = true)
        assertEquals(
            listOf("writeDop(0,1,true)", "writeDop(0,1,false)", "writeDop(0,1,false)", "writeDop(0,1,true)"),
            UacNative.calls.filter { it.startsWith("writeDop") },
        )
    }

    @Test
    fun aDopWriteReadsTwoDsdBytesPerChannelFromTheSourceArray() {
        val stream = open(SilenceDomain.DOP_MSB)
        assertEquals(4, stream.writeFrameBytes)
        assertEquals(6, stream.sourceFrameBytes)
        assertFailsWith<IllegalArgumentException> { stream.write(ByteArray(7), 0, 2) }
        assertEquals(2, stream.write(ByteArray(8), 0, 2))
    }

    @Test
    fun aRefusedDopWriteFailsLoudlyAndProducesNothing() {
        val stream = open(SilenceDomain.DOP_MSB)
        UacNative.dopWriteResult = -1
        assertFailsWith<IllegalStateException> { stream.write(ByteArray(8), 0, 2) }
        assertEquals(0, stream.queuedFrames())
    }

    @Test
    fun theReverseFlagIsRefusedOutsideTheDopDomains() {
        val stream = open(SilenceDomain.PCM)
        assertFailsWith<IllegalArgumentException> { stream.write(ByteArray(8), 0, 1, reverseBits = true) }
    }

    @Test
    fun aPcmWriteStaysOnTheRingBufferAndPublishesTheProducerCount() {
        val stream = open(SilenceDomain.PCM)
        assertEquals(4, stream.write(ByteArray(8 * 4), 0, 4))
        assertEquals(listOf(4L), UacNative.published)
        assertTrue(UacNative.calls.none { it.startsWith("writeDop") })
    }

    @Test
    fun aFlushResetsTheProducerCountOfADopStream() {
        val stream = open(SilenceDomain.DOP_MSB)
        stream.write(ByteArray(40), 0, 10)
        stream.flush()
        UacNative.ringTail = 0
        assertEquals(0, stream.queuedFrames())
    }

    @Test
    fun aWriteAfterCloseThrowsForPcmAndDop() {
        for (domain in listOf(SilenceDomain.PCM, SilenceDomain.DOP_MSB, SilenceDomain.DOP_LSB)) {
            val stream = open(domain)
            stream.close()
            UacNative.calls.clear()
            assertFailsWith<IllegalStateException>(domain.name) { stream.write(ByteArray(64), 0, 2) }
            assertTrue(UacNative.calls.none { it.startsWith("writeDop") || it.startsWith("publish") }, domain.name)
        }
    }

    @Test
    fun setDopMarkerIsOrderedWithWrites() {
        val stream = open(SilenceDomain.DOP_MSB)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        UacNative.onDopWrite = {
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        val writer = Thread { stream.write(ByteArray(8), 0, 2) }
        writer.start()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val marker = Thread { stream.setDopMarker(true) }
        marker.start()
        Thread.sleep(200)
        assertTrue(UacNative.calls.none { it.startsWith("setDopMarker") }, "the marker waited for the write in progress")
        release.countDown()
        writer.join(5000)
        marker.join(5000)
        val order = UacNative.calls.filter { it.startsWith("writeDop") || it.startsWith("setDopMarker") }
        assertEquals(listOf("writeDop(0,2,false)", "setDopMarker(1)"), order)
    }

    @Test
    fun theTailAndTheReadoutsAreOneCallEach() {
        val stream = open(SilenceDomain.PCM)
        assertEquals(UacStatus.OK, stream.requestTail())
        assertFalse(stream.tailComplete())
        UacNative.tailCompleteResult = 1
        assertTrue(stream.tailComplete())
        assertEquals(111L, stream.pipelineBytes())
        assertEquals(222L, stream.inflightSourceBytes())
        assertEquals(3, stream.inflightUrbs())
        assertEquals(444L, stream.completedSourceBytes())
        assertEquals(listOf("requestTail", "tailComplete", "tailComplete"), UacNative.calls)
    }

    @Test
    fun theSilenceSettersGoStraightThrough() {
        val stream = open(SilenceDomain.DOP_MSB)
        assertEquals(UacStatus.OK, stream.setSilenceByte(0x69))
        assertEquals(UacStatus.OK, stream.setSilencePattern(byteArrayOf(1, 2)))
        assertEquals(UacStatus.OK, stream.setSilencePattern(null))
        assertEquals(listOf("setSilenceByte(105)", "setSilencePattern([1, 2])", "setSilencePattern(null)"), UacNative.calls)
    }

    @Test
    fun everyCallAfterFreeIsRefused() {
        val stream = open(SilenceDomain.PCM)
        stream.free()
        assertFailsWith<IllegalStateException> { stream.requestTail() }
        assertFailsWith<IllegalStateException> { stream.tailComplete() }
        assertFailsWith<IllegalStateException> { stream.pipelineBytes() }
        assertFailsWith<IllegalStateException> { stream.pause() }
    }
}
