// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sync-type support matrix and the pairing rules (wire invariant W3: feedback pairs only to an
 * asynchronous data endpoint, and explicit and implicit feedback stay distinct).
 */
class EndpointPairingTest {

    private val uac1Head = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
    private val uac2Head = Desc.blob(
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
    )

    private fun uac1Path(vararg endpoints: ByteArray): EndpointPath {
        val alt = Desc.blob(Desc.asInterface(1, 1, endpoints.size), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)), *endpoints)
        return parseConfiguration(uac1Head + alt).functions.single().alt(1, 1)!!.path
    }

    private fun uac2Path(vararg endpoints: ByteArray): EndpointPath {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, endpoints.size, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), *endpoints,
        )
        return parseConfiguration(uac2Head + alt).functions.single().alt(1, 1)!!.path
    }

    private fun streaming(path: EndpointPath) = path as EndpointPath.Streaming

    // ---- matrix rows ----

    @Test
    fun `UAC2 ASYNC with an explicit feedback endpoint is feedback-paced`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
            ),
        )
        assertEquals(Feedback.Explicit(address = 0x81, wMaxPacketSizeRaw = 4, bInterval = 4, bRefresh = null), path.feedback)
        assertEquals(StreamDirection.PLAYBACK, path.direction)
        assertTrue(path.flags.isEmpty())
        assertEquals(0x01, path.data.address)
    }

    @Test
    fun `UAC1 ASYNC with a synch endpoint carries bRefresh in the feedback`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5),
            ),
        )
        assertEquals(Feedback.Explicit(address = 0x81, wMaxPacketSizeRaw = 3, bInterval = 1, bRefresh = 5), path.feedback)
    }

    @Test
    fun `UAC1 ASYNC naming no bSynchAddress still pairs a valid second endpoint`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5),
            ),
        )
        assertTrue(path.feedback is Feedback.Explicit)
    }

    @Test
    fun `ASYNC without a feedback endpoint is nominal-paced and flagged`() {
        for (path in listOf(
            uac2Path(Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1)),
            uac1Path(Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1)),
        )) {
            val streaming = streaming(path)
            assertEquals(Feedback.None, streaming.feedback)
            assertEquals(setOf<AltFlag>(AltFlag.AsyncWithoutFeedback), streaming.flags)
        }
    }

    @Test
    fun `ADAPTIVE is nominal-paced with no flag`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1)))
        assertEquals(Feedback.None, path.feedback)
        assertTrue(path.flags.isEmpty())
    }

    @Test
    fun `SYNCHRONOUS is nominal-paced with no flag`() {
        val path = streaming(uac1Path(Desc.endpoint9(0x01, Desc.ISO_SYNC_DATA, 200, 1)))
        assertEquals(Feedback.None, path.feedback)
        assertTrue(path.flags.isEmpty())
    }

    @Test
    fun `sync type NONE is treated as synchronous and flagged as a spec violation`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x01, Desc.ISO_NOSYNC_DATA, 392, 1)))
        assertEquals(Feedback.None, path.feedback)
        assertEquals(setOf<AltFlag>(AltFlag.SpecViolation(SpecViolationKind.SYNC_NONE)), path.flags)
        assertEquals(SyncType.NONE, path.data.syncType)
    }

    @Test
    fun `sync type NONE with a valid second endpoint pairs it and flags both`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_NOSYNC_DATA, 392, 1),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
            ),
        )
        assertEquals(Feedback.Explicit(0x81, 4, 4, null), path.feedback)
        assertEquals(setOf<AltFlag>(AltFlag.SpecViolation(SpecViolationKind.SYNC_NONE)), path.flags)
    }

    @Test
    fun `an OUT data endpoint with usage type 10 is a spec violation, not implicit feedback`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x01, Desc.ISO_ASYNC_IMPLICIT, 392, 1)))
        assertTrue(AltFlag.SpecViolation(SpecViolationKind.DATA_ENDPOINT_USAGE) in path.flags)
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `an IN data endpoint with usage type 10 after an async data endpoint is unsupported implicit feedback`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x81, Desc.ISO_ASYNC_IMPLICIT, 392, 1),
            ),
        )
        assertEquals(Feedback.Unsupported(UnsupportedCodes.IMPLICIT_FEEDBACK), path.feedback)
    }

    // ---- UAC1 validation ----

    @Test
    fun `UAC1 data bSynchAddress naming a different endpoint is an invalid sync pipe`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x82),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5),
            ),
        )
        assertEquals(Feedback.Unsupported(UnsupportedCodes.INVALID_SYNC_PIPE), path.feedback)
    }

    @Test
    fun `UAC1 synch endpoint with its own bSynchAddress not zero is invalid`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5, synchAddress = 0x01),
            ),
        )
        assertEquals(Feedback.Unsupported(UnsupportedCodes.INVALID_SYNC_PIPE), path.feedback)
    }

    @Test
    fun `an OUT second endpoint pairs as mainline does and is flagged`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1),
                Desc.endpoint9(0x02, 0x01, 3, 1, refresh = 5),
            ),
        )
        assertTrue(path.feedback is Feedback.Explicit)
        assertEquals(setOf<AltFlag>(AltFlag.SpecViolation(SpecViolationKind.FEEDBACK_ATTRIBUTES)), path.flags)
    }

    @Test
    fun `a non-isochronous second endpoint is not a feedback pipe`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x03, 3, 1, refresh = 5),
            ),
        )
        assertEquals(Feedback.Unsupported(UnsupportedCodes.INVALID_SYNC_PIPE), path.feedback)
    }

    // ---- UAC2 validation ----

    @Test
    fun `UAC2 second endpoint with usage type 00 pairs and is flagged`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x81, 0x01, 4, 4),
            ),
        )
        assertTrue(path.feedback is Feedback.Explicit)
        assertTrue(AltFlag.SpecViolation(SpecViolationKind.FEEDBACK_ATTRIBUTES) in path.flags)
    }

    @Test
    fun `UAC2 second endpoint with sync type other than 00 pairs and is flagged`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x81, 0x15, 4, 4), // iso, sync 01, usage 01
            ),
        )
        assertTrue(path.feedback is Feedback.Explicit)
        assertTrue(AltFlag.SpecViolation(SpecViolationKind.FEEDBACK_ATTRIBUTES) in path.flags)
    }

    // ---- W3: feedback pairs only to ASYNC ----

    @Test
    fun `a feedback-shaped second endpoint is ignored when the data endpoint is adaptive`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
            ),
        )
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `a feedback-shaped second endpoint is ignored when the data endpoint is synchronous`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_SYNC_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5),
            ),
        )
        assertEquals(Feedback.None, path.feedback)
    }

    // ---- other shapes ----

    @Test
    fun `an IN data endpoint is a capture path with no pairing`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x81, Desc.ISO_ASYNC_DATA, 392, 1)))
        assertEquals(StreamDirection.CAPTURE, path.direction)
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `a non-isochronous data endpoint is unsupported`() {
        val path = uac2Path(Desc.endpoint7(0x01, 0x02, 512, 0))
        assertEquals(EndpointPath.Unsupported(UnsupportedCodes.DATA_ENDPOINT_NOT_ISOCHRONOUS), path)
    }

    @Test
    fun `an alt with no endpoint is idle`() {
        assertEquals(EndpointPath.Idle, uac2Path())
    }
}
