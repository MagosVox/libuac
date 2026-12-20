// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * dop.h -- DSD over PCM packing and the DoP idle pattern.
 *
 * Pure: no operating-system or USB headers.
 */
#ifndef LIBUAC_DOP_H
#define LIBUAC_DOP_H

#include <cstdint>

namespace libuac {

constexpr uint8_t kDopMarkerEven = 0x05;
constexpr uint8_t kDopMarkerOdd = 0xFA;
constexpr uint8_t kDsdIdleMsb = 0x69;  // the DSD idle byte, MSB first
constexpr uint8_t kDsdIdleLsb = 0x96;  // the same byte bit-reversed

/** Reverses the bit order of one byte. */
uint8_t ReverseBits8(uint8_t value);

/**
 * Packs `frames` DoP frames into S24_3LE. Input per frame: 2 DSD bytes per channel, every channel's earlier
 * byte first, then every channel's later byte. Output per frame and channel, three bytes: [later, earlier,
 * marker]; the marker is 0x05 on an even frame and 0xFA on an odd one. reverse_bits reverses every input
 * byte (LSB-first input becomes MSB-first on the wire). marker_even is the phase of the first
 * frame and is flipped once per frame. Returns frames * 3 * channels.
 */
int PackDop(const uint8_t* in, int frames, int channels, bool reverse_bits, bool* marker_even, uint8_t* out);

/**
 * Writes the two-frame DoP idle pattern (6 * channels bytes): frame 0 carries marker 0x05, frame 1 marker
 * 0xFA; both payload bytes of every channel are `idle`. The caller passes kDsdIdleMsb for a source of
 * MSB-first bytes and kDsdIdleLsb for a source that is reversed while packing.
 */
void BuildDopIdlePattern(int channels, uint8_t idle, uint8_t* out);

/**
 * The idle-pattern offset that makes the next idle byte carry the marker that follows the last packed audio
 * frame: 0 when the next marker is even, else one frame in. Used when the idle fill is realigned to the audio.
 */
inline int DopIdleOffset(bool marker_even, int bytes_per_frame) { return marker_even ? 0 : bytes_per_frame; }

}  // namespace libuac

#endif
