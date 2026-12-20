// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import kotlin.math.round

/**
 * A Feature Unit volume range in decibels, built from the device's minimum, maximum and
 * resolution words.
 *
 * Volume values are signed 16-bit numbers in units of 1/256 dB (USB Audio 1.0 §5.2.2.4.3.2,
 * Table 5-18; USB Audio 2.0 §5.2.5.7.2). The word 0x8000 is silence (minus infinity); it is not a
 * usable position, so a range that starts at it has its [usableMinDb] one step higher.
 *
 * [usableMinDb] to [maxDb] is the range safe to request; [resDb] is the step.
 */
public data class VolumeRange(
    public val usableMinDb: Float,
    public val maxDb: Float,
    public val resDb: Float,
) {
    /**
     * Clamps [rawDb] into the range and snaps it to the step grid anchored at [usableMinDb].
     * The specifications name no anchor for the grid; anchoring at the usable minimum keeps the
     * silence word out of it.
     */
    public fun clampAndSnap(rawDb: Float): Float {
        val clamped = rawDb.coerceIn(usableMinDb, maxDb)
        if (resDb <= 0f) return clamped
        val steps = round((clamped - usableMinDb) / resDb).toInt()
        return (usableMinDb + steps * resDb).coerceIn(usableMinDb, maxDb)
    }

    public companion object {
        /** The silence word as a signed 16-bit value. */
        public const val SILENCE_SENTINEL: Int = -32768

        /** Converts a signed 16-bit 1/256 dB word to decibels. */
        public fun fromQ78Word(word16: Int): Float = word16.toShort().toFloat() / 256.0f

        /** Encodes decibels as a little-endian 1/256 dB word, saturating at the 16-bit limits. */
        public fun encodeQ78(db: Float): ByteArray {
            val raw = Math.round(db * 256.0f).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            return byteArrayOf((raw and 0xFF).toByte(), ((raw shr 8) and 0xFF).toByte())
        }

        /**
         * Builds a range from raw words, or returns null when the words describe no usable
         * volume control. A resolution of 0 reads as 1 (1/256 dB), as the Linux driver does
         * (`sound/usb/mixer.c` lines 1355-1358 and 1373-1374). Rejected: a negative resolution; a
         * minimum above the maximum; a zero-width range; a range starting at the silence word
         * whose maximum is not above minimum plus resolution; any other range narrower than one
         * resolution step.
         */
        public fun fromRaw(rawMin: Int, rawMax: Int, rawRes: Int): VolumeRange? {
            val min = rawMin.toShort().toInt()
            val max = rawMax.toShort().toInt()
            val res = if (rawRes == 0) 1 else rawRes.toShort().toInt()
            if (res <= 0 || min >= max) return null
            val effectiveMin = if (min == SILENCE_SENTINEL) {
                val clamped = min + res
                if (max <= clamped) return null
                clamped
            } else {
                if (max - min < res) return null
                min
            }
            return VolumeRange(fromQ78Word(effectiveMin), fromQ78Word(max), fromQ78Word(res))
        }
    }
}
