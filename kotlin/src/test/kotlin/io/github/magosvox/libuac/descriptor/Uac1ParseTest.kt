// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.Desc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UAC1 descriptor layouts, built from USB Audio 1.0 Tables 4-1 to 4-22 and Data Formats 1.0
 * Tables 2-1 to 2-3 (see [Desc]), read through [parseConfiguration].
 */
class Uac1ParseTest {

    private fun stream(alt: Int, terminalLink: Int = 1, rates: List<Int> = listOf(44100, 48000), csAttributes: Int = 0x01) =
        Desc.blob(
            Desc.asInterface(1, alt, 1),
            Desc.asGeneral1(terminalLink),
            Desc.format1Discrete(rates),
            Desc.endpoint9(0x01, Desc.ISO_ASYNC_DATA, 200, 1),
            Desc.csEndpoint1(csAttributes),
        )

    private fun playbackFunction(vararg streams: ByteArray): ByteArray = Desc.blob(
        Desc.acInterface(0), Desc.acHeader1(listOf(1)),
        Desc.inputTerminal1(1), Desc.featureUnit1(2, 1, 1, listOf(0x03, 0x02, 0x02)), Desc.outputTerminal1(3, 0x0301, 2),
        Desc.asInterface(1, 0, 0),
        *streams,
    )

    private fun parse(vararg streams: ByteArray) = parseConfiguration(playbackFunction(*streams)).functions.single()

    @Test
    fun `device and configuration descriptors before the interfaces are read`() {
        val body = playbackFunction(stream(1))
        val raw = Desc.config(body, device = Desc.device(bcdUsb = 0x0110, vid = 0x1234, pid = 0xABCD, bcdDevice = 0x0102))
        val config = parseConfiguration(raw)
        assertEquals(DeviceIdentity(bcdUsb = 0x0110, vendorId = 0x1234, productId = 0xABCD, bcdDevice = 0x0102), config.device)
        assertFalse(config.hasFurtherConfigurations)
        val function = config.functions.single()
        assertEquals(UacVersion.UAC1, function.version)
        assertEquals(0x0100, function.bcdAdc)
        assertEquals(0, function.controlInterface)
    }

    @Test
    fun `a second configuration descriptor is flagged and not read`() {
        val first = Desc.config(playbackFunction(stream(1)))
        val second = Desc.config(Desc.blob(Desc.acInterface(0), Desc.acHeader1(listOf(1))))
        val config = parseConfiguration(first + second)
        assertTrue(config.hasFurtherConfigurations)
        assertEquals(1, config.functions.size)
    }

    @Test
    fun `bytes without a device descriptor leave identity null`() {
        assertNull(parseConfiguration(playbackFunction(stream(1))).device)
    }

    @Test
    fun `entities are typed from Tables 4-3 4-4 and 4-7`() {
        val function = parse(stream(1))
        assertEquals(InputTerminal(id = 1, terminalType = 0x0101, associatedTerminal = 0, clockSourceId = null), function.entity(1))
        assertEquals(
            OutputTerminal(id = 3, terminalType = 0x0301, associatedTerminal = 0, sourceId = 2, clockSourceId = null),
            function.entity(3),
        )
        val fu = function.entity(2) as FeatureUnit
        assertEquals(1, fu.sourceId)
        assertEquals(3, fu.channels.size)
    }

    @Test
    fun `alt 0 is kept as the idle alt beside the streaming alts`() {
        val function = parse(stream(1), stream(2, rates = listOf(96000)))
        val iface = function.streams.single()
        assertEquals(listOf(0, 1, 2), iface.alts.map { it.altSetting })
        val idle = iface.alts.first()
        assertTrue(idle.isIdle)
        assertEquals(EndpointPath.Idle, idle.path)
        assertNull(idle.format)
    }

    // ---- class-specific endpoint (Table 4-21) ----

    @Test
    fun `D0 set reads the sampling frequency control`() {
        val alt = parse(stream(1, csAttributes = 0x01)).alt(1, 1)!!
        assertTrue(alt.endpoints.single().classSpecific!!.samplingFrequencyControl)
    }

    @Test
    fun `D0 clear reads no sampling frequency control`() {
        val alt = parse(stream(1, csAttributes = 0x00)).alt(1, 1)!!
        assertFalse(alt.endpoints.single().classSpecific!!.samplingFrequencyControl)
    }

    @Test
    fun `D0 and D7 together read as sampling control and MaxPacketsOnly`() {
        val cs = parse(stream(1, csAttributes = 0x81)).alt(1, 1)!!.endpoints.single().classSpecific!!
        assertTrue(cs.samplingFrequencyControl)
        assertTrue(cs.maxPacketsOnly)
        assertEquals(ControlPresence.ABSENT, cs.pitchControl)
    }

