// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * packet_sizer.h -- how many frames the next isochronous packet carries.
 *
 * Pure: no operating-system or USB headers.
 */
#ifndef LIBUAC_PACKET_SIZER_H
#define LIBUAC_PACKET_SIZER_H

namespace libuac {

struct PacketSizer {
    // Fixed at construction.
    int sample_rate_hz = 0;
    int packet_rate_hz = 1;
    int bytes_per_frame = 1;
    int max_packet_bytes = 0;

    // State.
    int remainder = 0;            // integer Bresenham remainder, in frames * packet-rate units
    double accumulator = 0.0;     // feedback-paced accumulator, in Hz units
    long long clamp_count = 0;    // packets cut to max_packet_bytes
    int last_packet_bytes = 0;
    bool last_was_clamped = false;

    /**
     * Returns the byte length of the next packet and advances the state. The nominal length comes from an
     * exact integer Bresenham accumulator (no drift) and is always advanced. When the feedback is trusted and
     * the smoothed device rate is above 1 Hz, the length comes instead from a double accumulator fed with
     * that rate. A zero-frame result becomes one frame. A length above max_packet_bytes is cut to a whole
     * number of frames (at least one) and counted.
     */
    int Next(bool feedback_trusted, double smoothed_hz);

    /** Re-seeds the feedback accumulator from the integer remainder (done when trust is established). */
    void SeedAccumulatorFromRemainder() { accumulator = static_cast<double>(remainder); }
};

}  // namespace libuac

#endif
