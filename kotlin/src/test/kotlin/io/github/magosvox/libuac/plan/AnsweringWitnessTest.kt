// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.Uac2ClockPlan
import io.github.magosvox.libuac.descriptor.AltFlag
import io.github.magosvox.libuac.descriptor.EndpointPath
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.descriptor.parseConfiguration
import io.github.magosvox.libuac.support.AnsweringRig
import io.github.magosvox.libuac.support.AnsweringRig.Ep
import io.github.magosvox.libuac.support.AnsweringRig.in81
import io.github.magosvox.libuac.support.AnsweringRig.out1
import io.github.magosvox.libuac.support.AnsweringRig.p
import io.github.magosvox.libuac.support.Desc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The answering-source rule read from raw descriptors: an asynchronous UAC2 OUT alt with no
 * feedback endpoint of its own is paired with the implicit-feedback IN data endpoint of a separate
 * capture interface in the same function and configuration. Driven through [planPlayback] over
 * synthetic descriptor bytes.
 *
 * Each refused condition (FUNCTION, PARTNER, INTERVAL) names itself; two functions and two
 * configurations never pair across their boundary; no capture alt becomes a playback alt; a device
 * with no source plans exactly as it would without the capture interface.
 */
class AnsweringWitnessTest {

    // ---- helpers ----

    private val asyncOut = Desc.ISO_ASYNC_DATA

    /** Plans alt [subslot]-byte, [channels]-channel playback of the descriptor bytes [raw] at [rateHz]. */
    private fun planRaw(raw: ByteArray, channels: Int = 2, subslot: Int = 4, rateHz: Int = 48_000): PlaybackPlan {
        val result = planPlayback(
            parseConfiguration(raw), PlaybackRequest(rateHz, channels, subslotBytes = subslot), FidelityPolicy.WIDE,
        )
        return (result as? PlaybackPlanResult.Planned)?.plan ?: throw AssertionError("not planned: $result")
    }

    private fun plan(vararg groups: ByteArray, channels: Int = 2, subslot: Int = 4): PlaybackPlan =
        planRaw(AnsweringRig.device(*groups), channels, subslot)

    private fun planConfigs(configs: List<ByteArray>): PlaybackPlan = planRaw(AnsweringRig.device(configs))

    /** Nothing on a capture interface, and no IN endpoint, is ever a playback alt. */
    private fun assertNoCaptureAlt(raw: ByteArray, plan: PlaybackPlan, captureInterfaces: Set<Int>) {
        assertTrue("planned on ${plan.interfaceNumber}", plan.interfaceNumber !in captureInterfaces)
        assertEquals("an IN endpoint became the playback endpoint", 0, plan.endpointAddress and 0x80)
        val function = parseConfiguration(raw).function!!
        val playing = function.streams.flatMap { s -> s.alts.filter { it.path is EndpointPath.Streaming }.map { s.interfaceNumber to it.altSetting } }
        assertTrue("playback alts=$playing", playing.none { it.first in captureInterfaces })
    }

    /** The plan with the answering field cleared and the capture interfaces removed from the clock's function. */
    private fun PlaybackPlan.withoutCapture(captures: Set<Int>): PlaybackPlan {
        val c = clock
        val clock = if (c is Uac2ClockPlan) {
            c.copy(function = c.function.copy(streams = c.function.streams.filter { it.interfaceNumber !in captures }))
        } else {
            c
        }
        return copy(answering = null, clock = clock)
    }

    private fun source(captureInterface: Int, address: Int, interval: Int, vararg alts: AnsweringWitness.CaptureAlt) =
        AnsweringWitness.Source(captureInterface, address, interval, alts.toList())

    private fun unmet(condition: AnsweringCondition) = AnsweringWitness.Unmet(condition)

    // ---- the four-channel duplex dump: descriptor order and every length and field the rule reads; string-index bytes are zeroed ----

