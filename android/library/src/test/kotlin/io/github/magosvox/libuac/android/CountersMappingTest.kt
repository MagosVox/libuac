// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import io.github.magosvox.libuac.plan.AnsweringCause
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.memberProperties
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CountersMappingTest {
    private val propertyNames: List<String> = UacCounters::class.primaryConstructor!!.parameters.map { it.name!! }

    @Test
    fun theHeaderStructHasThirtyThreeCounters() {
        assertEquals(33, NativeSources.counterNames.size)
        assertEquals(UacCounters.COUNT, NativeSources.counterNames.size)
        assertTrue(NativeSources.jni.contains("kCounterCount = 33"))
    }

    @Test
    fun theAnsweringCauseIsTheLastSlot() {
        assertEquals("answering_cause", NativeSources.counterNames.last())
        assertEquals("last_submit_errno", NativeSources.counterNames[NativeSources.counterNames.size - 2])
        assertEquals("answeringCause", propertyNames.last())
        val v = LongArray(UacCounters.COUNT)
        v[UacCounters.COUNT - 1] = 4
        v[UacCounters.COUNT - 2] = 19
        val c = UacCounters.fromArray(v)
        assertEquals(AnsweringCause.SUBMIT_REFUSED, c.answeringCause)
        assertEquals(19L, c.lastSubmitErrno)
    }

    @Test
    fun theCauseSlotDecodesZeroToFourAndEverythingElseAsOff() {
        val expected = mapOf(
            0L to AnsweringCause.OFF, 1L to AnsweringCause.ARMED, 2L to AnsweringCause.ALT_REFUSED,
            3L to AnsweringCause.ALLOC_FAILED, 4L to AnsweringCause.SUBMIT_REFUSED,
            5L to AnsweringCause.OFF, -1L to AnsweringCause.OFF, 99L to AnsweringCause.OFF,
        )
        for ((code, cause) in expected) {
            val v = LongArray(UacCounters.COUNT)
            v[UacCounters.COUNT - 1] = code
            assertEquals(cause, UacCounters.fromArray(v).answeringCause, "slot value $code")
        }
    }

    @Test
    fun theCauseDecodesZeroToFourAndEverythingElseAsOff() {
        assertEquals(AnsweringCause.OFF, AnsweringCause.fromNative(0))
        assertEquals(AnsweringCause.ARMED, AnsweringCause.fromNative(1))
        assertEquals(AnsweringCause.ALT_REFUSED, AnsweringCause.fromNative(2))
        assertEquals(AnsweringCause.ALLOC_FAILED, AnsweringCause.fromNative(3))
        assertEquals(AnsweringCause.SUBMIT_REFUSED, AnsweringCause.fromNative(4))
        for (code in listOf(-1, 5, 6, 100, Int.MAX_VALUE, Int.MIN_VALUE)) {
            assertEquals(AnsweringCause.OFF, AnsweringCause.fromNative(code), "code $code")
        }
        // The two refusals the caller makes itself are never a native code.
        assertEquals(7, AnsweringCause.entries.size)
    }

    @Test
    fun propertiesFollowTheStructMembersInOrder() {
        assertEquals(NativeSources.counterNames.map { NativeSources.snakeToCamel(it) }, propertyNames)
    }

    @Test
    fun eachArraySlotLandsInItsOwnField() {
        val values = LongArray(UacCounters.COUNT) { (it + 1) * 1000L + 7 }
        val counters = UacCounters.fromArray(values)
        val byName = UacCounters::class.memberProperties.associateBy { it.name }
        propertyNames.forEachIndexed { i, name ->
            if (name == "answeringCause") return@forEachIndexed  // decoded to an enum; covered below
            assertEquals(values[i], byName.getValue(name).get(counters) as Long, "slot $i ($name)")
        }
        assertEquals(AnsweringCause.OFF, counters.answeringCause)  // 33007 is outside 0..4
    }

    @Test
    fun namedSlotsOfInterest() {
        val v = LongArray(UacCounters.COUNT)
        val names = NativeSources.counterNames
        v[names.indexOf("packet_clamps")] = 3
        v[names.indexOf("underrun_events")] = 5
        v[names.indexOf("underrun_silence_frames")] = 640
        v[names.indexOf("pause_silence_frames")] = 960
        v[names.indexOf("device_lost")] = 1
        v[names.indexOf("last_submit_errno")] = 19
        val c = UacCounters.fromArray(v)
        assertEquals(3L, c.packetClamps)
        assertEquals(5L, c.underrunEvents)
        assertEquals(640L, c.underrunSilenceFrames)
        assertEquals(960L, c.pauseSilenceFrames)
        assertEquals(13, names.indexOf("pause_silence_frames"))
        assertEquals(14, names.indexOf("seek_silence_frames"))
        assertEquals(15, names.indexOf("graceful_drain_silence_frames"))
        assertEquals(16, names.indexOf("max_reap_ns"))
        assertEquals(1L, c.deviceLost)
        assertEquals(19L, c.lastSubmitErrno)
        assertEquals(0L, c.bytesWritten)
    }

    @Test
    fun theSeekAndGracefulCountersLandInTheirOwnFields() {
        val v = LongArray(UacCounters.COUNT)
        val names = NativeSources.counterNames
        v[names.indexOf("seek_silence_frames")] = 2205
        v[names.indexOf("graceful_drain_silence_frames")] = 441
        val c = UacCounters.fromArray(v)
        assertEquals(2205L, c.seekSilenceFrames)
        assertEquals(441L, c.gracefulDrainSilenceFrames)
        assertEquals(0L, c.pauseSilenceFrames)
        assertEquals(0L, c.underrunSilenceFrames)
    }

    @Test
    fun clampsAboveZeroMeanTheCaseWasPlannedWrong() {
        val v = LongArray(UacCounters.COUNT)
        assertFalse(UacCounters.fromArray(v).planFailed)
        v[NativeSources.counterNames.indexOf("packet_clamps")] = 1
        assertTrue(UacCounters.fromArray(v).planFailed)
    }

    @Test
    fun aWrongLengthIsRefused() {
        assertFailsWith<IllegalArgumentException> { UacCounters.fromArray(LongArray(UacCounters.COUNT - 1)) }
        assertFailsWith<IllegalArgumentException> { UacCounters.fromArray(LongArray(UacCounters.COUNT + 1)) }
    }
}
