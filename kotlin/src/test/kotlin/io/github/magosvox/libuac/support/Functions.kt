// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.support

import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.UacConfiguration
import io.github.magosvox.libuac.descriptor.parseConfiguration

/** Whole-function descriptor sets used by the path-level tests. */
internal object Functions {
    const val CLOCK_A = 10
    const val CLOCK_B = 11
    const val SELECTOR = 12

    /**
     * A UAC2 function: clocks 10 and 11 (internal programmable, frequency host-programmable, validity
     * read-only), optionally a selector 12 over [10, 11] feeding Input Terminal 1, a Feature Unit 2,
     * an Output Terminal 3 and one playback stream, interface 1: alt 0 idle, alt 1 asynchronous with a
     * feedback endpoint (UAC2 Tables 4-26, 4-27, 4-33, 4-34, 4-35).
     */
    fun uac2(selector: Boolean = true, selectorProgrammable: Boolean = true, maxPacket: Int = 392, rawData: Boolean = false, feedbackInterval: Int = 4, dataInterval: Int = 1, feedbackMaxPacket: Int = 4, dataAltSetting: Int = 1, feedback: Boolean = true): ByteArray {
        val terminalClock = if (selector) SELECTOR else CLOCK_A
        return Desc.blob(
            Desc.iad(0, 2, 0x20), Desc.acInterface(0, 0x20), Desc.acHeader2(),
            Desc.clockSource(CLOCK_A, 0x03, 0x07), Desc.clockSource(CLOCK_B, 0x03, 0x07),
            if (selector) Desc.clockSelector(SELECTOR, listOf(CLOCK_A, CLOCK_B), if (selectorProgrammable) 0x03 else 0x01) else ByteArray(0),
            Desc.inputTerminal2(1, clock = terminalClock),
            Desc.featureUnit2(2, 1, listOf(Desc.pair(1, 3), 0, 0)),
            Desc.outputTerminal2(3, 0x0301, source = 2, clock = terminalClock),
            Desc.asInterface(1, 0, 0, 0x20),
            Desc.asInterface(1, dataAltSetting, if (feedback) 2 else 1, 0x20),
            Desc.asGeneral2(1, bmFormats = if (rawData) 0x8000_0000L else 0x1L),
            Desc.format2(4, 24),
            Desc.endpoint7(0x01, Desc.ISO_ASYNC_DATA, maxPacket, dataInterval), Desc.csEndpoint2(),
            *(if (feedback) arrayOf(Desc.endpoint7(0x81, Desc.ISO_FEEDBACK, feedbackMaxPacket, feedbackInterval)) else emptyArray()),
        )
    }

    /** A UAC1 function with one playback stream (interface 1, alt 1: 44.1 and 48 kHz, 2 channels, 2-byte subslots, adaptive). */
    fun uac1(samplingControl: Boolean, maxPacket: Int = 200, rates: List<Int> = listOf(44100, 48000), subframe: Int = 2, bits: Int = 16, channels: Int = 2): ByteArray = Desc.blob(
        Desc.acInterface(0), Desc.acHeader1(listOf(1)),
        Desc.inputTerminal1(1), Desc.featureUnit1(2, 1, 1, listOf(0x03, 0x02, 0x02)), Desc.outputTerminal1(3, 0x0301, 2),
        Desc.asInterface(1, 0, 0),
        Desc.asInterface(1, 1, 1), Desc.asGeneral1(1), Desc.format1Discrete(rates, channels = channels, subframe = subframe, bits = bits),
        Desc.endpoint9(0x01, Desc.ISO_ADAPTIVE_DATA, maxPacket, 1),
        Desc.csEndpoint1(if (samplingControl) 0x01 else 0x00),
    )

    fun parse(raw: ByteArray): AudioFunction = parseConfiguration(raw).function!!

    /** The bytes behind a device descriptor that claims [bcdUsb]. */
    fun configuration(raw: ByteArray, bcdUsb: Int = 0x0200): UacConfiguration = parseConfiguration(Desc.blob(Desc.device(bcdUsb), raw))
}

/**
 * A scripted UAC2 device behind the Audio Control interface: clock selector 12, rate control on
 * every clock, RANGE, validity. Anything the script does not name stalls.
 */
internal class Uac2Device(
    var activePin: Int = 1,
    /** The sub-ranges a RANGE request returns (min, max, res); null stalls. */
    var ranges: List<Triple<Long, Long, Long>>? = listOf(Triple(44_100L, 192_000L, 0L)),
    /** Answers to successive GET_CUR of the rate, the last repeating; null is a stall. */
    var readbacks: List<Int?> = listOf(48_000),
    var setRateResult: Int? = null,
    var valid: Int? = 1,
    var selectorWriteResult: Int? = null,
) {
    val rateWrites = mutableListOf<Pair<Int, Int>>()
    val rateReads = mutableListOf<Int>()
    val selectorWrites = mutableListOf<Int>()
    private var readStep = 0

    private fun le(v: Long) = intArrayOf((v and 0xFF).toInt(), ((v shr 8) and 0xFF).toInt(), ((v shr 16) and 0xFF).toInt(), ((v shr 24) and 0xFF).toInt())

    fun respond(t: Transfer, buffer: ByteArray?): Int {
        val entity = t.index shr 8
        return when {
            t.requestType == 0xA1 && t.request == 0x02 && t.value == 0x0100 -> {
                val r = ranges ?: return -1
                var block = intArrayOf(r.size and 0xFF, 0)
                for ((min, max, res) in r) block += le(min) + le(max) + le(res)
                reply(buffer, *block.copyOf(minOf(block.size, t.length)))
            }
            t.requestType == 0xA1 && t.request == 0x01 && t.value == 0x0100 && entity == Functions.SELECTOR -> reply(buffer, activePin)
            t.requestType == 0xA1 && t.request == 0x01 && t.value == 0x0100 -> {
                rateReads += entity
                val v = readbacks.getOrElse(readStep) { readbacks.last() }
                readStep++
                if (v == null) -1 else reply(buffer, *le(v.toLong()))
            }
            t.requestType == 0x21 && t.value == 0x0100 && entity == Functions.SELECTOR -> {
                selectorWrites += t.data[0]
                val result = selectorWriteResult ?: t.length
                if (result >= 0) activePin = t.data[0]
                result
            }
            t.requestType == 0x21 && t.value == 0x0100 -> {
                rateWrites += entity to (t.data[0] or (t.data[1] shl 8) or (t.data[2] shl 16) or (t.data[3] shl 24))
                setRateResult ?: t.length
            }
            t.requestType == 0xA1 && t.request == 0x01 && t.value == 0x0200 -> {
                val v = valid ?: return -1
                buffer!![0] = v.toByte()
                1
            }
            else -> -1
        }
    }

    fun port(): FakePort = FakePort(responder = ::respond)
}