    private fun dumpConfig(withIad: Boolean = true, withCapture: Boolean = true): ByteArray {
        val int3 = Ep(0x83, 0x03, 6, 1)
        val ac = Desc.blob(
            p(9, 4, 0, 0, 1, 1, 1, 32, 3),
            p(9, 0x24, 1, 0x00, 0x02, 8, 0x53, 0x00, 0),
            p(8, 0x24, 10, 1, 3, 0x07, 0, 9),
            p(8, 0x24, 11, 4, 1, 1, 0x03, 8),
            p(17, 0x24, 2, 42, 0x01, 0x01, 0, 4, 4, 0, 0, 0, 0, 12, 0, 0, 6),
            p(12, 0x24, 3, 20, 0x01, 0x03, 0, 42, 4, 0, 0, 0),
            p(17, 0x24, 2, 41, 0x01, 0x02, 0, 4, 4, 0, 0, 0, 0, 16, 0, 0, 0),
            p(12, 0x24, 3, 22, 0x01, 0x01, 0, 41, 4, 0, 0, 7),
            p(7, 5, int3.address, int3.attributes, int3.wMaxPacketSize and 0xFF, int3.wMaxPacketSize shr 8, int3.interval),
        )
        val play = AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1), channels = 4)
        val capture = if (withCapture) {
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4)
        } else {
            ByteArray(0)
        }
        val strayAc = Desc.blob(p(9, 4, 3, 0, 0, 1, 1, 0, 0), p(9, 0x24, 1, 0x00, 0x01, 0x09, 0x00, 1, 1))
        val midi = Desc.blob(
            p(9, 4, 4, 0, 2, 1, 3, 0, 0),
            p(7, 0x24, 1, 0x00, 0x01, 0x41, 0x00),
            p(6, 0x24, 2, 1, 1, 0), p(6, 0x24, 2, 2, 2, 11),
            p(9, 0x24, 3, 1, 3, 1, 2, 1, 0), p(9, 0x24, 3, 2, 4, 1, 1, 1, 10),
            p(9, 5, 0x02, 2, 0x00, 0x02, 0, 0, 0), p(5, 0x25, 1, 1, 1),
            p(9, 5, 0x82, 2, 0x00, 0x02, 0, 0, 0), p(5, 0x25, 1, 1, 3),
        )
        val vendor = p(9, 4, 5, 0, 0, 255, 4, 1, 0)
        return AnsweringRig.config(
            1,
            if (withIad) AnsweringRig.iad(0, 3) else ByteArray(0),
            ac, play, capture, strayAc, midi, vendor,
        )
    }

    @Test
    fun `the duplex dump is 0x147 bytes long`() {
        assertEquals(0x0147, dumpConfig().size)
    }

    @Test
    fun `the duplex dump resolves to its capture interface 2 EP 0x81, the IAD deciding over the stray AC interface 3`() {
        val raw = AnsweringRig.device(listOf(dumpConfig()))
        val plan = planRaw(raw, channels = 4)
        assertEquals(source(2, 0x81, 1, AnsweringWitness.CaptureAlt(alt = 1, maxPacketBytes = 400, bytesPerFrame = 16)), plan.answering)
        assertEquals(1, plan.interfaceNumber)
        assertEquals(1, plan.altSetting)
        assertEquals(0x01, plan.endpointAddress)
        assertNull(plan.feedback)
        assertEquals(SyncType.ASYNCHRONOUS, plan.sync)
        assertEquals(4, plan.channels)
        assertEquals(400, plan.maxPacketBytes)
        assertEquals(1, plan.bInterval)
        assertNoCaptureAlt(raw, plan, setOf(2, 3, 4, 5))
        val playing = parseConfiguration(raw).function!!.streams.flatMap { s -> s.alts.filter { it.path is EndpointPath.Streaming }.map { s.interfaceNumber to it.altSetting } }
        assertEquals(listOf(1 to 1), playing)
    }

    // A duplex descriptor leaves every existing field unchanged.
    @Test
    fun `the duplex dump plans field-identical to the dump without its capture interface`() {
        val withCapture = planRaw(AnsweringRig.device(listOf(dumpConfig())), channels = 4)
        val without = planRaw(AnsweringRig.device(listOf(dumpConfig(withCapture = false))), channels = 4)
        assertEquals(unmet(AnsweringCondition.PARTNER), without.answering)
        assertTrue(withCapture.answering is AnsweringWitness.Source)
        assertEquals(without.withoutCapture(setOf(2)), withCapture.withoutCapture(setOf(2)))
    }

    @Test
    fun `the duplex dump without its IAD has two AudioControl interfaces and is unmet FUNCTION`() {
        val plan = planRaw(AnsweringRig.device(listOf(dumpConfig(withIad = false))), channels = 4)
        assertEquals(unmet(AnsweringCondition.FUNCTION), plan.answering)
    }

    // ---- function ----

    // Explicit feedback IN 0x84 on the playback alt, an implicit-usage IN 0x88 on interface 2.
    @Test
    fun `explicit feedback does not enter`() {
        val raw = AnsweringRig.device(
            AnsweringRig.function(
                out = Ep(0x08, asyncOut, 400, 1),
                feedback = Ep(0x84, Desc.ISO_FEEDBACK, 4, 4),
                captures = listOf(2 to Ep(0x88, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1)),
            ),
        )
        val plan = planRaw(raw)
        assertNull(plan.answering)
        assertEquals(0x84, plan.feedback?.endpointAddress)
        assertEquals(0x08, plan.endpointAddress)
        assertNoCaptureAlt(raw, plan, setOf(2))
    }

    @Test
    fun `no IAD with two AudioControl interfaces is unmet FUNCTION`() {
        val plan = plan(
            AnsweringRig.function(withIad = false, captures = listOf(2 to in81)),
            AnsweringRig.ac2(3),
        )
        assertEquals(unmet(AnsweringCondition.FUNCTION), plan.answering)
    }

    @Test
    fun `no IAD with exactly one AudioControl interface enters`() {
        val plan = plan(AnsweringRig.function(withIad = false, captures = listOf(2 to in81)))
        assertEquals(source(2, 0x81, 1, AnsweringWitness.CaptureAlt(1, 400, 16)), plan.answering)
    }

    @Test
    fun `an IAD that does not cover the playback interface is unmet FUNCTION`() {
        val plan = plan(
            AnsweringRig.iad(5, 2),
            AnsweringRig.function(withIad = false, captures = listOf(2 to in81)),
        )
        assertEquals(unmet(AnsweringCondition.FUNCTION), plan.answering)
    }

    @Test
    fun `a non-audio IAD is ignored and a lone AudioControl interface still makes the function`() {
        val plan = plan(
            AnsweringRig.iad(0, 3, functionClass = 0x02),
            AnsweringRig.function(withIad = false, captures = listOf(2 to in81)),
        )
        assertEquals(source(2, 0x81, 1, AnsweringWitness.CaptureAlt(1, 400, 16)), plan.answering)
    }

    // ---- partner ----

    @Test
    fun `no implicit-usage IN is unmet PARTNER`() {
        val ordinaryRaw = AnsweringRig.device(
            AnsweringRig.function(captures = listOf(2 to Ep(0x81, AnsweringRig.ISO_ASYNC_DATA_IN, 400, 1))),
        )
        val ordinaryIn = planRaw(ordinaryRaw)
        assertEquals(unmet(AnsweringCondition.PARTNER), ordinaryIn.answering)
        assertNoCaptureAlt(ordinaryRaw, ordinaryIn, setOf(2))

        val noCapture = plan(AnsweringRig.function())
        assertEquals(unmet(AnsweringCondition.PARTNER), noCapture.answering)

        // An implicit-usage IN that is adaptive (not asynchronous) is not a partner.
        val adaptiveIn = plan(AnsweringRig.function(captures = listOf(2 to Ep(0x81, AnsweringRig.ISO_ADAPTIVE_IMPLICIT_IN, 400, 1))))
        assertEquals(unmet(AnsweringCondition.PARTNER), adaptiveIn.answering)
    }

    @Test
    fun `OUT endpoint 3 with IN endpoints 1 and 2 takes the greatest number not above the OUT's, endpoint 2`() {
        val raw = AnsweringRig.device(
            AnsweringRig.function(
                out = Ep(0x03, asyncOut, 400, 1),
                captures = listOf(
                    2 to Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1),
                    3 to Ep(0x82, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 200, 1),
                ),
            ),
        )
        val plan = planRaw(raw)
        assertEquals(source(3, 0x82, 1, AnsweringWitness.CaptureAlt(1, 200, 16)), plan.answering)
        assertNoCaptureAlt(raw, plan, setOf(2, 3))
    }

    @Test
    fun `a sole IN endpoint numbered above the OUT's is unmet PARTNER`() {
        val plan = plan(AnsweringRig.function(captures = listOf(2 to Ep(0x85, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1))))
        assertEquals(unmet(AnsweringCondition.PARTNER), plan.answering)
    }

    @Test
    fun `two capture interfaces tied on the winning endpoint number is unmet PARTNER`() {
        val plan = plan(
            AnsweringRig.function(
                out = Ep(0x03, asyncOut, 400, 1),
                captures = listOf(
                    2 to Ep(0x82, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1),
                    3 to Ep(0x82, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1),
                ),
            ),
        )
        assertEquals(unmet(AnsweringCondition.PARTNER), plan.answering)
    }

    @Test
    fun `a capture alt whose FORMAT_TYPE is not Type I has no frame size and is unmet PARTNER`() {
        val plan = plan(
            AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4, formatType = 2),
        )
        assertEquals(unmet(AnsweringCondition.PARTNER), plan.answering)
    }

    @Test
    fun `a capture alt with no AS_GENERAL has no channel count and is unmet PARTNER`() {
        val plan = plan(
            AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4, withGeneral = false),
        )
        assertEquals(unmet(AnsweringCondition.PARTNER), plan.answering)
    }

    @Test
    fun `two qualifying capture interfaces with one matching the OUT endpoint number take the matching one, listed second`() {
        val plan = plan(
            AnsweringRig.function(
                out = Ep(0x02, asyncOut, 400, 1),
                captures = listOf(
                    2 to Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1),
                    3 to Ep(0x82, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 200, 1),
                ),
            ),
        )
        assertEquals(source(3, 0x82, 1, AnsweringWitness.CaptureAlt(1, 200, 16)), plan.answering)
    }

    // ---- interval ----

    @Test
    fun `interval 0 on both sides matches`() {
        val plan = plan(
            AnsweringRig.function(
                out = Ep(0x01, asyncOut, 400, 0),
                captures = listOf(2 to Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 0)),
            ),
        )
        val answering = plan.answering
        assertTrue(answering.toString(), answering is AnsweringWitness.Source)
        assertEquals(1, (answering as AnsweringWitness.Source).alts.size)
    }

    @Test
    fun `a bInterval different from the OUT endpoint is unmet INTERVAL`() {
        val plan = plan(AnsweringRig.function(captures = listOf(2 to Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 4))))
        assertEquals(unmet(AnsweringCondition.INTERVAL), plan.answering)
    }

    @Test
    fun `a capture interface with several alts lists those at the OUT interval, ascending, with normalized packet sizes`() {
        val capture = AnsweringRig.zeroAlt(2) +
            AnsweringRig.streamAlt(2, 2, 22, listOf(Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, (1 shl 11) or 200, 1)), channels = 2) +
            AnsweringRig.streamAlt(2, 1, 22, listOf(Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1)), channels = 4) +
            AnsweringRig.streamAlt(2, 3, 22, listOf(Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 4)), channels = 4)
        val raw = AnsweringRig.device(
            AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            capture,
        )
        val plan = planRaw(raw)
        assertEquals(
            source(2, 0x81, 1, AnsweringWitness.CaptureAlt(1, 400, 16), AnsweringWitness.CaptureAlt(2, 400, 8)),
            plan.answering,
        )
        assertNoCaptureAlt(raw, plan, setOf(2))
    }

    // ---- functions ----

    @Test
    fun `a two-function composite never pairs across functions`() {
        // Function A: AC 0 + playback 1, no capture of its own. Function B: AC 2 + capture 3 + playback 4.
        // B's playback uses 3-byte subslots so that the request tells the two playback alts apart.
        val functionA = AnsweringRig.iad(0, 2) + AnsweringRig.ac2(0) +
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1))
        val functionB = AnsweringRig.iad(2, 3) + AnsweringRig.ac2(2) +
            AnsweringRig.zeroAlt(3) + AnsweringRig.streamAlt(3, 1, 22, listOf(in81), channels = 4) +
            AnsweringRig.zeroAlt(4) + AnsweringRig.streamAlt(4, 1, 42, listOf(out1), subslot = 3)
        val raw = AnsweringRig.device(functionA, functionB)
        val a = planRaw(raw, subslot = 4)
        assertEquals(1, a.interfaceNumber)
        assertEquals(
            "function A's playback must not take function B's capture stream",
            unmet(AnsweringCondition.PARTNER), a.answering,
        )
        val b = planRaw(raw, subslot = 3)
        assertEquals(4, b.interfaceNumber)
        assertEquals(source(3, 0x81, 1, AnsweringWitness.CaptureAlt(1, 400, 16)), b.answering)
        assertNoCaptureAlt(raw, b, setOf(3))
    }

    // ---- configurations ----

    private fun playbackOnlyConfig(value: Int) = AnsweringRig.config(
        value, AnsweringRig.iad(0, 2), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
    )

    private fun captureOnlyConfig(value: Int, capture: Ep = in81) = AnsweringRig.config(
        value, AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(capture), channels = 4),
    )

    private fun duplexConfig(value: Int) = AnsweringRig.config(
        value, AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
        AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4),
    )

    @Test
    fun `a playback alt declared in one configuration never takes a capture stream of the other`() {
        val forwardRaw = AnsweringRig.device(listOf(playbackOnlyConfig(1), captureOnlyConfig(2)))
        val forward = planRaw(forwardRaw)
        assertEquals(unmet(AnsweringCondition.PARTNER), forward.answering)
        assertNoCaptureAlt(forwardRaw, forward, setOf(2))
        val reverse = planConfigs(listOf(captureOnlyConfig(1), playbackOnlyConfig(2)))
        assertEquals(unmet(AnsweringCondition.PARTNER), reverse.answering)
    }

    @Test
    fun `a capture interface number reused across configurations does not borrow the other configuration's endpoint`() {
        val first = AnsweringRig.config(
            1, AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(Ep(0x81, AnsweringRig.ISO_ASYNC_DATA_IN, 400, 1)), channels = 4),
        )
        val plan = planConfigs(listOf(first, captureOnlyConfig(2)))
        assertEquals(unmet(AnsweringCondition.PARTNER), plan.answering)
    }

    @Test
    fun `a playback alt declared in two configurations is unmet FUNCTION, whichever configuration holds the partner`() {
        val partnerFirst = planConfigs(listOf(duplexConfig(1), playbackOnlyConfig(2)))
        assertEquals(unmet(AnsweringCondition.FUNCTION), partnerFirst.answering)
        val partnerSecond = planConfigs(listOf(playbackOnlyConfig(1), duplexConfig(2)))
        assertEquals(unmet(AnsweringCondition.FUNCTION), partnerSecond.answering)
        val both = planConfigs(listOf(duplexConfig(1), duplexConfig(2)))
        assertEquals(unmet(AnsweringCondition.FUNCTION), both.answering)
    }

    @Test
    fun `a duplex alt declared in the second configuration only is read from that configuration`() {
        val plan = planConfigs(listOf(captureOnlyConfig(1, Ep(0x81, AnsweringRig.ISO_ASYNC_DATA_IN, 400, 1)), duplexConfig(2)))
        assertEquals(source(2, 0x81, 1, AnsweringWitness.CaptureAlt(1, 400, 16)), plan.answering)
    }

    // ---- the trigger ----

    @Test
    fun `a UAC1 async OUT with no feedback endpoint and a capture interface has no witness`() {
        val raw = AnsweringRig.device(AnsweringRig.function(uac2 = false, withIad = false, captures = listOf(2 to in81)))
        val plan = planRaw(raw, rateHz = 44_100)
        assertTrue(plan.clock is io.github.magosvox.libuac.clock.Uac1ClockPlan)
        assertEquals(SyncType.ASYNCHRONOUS, plan.sync)
        assertNull(plan.feedback)
        assertTrue(AltFlag.AsyncWithoutFeedback in plan.flags)
        assertNull(plan.answering)
        assertNoCaptureAlt(raw, plan, setOf(2))
    }

    @Test
    fun `a UAC1 async alt whose capture interface offers every partner condition never resolves`() {
        // The same partner shape that resolves under UAC2, at every interval and endpoint number.
        for (captureEp in listOf(in81, Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 200, 1), Ep(0x81, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 0))) {
            val raw = AnsweringRig.device(AnsweringRig.function(uac2 = false, withIad = true, captures = listOf(2 to captureEp)))
            assertNull(captureEp.wMaxPacketSize.toString(), planRaw(raw, rateHz = 44_100).answering)
        }
    }

    @Test
    fun `a synchronous or adaptive UAC2 OUT has no witness`() {
        for ((name, attr) in listOf("synchronous" to Desc.ISO_SYNC_DATA, "adaptive" to Desc.ISO_ADAPTIVE_DATA)) {
            val plan = plan(AnsweringRig.function(out = Ep(0x01, attr, 400, 1), captures = listOf(2 to in81)))
            assertEquals(name, if (name == "synchronous") SyncType.SYNCHRONOUS else SyncType.ADAPTIVE, plan.sync)
            assertNull("$name OUT must carry no witness", plan.answering)
        }
    }

    // ---- invariants ----

    @Test
    fun `no capture alt is a playback alt in a duplex function yields exactly the playback alts`() {
        val raw = AnsweringRig.device(
            AnsweringRig.function(captures = listOf(2 to in81, 3 to Ep(0x82, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1))),
        )
        val function = parseConfiguration(raw).function!!
        val playing = function.streams.flatMap { s -> s.alts.filter { it.path is EndpointPath.Streaming }.map { s.interfaceNumber to it.altSetting } }
        assertEquals(listOf(1 to 1), playing)
        assertNoCaptureAlt(raw, planRaw(raw), setOf(2, 3))
    }

    @Test
    fun `a device with no source plans identically with and without the capture interface`() {
        val explicit = Ep(0x84, Desc.ISO_FEEDBACK, 4, 4)
        val withCapture = plan(
            AnsweringRig.function(
                out = Ep(0x08, asyncOut, 400, 1), feedback = explicit,
                captures = listOf(2 to Ep(0x88, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1)),
            ),
        )
        val without = plan(AnsweringRig.function(out = Ep(0x08, asyncOut, 400, 1), feedback = explicit))
        assertNull(withCapture.answering)
        assertEquals(without.withoutCapture(setOf(2)), withCapture.withoutCapture(setOf(2)))
    }

    @Test
    fun `a UAC1 and a synchronous device plan the same with or without a capture interface`() {
        val uac1With = planRaw(AnsweringRig.device(AnsweringRig.function(uac2 = false, withIad = false, captures = listOf(2 to in81))), rateHz = 44_100)
        val uac1Without = planRaw(AnsweringRig.device(AnsweringRig.function(uac2 = false, withIad = false)), rateHz = 44_100)
        assertEquals(uac1Without, uac1With)

        val syncWith = plan(AnsweringRig.function(out = Ep(0x01, Desc.ISO_SYNC_DATA, 400, 1), captures = listOf(2 to in81)))
        val syncWithout = plan(AnsweringRig.function(out = Ep(0x01, Desc.ISO_SYNC_DATA, 400, 1)))
        assertEquals(syncWithout.withoutCapture(setOf(2)), syncWith.withoutCapture(setOf(2)))
        assertNull(syncWith.answering)
    }
}
