// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.altOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The endpoint choice of one alt, as the reference scanner makes it (DescriptorScanner.kt lines
 * 1145-1184, 1305-1333): the data endpoint is the last OUT isochronous endpoint whose usage is not
 * feedback, the feedback endpoint is the last IN isochronous endpoint with usage 1 or 2, and
 * nothing else is looked at. A UAC1 data endpoint that names a bSynchAddress takes the IN
 * isochronous endpoint of exactly that address.
 */
class EndpointPairingTest {

    private val uac1Head = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
    private val uac2Head = Desc.blob(
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
    )

    private fun uac1Path(vararg endpoints: ByteArray): EndpointPath {
        val alt = Desc.blob(Desc.asInterface(1, 1, endpoints.size), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)), *endpoints)
        return parseConfiguration(uac1Head + alt).function!!.altOf(1, 1)!!.path
    }

    private fun uac2Path(vararg endpoints: ByteArray): EndpointPath {
        val alt = Desc.blob(
            Desc.asInterface(1, 1, endpoints.size, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), *endpoints,
        )
        return parseConfiguration(uac2Head + alt).function!!.altOf(1, 1)!!.path
    }

    private fun streaming(path: EndpointPath) = path as EndpointPath.Streaming

    private val data = Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1)

    // ---- the data endpoint ----

    @Test
    fun `the data endpoint is the last OUT isochronous endpoint that is not a feedback endpoint`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x03, Desc.ISO_ASYNC_DATA, 200, 1),
                Desc.endpoint7(0x05, 0x11, 4, 1), // OUT, usage 1: not data
            ),
        )
        assertEquals(0x03, path.data.address)
    }

    @Test
    fun `an endpoint that is not isochronous is skipped`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x02, 0x02, 64, 0), // bulk OUT
            ),
        )
        assertEquals(0x01, path.data.address)
    }

    @Test
    fun `an alt whose only endpoints are not OUT isochronous data has no playback profile`() {
        for (alt in listOf(
            arrayOf(Desc.endpoint7(0x02, 0x02, 64, 0)),
            arrayOf(Desc.endpoint7(0x81, Desc.ISO_ASYNC_DATA, 392, 1)),
            arrayOf(Desc.endpoint7(0x01, 0x11, 4, 1)),
        )) {
            assertEquals(EndpointPath.Unsupported(UnsupportedCodes.NO_OUT_DATA_ENDPOINT), uac2Path(*alt))
        }
    }

    @Test
    fun `an alt with no endpoint is idle`() {
        assertEquals(EndpointPath.Idle, uac2Path())
    }

    @Test
    fun `a data endpoint is read whatever its usage bits other than feedback`() {
        for (attributes in listOf(0x05, 0x25, 0x35)) {
            assertEquals("attributes $attributes", 0x01, streaming(uac2Path(Desc.endpoint7(0x01, attributes, 392, 1))).data.address)
        }
    }

    // ---- the feedback endpoint ----

    @Test
    fun `an IN isochronous endpoint with usage 1 is the feedback endpoint`() {
        val path = streaming(uac2Path(data, Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4)))
        assertEquals(Feedback.Explicit(address = 0x81, wMaxPacketSizeRaw = 4, bInterval = 4, bRefresh = null), path.feedback)
        assertTrue(path.flags.isEmpty())
    }

    @Test
    fun `an IN isochronous endpoint with usage 2 is the feedback endpoint too`() {
        val path = streaming(uac2Path(data, Desc.endpoint7(0x81, Desc.ISO_ASYNC_IMPLICIT, 392, 1)))
        assertEquals(Feedback.Explicit(0x81, 392, 1, null), path.feedback)
    }

    @Test
    fun `an IN isochronous endpoint with usage 0 is never promoted to feedback`() {
        val path = streaming(uac2Path(data, Desc.endpoint7(0x81, Desc.ISO_ASYNC_DATA, 4, 4)))
        assertEquals(Feedback.None, path.feedback)
        assertEquals(setOf<AltFlag>(AltFlag.AsyncWithoutFeedback), path.flags)
    }

    @Test
    fun `an IN endpoint that is not isochronous is never feedback`() {
        val path = streaming(uac2Path(data, Desc.endpoint7(0x81, 0x12, 4, 4))) // interrupt IN, usage 1 bits
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `the last feedback-usage IN endpoint wins`() {
        val path = streaming(
            uac2Path(
                data,
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
                Desc.endpoint7(0x82, Desc.ISO_FEEDBACK, 3, 2),
            ),
        )
        assertEquals(Feedback.Explicit(0x82, 3, 2, null), path.feedback)
    }

    @Test
    fun `the feedback endpoint is found wherever it sits among the endpoints`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4), data))
        assertEquals(0x01, path.data.address)
        assertEquals(0x81, (path.feedback as Feedback.Explicit).address)
    }

    @Test
    fun `a feedback bInterval of zero is read as one`() {
        val path = streaming(uac2Path(data, Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 0)))
        assertEquals(1, (path.feedback as Feedback.Explicit).bInterval)
    }

    @Test
    fun `an IN endpoint of a sibling stream interface is not this alt's feedback`() {
        // reference: a sibling interface's usage-2 IN endpoint is read by no rule of the alt walk
        val sibling = Desc.blob(
            Desc.asInterface(2, 1, 1), Desc.asGeneral1(3), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x81, 0x25, 392, 1),
        )
        val alt = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)), Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1))
        val path = parseConfiguration(uac1Head + alt + sibling).function!!.altOf(1, 1)!!.path as EndpointPath.Streaming
        assertEquals(Feedback.None, path.feedback)
        assertEquals(setOf<AltFlag>(AltFlag.AsyncWithoutFeedback), path.flags)
    }

    // ---- UAC1 bSynchAddress ----

    @Test
    fun `UAC1 ASYNC naming bSynchAddress takes that IN endpoint, whatever its usage, and its bRefresh`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5),
            ),
        )
        assertEquals(Feedback.Explicit(address = 0x81, wMaxPacketSizeRaw = 3, bInterval = 1, bRefresh = 5), path.feedback)
    }

    @Test
    fun `the named endpoint wins over a usage-1 endpoint`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x82),
                Desc.endpoint9(0x81, 0x11, 3, 1),
                Desc.endpoint9(0x82, 0x01, 4, 2),
            ),
        )
        assertEquals(0x82, (path.feedback as Feedback.Explicit).address)
    }

    @Test
    fun `the match is exact, there is no direction bit added`() {
        // bSynchAddress 0x01 does not name the IN endpoint 0x81; the usage-1 endpoint stays the feedback
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x01),
                Desc.endpoint9(0x81, 0x11, 3, 1),
            ),
        )
        assertEquals(0x81, (path.feedback as Feedback.Explicit).address)
        val noUsage = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x01),
                Desc.endpoint9(0x81, 0x01, 3, 1),
            ),
        )
        assertEquals(Feedback.None, noUsage.feedback)
    }

    @Test
    fun `a bSynchAddress naming no endpoint of the alt falls back to the usage choice`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x85),
                Desc.endpoint9(0x81, 0x11, 3, 1),
            ),
        )
        assertEquals(0x81, (path.feedback as Feedback.Explicit).address)
    }

    @Test
    fun `a bSynchAddress on a non-asynchronous data endpoint is ignored`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 3, 1),
            ),
        )
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `a UAC2 alt ignores bSynchAddress`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 392, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 4, 4),
            ),
        )
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `a 7-byte data endpoint names no bSynchAddress`() {
        val path = streaming(uac1Path(Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 200, 1), Desc.endpoint7(0x81, 0x01, 3, 1)))
        assertEquals(Feedback.None, path.feedback)
    }

    // ---- sync type and flags ----

    @Test
    fun `ASYNC without a feedback endpoint is flagged`() {
        val path = streaming(uac2Path(data))
        assertEquals(Feedback.None, path.feedback)
        assertEquals(setOf<AltFlag>(AltFlag.AsyncWithoutFeedback), path.flags)
    }

    @Test
    fun `ADAPTIVE and SYNCHRONOUS carry no flag`() {
        for (attributes in listOf(Desc.ISO_ADAPTIVE_DATA, Desc.ISO_SYNC_DATA)) {
            val path = streaming(uac2Path(Desc.endpoint7(0x01, attributes, 392, 1)))
            assertEquals(Feedback.None, path.feedback)
            assertTrue(path.flags.isEmpty())
        }
    }

    @Test
    fun `a feedback endpoint beside an adaptive or synchronous data endpoint is kept in the path, and the plan ignores it`() {
        for (attributes in listOf(Desc.ISO_ADAPTIVE_DATA, Desc.ISO_SYNC_DATA)) {
            val path = streaming(uac2Path(Desc.endpoint7(0x01, attributes, 392, 1), Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4)))
            assertEquals(0x81, (path.feedback as Feedback.Explicit).address)
            assertTrue(path.flags.isEmpty())
        }
    }

    @Test
    fun `sync type NONE is flagged and still read`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x01, Desc.ISO_NOSYNC_DATA, 392, 1)))
        assertEquals(Feedback.None, path.feedback)
        assertEquals(setOf<AltFlag>(AltFlag.SyncNone), path.flags)
        assertEquals(SyncType.NONE, path.data.syncType)
    }

    @Test
    fun `a usage 2 data endpoint on the OUT side is still the data endpoint`() {
        val path = streaming(uac2Path(Desc.endpoint7(0x01, Desc.ISO_ASYNC_IMPLICIT, 392, 1)))
        assertEquals(0x01, path.data.address)
        assertEquals(Feedback.None, path.feedback)
    }

    // ---- SynchAddressParserTest.kt, case by case, from bytes ----

    private fun uac1Alt(iface: Int, alt: Int, vararg endpoints: ByteArray) =
        Desc.blob(Desc.asInterface(iface, alt, endpoints.size), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)), *endpoints)

    @Test
    fun `reference - UAC1 async OUT with bSynchAddress names its IN endpoint, and with none present has no feedback`() {
        val named = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x83),
                Desc.endpoint9(0x83, 0x01, 4, 1),
            ),
        )
        assertEquals(0x83, (named.feedback as Feedback.Explicit).address)
        val absent = streaming(uac1Path(Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x83)))
        assertEquals(Feedback.None, absent.feedback)
    }

    @Test
    fun `reference - bSynchAddress zero names nothing, a usage-0 IN endpoint is not promoted`() {
        val path = streaming(
            uac1Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x00),
                Desc.endpoint9(0x83, 0x01, 4, 1),
            ),
        )
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `reference - an async IN endpoint alone is not a data endpoint`() {
        val path = uac1Path(Desc.endpoint9(0x83, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x84))
        assertEquals(EndpointPath.Unsupported(UnsupportedCodes.NO_OUT_DATA_ENDPOINT), path)
    }

    @Test
    fun `reference - adaptive and synchronous OUT endpoints ignore a non-zero bSynchAddress`() {
        for (attributes in listOf(Desc.ISO_ADAPTIVE_DATA, Desc.ISO_SYNC_DATA)) {
            val path = streaming(
                uac1Path(
                    Desc.endpoint9(0x01, attributes, 4, 1, synchAddress = 0x83),
                    Desc.endpoint9(0x83, 0x01, 4, 1),
                ),
            )
            assertEquals(Feedback.None, path.feedback)
        }
    }

    @Test
    fun `reference - a UAC2 header gives no bSynchAddress pairing`() {
        val path = streaming(
            uac2Path(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x83),
                Desc.endpoint9(0x83, 0x01, 4, 1),
            ),
        )
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `reference - an AS endpoint listed before the AC header is not paired by bSynchAddress`() {
        val raw = Desc.blob(
            Desc.asInterface(1, 1, 2), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x83),
            Desc.endpoint9(0x83, 0x01, 4, 1),
            Desc.acInterface(0), Desc.acHeader1(listOf(1)),
        )
        val path = parseConfiguration(raw).function!!.altOf(1, 1)!!.path
        assertEquals(Feedback.None, streaming(path).feedback)
    }

    @Test
    fun `reference - a data endpoint cut short of nine bytes names nothing and does not crash`() {
        val path = streaming(uac1Path(Desc.endpoint7(0x01, 0x05, 4, 1)))
        assertEquals(Feedback.None, path.feedback)
    }

    @Test
    fun `reference - an empty descriptor buffer parses to no function`() {
        assertEquals(null, parseConfiguration(ByteArray(0)).function)
    }

    @Test
    fun `reference - each async OUT alt names its own feedback endpoint`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0),
            uac1Alt(1, 1, Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x83), Desc.endpoint9(0x83, 0x01, 4, 1), Desc.endpoint9(0x84, 0x01, 4, 1)),
            uac1Alt(1, 2, Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x84), Desc.endpoint9(0x83, 0x01, 4, 1), Desc.endpoint9(0x84, 0x01, 4, 1)),
        )
        val function = parseConfiguration(raw).function!!
        assertEquals(0x83, ((function.altOf(1, 1)!!.path as EndpointPath.Streaming).feedback as Feedback.Explicit).address)
        assertEquals(0x84, ((function.altOf(1, 2)!!.path as EndpointPath.Streaming).feedback as Feedback.Explicit).address)
    }

    // ---- the bSynchAddress gate is the last AudioControl header seen so far ----

    private val named = Desc.blob(
        Desc.asInterface(1, 0, 0),
        Desc.asInterface(1, 1, 2), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
        Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 4, 1, synchAddress = 0x83),
        Desc.endpoint9(0x83, 0x01, 4, 1),
    )

    private fun feedbackOf(raw: ByteArray) =
        (parseConfiguration(raw).function!!.altOf(1, 1)!!.path as EndpointPath.Streaming).feedback

    @Test
    fun `a later UAC2 header in another AudioControl interface closes the gate for the alts after it`() {
        val raw = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.acInterface(5, protocol = 0x20), Desc.acHeader2(), named)
        assertEquals(Feedback.None, feedbackOf(raw))
    }

    @Test
    fun `a later UAC1 header in another AudioControl interface opens the gate for the alts after it`() {
        val raw = Desc.blob(
            Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.acInterface(5), Desc.acHeader1(listOf(1)),
            Desc.asInterface(1, 0, 0, protocol = 0x20),
            Desc.asInterface(1, 1, 2, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
            Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 392, 1, synchAddress = 0x83),
            Desc.endpoint9(0x83, 0x01, 4, 4),
        )
        assertEquals(0x83, (feedbackOf(raw) as Feedback.Explicit).address)
    }

    @Test
    fun `a header that comes after the endpoint does not change its pairing`() {
        val raw = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), named, Desc.acInterface(5, protocol = 0x20), Desc.acHeader2())
        assertEquals(0x83, (feedbackOf(raw) as Feedback.Explicit).address)
    }
}
