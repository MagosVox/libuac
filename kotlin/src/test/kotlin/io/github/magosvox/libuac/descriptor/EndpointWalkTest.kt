// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The byte walk of endpoint descriptors: raw bLength, the 9-byte UAC1 audio form with bRefresh and
 * bSynchAddress, the 7-byte form, attribute bit fields, and wMaxPacketSize kept raw.
 */
class EndpointWalkTest {

    private val uac1Head = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))
    private val uac2Head = Desc.blob(
        Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00),
        Desc.asInterface(1, 0, 0, protocol = 0x20),
    )

    private fun uac1Alt(vararg endpoints: ByteArray) = Desc.blob(
        Desc.asInterface(1, 1, endpoints.size), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)), *endpoints,
    )

    private fun uac2Alt(vararg endpoints: ByteArray) = Desc.blob(
        Desc.asInterface(1, 1, endpoints.size, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24), *endpoints,
    )

    private fun endpointsOf(head: ByteArray, alt: ByteArray) =
        parseConfiguration(head + alt).functions.single().alt(1, 1)!!.endpoints

    @Test
    fun `UAC1 nine-byte data endpoint keeps bLength bRefresh and bSynchAddress`() {
        val endpoints = endpointsOf(
            uac1Head,
            uac1Alt(Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 0x00C8, 1, refresh = 0, synchAddress = 0x81)),
        )
        val data = endpoints.single()
        assertEquals(9, data.bLength)
        assertEquals(0x01, data.address)
        assertEquals(0x05, data.bmAttributes)
        assertEquals(0x00C8, data.wMaxPacketSizeRaw)
        assertEquals(1, data.bInterval)
        assertEquals(0, data.bRefresh)
        assertEquals(0x81, data.bSynchAddress)
    }

    @Test
    fun `UAC1 synch endpoint keeps its bRefresh exponent`() {
        val endpoints = endpointsOf(
            uac1Head,
            uac1Alt(
                Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = 0x81),
                Desc.endpoint9(0x81, 0x01, 3, 1, refresh = 5, synchAddress = 0),
            ),
        )
        assertEquals(5, endpoints[1].bRefresh)
        assertEquals(0, endpoints[1].bSynchAddress)
        assertEquals(3, endpoints[1].wMaxPacketSizeRaw)
    }

    @Test
    fun `UAC2 seven-byte endpoint has no bRefresh or bSynchAddress`() {
        val data = endpointsOf(uac2Head, uac2Alt(Desc.endpoint7(0x03, Desc.ISO_ASYNC_DATA, 392, 1))).single()
        assertEquals(7, data.bLength)
        assertNull(data.bRefresh)
        assertNull(data.bSynchAddress)
        assertEquals(0x03, data.address)
    }

    @Test
    fun `endpoints keep descriptor order and each takes its own class-specific descriptor`() {
        val endpoints = endpointsOf(
            uac2Head,
            uac2Alt(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1), Desc.csEndpoint2(bmAttributes = 0x80),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
            ),
        )
        assertEquals(listOf(0x01, 0x81), endpoints.map { it.address })
        assertTrue(endpoints[0].classSpecific!!.maxPacketsOnly)
        assertNull(endpoints[1].classSpecific)
    }

    @Test
    fun `attribute bit fields decode transfer sync and usage`() {
        val data = endpointsOf(uac2Head, uac2Alt(Desc.endpoint7(0x01, 0b00_01_10_01, 100, 1))).single()
        assertEquals(1, data.transferType)
        assertTrue(data.isIsochronous)
        assertEquals(SyncType.ADAPTIVE, data.syncType)
        assertEquals(1, data.usageType)
        assertEquals(false, data.isIn)
    }

    @Test
    fun `wMaxPacketSize stays raw and the geometry helper is its only decoder`() {
        // bits 12:11 = 0b10 (two additional transactions), bits 10:0 = 0x0180
        val raw = (0b10 shl 11) or 0x0180
        val data = endpointsOf(uac2Head, uac2Alt(Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, raw, 1))).single()
        assertEquals(raw, data.wMaxPacketSizeRaw)

    }

    @Test
    fun `an IN endpoint address reports its direction`() {
        val data = endpointsOf(uac2Head, uac2Alt(Desc.endpoint7(0x82, Desc.ISO_ASYNC_DATA, 100, 1))).single()
        assertTrue(data.isIn)
    }

    @Test
    fun `an endpoint shorter than seven bytes is skipped`() {
        val short = Desc.bytes(6, 0x05, 0x01, 0x05, 0x00, 0x01)
        val endpoints = endpointsOf(uac2Head, uac2Alt(short, Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 100, 1)))
        assertEquals(1, endpoints.size)
    }

    @Test
    fun `a descriptor that runs past the end of the bytes stops the walk without a crash`() {
        val truncated = (uac2Head + uac2Alt(Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 100, 1))).copyOf().let { it.copyOf(it.size - 3) }
        val config = parseConfiguration(truncated)
        assertEquals(1, config.functions.size)
    }

    @Test
    fun `a zero bLength stops the walk without a crash or a loop`() {
        val config = parseConfiguration(uac2Head + Desc.bytes(0, 0, 0, 0))
        assertEquals(1, config.functions.size)
    }

    @Test
    fun `an empty byte array parses to an empty model`() {
        val config = parseConfiguration(ByteArray(0))
        assertTrue(config.functions.isEmpty())
        assertNull(config.device)
    }

    // ---- where the class-specific endpoint descriptor is found ----

    private fun classSpecificOf(alt: ByteArray) = endpointsOf(uac2Head, alt).first().classSpecific

    @Test
    fun `a class-specific descriptor after the data endpoint belongs to it`() {
        val cs = classSpecificOf(
            uac2Alt(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1), Desc.csEndpoint2(bmAttributes = 0x80),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4),
            ),
        )
        assertTrue(cs!!.maxPacketsOnly)
    }

    @Test
    fun `a class-specific descriptor after the second endpoint is used when none follows the first`() {
        val endpoints = endpointsOf(
            uac2Head,
            uac2Alt(
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4), Desc.csEndpoint2(bmAttributes = 0x80),
            ),
        )
        assertTrue(endpoints[0].classSpecific!!.maxPacketsOnly)
        assertNull(endpoints[1].classSpecific)
    }

    @Test
    fun `a class-specific descriptor placed before the endpoint is used when none follows`() {
        val cs = classSpecificOf(
            Desc.blob(
                Desc.asInterface(1, 1, 1, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
                Desc.csEndpoint2(bmAttributes = 0x80), Desc.endpoint7(0x01, Desc.ISO_ADAPTIVE_DATA, 392, 1),
            ),
        )
        assertTrue(cs!!.maxPacketsOnly)
    }

    @Test
    fun `the one after the first endpoint wins over the others`() {
        val cs = classSpecificOf(
            Desc.blob(
                Desc.asInterface(1, 1, 2, protocol = 0x20), Desc.asGeneral2(1), Desc.format2(4, 24),
                Desc.csEndpoint2(bmAttributes = 0x00),
                Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1), Desc.csEndpoint2(bmAttributes = 0x80),
                Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, 4, 4), Desc.csEndpoint2(bmAttributes = 0x00),
            ),
        )
        assertTrue(cs!!.maxPacketsOnly)
    }
}
