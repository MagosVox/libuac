// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.geometry

/**
 * The bus speed class of an audio endpoint, as `planPlayback` infers it from descriptors. SuperSpeed
 * is not modeled: its endpoint companion descriptor is not parsed.
 */
public enum class UsbSpeed {
    FULL,
    HIGH,
}

/**
 * How an isochronous audio endpoint is serviced on the bus: how often a packet is due, and how
 * many bytes one packet can carry.
 *
 * - The packet rate is `8000 / 2^(bInterval - 1)` at [UsbSpeed.HIGH] and `1000 / bInterval` at
 *   [UsbSpeed.FULL], for a `bInterval` of 1..16 (USB 2.0 §9.6.6, Table 9-13), in whole hertz. A
 *   `bInterval` outside 1..16, or one whose rate floors to 0 (high speed 14..16), has no packet
 *   rate: [packetRateHz] is 0 and nothing [fits].
 * - [maxPacketBytes] is the descriptor's `wMaxPacketSize` decoded as payload bits 10:0 times the
 *   transaction count `bits 12:11 + 1`, at every speed. It is decoded here and nowhere else; pass
 *   the raw descriptor value.
 */
public data class UsbGeometry(
    public val speed: UsbSpeed,
    public val bInterval: Int,
    public val wMaxPacketSizeRaw: Int,
    /** How many packets per second the endpoint is serviced at; 0 when there is none. */
    public val packetRateHz: Int,
    /** The most bytes one packet can carry. */
    public val maxPacketBytes: Int,
) {
    /**
     * The larger packet size, in bytes, for [rateHz] samples per second of [frameBytes]-byte
     * frames: when the rate does not divide evenly by [packetRateHz] some packets carry one frame
     * more than the others.
     */
    public fun ceilPacketBytes(rateHz: Int, frameBytes: Int): Int {
        require(packetRateHz > 0) { "no packet rate" }
        require(rateHz > 0 && frameBytes > 0) { "rateHz and frameBytes must be positive" }
        return ((rateHz + packetRateHz - 1) / packetRateHz) * frameBytes
    }

    /** True when the endpoint has a packet rate and the larger packet for [rateHz] fits [maxPacketBytes]. */
    public fun fits(rateHz: Int, frameBytes: Int): Boolean =
        packetRateHz > 0 && rateHz > 0 && frameBytes > 0 && ceilPacketBytes(rateHz, frameBytes) <= maxPacketBytes

    public companion object {
        /**
         * Derives the geometry for one endpoint.
         *
         * @param speed the bus speed class.
         * @param bInterval the endpoint descriptor's `bInterval`, read as at least 1.
         * @param wMaxPacketSizeRaw the endpoint descriptor's `wMaxPacketSize`, undecoded (0..0xFFFF).
         */
        public fun of(speed: UsbSpeed, bInterval: Int, wMaxPacketSizeRaw: Int): UsbGeometry {
            require(bInterval in 0..0xFF) { "bInterval out of range: $bInterval" }
            require(wMaxPacketSizeRaw in 0..0xFFFF) { "wMaxPacketSize out of range: $wMaxPacketSizeRaw" }
            val interval = bInterval.coerceAtLeast(1)
            val rate = when {
                interval !in 1..16 -> 0
                speed == UsbSpeed.HIGH -> 8000 / (1 shl (interval - 1))
                else -> 1000 / interval
            }
            return UsbGeometry(speed, interval, wMaxPacketSizeRaw, rate, decodeMaxPacketBytes(wMaxPacketSizeRaw))
        }

        /** `wMaxPacketSize` bits 10:0 times (bits 12:11 + 1): the bytes one packet can carry. */
        public fun decodeMaxPacketBytes(wMaxPacketSizeRaw: Int): Int =
            (wMaxPacketSizeRaw and 0x07FF) * (((wMaxPacketSizeRaw shr 11) and 0x03) + 1)
    }
}
