// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.support

/**
 * Byte builders for raw USB descriptors, one function per descriptor, each citing the table whose
 * field layout it follows. Nothing here reuses the library's own parser or constants: the layouts
 * are written out as numbers so a parser fault cannot hide behind a matching builder fault.
 *
 * Sources:
 * - USB Audio Class 2.0, release of April 2025: "UAC2 p.N" is the extracted text's `=== PAGE N ===` marker.
 * - USB Audio Class 1.0 (March 18, 1998) and USB Audio Data Formats 1.0: cited by table number.
 * - USB 2.0 §9.6 for the standard device, configuration, interface and endpoint descriptors.
 */
internal object Desc {

    // ---- helpers ----

    fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    fun le16(v: Int): IntArray = intArrayOf(v and 0xFF, (v shr 8) and 0xFF)

    fun le24(v: Int): IntArray = intArrayOf(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF)

    fun le32(v: Long): IntArray =
        intArrayOf((v and 0xFF).toInt(), ((v shr 8) and 0xFF).toInt(), ((v shr 16) and 0xFF).toInt(), ((v shr 24) and 0xFF).toInt())

    /** Concatenates descriptors into one blob. */
    fun blob(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { a, b -> a + b }

    private fun d(vararg v: Int): ByteArray = bytes(*v)

    private fun d(head: IntArray, vararg tail: IntArray): ByteArray =
        bytes(*tail.fold(head) { a, b -> a + b })

    // ---- standard descriptors (USB 2.0 §9.6) ----

    /** Device descriptor, 18 bytes (USB 2.0 Table 9-8). Audio is declared per interface (class 0). */
    fun device(bcdUsb: Int = 0x0200, vid: Int = 0x1234, pid: Int = 0x5678, bcdDevice: Int = 0x0100): ByteArray =
        d(
            intArrayOf(18, 0x01), le16(bcdUsb),
            intArrayOf(0x00, 0x00, 0x00, 64), le16(vid), le16(pid), le16(bcdDevice),
            intArrayOf(0, 0, 0, 1),
        )

    /** Configuration descriptor, 9 bytes (USB 2.0 Table 9-10). */
    fun configuration(totalLength: Int, numInterfaces: Int, value: Int = 1): ByteArray =
        d(intArrayOf(9, 0x02), le16(totalLength), intArrayOf(numInterfaces, value, 0, 0x80, 50))

    /**
     * Wraps [body] (interface descriptors onward) in a configuration descriptor whose
     * wTotalLength is exact, preceded by a device descriptor when [device] is given.
     */
    fun config(body: ByteArray, numInterfaces: Int = 2, device: ByteArray? = null): ByteArray =
        blob(device ?: ByteArray(0), configuration(9 + body.size, numInterfaces), body)

    /** Interface Association Descriptor, 8 bytes (USB IAD ECN Table 9-Z). */
    fun iad(firstInterface: Int, count: Int, protocol: Int): ByteArray =
        d(8, 0x0B, firstInterface, count, 0x01, 0x00, protocol, 0)

    /** Standard interface descriptor, 9 bytes (USB 2.0 Table 9-12; UAC1 Table 4-1, UAC2 Table 4-4/4-26). */
    fun iface(number: Int, alt: Int, numEndpoints: Int, subclass: Int, protocol: Int = 0, cls: Int = 0x01): ByteArray =
        d(9, 0x04, number, alt, numEndpoints, cls, subclass, protocol, 0)

    fun acInterface(number: Int, protocol: Int = 0): ByteArray = iface(number, 0, 0, 0x01, protocol)

    fun asInterface(number: Int, alt: Int, numEndpoints: Int, protocol: Int = 0): ByteArray =
        iface(number, alt, numEndpoints, 0x02, protocol)

    /** Standard endpoint, 7 bytes (USB 2.0 Table 9-13; UAC2 Tables 4-33 and 4-35, UAC2 p.85 and p.87). */
    fun endpoint7(address: Int, bmAttributes: Int, maxPacket: Int, interval: Int): ByteArray =
        d(intArrayOf(7, 0x05, address, bmAttributes), le16(maxPacket), intArrayOf(interval))

    /**
     * Audio endpoint, 9 bytes: the standard endpoint plus bRefresh and bSynchAddress
     * (UAC1 Table 4-20 and Table 4-22 for the data and the synch endpoint).
     */
    fun endpoint9(address: Int, bmAttributes: Int, maxPacket: Int, interval: Int, refresh: Int = 0, synchAddress: Int = 0): ByteArray =
        d(intArrayOf(9, 0x05, address, bmAttributes), le16(maxPacket), intArrayOf(interval, refresh, synchAddress))

    // ---- endpoint attribute shorthands (bmAttributes: D1..0 transfer, D3..2 sync, D5..4 usage) ----

    const val ISO_ASYNC_DATA = 0x05
    const val ISO_ADAPTIVE_DATA = 0x09
    const val ISO_SYNC_DATA = 0x0D
    const val ISO_NOSYNC_DATA = 0x01

    /** Isochronous, sync type 00, usage 01: the UAC2 feedback endpoint (UAC2 Table 4-35, p.88). */
    const val ISO_FEEDBACK = 0x11

    /** Isochronous, asynchronous, usage 10: implicit feedback data endpoint (UAC2 Table 4-33, p.85). */
    const val ISO_ASYNC_IMPLICIT = 0x25

    // ---- class-specific endpoint ----

    /** UAC1 CS_ENDPOINT EP_GENERAL, 7 bytes (UAC1 Table 4-21): D0 sampling freq, D1 pitch, D7 MaxPacketsOnly. */
    fun csEndpoint1(bmAttributes: Int, lockDelayUnits: Int = 0, lockDelay: Int = 0): ByteArray =
        d(intArrayOf(7, 0x25, 0x01, bmAttributes, lockDelayUnits), le16(lockDelay))

    /** UAC2 CS_ENDPOINT EP_GENERAL, 8 bytes (UAC2 Table 4-34, p.86-87): bmAttributes D7, bmControls bit pairs. */
    fun csEndpoint2(bmAttributes: Int = 0, bmControls: Int = 0, lockDelayUnits: Int = 0, lockDelay: Int = 0): ByteArray =
        d(intArrayOf(8, 0x25, 0x01, bmAttributes, bmControls, lockDelayUnits), le16(lockDelay))

    // ---- AudioControl, UAC1 ----

    /** UAC1 header, 8+n bytes (UAC1 Table 4-2). */
    fun acHeader1(streamInterfaces: List<Int>): ByteArray {
        val len = 8 + streamInterfaces.size
        return d(intArrayOf(len, 0x24, 0x01), le16(0x0100), le16(len), intArrayOf(streamInterfaces.size), streamInterfaces.toIntArray())
    }

    /** UAC1 Input Terminal, 12 bytes (UAC1 Table 4-3): wTerminalType bytes 4-5, bAssocTerminal 6, bNrChannels 7. */
    fun inputTerminal1(id: Int, type: Int = 0x0101, assoc: Int = 0, channels: Int = 2): ByteArray =
        d(intArrayOf(12, 0x24, 0x02, id), le16(type), intArrayOf(assoc, channels), le16(0x0003), intArrayOf(0, 0))

    /** UAC1 Output Terminal, 9 bytes (UAC1 Table 4-4): wTerminalType bytes 4-5, bAssocTerminal 6, bSourceID 7. */
    fun outputTerminal1(id: Int, type: Int, source: Int, assoc: Int = 0): ByteArray =
        d(intArrayOf(9, 0x24, 0x03, id), le16(type), intArrayOf(assoc, source, 0))

    /**
     * UAC1 Feature Unit, 7+(ch+1)*n bytes (UAC1 Table 4-7): bControlSize at byte 5, one n-byte
     * little-endian bitmap per channel from byte 6 (index 0 = master), iFeature last.
     * [perChannel] holds each channel's bitmap as an integer (D0 mute, D1 volume, ...).
     */
    fun featureUnit1(id: Int, source: Int, controlSize: Int, perChannel: List<Long>): ByteArray {
        val len = 7 + perChannel.size * controlSize
        val body = perChannel.flatMap { v -> (0 until controlSize).map { i -> ((v shr (8 * i)) and 0xFF).toInt() } }
        return d(intArrayOf(len, 0x24, 0x06, id, source, controlSize), body.toIntArray(), intArrayOf(0))
    }

    /** UAC1 Selector Unit, 6+p bytes (UAC1 Table 4-6): bNrInPins at byte 4, baSourceID from byte 5. */
    fun selectorUnit1(id: Int, sources: List<Int>): ByteArray =
        d(intArrayOf(6 + sources.size, 0x24, 0x05, id, sources.size), sources.toIntArray(), intArrayOf(0))

    // ---- AudioControl, UAC2 ----

    /** UAC2 header, 9 bytes (UAC2 Table 4-5, p.48): bcdADC 3-4, bCategory 5, wTotalLength 6-7, bmControls 8. */
    fun acHeader2(category: Int = 0x01): ByteArray =
        d(intArrayOf(9, 0x24, 0x01), le16(0x0200), intArrayOf(category), le16(0), intArrayOf(0))

    /** UAC2 Clock Source, 8 bytes (UAC2 Table 4-6, p.49): bmAttributes D1..0 type, D2 SOF sync; bmControls bit pairs. */
    fun clockSource(id: Int, bmAttributes: Int, bmControls: Int, assocTerminal: Int = 0): ByteArray =
        d(8, 0x24, 0x0A, id, bmAttributes, bmControls, assocTerminal, 0)

    /** UAC2 Clock Selector, 7+p bytes (UAC2 Table 4-7, p.50): bNrInPins 4, baCSourceID from 5, bmControls after them. */
    fun clockSelector(id: Int, sources: List<Int>, bmControls: Int): ByteArray =
        d(intArrayOf(7 + sources.size, 0x24, 0x0B, id, sources.size), sources.toIntArray(), intArrayOf(bmControls, 0))

    /** UAC2 Clock Multiplier, 7 bytes (UAC2 Table 4-8, p.51): bCSourceID 4, bmControls 5 (D1..0 numerator, D3..2 denominator). */
    fun clockMultiplier(id: Int, source: Int, bmControls: Int): ByteArray =
        d(7, 0x24, 0x0C, id, source, bmControls, 0)

    /** UAC2 Input Terminal, 17 bytes (UAC2 Table 4-9, p.52): bAssocTerminal 6, bCSourceID 7, bNrChannels 8. */
    fun inputTerminal2(id: Int, clock: Int, type: Int = 0x0101, assoc: Int = 0, channels: Int = 2): ByteArray =
        d(intArrayOf(17, 0x24, 0x02, id), le16(type), intArrayOf(assoc, clock, channels), le32(0x3), intArrayOf(0), le16(0), intArrayOf(0))

    /** UAC2 Output Terminal, 12 bytes (UAC2 Table 4-10, p.54): bAssocTerminal 6, bSourceID 7, bCSourceID 8. */
    fun outputTerminal2(id: Int, type: Int, source: Int, clock: Int, assoc: Int = 0): ByteArray =
        d(intArrayOf(12, 0x24, 0x03, id), le16(type), intArrayOf(assoc, source, clock), le16(0), intArrayOf(0))

    /**
     * UAC2 Feature Unit, 6+(ch+1)*4 bytes (UAC2 Table 4-13, p.59): bSourceID 4, then one 4-byte
     * little-endian bmaControls per channel from byte 5 (index 0 = master); D1..0 Mute, D3..2 Volume.
     */
    fun featureUnit2(id: Int, source: Int, perChannel: List<Long>): ByteArray {
        val len = 6 + perChannel.size * 4
        return d(intArrayOf(len, 0x24, 0x06, id, source), perChannel.flatMap { le32(it).toList() }.toIntArray(), intArrayOf(0))
    }

    /** Bit-pair helper for UAC2 bmaControls: [pair] (0b01 read-only, 0b11 programmable) at control position [index] (0 = mute). */
    fun pair(index: Int, pair: Int): Long = pair.toLong() shl (2 * index)

    // ---- AudioStreaming ----

    /** UAC1 AS_GENERAL, 7 bytes (UAC1 Table 4-19): bTerminalLink 3, bDelay 4, wFormatTag 5-6. */
    fun asGeneral1(terminalLink: Int, formatTag: Int = 0x0001, delay: Int = 1): ByteArray =
        d(intArrayOf(7, 0x24, 0x01, terminalLink, delay), le16(formatTag))

    /**
     * UAC2 AS_GENERAL, 16 bytes (UAC2 Table 4-27, p.76): bTerminalLink 3, bmControls 4, bFormatType 5,
     * bmFormats 6-9, bNrChannels 10, bmChannelConfig 11-14, iChannelNames 15. Bit 31 of bmFormats is raw data.
     */
    fun asGeneral2(terminalLink: Int, bmFormats: Long = 0x1, channels: Int = 2, formatType: Int = 1): ByteArray =
        d(intArrayOf(16, 0x24, 0x01, terminalLink, 0, formatType), le32(bmFormats), intArrayOf(channels), le32(0x3), intArrayOf(0))

    /** UAC1 Format Type I or III with discrete rates (`uac_format_type_i_discrete_descriptor`, audio.h lines 525-536; format.c lines 207-262): 8+3n bytes. */
    fun format1Discrete(rates: List<Int>, formatType: Int = 1, channels: Int = 2, subframe: Int = 2, bits: Int = 16): ByteArray =
        d(
            intArrayOf(8 + 3 * rates.size, 0x24, 0x02, formatType, channels, subframe, bits, rates.size),
            rates.flatMap { le24(it).toList() }.toIntArray(),
        )

    /** UAC1 Format Type I with a continuous range (`uac_format_type_i_continuous_descriptor`, audio.h lines 510-523; format.c lines 207-262): bSamFreqType 0, 14 bytes. */
    fun format1Continuous(minHz: Int, maxHz: Int, channels: Int = 2, subframe: Int = 2, bits: Int = 16, formatType: Int = 1): ByteArray =
        d(intArrayOf(14, 0x24, 0x02, formatType, channels, subframe, bits, 0), le24(minHz), le24(maxHz))

    /** UAC1 Format Type II (a type the library reports and does not read; 9+3n bytes): wMaxBitRate, wSamplesPerFrame, bSamFreqType, one rate. */
    fun format1TypeII(): ByteArray =
        d(intArrayOf(12, 0x24, 0x02, 2), le16(448), le16(1536), intArrayOf(1), le24(48000))

    /** UAC2 Format Type I or III, 6 bytes: bFormatType 3, bSubslotSize 4, bBitResolution 5. */
    fun format2(subslot: Int, bits: Int, formatType: Int = 1): ByteArray =
        d(6, 0x24, 0x02, formatType, subslot, bits)

    /** UAC2 Format Type II, 8 bytes: wMaxBitRate, wSlotsPerFrame. */
    fun format2TypeII(): ByteArray = d(intArrayOf(8, 0x24, 0x02, 2), le16(448), le16(1536))

    /** UAC2 Format Type IV, 4 bytes: bFormatType only. */
    fun format2TypeIV(): ByteArray = d(4, 0x24, 0x02, 4)
}
