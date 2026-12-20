// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.example

import kotlin.math.PI
import kotlin.math.sin

/** Generates frames for the source ring. Called from one feeder thread. */
internal interface FrameSource {
    /** Bytes in one source frame. */
    val frameBytes: Int

    /** Returns [frames] whole frames. */
    fun generate(frames: Int): ByteArray

    /** Returns [frames] whole frames of the domain's silence. */
    fun silence(frames: Int): ByteArray

    /** Moves the next frame to source frame index [frame]. */
    fun seekTo(frame: Long)
}

/** The bit depth of the samples [PcmSineSource] generates. */
internal const val SINE_BIT_DEPTH = 24

/**
 * A stereo sine of [SINE_BIT_DEPTH]-bit samples as little-endian signed PCM in 3 or 4 bytes per
 * sample. In a 4-byte slot the sample is left-justified, so its top 24 bits carry the sine.
 */
internal class PcmSineSource(
    private val rateHz: Int,
    private val subslotBytes: Int,
    private val channels: Int,
    private val freqHz: Double = 1000.0,
    private val amplitude: Double = 0.25,
) : FrameSource {
    private var phase = 0.0
    private val step = 2.0 * PI * freqHz / rateHz

    init {
        require(subslotBytes in 3..4) { "the sine is $SINE_BIT_DEPTH-bit and needs a 3 or 4 byte slot" }
    }

    override val frameBytes: Int = subslotBytes * channels

    override fun silence(frames: Int): ByteArray = ByteArray(frames * frameBytes)

    override fun seekTo(frame: Long) {
        phase = (frame % rateHz.toLong()).toDouble() * step % (2.0 * PI)
    }

    override fun generate(frames: Int): ByteArray {
        val out = ByteArray(frames * frameBytes)
        val full = (1L shl (SINE_BIT_DEPTH - 1)) - 1
        val justify = 8 * (subslotBytes - SINE_BIT_DEPTH / 8)
        var at = 0
        repeat(frames) {
            val sample = (sin(phase) * amplitude * full).toLong() shl justify
            phase += step
            if (phase > 2.0 * PI) phase -= 2.0 * PI
            repeat(channels) {
                for (b in 0 until subslotBytes) out[at++] = (sample shr (8 * b)).toByte()
            }
        }
        return out
    }
}

/**
 * DoP source: DSD bytes, MSB first, two per channel per frame (every channel's earlier byte, then
 * every channel's later byte). It plays the DSD silence pattern (0x69) for [leadInFrames], then a tone made by a
 * second-order delta-sigma modulator running at 64 times 44.1 kHz.
 */
internal class DopToneSource(
    private val channels: Int,
    private val leadInFrames: Int,
    private val freqHz: Double = 1000.0,
    private val amplitude: Double = 0.3,
) : FrameSource {
    private val dsdRateHz = 2_822_400.0
    private val step = 2.0 * PI * freqHz / dsdRateHz
    private var phase = 0.0
    private var produced = 0L
    private val i1 = DoubleArray(channels)
    private val i2 = DoubleArray(channels)
    private val last = DoubleArray(channels) { -1.0 }

    override val frameBytes: Int = 2 * channels

    override fun silence(frames: Int): ByteArray = ByteArray(frames * frameBytes) { SILENCE_BYTE }

    override fun seekTo(frame: Long) {
        produced = maxOf(frame, leadInFrames.toLong())
        phase = (produced % 1_000_000L).toDouble() * 16 * step % (2.0 * PI)
        for (c in 0 until channels) {
            i1[c] = 0.0
            i2[c] = 0.0
            last[c] = -1.0
        }
    }

    override fun generate(frames: Int): ByteArray {
        val out = ByteArray(frames * frameBytes)
        for (f in 0 until frames) {
            val base = f * frameBytes
            if (produced < leadInFrames) {
                for (i in 0 until frameBytes) out[base + i] = SILENCE_BYTE
            } else {
                // Every channel carries the same tone, so the modulator runs once and its bytes are copied.
                run {
                    val c = 0
                    var early = 0
                    var later = 0
                    for (bit in 0 until 16) {
                        val v = sin(phase + bit * step) * amplitude
                        i1[c] += 0.5 * (v - last[c])
                        i2[c] += 0.5 * (i1[c] - last[c])
                        val one = i2[c] >= 0.0
                        last[c] = if (one) 1.0 else -1.0
                        val bitValue = if (one) 1 else 0
                        if (bit < 8) early = (early shl 1) or bitValue else later = (later shl 1) or bitValue
                    }
                    for (copy in 0 until channels) {
                        out[base + copy] = early.toByte()
                        out[base + channels + copy] = later.toByte()
                    }
                }
                phase += 16 * step
                if (phase > 2.0 * PI) phase -= 2.0 * PI
            }
            produced++
        }
        return out
    }

    private companion object {
        const val SILENCE_BYTE: Byte = 0x69
    }
}
