// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import io.github.magosvox.libuac.descriptor.ChannelControls
import io.github.magosvox.libuac.descriptor.ControlPresence
import io.github.magosvox.libuac.descriptor.FeatureUnit
import io.github.magosvox.libuac.descriptor.FeatureUnitControl
import io.github.magosvox.libuac.descriptor.UacVersion
import io.github.magosvox.libuac.descriptor.entity
import io.github.magosvox.libuac.descriptor.parseConfiguration
import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.FakePort
import io.github.magosvox.libuac.support.Transfer
import io.github.magosvox.libuac.support.reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Volume classification and control through a scripted port. Wire layouts: USB Audio 2.0 §5.2.5.7
 * (Feature Unit controls; Table 5-5 RANGE block, selector 2 = volume), USB Audio 1.0 §5.2.2.4
 * (GET_MIN 0x82, GET_MAX 0x83, GET_RES 0x84). Values are signed 1/256 dB words.
 *
 * Tests marked "Reference behaviour" assert the behaviour of the player this code was extracted from.
 */
class VolumeControllerTest {

    private val fu = 5
    private val ac = 1

    private fun unit(uac2: Boolean, vararg channelsWithVolume: Boolean): FeatureUnit {
        val presence = if (uac2) ControlPresence.HOST_PROGRAMMABLE else ControlPresence.PRESENT
        return FeatureUnit(
            fu, 2,
            channelsWithVolume.mapIndexed { i, v ->
                ChannelControls(i, if (v) mapOf(FeatureUnitControl.VOLUME to presence) else emptyMap())
            },
        )
    }

    private class Range(val min: Int, val max: Int, val res: Int)

    /** A device answering volume range requests per channel; a missing channel stalls. */
    private fun device(uac2: Boolean, ranges: Map<Int, Range>): FakePort = FakePort(responder = { t, buffer ->
        val range = ranges[t.value and 0xFF]
        when {
            range == null -> -1
            uac2 -> reply(buffer, 1, 0, range.min and 0xFF, (range.min shr 8) and 0xFF, range.max and 0xFF, (range.max shr 8) and 0xFF, range.res and 0xFF, (range.res shr 8) and 0xFF)
            else -> {
                val v = when (t.request) { 0x82 -> range.min; 0x83 -> range.max; 0x84 -> range.res; else -> 0 }
                reply(buffer, v and 0xFF, (v shr 8) and 0xFF)
            }
        }
    })

    private fun controller(port: FakePort, uac2: Boolean) =
        VolumeController(port.session(), if (uac2) UacVersion.UAC2 else UacVersion.UAC1, ac)

    private val sixty = Range(-15360, 0, 256)

    // ---- UAC2 classification ----

