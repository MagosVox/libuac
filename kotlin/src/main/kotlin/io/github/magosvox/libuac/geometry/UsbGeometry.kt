// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.geometry

/**
 * The bus speed the device enumerated at. The host API supplies it; the library never infers it
 * from descriptors. SuperSpeed is not supported: its endpoint companion descriptor is not parsed.
 */
public enum class UsbSpeed {
    FULL,
    HIGH,
}

/**
 * How an isochronous audio endpoint is serviced on the bus: how often a packet is due, and how
 * many bytes one service interval can carry.
 *
 * The rules follow the Linux `snd-usb-audio` driver at tag v7.3-rc7:
 * - the data interval (`datainterval`) comes from `sound/usb/helper.c` lines 107-122: at high
 *   speed a `bInterval` of 1 to 4 gives `bInterval - 1`; every other case gives 0;
 * - packets per second is `1000 >> datainterval` at full speed and `8000 >> datainterval` at high
 *   speed (`sound/usb/endpoint.c` lines 1381-1386);
 * - the bytes one service interval can carry come from `usb_endpoint_max_periodic_payload()` in
 *   `drivers/usb/core/usb.c` lines 1126-1145 (payload bits 10:0 times the transaction count in bits
 *   12:11 plus one). Release v7.3-rc7 applies the transaction count at every speed below
 *   SuperSpeed; v6.12 decoded it at high speed only (`sound/usb/stream.c` lines 698-700). This
 *   library applies it only at [UsbSpeed.HIGH], the only speed at which bits 12:11 carry meaning
 *   (USB 2.0 §9.6.6, Table 9-13), so a full-speed descriptor with stray high bits is not read as
 *   extra bandwidth.
 *
 * [wMaxPacketSizeRaw] is decoded here and nowhere else; pass the raw descriptor value.
 */
public data class UsbGeometry(
    public val speed: UsbSpeed,
    public val bInterval: Int,
    public val wMaxPacketSizeRaw: Int,
    /** The power of two by which the base service rate (1000 or 8000 per second) is divided. */
    public val datainterval: Int,
    /** How many packets per second the endpoint is serviced at. */
    public val packetRateHz: Int,
    /** The largest payload one transaction can carry: wMaxPacketSize bits 10:0. */
    public val payloadBytes: Int,
    /** Transactions per service interval: 1, or 1 plus bits 12:11 at high speed. */
    public val transactionsPerInterval: Int,
) {
    /** The most bytes one service interval can carry. */
    public val bytesPerInterval: Int get() = payloadBytes * transactionsPerInterval

    /**
     * The smaller packet size, in bytes, for [rateHz] samples per second of [frameBytes]-byte
     * frames: every packet carries at least this many bytes (`sound/usb/endpoint.c` line 1390).
     */
    public fun floorPacketBytes(rateHz: Int, frameBytes: Int): Int {
        require(rateHz > 0 && frameBytes > 0) { "rateHz and frameBytes must be positive" }
        return (rateHz / packetRateHz) * frameBytes
    }

    /**
     * The larger packet size, in bytes: some packets carry one frame more than the floor when
     * the rate does not divide evenly by [packetRateHz] (`sound/usb/endpoint.c` line 1391).
     */
    public fun ceilPacketBytes(rateHz: Int, frameBytes: Int): Int {
        require(rateHz > 0 && frameBytes > 0) { "rateHz and frameBytes must be positive" }
        return ((rateHz + packetRateHz - 1) / packetRateHz) * frameBytes
    }

    /**
     * True when the larger packet size for [rateHz], in bytes, fits [bytesPerInterval].
     *
     * The driver does not make this test in bytes: it compares the larger packet size in
     * frames with the byte limit (`sound/usb/endpoint.c` line 1392), then clamps packets to the
     * whole frames that fit (lines 1424-1425). This library refuses a rate whose larger packet
     * does not fit instead of clamping it, so a refused rate is never sent short.
     */
    public fun fits(rateHz: Int, frameBytes: Int): Boolean =
        ceilPacketBytes(rateHz, frameBytes) <= bytesPerInterval

    public companion object {
        /**
         * Derives the geometry for one endpoint.
         *
         * @param speed the negotiated bus speed, supplied by the caller.
         * @param bInterval the endpoint descriptor's `bInterval` (0..255).
         * @param wMaxPacketSizeRaw the endpoint descriptor's `wMaxPacketSize`, undecoded (0..0xFFFF).
         */
        public fun of(speed: UsbSpeed, bInterval: Int, wMaxPacketSizeRaw: Int): UsbGeometry {
            require(bInterval in 0..0xFF) { "bInterval out of range: $bInterval" }
            require(wMaxPacketSizeRaw in 0..0xFFFF) { "wMaxPacketSize out of range: $wMaxPacketSizeRaw" }
            val datainterval = when {
                speed == UsbSpeed.HIGH && bInterval in 1..4 -> bInterval - 1
                else -> 0
            }
            val baseRate = if (speed == UsbSpeed.HIGH) 8000 else 1000
            val transactions = if (speed == UsbSpeed.HIGH) ((wMaxPacketSizeRaw shr 11) and 0x03) + 1 else 1
            return UsbGeometry(
                speed = speed,
                bInterval = bInterval,
                wMaxPacketSizeRaw = wMaxPacketSizeRaw,
                datainterval = datainterval,
                packetRateHz = baseRate shr datainterval,
                payloadBytes = wMaxPacketSizeRaw and 0x07FF,
                transactionsPerInterval = transactions,
            )
        }
    }
}