    @Test
    fun `D1 reads the pitch control as present`() {
        val cs = parse(stream(1, csAttributes = 0x03)).alt(1, 1)!!.endpoints.single().classSpecific!!
        assertEquals(ControlPresence.PRESENT, cs.pitchControl)
        assertTrue(cs.samplingFrequencyControl)
    }

    @Test
    fun `each alt carries its own endpoint control bits`() {
        val function = parse(stream(1, csAttributes = 0x01), stream(2, csAttributes = 0x00))
        assertTrue(function.alt(1, 1)!!.endpoints.single().classSpecific!!.samplingFrequencyControl)
        assertFalse(function.alt(1, 2)!!.endpoints.single().classSpecific!!.samplingFrequencyControl)
    }

    @Test
    fun `an endpoint without a class-specific descriptor has none`() {
        val raw = Desc.blob(
            playbackFunction(),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val endpoint = parseConfiguration(raw).functions.single().alt(1, 1)!!.endpoints.single()
        assertNull(endpoint.classSpecific)
    }

    @Test
    fun `lock delay fields are read from the class-specific endpoint`() {
        val raw = Desc.blob(
            playbackFunction(),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
            Desc.csEndpoint1(0x00, lockDelayUnits = 1, lockDelay = 0x0123),
        )
        val cs = parseConfiguration(raw).functions.single().alt(1, 1)!!.endpoints.single().classSpecific!!
        assertEquals(1, cs.lockDelayUnits)
        assertEquals(0x0123, cs.lockDelay)
    }

    // ---- AS_GENERAL and Format Type (Table 4-19; Data Formats Table 2-1) ----

    @Test
    fun `AS_GENERAL carries terminal link delay and format tag`() {
        val function = parse(stream(1, terminalLink = 1))
        val alt = function.alt(1, 1)!!
        assertEquals(1, alt.terminalLink)
        assertEquals(AsGeneral.Uac1(terminalLink = 1, delay = 1, formatTag = 0x0001), alt.general)
    }

    @Test
    fun `discrete rates are returned as listed`() {
        val format = parse(stream(1, rates = listOf(44100, 48000, 96000))).alt(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates.Discrete(listOf(44100, 48000, 96000)), format.rates)
        assertEquals(FormatKind.TYPE_I, format.kind)
        assertEquals(2, format.channels)
        assertEquals(2, format.subslotBytes)
        assertEquals(16, format.bitResolution)
        assertFalse(format.rawData)
    }

    @Test
    fun `bSamFreqType 0 reads the continuous bounds verbatim`() {
        val raw = Desc.blob(
            playbackFunction(),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Continuous(50000, 176399),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val format = parseConfiguration(raw).functions.single().alt(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates.Continuous(50000, 176399), format.rates)
    }

    @Test
    fun `Type III shares the Type I layout`() {
        val raw = Desc.blob(
            playbackFunction(),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1, formatTag = 0x2000),
            Desc.format1Discrete(listOf(48000), formatType = 3),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val format = parseConfiguration(raw).functions.single().alt(1, 1)!!.format as AltFormat.Typed
        assertEquals(FormatKind.TYPE_III, format.kind)
        assertEquals(SampleRates.Discrete(listOf(48000)), format.rates)
    }

    // ---- ownership ----

    @Test
    fun `the header's baInterfaceNr list assigns a stream interface to its function`() {
        val raw = Desc.blob(
            Desc.acInterface(0), Desc.acHeader1(listOf(1)),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val config = parseConfiguration(raw)
        assertEquals(listOf(1), config.functions.single().streams.map { it.interfaceNumber })
        assertTrue(config.unsupported.isEmpty())
    }

    @Test
    fun `an AudioControl header naming another class release is reported unsupported`() {
        val header = Desc.acHeader1(listOf(1)).also { it[3] = 0x00; it[4] = 0x03 } // bcdADC 3.00
        val config = parseConfiguration(Desc.blob(Desc.acInterface(0), header))
        assertTrue(config.functions.isEmpty())
        assertEquals(listOf(UnsupportedInterface(0, UnsupportedCodes.ADC_VERSION)), config.unsupported)
    }

    @Test
    fun `a stream interface with no AudioControl interface is reported as an orphan`() {
        val raw = Desc.blob(Desc.asInterface(4, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)))
        val config = parseConfiguration(raw)
        assertNotNull(config.unsupported.singleOrNull { it.code == UnsupportedCodes.ORPHAN_STREAM_INTERFACE && it.interfaceNumber == 4 })
    }
}