    @Test
    fun `UAC2 master only queries channel 0 and is MASTER`() {
        val port = device(true, mapOf(0 to Range(-15360, 0, 307)))
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertEquals(VolumeCapability.MASTER, result.capability)
        assertEquals(-60f, result.range!!.usableMinDb, 1e-4f)
        assertEquals(0f, result.range!!.maxDb, 1e-4f)
        assertEquals(307 / 256f, result.range!!.resDb, 1e-4f)
        assertTrue(result.outcome is ControlOutcome.Answered)
        val t = port.transfers.single()
        assertEquals(listOf(0xA1, 0x02, 0x0200, (fu shl 8) or ac, 26, 250), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(listOf(ac to true), port.claims)
    }

    @Test
    fun `UAC2 per-channel queries channels 1 and 2 and never the master`() {
        val port = device(true, mapOf(1 to sixty, 2 to sixty))
        val result = controller(port, true).classify(unit(true, false, true, true))
        assertEquals(VolumeCapability.PER_CHANNEL, result.capability)
        assertEquals(listOf(0x0201, 0x0202), port.transfers.map { it.value })
        assertEquals(listOf(ac to true), port.claims)
        assertEquals(listOf(ac), port.releases)
    }

    @Test
    fun `UAC2 both uses the channels, not the master, and keeps the intersection`() {
        val port = device(true, mapOf(0 to Range(-100, 0, 256), 1 to Range(-15360, 0, 256), 2 to Range(-10240, 1536, 512)))
        val result = controller(port, true).classify(unit(true, true, true, true))
        assertEquals(VolumeCapability.BOTH, result.capability)
        assertEquals(listOf(0x0201, 0x0202), port.transfers.map { it.value })
        assertEquals(-40f, result.range!!.usableMinDb, 1e-4f)
        assertEquals(0f, result.range!!.maxDb, 1e-4f)
        assertEquals(2f, result.range!!.resDb, 1e-4f)
    }

    @Test
    fun `UAC2 per-channel asymmetric ranges resolve to the intersection`() {
        val port = device(true, mapOf(1 to sixty, 2 to Range(-10240, 1536, 512)))
        val result = controller(port, true).classify(unit(true, false, true, true))
        assertEquals(-40f, result.range!!.usableMinDb, 1e-4f)
        assertEquals(0f, result.range!!.maxDb, 1e-4f)
        assertEquals(2f, result.range!!.resDb, 1e-4f)
    }

    @Test
    fun `UAC2 per-channel with identical ranges equals the channel range`() {
        val port = device(true, mapOf(1 to sixty, 2 to sixty))
        val range = controller(port, true).classify(unit(true, false, true, true)).range!!
        assertEquals(VolumeRange(-60f, 0f, 1f), range)
    }

    @Test
    fun `Reference behaviour - UAC2 per-channel sub-step intersection falls back to channel 1, not degenerate`() {
        val port = device(true, mapOf(1 to Range(-2560, 0, 128), 2 to Range(-96, 2560, 128)))
        val result = controller(port, true).classify(unit(true, false, true, true))
        assertEquals(VolumeCapability.PER_CHANNEL, result.capability)
        assertEquals(VolumeRange(-10f, 0f, 0.5f), result.range)
    }

    @Test
    fun `Reference behaviour - UAC2 per-channel with channel 2 stalled falls back to channel 1`() {
        val port = device(true, mapOf(1 to sixty))
        val result = controller(port, true).classify(unit(true, false, true, true))
        assertEquals(VolumeCapability.PER_CHANNEL, result.capability)
        assertEquals(VolumeRange(-60f, 0f, 1f), result.range)
    }

    @Test
    fun `Reference behaviour - UAC1 per-channel with channel 2 stalled falls back to channel 1`() {
        val port = device(false, mapOf(1 to sixty))
        val result = controller(port, false).classify(unit(false, false, true, true))
        assertEquals(VolumeCapability.PER_CHANNEL, result.capability)
        assertEquals(VolumeRange(-60f, 0f, 1f), result.range)
    }

    @Test
    fun `UAC2 per-channel with channel 1 stalled is degenerate with a transfer failure`() {
        val port = device(true, mapOf(2 to sixty))
        val result = controller(port, true).classify(unit(true, false, true, true))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        assertNull(result.range)
        assertEquals(ControlOutcome.TransferFailed(-1), result.outcome)
    }

    @Test
    fun `UAC2 both with channel 1 stalled falls back to the master range and stays BOTH`() {
        val port = device(true, mapOf(0 to sixty))
        val result = controller(port, true).classify(unit(true, true, true, true))
        assertEquals(VolumeCapability.BOTH, result.capability)
        assertEquals(VolumeRange(-60f, 0f, 1f), result.range)
    }

    @Test
    fun `UAC2 both with the channels and the master all stalled is degenerate`() {
        val result = controller(device(true, emptyMap()), true).classify(unit(true, true, true, true))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        assertTrue(result.outcome is ControlOutcome.TransferFailed)
    }

    @Test
    fun `a zero-width range is degenerate with a rejected outcome that carries its reason`() {
        val port = device(true, mapOf(0 to Range(-256, -256, 256)))
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        val outcome = result.outcome as ControlOutcome.ResponseRejected
        assertTrue(outcome.reason.isNotEmpty())
        assertEquals(8, outcome.bytesTransferred)
        assertEquals(listOf(ac to true), port.claims)
    }

    @Test
    fun `a silence-word minimum with usable range above it is accepted`() {
        val port = device(true, mapOf(0 to Range(-32768, 0, 256)))
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertEquals(VolumeCapability.MASTER, result.capability)
        assertEquals(-127f, result.range!!.usableMinDb, 1e-4f)
    }

    @Test
    fun `a silence-word minimum with no usable range above it is degenerate`() {
        val port = device(true, mapOf(0 to Range(-32768, -32768 + 256, 256)))
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        assertTrue(result.outcome is ControlOutcome.ResponseRejected)
    }

    @Test
    fun `a short RANGE answer is a failed transfer, not read`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 1, 0, 0, 0) })
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        assertEquals(ControlOutcome.TransferFailed(4), result.outcome)
    }

    @Test
    fun `a RANGE answer with zero sub-ranges is rejected`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 0, 0, 0, 0, 0, 0, 0, 0) })
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertTrue(result.outcome is ControlOutcome.ResponseRejected)
    }

    @Test
    fun `an absent or read-only Volume Control is ABSENT without a transfer`() {
        val port = device(true, mapOf(0 to sixty))
        val none = controller(port, true).classify(unit(true, false, false, false))
        assertEquals(VolumeCapability.ABSENT, none.capability)
        assertNull(none.outcome)
        val readOnly = FeatureUnit(fu, 2, listOf(ChannelControls(0, mapOf(FeatureUnitControl.VOLUME to ControlPresence.READ_ONLY))))
        assertEquals(VolumeCapability.ABSENT, controller(port, true).classify(readOnly).capability)
        assertTrue(port.events.isEmpty())
    }

    @Test
    fun `a failed claim is degenerate with the claim-failed result`() {
        val port = device(true, mapOf(0 to sixty))
        port.claimResult = false
        val result = controller(port, true).classify(unit(true, true, false, false))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        assertEquals(ControlOutcome.ClaimFailed(ac), result.outcome)
        assertTrue(port.transfers.isEmpty())
    }

    // ---- UAC1 classification ----

    @Test
    fun `UAC1 master reads GET_MIN GET_MAX and GET_RES with two bytes each`() {
        val port = device(false, mapOf(0 to sixty))
        val result = controller(port, false).classify(unit(false, true, false, false))
        assertEquals(VolumeCapability.MASTER, result.capability)
        assertEquals(VolumeRange(-60f, 0f, 1f), result.range)
        assertEquals(listOf(0x82, 0x83, 0x84), port.transfers.map { it.request })
        val t: Transfer = port.transfers[0]
        assertEquals(listOf(0xA1, 0x0200, (fu shl 8) or ac, 2, 250), listOf(t.requestType, t.value, t.index, t.length, t.timeoutMs))
    }

    @Test
    fun `UAC1 per-channel asymmetric ranges resolve to the intersection`() {
        val port = device(false, mapOf(1 to sixty, 2 to Range(-10240, 1536, 512)))
        val range = controller(port, false).classify(unit(false, false, true, true)).range!!
        assertEquals(VolumeRange(-40f, 0f, 2f), range)
    }

    @Test
    fun `UAC1 one-byte answers are failed transfers and the read stops at the first`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 1) })
        val result = controller(port, false).classify(unit(false, true, false, false))
        assertEquals(VolumeCapability.DEGENERATE, result.capability)
        assertEquals(ControlOutcome.TransferFailed(1), result.outcome)
        assertEquals(1, port.transfers.size)
    }

    @Test
    fun `UAC1 a failed GET_RES alone reads as a resolution of one 256th of a dB`() {
        val port = FakePort(responder = { t, buffer ->
            when (t.request) {
                0x82 -> reply(buffer, 0x00, 0xC4) // -60 dB
                0x83 -> reply(buffer, 0x00, 0x00)
                else -> -1
            }
        })
        val result = controller(port, false).classify(unit(false, true, false, false))
        assertEquals(VolumeCapability.MASTER, result.capability)
        assertEquals(1f / 256f, result.range!!.resDb, 1e-7f)
        assertEquals(-60f, result.range!!.usableMinDb, 1e-6f)
        assertEquals(3, port.transfers.size)
    }

    @Test
    fun `a resolution of zero reads as one 256th of a dB on both versions`() {
        for (uac2 in listOf(true, false)) {
            val port = device(uac2, mapOf(0 to Range(-15360, 0, 0)))
            val range = controller(port, uac2).classify(unit(uac2, true, false, false)).range!!
            assertEquals(1f / 256f, range.resDb, 1e-7f)
            assertEquals(-60f, range.usableMinDb, 1e-6f)
            assertEquals(0f, range.maxDb, 1e-6f)
        }
    }

    @Test
    fun `the whole classification of a per-channel unit is one claim bracket`() {
        val port = device(true, mapOf(1 to sixty, 2 to sixty, 0 to sixty))
        controller(port, true).classify(unit(true, true, true, true))
        assertEquals(1, port.claims.size)
        assertEquals(1, port.releases.size)
        assertEquals(2, port.transfers.size)
        val failedPair = device(true, mapOf(0 to sixty))
        controller(failedPair, true).classify(unit(true, true, true, true))
        assertEquals(1, failedPair.claims.size)
        assertEquals(2, failedPair.transfers.size)
    }

    @Test
    fun `UAC1 a stall on GET_MAX ends the read with a transfer failure`() {
        val port = FakePort(responder = { t, buffer -> if (t.request == 0x83) -1 else reply(buffer, 0, 1) })
        val result = controller(port, false).classify(unit(false, true, false, false))
        assertEquals(ControlOutcome.TransferFailed(-1), result.outcome)
        assertEquals(2, port.transfers.size)
    }

    // ---- end to end from descriptor bytes ----

    @Test
    fun `a Feature Unit parsed from descriptor bytes classifies through the terminal link`() {
        val raw = Desc.blob(
            Desc.acInterface(ac, 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
            Desc.inputTerminal2(1, 10), Desc.featureUnit2(fu, 1, listOf(Desc.pair(1, 3), 0, 0)),
            Desc.outputTerminal2(3, 0x0301, fu, 10),
        )
        val function = parseConfiguration(raw).functions.single()
        val unit = function.entity(fu) as FeatureUnit
        val port = device(true, mapOf(0 to sixty))
        assertEquals(VolumeCapability.MASTER, VolumeController(port.session(), function.version, function.controlInterface).classify(unit).capability)
    }

    // ---- set and get ----

    private val range = VolumeRange(-60f, 0f, 1f)

    @Test
    fun `UAC2 setVolumeDb sends SET_CUR with a little-endian 1 over 256 dB word and returns the snapped value`() {
        val port = FakePort(responder = { t, _ -> t.length })
        val result = controller(port, true).setVolumeDb(fu, 0, -20.2f, range)
        assertEquals(ControlOutcome.Answered(-20f, 2), result)
        val t = port.transfers.single()
        assertEquals(listOf(0x21, 0x01, 0x0200, (fu shl 8) or ac, 2, 250), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(listOf(0x00, 0xEC), t.data)
        assertEquals(listOf(ac to true), port.claims)
        assertEquals(listOf(ac), port.releases)
    }

    @Test
    fun `setVolumeDb addresses the master, left and right channels in the low byte of wValue`() {
        val values = (0..2).map { ch ->
            val port = FakePort(responder = { t, _ -> t.length })
            controller(port, true).setVolumeDb(fu, ch, -15f, range)
            port.transfers.single().value
        }
        assertEquals(listOf(0x0200, 0x0201, 0x0202), values)
    }

    @Test
    fun `setVolumeDb clamps to the range before it is sent`() {
        val port = FakePort(responder = { t, _ -> t.length })
        controller(port, true).setVolumeDb(fu, 0, -200f, range)
        assertEquals(listOf(0x00, 0xC4), port.transfers.single().data) // -60 dB = -15360 = 0xC400
        val above = FakePort(responder = { t, _ -> t.length })
        controller(above, true).setVolumeDb(fu, 0, 12f, range)
        assertEquals(listOf(0x00, 0x00), above.transfers.single().data)
    }

    @Test
    fun `setVolumeDb on a failed transfer reports it and still releases`() {
        val port = FakePort(responder = { _, _ -> -1 })
        assertEquals(ControlOutcome.TransferFailed(-1), controller(port, true).setVolumeDb(fu, 0, -20f, range))
        assertEquals(listOf(ac), port.releases)
    }

    @Test
    fun `setVolumeDb on a failed claim sends nothing`() {
        val port = FakePort(claimResult = false)
        assertEquals(ControlOutcome.ClaimFailed(ac), controller(port, true).setVolumeDb(fu, 0, -20f, range))
        assertTrue(port.transfers.isEmpty())
        assertTrue(port.releases.isEmpty())
    }

    @Test
    fun `Q7-8 encoding matches known values`() {
        fun enc(db: Float) = VolumeRange.encodeQ78(db).map { it.toInt() and 0xFF }
        assertEquals(listOf(0x00, 0x00), enc(0f))
        assertEquals(listOf(0x00, 0x01), enc(1f))
        assertEquals(listOf(0x00, 0xFF), enc(-1f))
        assertEquals(listOf(0x80, 0x00), enc(0.5f))
        assertEquals(listOf(0x00, 0xEC), enc(-20f))
        assertEquals(listOf(0x00, 0xD8), enc(-40f))
        assertEquals(listOf(0xFF, 0x7F), enc(500f))
        assertEquals(listOf(0x00, 0x80), enc(-500f))
    }

    @Test
    fun `getVolumeDb uses GET_CUR 0x81 on UAC1 and CUR 0x01 on UAC2 and decodes the word`() {
        for ((uac2, code) in listOf(true to 0x01, false to 0x81)) {
            val port = FakePort(responder = { _, buffer -> reply(buffer, 0x00, 0xEC) })
            assertEquals(ControlOutcome.Answered(-20f, 2), controller(port, uac2).getVolumeDb(fu, 1))
            val t = port.transfers.single()
            assertEquals(listOf(0xA1, code, 0x0201, (fu shl 8) or ac, 2), listOf(t.requestType, t.request, t.value, t.index, t.length))
        }
    }

    @Test
    fun `getVolumeDb reads the silence word as the lowest representable value`() {
        val port = FakePort(responder = { _, buffer -> reply(buffer, 0x00, 0x80) })
        assertEquals(-128f, (controller(port, true).getVolumeDb(fu, 0) as ControlOutcome.Answered).value, 0f)
    }

    @Test
    fun `getVolumeDb with a one-byte answer or a stall is a transfer failure`() {
        val short = FakePort(responder = { _, buffer -> reply(buffer, 0x00) })
        assertEquals(ControlOutcome.TransferFailed(1), controller(short, true).getVolumeDb(fu, 0))
        val stalled = FakePort(responder = { _, _ -> -1 })
        assertEquals(ControlOutcome.TransferFailed(-1), controller(stalled, true).getVolumeDb(fu, 0))
    }

    // ---- mute ----

    @Test
    fun `setMute sends one byte to selector 1 of the unit`() {
        val port = FakePort(responder = { t, _ -> t.length })
        assertEquals(ControlOutcome.Answered(true, 1), controller(port, true).setMute(fu, 0, true))
        val t = port.transfers.single()
        assertEquals(listOf(0x21, 0x01, 0x0100, (fu shl 8) or ac, 1, 250), listOf(t.requestType, t.request, t.value, t.index, t.length, t.timeoutMs))
        assertEquals(listOf(1), t.data)
        val off = FakePort(responder = { t2, _ -> t2.length })
        controller(off, true).setMute(fu, 2, false)
        assertEquals(listOf(0), off.transfers.single().data)
        assertEquals(0x0102, off.transfers.single().value)
    }

    @Test
    fun `getMute reads any nonzero byte as muted`() {
        for ((byte, muted) in listOf(0 to false, 1 to true, 0xFF to true)) {
            val port = FakePort(responder = { _, buffer -> reply(buffer, byte) })
            assertEquals(ControlOutcome.Answered(muted, 1), controller(port, false).getMute(fu, 0))
            assertEquals(0x81, port.transfers.single().request)
        }
        assertEquals(ControlOutcome.TransferFailed(-1), controller(FakePort(responder = { _, _ -> -1 }), true).getMute(fu, 0))
        assertEquals(ControlOutcome.TransferFailed(0), controller(FakePort(responder = { _, _ -> 0 }), true).getMute(fu, 0))
    }

    @Test
    fun `mute and volume never interleave on one session`() {
        val port = FakePort(responder = { t, _ -> t.length })
        val controller = controller(port, true)
        controller.setMute(fu, 0, true)
        controller.setVolumeDb(fu, 0, -10f, range)
        assertEquals(listOf("claim($ac,force=true)", "xfer(0x21,0x1,0x100,0x501)", "release($ac)"),
            port.events.take(3))
        assertNotNull(port.events.getOrNull(5))
    }
}
