// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

#include "dop.h"

#include <array>

namespace libuac {

namespace {

constexpr uint8_t Reverse8(unsigned value) {
    unsigned r = 0;
    for (int b = 0; b < 8; ++b) {
        r = (r << 1) | (value & 1u);
        value >>= 1;
    }
    return static_cast<uint8_t>(r);
}

constexpr std::array<uint8_t, 256> MakeReverseTable() {
    std::array<uint8_t, 256> table{};
    for (unsigned i = 0; i < 256; ++i) table[i] = Reverse8(i);
    return table;
}

constexpr std::array<uint8_t, 256> kReverse = MakeReverseTable();

}  // namespace

uint8_t ReverseBits8(uint8_t value) { return kReverse[value]; }

int PackDop(const uint8_t* in, int frames, int channels, bool reverse_bits, bool* marker_even, uint8_t* out) {
    const int in_stride = 2 * channels;
    const int out_stride = 3 * channels;
    for (int f = 0; f < frames; ++f) {
        const uint8_t marker = *marker_even ? kDopMarkerEven : kDopMarkerOdd;
        for (int c = 0; c < channels; ++c) {
            uint8_t high = in[f * in_stride + c];             // earlier byte
            uint8_t low = in[f * in_stride + channels + c];   // later byte
            if (reverse_bits) {
                high = kReverse[high];
                low = kReverse[low];
            }
            out[f * out_stride + c * 3 + 0] = low;
            out[f * out_stride + c * 3 + 1] = high;
            out[f * out_stride + c * 3 + 2] = marker;
        }
        *marker_even = !*marker_even;
    }
    return frames * out_stride;
}

void BuildDopIdlePattern(int channels, uint8_t idle, uint8_t* out) {
    const int bytes_per_frame = 3 * channels;
    for (int c = 0; c < channels; ++c) {
        const int even = c * 3;
        out[even + 0] = idle;
        out[even + 1] = idle;
        out[even + 2] = kDopMarkerEven;
        const int odd = bytes_per_frame + c * 3;
        out[odd + 0] = idle;
        out[odd + 1] = idle;
        out[odd + 2] = kDopMarkerOdd;
    }
}

}  // namespace libuac

