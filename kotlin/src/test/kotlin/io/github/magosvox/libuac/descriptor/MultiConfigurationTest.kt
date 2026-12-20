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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A device with several configuration descriptors is walked through all of them and merged by
 * (interface, alt), as a host lists the interfaces of every configuration: the first AudioControl
 * interface met is the one function, a streaming alt that appears again has its format fields
 * accumulated, its endpoints are those of the last appearance that has an OUT isochronous data
 * endpoint, and its class-specific endpoint descriptor and `bSynchAddress` are the last seen.
 */
class MultiConfigurationTest {

    private val control = Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1)), Desc.asInterface(1, 0, 0))

    private fun alt(
        altSetting: Int,
        rates: List<Int> = listOf(48_000),
        address: Int = 0x01,
        csAttributes: Int? = 0x01,
        synchAddress: Int = 0,
        vararg extra: ByteArray,
    ) = Desc.blob(
        Desc.asInterface(1, altSetting, 1 + extra.size), Desc.asGeneral1(1), Desc.format1Discrete(rates),
        Desc.endpoint9(address, Desc.ISO_ASYNC_DATA, 200, 1, synchAddress = synchAddress),
        *extra,
        if (csAttributes != null) Desc.csEndpoint1(csAttributes) else ByteArray(0),
    )

    private fun configuration(vararg body: ByteArray) = Desc.config(Desc.blob(*body))

    private fun dataEndpoint(function: AudioFunction, altSetting: Int) =
        (function.altOf(1, altSetting)!!.path as EndpointPath.Streaming).data

    @Test
    fun `an alt that exists only in a later configuration is read`() {
        val raw = configuration(control, alt(1)) + configuration(control, alt(2, rates = listOf(96_000)))
        val function = parseConfiguration(raw).function!!
        assertNotNull(function.altOf(1, 1))
        assertEquals(SampleRates(listOf(96_000), null), (function.altOf(1, 2)!!.format as AltFormat.Typed).rates)
    }

    @Test
    fun `the first AudioControl interface met is the function, and a later configuration's is ignored`() {
        val second = Desc.blob(Desc.acInterface(7, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00))
        val raw = configuration(control, alt(1)) + configuration(second, alt(2))
        val function = parseConfiguration(raw).function!!
        assertEquals(0, function.controlInterface)
        assertEquals(UacVersion.UAC1, function.version)
        assertTrue(function.entities.none { it is ClockSource })
    }

    @Test
    fun `an alt in two configurations accumulates its rates, and a later valid layout wins`() {
        val raw = configuration(control, alt(1, rates = listOf(44_100))) + configuration(control, alt(1, rates = listOf(48_000, 44_100)))
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates(listOf(44_100, 48_000), null), format.rates)
    }

    @Test
    fun `the data endpoint is that of the last appearance that has an OUT isochronous data endpoint`() {
        val inOnly = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48_000)), Desc.endpoint9(0x81, 0x01, 4, 1))
        val moved = configuration(control, alt(1, address = 0x01)) + configuration(control, alt(1, address = 0x02))
        assertEquals(0x02, dataEndpoint(parseConfiguration(moved).function!!, 1).address)
        val kept = configuration(control, alt(1, address = 0x01)) + configuration(control, inOnly)
        assertEquals(0x01, dataEndpoint(parseConfiguration(kept).function!!, 1).address)
    }

    @Test
    fun `the class-specific endpoint descriptor is the last one seen in any appearance`() {
        val set = alt(1, csAttributes = 0x01)
        val clear = alt(1, csAttributes = 0x00)
        val none = alt(1, csAttributes = null)
        fun control(raw: ByteArray) = dataEndpoint(parseConfiguration(raw).function!!, 1).classSpecific?.samplingFrequencyControl
        assertEquals(false, control(configuration(this.control, set) + configuration(this.control, clear)))
        assertEquals(true, control(configuration(this.control, clear) + configuration(this.control, set)))
        assertEquals(true, control(configuration(this.control, set) + configuration(this.control, none)))
    }

    @Test
    fun `bSynchAddress is the last one seen in any appearance`() {
        val feedback = Desc.endpoint9(0x83, 0x01, 4, 1)
        val other = Desc.endpoint9(0x84, 0x01, 4, 1)
        val first = alt(1, synchAddress = 0x83, extra = arrayOf(feedback, other))
        val second = alt(1, synchAddress = 0x84, extra = arrayOf(feedback, other))
        val raw = configuration(control, first) + configuration(control, second)
        val path = parseConfiguration(raw).function!!.altOf(1, 1)!!.path as EndpointPath.Streaming
        assertEquals(0x84, (path.feedback as Feedback.Explicit).address)
    }

    @Test
    fun `a single configuration reads as before, and no configuration descriptor is needed`() {
        assertNotNull(parseConfiguration(configuration(control, alt(1))).function!!.altOf(1, 1))
        assertNotNull(parseConfiguration(Desc.blob(control, alt(1))).function!!.altOf(1, 1))
        assertNull(parseConfiguration(configuration(control, alt(1))).function!!.altOf(1, 2))
        assertFalse(parseConfiguration(ByteArray(0)).function != null)
    }

    @Test
    fun `an alt repeated across configurations appears once, and alts are listed in order of first appearance`() {
        val raw = configuration(control, alt(2), alt(1)) + configuration(control, alt(1), alt(3), alt(2))
        val function = parseConfiguration(raw).function!!
        assertEquals(listOf(0, 2, 1, 3), function.streams.single().alts.map { it.altSetting })
    }

    @Test
    fun `a second appearance with a data endpoint replaces the first appearance's endpoints whole`() {
        val extra = Desc.endpoint9(0x83, 0x01, 4, 1)
        val raw = configuration(control, alt(1, address = 0x01, extra = arrayOf(extra))) +
            configuration(control, alt(1, address = 0x02))
        val endpoints = parseConfiguration(raw).function!!.altOf(1, 1)!!.endpoints
        assertEquals(listOf(0x02), endpoints.map { it.address })
    }

    @Test
    fun `a second appearance without a data endpoint leaves the first appearance's endpoints`() {
        val inOnly = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48_000)), Desc.endpoint9(0x81, 0x01, 4, 1))
        val raw = configuration(control, alt(1, address = 0x01, csAttributes = null)) + configuration(control, inOnly)
        val endpoints = parseConfiguration(raw).function!!.altOf(1, 1)!!.endpoints
        assertEquals(listOf(0x01), endpoints.map { it.address })
    }

    @Test
    fun `with no data endpoint in any appearance the last non-empty appearance stands and has no playback profile`() {
        val first = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48_000)), Desc.endpoint9(0x81, 0x01, 4, 1))
        val second = Desc.blob(Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48_000)), Desc.endpoint9(0x82, 0x01, 4, 1))
        val empty = Desc.blob(Desc.asInterface(1, 1, 0), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48_000)))
        val raw = configuration(control, first) + configuration(control, second) + configuration(control, empty)
        val alt = parseConfiguration(raw).function!!.altOf(1, 1)!!
        assertEquals(listOf(0x82), alt.endpoints.map { it.address })
        assertEquals(EndpointPath.Unsupported(UnsupportedCodes.NO_OUT_DATA_ENDPOINT), alt.path)
    }

    @Test
    fun `the UAC2 channel byte of one alt does not carry into the next alt of another configuration`() {
        val head = Desc.blob(Desc.acInterface(0, protocol = 0x20), Desc.acHeader2(), Desc.clockSource(10, 0x01, 0x00), Desc.asInterface(1, 0, 0, protocol = 0x20))
        fun uac2Alt(altSetting: Int, withChannels: Boolean) = Desc.blob(
            Desc.asInterface(1, altSetting, 1, protocol = 0x20),
            if (withChannels) Desc.asGeneral2(1, channels = 6) else Desc.asGeneral2(1).copyOf(10).also { it[0] = 10 },
            Desc.format2(4, 24), Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, 392, 1),
        )
        val raw = configuration(head, uac2Alt(1, true)) + configuration(head, uac2Alt(2, false))
        val function = parseConfiguration(raw).function!!
        assertEquals(6, (function.altOf(1, 1)!!.format as AltFormat.Typed).channels)
        val second = function.altOf(1, 2)!!.format as AltFormat.Typed
        assertEquals(2, second.channels)
        assertTrue(second.channelsAssumed)
    }

    @Test
    fun `rates of an alt in two configurations are unioned, in order of appearance`() {
        val raw = configuration(control, alt(1, rates = listOf(96_000, 44_100))) + configuration(control, alt(1, rates = listOf(48_000, 96_000)))
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(listOf(96_000, 44_100, 48_000), format.rates!!.discrete)
    }
}
