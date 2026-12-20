// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * config.h -- validation of a uac_stream_config and the sizes derived from it.
 *
 * Pure: no operating-system or USB headers.
 */
#ifndef LIBUAC_CONFIG_H
#define LIBUAC_CONFIG_H

#include "libuac/uac_stream.h"

namespace libuac {

constexpr int kPacketsPerUrb = 8;           // isochronous packets per data URB
constexpr int kMinQueueDepth = 40;          // URB slots, at least
constexpr int kQueueHeadroom = 4;           // URB slots beyond the in-flight cap
constexpr int kFeedbackSlots = 4;           // feedback URBs kept in flight
constexpr int kFeedbackBufferBytes = 4;     // large enough for both feedback widths
constexpr int kSetInterfaceAttempts = 5;    // 1 try + the 5/10/20/40 ms backoffs
constexpr int kAltSettleMs = 50;            // wait after the alternate-0 request, at open and at close
constexpr int kPostSelectDelayMs = 150;     // wait after the alternate is selected, before any URB
constexpr int kMaxInflightMs = 100;         // upper bound of max_inflight_ms
constexpr int kStartupGateMs = 50;          // startup gate: 50 ms of audio at the nominal rate
constexpr int kLowWaterMs = 50;             // seek silence ends once the source holds more than this
constexpr int kGracefulDrainMs = 10;        // idle tail confirmed at reap before stop ends the worker
constexpr int kGracefulWaitMs = 50;         // longest wait for that confirmation (counted 1 ms parks)

/**
 * Returns nullptr when the configuration is acceptable, else a short reason. Refused: a wrong struct_size, a domain
 * outside the enum, a missing available or pull, a frame_bytes below 1, a bytes_per_interval below frame_bytes, and
 * a DoP domain whose frame_bytes is not 3 * channels. Everything else is accepted and normalized by Normalize.
 */
const char* ValidateConfig(const uac_stream_config& c);

/** Clamps max_inflight_ms to 1..kMaxInflightMs and packet_rate_hz to at least 1, and keeps the low two bits of sync. */
void Normalize(uac_stream_config* c);

/** Sizes derived from a normalized configuration. */
struct Derived {
    int max_inflight_bytes;    // audio the kernel queue may hold, at least two frames
    int queue_depth;           // URB slots
    int feedback_packet_bytes; // bytes requested per feedback packet; 0 when no feedback endpoint is used
    bool feedback_active;      // an ASYNC data endpoint with an explicit feedback endpoint
    bool feedback_discovery;   // the octave search is permitted (feedback_discovery_permitted == 1)
    bool dop;                  // the stream packs DoP itself
    bool dsd_lsb;              // the source is reversed while packing, or the idle fill is LSB first
    unsigned char idle_byte;   // idle fill byte: 0 for PCM, 0x69 or 0x96 for DSD and DoP
};

Derived Derive(const uac_stream_config& c);

}  // namespace libuac

#endif
