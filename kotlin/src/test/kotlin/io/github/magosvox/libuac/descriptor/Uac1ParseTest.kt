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

    private fun parse(vararg streams: ByteArray) = parseConfiguration(playbackFunction(*streams)).function!!

    @Test
    fun `device and configuration descriptors before the interfaces are read`() {
        val body = playbackFunction(stream(1))
        val raw = Desc.config(body, device = Desc.device(bcdUsb = 0x0110, vid = 0x1234, pid = 0xABCD, bcdDevice = 0x0102))
        val config = parseConfiguration(raw)
        assertEquals(DeviceIdentity(bcdUsb = 0x0110, vendorId = 0x1234, productId = 0xABCD, bcdDevice = 0x0102), config.device)
        val function = config.function!!
        assertEquals(UacVersion.UAC1, function.version)
        assertEquals(0x0100, function.bcdAdc)
        assertEquals(0, function.controlInterface)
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
        val alt = parse(stream(1, csAttributes = 0x01)).altOf(1, 1)!!
        assertTrue(alt.endpoints.single().classSpecific!!.samplingFrequencyControl)
    }

    @Test
    fun `D0 clear reads no sampling frequency control`() {
        val alt = parse(stream(1, csAttributes = 0x00)).altOf(1, 1)!!
        assertFalse(alt.endpoints.single().classSpecific!!.samplingFrequencyControl)
    }

    @Test
    fun `D0 and D7 together read as sampling control and MaxPacketsOnly`() {
        val cs = parse(stream(1, csAttributes = 0x81)).altOf(1, 1)!!.endpoints.single().classSpecific!!
        assertTrue(cs.samplingFrequencyControl)
        assertTrue(cs.maxPacketsOnly)
        assertEquals(ControlPresence.ABSENT, cs.pitchControl)
    }

    @Test
    fun `D1 reads the pitch control as present`() {
        val cs = parse(stream(1, csAttributes = 0x03)).altOf(1, 1)!!.endpoints.single().classSpecific!!
        assertEquals(ControlPresence.PRESENT, cs.pitchControl)
        assertTrue(cs.samplingFrequencyControl)
    }

    @Test
    fun `each alt carries its own endpoint control bits`() {
        val function = parse(stream(1, csAttributes = 0x01), stream(2, csAttributes = 0x00))
        assertTrue(function.altOf(1, 1)!!.endpoints.single().classSpecific!!.samplingFrequencyControl)
        assertFalse(function.altOf(1, 2)!!.endpoints.single().classSpecific!!.samplingFrequencyControl)
    }

    @Test
    fun `an endpoint without a class-specific descriptor has none`() {
        val raw = Desc.blob(
            playbackFunction(),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val endpoint = parseConfiguration(raw).function!!.altOf(1, 1)!!.endpoints.single()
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
        val cs = parseConfiguration(raw).function!!.altOf(1, 1)!!.endpoints.single().classSpecific!!
        assertEquals(1, cs.lockDelayUnits)
        assertEquals(0x0123, cs.lockDelay)
    }

    // ---- AS_GENERAL and Format Type (Table 4-19; Data Formats Table 2-1) ----

    @Test
    fun `AS_GENERAL carries terminal link delay and format tag`() {
        val function = parse(stream(1, terminalLink = 1))
        val alt = function.altOf(1, 1)!!
        assertEquals(1, alt.terminalLink)
        assertEquals(AsGeneral.Uac1(terminalLink = 1, delay = 1, formatTag = 0x0001), alt.general)
    }

    @Test
    fun `discrete rates are returned as listed`() {
        val format = parse(stream(1, rates = listOf(44100, 48000, 96000))).altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates(listOf(44100, 48000, 96000), null), format.rates)
        assertEquals(1, format.formatType)
        assertFalse(format.channelsAssumed)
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
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates(emptyList(), 50000..176399), format.rates)
    }

    @Test
    fun `Type III shares the Type I layout`() {
        val raw = Desc.blob(
            playbackFunction(),
            Desc.asInterface(1, 1, 1), Desc.asGeneral1(1, formatTag = 0x2000),
            Desc.format1Discrete(listOf(48000), formatType = 3),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(3, format.formatType)
        assertEquals(SampleRates(listOf(48000), null), format.rates)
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
        assertEquals(listOf(1), config.function!!.streams.map { it.interfaceNumber })
    }

    @Test
    fun `a release below 2_00 is UAC1 and 2_00 or more is UAC2`() {
        // reference: DescriptorScanner.kt:888,1388, UAC2 iff bcdADC >= 0x0200
        for ((bcd, version) in listOf(0x0000 to UacVersion.UAC1, 0x0100 to UacVersion.UAC1, 0x01FF to UacVersion.UAC1, 0x0200 to UacVersion.UAC2, 0x0210 to UacVersion.UAC2, 0x0300 to UacVersion.UAC2)) {
            val header = Desc.acHeader1(listOf(1)).also { it[3] = (bcd and 0xFF).toByte(); it[4] = (bcd shr 8).toByte() }
            val function = parseConfiguration(Desc.blob(Desc.acInterface(0), header)).function!!
            assertEquals("bcdADC $bcd", version, function.version)
            assertEquals(bcd, function.bcdAdc)
        }
    }

    @Test
    fun `an AudioControl interface with no header is UAC1`() {
        val function = parseConfiguration(Desc.blob(Desc.acInterface(0))).function!!
        assertEquals(UacVersion.UAC1, function.version)
        assertEquals(0, function.bcdAdc)
    }

    @Test
    fun `a stream interface with no AudioControl interface is parsed, not rejected`() {
        val raw = Desc.blob(
            Desc.asInterface(4, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val function = parseConfiguration(raw).function!!
        assertEquals(-1, function.controlInterface)
        assertEquals(UacVersion.UAC1, function.version)
        val alt = function.altOf(4, 1)!!
        assertEquals(1, alt.terminalLink)
        assertEquals(SampleRates(listOf(48_000), null), (alt.format as AltFormat.Typed).rates)
    }

    // ---- AS_GENERAL and Format Type read as the reference scanner reads them ----

    @Test
    fun `a UAC1 AS_GENERAL of 4 bytes still gives the terminal link`() {
        // reference: DescriptorScanner.kt:1005-1009, terminalLink at length >= 4
        val general = Desc.asGeneral1(7).copyOf(4).also { it[0] = 4 }
        val raw = Desc.blob(playbackFunction(), Desc.asInterface(1, 1, 1), general, Desc.format1Discrete(listOf(48000)), Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        val alt = parseConfiguration(raw).function!!.altOf(1, 1)!!
        assertEquals(7, alt.terminalLink)
        assertTrue(alt.format is AltFormat.Typed)
    }

    @Test
    fun `a rate list longer than its descriptor keeps the leading complete rates`() {
        // reference: DescriptorScanner.kt:1074-1086
        val full = Desc.format1Discrete(listOf(44100, 48000, 96000))
        val cut = full.copyOf(full.size - 3).also { it[0] = (full.size - 3).toByte() }
        val raw = Desc.blob(playbackFunction(), Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), cut, Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates(listOf(44100, 48000), null), format.rates)
    }

    @Test
    fun `a continuous range shorter than 14 bytes is no rate list at all`() {
        val full = Desc.format1Continuous(8000, 96000)
        val cut = full.copyOf(12).also { it[0] = 12 }
        val raw = Desc.blob(playbackFunction(), Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), cut, Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1))
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format
        assertFalse(format is AltFormat.Typed && format.rates?.continuous != null)
    }

    @Test
    fun `a Type II format byte layout is read with the Type I layout and keeps its type`() {
        val raw = Desc.blob(
            playbackFunction(), Desc.asInterface(1, 1, 1), Desc.asGeneral1(1, formatTag = 0x1002),
            Desc.format1Discrete(listOf(48000), formatType = 2),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(2, format.formatType)
        assertEquals(2, format.channels)
        assertEquals(2, format.subslotBytes)
        assertEquals(SampleRates(listOf(48000), null), format.rates)
        assertFalse(format.rawData)
    }

    // ---- CS_ENDPOINT: the last one in the alt, anywhere (reference DescriptorScanner.kt:756-783) ----

    private fun samplingControlOf(vararg parts: ByteArray): Boolean? =
        parseConfiguration(Desc.blob(playbackFunction(), Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(listOf(48000)), *parts))
            .function!!.altOf(1, 1)!!.endpoints.single().classSpecific?.samplingFrequencyControl

    private val endpoint = Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1)

    @Test
    fun `the last CS_ENDPOINT of the alt decides D0, after the endpoint`() {
        assertEquals(false, samplingControlOf(endpoint, Desc.csEndpoint1(0x01), Desc.csEndpoint1(0x00)))
        assertEquals(true, samplingControlOf(endpoint, Desc.csEndpoint1(0x00), Desc.csEndpoint1(0x01)))
    }

    @Test
    fun `a CS_ENDPOINT before the endpoint counts too`() {
        assertEquals(true, samplingControlOf(Desc.csEndpoint1(0x01), endpoint))
        assertEquals(false, samplingControlOf(Desc.csEndpoint1(0x01), endpoint, Desc.csEndpoint1(0x00)))
    }

    @Test
    fun `a CS_ENDPOINT shorter than 4 bytes is not read`() {
        val short = Desc.csEndpoint1(0x01).copyOf(3).also { it[0] = 3 }
        assertEquals(null, samplingControlOf(endpoint, short))
        assertEquals(true, samplingControlOf(endpoint, Desc.csEndpoint1(0x01), short))
    }

    @Test
    fun `a discrete rate outside 8000 to 6000000 Hz is dropped from the list`() {
        // reference: UsbIsoMath.kt:188, the rate admission band
        val raw = Desc.blob(
            playbackFunction(), Desc.asInterface(1, 1, 1), Desc.asGeneral1(1),
            Desc.format1Discrete(listOf(4_000, 7_999, 8_000, 48_000, 6_000_000, 6_000_001)),
            Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, 200, 1),
        )
        val format = parseConfiguration(raw).function!!.altOf(1, 1)!!.format as AltFormat.Typed
        assertEquals(SampleRates(listOf(8_000, 48_000, 6_000_000), null), format.rates)
    }
}
