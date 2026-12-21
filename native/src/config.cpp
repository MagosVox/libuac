// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

#include "config.h"

#include <algorithm>

#include "dop.h"

namespace libuac {

const char* ValidateConfig(const uac_stream_config& c) {
    if (c.struct_size != sizeof(uac_stream_config)) return "struct_size";
    if (c.domain < UAC_DOMAIN_PCM || c.domain > UAC_DOMAIN_DOP_LSB) return "domain";
    if (c.available == nullptr || c.pull == nullptr) return "source";
    if (c.frame_bytes <= 0) return "frame_bytes";
    if (c.bytes_per_interval < c.frame_bytes) return "bytes_per_interval";
    if ((c.domain == UAC_DOMAIN_DOP_MSB || c.domain == UAC_DOMAIN_DOP_LSB) &&
        (c.channels < 1 || c.frame_bytes != 3 * c.channels)) {
        return "dop_frame_bytes";
    }
    return nullptr;
}

void Normalize(uac_stream_config* c) {
    c->max_inflight_ms = std::clamp(c->max_inflight_ms, 1, kMaxInflightMs);
    c->packet_rate_hz = std::max(1, c->packet_rate_hz);
    c->set_interface_attempts = std::max(1, c->set_interface_attempts);
    c->sync &= 3;
}

bool AnsweringGeometryComplete(const uac_stream_config& c) {
    return c.answering_permitted == 1 && c.feedback_endpoint_address <= 0 && c.sync == UAC_SYNC_ASYNC &&
           c.capture_interface_number >= 0 && c.capture_interface_number != c.interface_number &&
           c.capture_alt_setting > 0 && (c.capture_endpoint_address & 0x80) != 0 && c.capture_bytes_per_frame > 0 &&
           c.capture_max_packet_size >= c.capture_bytes_per_frame && c.capture_max_packet_size <= kCaptureMaxPacketLimit;
}

int CapturePacketsPerUrb(int packet_rate_hz) {
    const long long packets = static_cast<long long>(packet_rate_hz) * kCaptureWindowMs / 1000;
    return static_cast<int>(std::clamp<long long>(packets, 1, kCaptureMaxPacketsPerUrb));
}

Derived Derive(const uac_stream_config& c) {
    Derived d{};
    const long long rate = std::max(1, c.sample_rate_hz);  // a rate below 1 cannot size a queue; treat it as 1 Hz
    long long inflight = rate * c.frame_bytes * c.max_inflight_ms / 1000;
    if (inflight < static_cast<long long>(c.frame_bytes) * 2) inflight = static_cast<long long>(c.frame_bytes) * 2;
    if (inflight > 0x7fffffff) inflight = 0x7fffffff;
    d.max_inflight_bytes = static_cast<int>(inflight);

    // Queue depth: enough URBs to hold the in-flight cap. A data URB carries kPacketsPerUrb packets of the
    // rounded-up frames per packet.
    const long long frames_per_packet = (rate + c.packet_rate_hz - 1) / c.packet_rate_hz;
    const long long frames_per_urb = static_cast<long long>(kPacketsPerUrb) * frames_per_packet;
    const long long ms_per_urb = std::max<long long>(1, frames_per_urb * 1000 / rate);
    d.queue_depth = static_cast<int>(
        std::max<long long>(kMinQueueDepth, (c.max_inflight_ms + ms_per_urb - 1) / ms_per_urb + kQueueHeadroom));

    d.feedback_active = (c.sync == UAC_SYNC_ASYNC && c.feedback_endpoint_address > 0);
    if (d.feedback_active) {
        // The descriptor's packet size when it has one, else the size the caller derived from the speed class;
        // never more than the slot buffer holds.
        const int requested = c.feedback_max_packet_bytes > 0 ? c.feedback_max_packet_bytes
                                                              : (c.feedback_size_hint == 3 ? 3 : 4);
        d.feedback_packet_bytes = std::min(requested, kFeedbackBufferBytes);
        d.feedback_discovery = (c.feedback_discovery_permitted == 1);
    }

    d.dop = (c.domain == UAC_DOMAIN_DOP_MSB || c.domain == UAC_DOMAIN_DOP_LSB);
    d.dsd_lsb = (c.domain == UAC_DOMAIN_DSD_LSB || c.domain == UAC_DOMAIN_DOP_LSB);
    d.idle_byte = (c.domain == UAC_DOMAIN_DSD_MSB || c.domain == UAC_DOMAIN_DOP_MSB) ? kDsdIdleMsb
                  : d.dsd_lsb                                                          ? kDsdIdleLsb
                                                                                       : 0x00;
    return d;
}

}  // namespace libuac
