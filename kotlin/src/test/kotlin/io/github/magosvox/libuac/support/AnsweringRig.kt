// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.support

/**
 * Whole-device descriptor builders for duplex functions: an AudioControl interface, one playback
 * interface and any number of capture interfaces, optionally under an Interface Association
 * Descriptor. Each group is raw bytes; [config] wraps groups in a configuration descriptor with an
 * exact wTotalLength and [device] puts a device descriptor in front of one or more configurations.
 */
internal object AnsweringRig {

    /** One isochronous endpoint: [wMaxPacketSize] is the raw field, transaction bits included. */
    class Ep(val address: Int, val attributes: Int, val wMaxPacketSize: Int, val interval: Int)

    /** Isochronous IN, asynchronous, usage 0 (an ordinary data endpoint). */
    const val ISO_ASYNC_DATA_IN = 0x05

    /** Isochronous IN, asynchronous, usage 2 (implicit feedback data). */
    const val ISO_ASYNC_IMPLICIT_IN = 0x25

    /** Isochronous IN, adaptive, usage 2: not a partner, since the sync type is not asynchronous. */
    const val ISO_ADAPTIVE_IMPLICIT_IN = 0x29

    val out1 = Ep(0x01, Desc.ISO_ASYNC_DATA, 400, 1)
    val in81 = Ep(0x81, ISO_ASYNC_IMPLICIT_IN, 400, 1)

    fun p(vararg v: Int): ByteArray = Desc.bytes(*v)

    /** An Interface Association Descriptor with an explicit function class (1 is audio). */
    fun iad(first: Int, count: Int, functionClass: Int = 1): ByteArray = p(8, 0x0B, first, count, functionClass, 0, 0x20, 0)

    /** A UAC2 AudioControl interface: header, clock source 1, USB-streaming terminals 42 to 20 and 41 to 22. */
    fun ac2(num: Int): ByteArray = Desc.blob(
        Desc.acInterface(num, 0x20), Desc.acHeader2(),
        Desc.clockSource(1, 0x03, 0x07),
        Desc.inputTerminal2(42, clock = 1, type = 0x0101, channels = 4),
        Desc.outputTerminal2(20, 0x0301, source = 42, clock = 1),
        Desc.inputTerminal2(41, clock = 1, type = 0x0201, channels = 4),
        Desc.outputTerminal2(22, 0x0101, source = 41, clock = 1),
    )

    /** A UAC1 AudioControl interface: header and one terminal pair. */
    fun ac1(num: Int): ByteArray = Desc.blob(
        Desc.acInterface(num), Desc.acHeader1(listOf(1)),
        Desc.inputTerminal1(1), Desc.outputTerminal1(2, 0x0301, source = 1),
    )

    /** The zero-bandwidth alt 0 of a streaming interface. */
    fun zeroAlt(iface: Int, uac2: Boolean = true): ByteArray = Desc.asInterface(iface, 0, 0, if (uac2) 0x20 else 0)

    /** A streaming alt carrying [eps], each followed by its class-specific endpoint descriptor. */
    fun streamAlt(
        iface: Int, alt: Int, link: Int, eps: List<Ep>,
        uac2: Boolean = true, channels: Int = 2, subslot: Int = 4, bits: Int = 24,
        formatType: Int = 1, withGeneral: Boolean = true,
    ): ByteArray {
        val parts = mutableListOf<ByteArray>()
        if (uac2) {
            parts += Desc.asInterface(iface, alt, eps.size, 0x20)
            if (withGeneral) parts += Desc.asGeneral2(link, bmFormats = 0x1, channels = channels)
            parts += Desc.format2(subslot, bits, formatType)
            for (ep in eps) {
                parts += Desc.endpoint7(ep.address, ep.attributes, ep.wMaxPacketSize, ep.interval)
                parts += Desc.csEndpoint2()
            }
        } else {
            parts += Desc.asInterface(iface, alt, eps.size)
            parts += Desc.asGeneral1(link)
            parts += Desc.format1Discrete(listOf(44_100), channels = channels, subframe = subslot, bits = bits)
            for (ep in eps) {
                parts += Desc.endpoint9(ep.address, ep.attributes, ep.wMaxPacketSize, ep.interval)
                parts += Desc.csEndpoint1(0x01)
            }
        }
        return Desc.blob(*parts.toTypedArray())
    }

    /**
     * One audio function: [iad] (optional) over the interfaces; the AudioControl interface [ac];
     * the playback interface [play] alt 1 (OUT [out] plus [feedback]); and one capture interface
     * per entry of [captures] (interface number to its IN endpoint), each with a zero alt and an
     * alt 1 of four channels.
     */
    fun function(
        ac: Int = 0, play: Int = 1, out: Ep = out1,
        feedback: Ep? = null, captures: List<Pair<Int, Ep>> = emptyList(),
        withIad: Boolean = true, uac2: Boolean = true,
    ): ByteArray {
        val ifaces = listOf(ac, play) + captures.map { it.first }
        val first = ifaces.min()
        val count = ifaces.max() - first + 1
        val parts = mutableListOf<ByteArray>()
        if (withIad) parts += iad(first, count)
        parts += if (uac2) ac2(ac) else ac1(ac)
        parts += zeroAlt(play, uac2)
        parts += streamAlt(play, 1, 42, listOfNotNull(out, feedback), uac2)
        for ((num, ep) in captures) {
            parts += zeroAlt(num, uac2)
            parts += streamAlt(num, 1, 22, listOf(ep), uac2, channels = 4)
        }
        return Desc.blob(*parts.toTypedArray())
    }

    /** Wraps [groups] in a configuration descriptor numbered [value] with an exact wTotalLength. */
    fun config(value: Int, vararg groups: ByteArray): ByteArray {
        val body = Desc.blob(*groups)
        return Desc.blob(Desc.configuration(9 + body.size, interfaceCount(body), value), body)
    }

    /** The distinct interface numbers of the standard interface descriptors in [body]. */
    private fun interfaceCount(body: ByteArray): Int {
        val seen = mutableSetOf<Int>()
        var at = 0
        while (at + 1 < body.size) {
            val length = body[at].toInt() and 0xFF
            if (length < 2) break
            if ((body[at + 1].toInt() and 0xFF) == 0x04 && length >= 9) seen += body[at + 2].toInt() and 0xFF
            at += length
        }
        return seen.size
    }

    /** A device descriptor (bcdUSB 2.00) followed by each configuration. */
    fun device(configs: List<ByteArray>): ByteArray = Desc.blob(Desc.device(), *configs.toTypedArray())

    fun device(vararg groups: ByteArray): ByteArray = device(listOf(config(1, *groups)))
}
