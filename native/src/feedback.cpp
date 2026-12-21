// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

#include "feedback.h"

#include <cmath>

namespace libuac {

double DecodeFeedbackSample(const uint8_t* buf, int len) {
    if (len == 4) {
        const uint32_t raw = static_cast<uint32_t>(buf[0]) | (static_cast<uint32_t>(buf[1]) << 8) |
                             (static_cast<uint32_t>(buf[2]) << 16) | (static_cast<uint32_t>(buf[3]) << 24);
        return raw * 8000.0 / 65536.0;
    }
    if (len == 3) {
        const uint32_t raw = static_cast<uint32_t>(buf[0]) | (static_cast<uint32_t>(buf[1]) << 8) |
                             (static_cast<uint32_t>(buf[2]) << 16);
        return raw * 1000.0 / 16384.0;
    }
    return 0.0;
}

int DiscoverFeedbackShift(double rate_hz, double nominal_hz) {
    if (nominal_hz <= 0.0) return kNoShiftFound;
    const double window_low = 0.75 * nominal_hz;
    const double window_high = 1.5 * nominal_hz;
    static constexpr int kOrder[] = {0, -1, 1, -2, 2, -3, 3, -4, 4, -5, 5};
    static_assert(sizeof(kOrder) / sizeof(kOrder[0]) == 2 * kFeedbackMaxShift + 1,
                  "the order must list every shift in [-kFeedbackMaxShift, +kFeedbackMaxShift]");
    int best = kNoShiftFound;
    double best_delta = 0.0;
    for (int k : kOrder) {
        const double candidate = rate_hz * std::exp2(static_cast<double>(k));
        if (candidate < window_low || candidate > window_high) continue;
        const double delta = std::fabs(candidate - nominal_hz);
        if (best == kNoShiftFound || delta < best_delta) {
            best = k;
            best_delta = delta;
        }
    }
    return best;
}

CaptureWindowResult EvaluateCaptureWindow(const CapturePacket* packets, int count, int bytes_per_frame,
                                          int sample_rate_hz, int packet_rate_hz, bool started) {
    int good_packets = 0;
    long long good_frames = 0;
    bool every_packet_full = true;
    for (int p = 0; p < count; ++p) {
        const bool whole = packets[p].status == 0 && packets[p].actual % bytes_per_frame == 0;
        if (whole) {
            ++good_packets;
            good_frames += packets[p].actual / bytes_per_frame;
        }
        if (!whole || packets[p].actual == 0) every_packet_full = false;
    }
    if (good_packets * 2 < count) return {CaptureWindowVerdict::kDeliveryFault, 0.0};
    if (!started && !every_packet_full) return {CaptureWindowVerdict::kEmptyReap, 0.0};
    const double expected = static_cast<double>(sample_rate_hz) * good_packets / static_cast<double>(packet_rate_hz);
    if (std::fabs(static_cast<double>(good_frames) - expected) > 1.0 + kCaptureWindowClockErrorFraction * expected) {
        return {CaptureWindowVerdict::kBandFault, 0.0};
    }
    return {CaptureWindowVerdict::kSample,
            static_cast<double>(good_frames) / good_packets * static_cast<double>(packet_rate_hz)};
}

void FeedbackTracker::Reset() { *this = FeedbackTracker(); }

FeedbackOutcome FeedbackTracker::ApplyWindow(const CaptureWindowResult& window, double nominal_hz, bool* started) {
    switch (window.verdict) {
        case CaptureWindowVerdict::kDeliveryFault:
        case CaptureWindowVerdict::kBandFault:
            ++anomalies;
            return FeedbackOutcome();
        case CaptureWindowVerdict::kEmptyReap:
            ++empty_reaps;
            return FeedbackOutcome();
        case CaptureWindowVerdict::kSample:
            break;
    }
    *started = true;
    return Apply(window.rate_hz, nominal_hz);
}

void FeedbackTracker::ResetTrust() {
    trusted = false;
    anomaly_streak = 0;
    convergence_count = 0;
    convergence_shift = 0;
    smoothed_hz = 0.0;
    rate_q16 = 0;
    discovery = FeedbackDiscovery::kInactive;
    shift = 0;
    shift_factor = 1.0;
    width_arrived = 0;
}

FeedbackOutcome FeedbackTracker::Apply(double interpreted, double nominal) {
    FeedbackOutcome out;
    if (nominal <= 0 || interpreted < nominal * (1.0 - kFeedbackBandFraction) ||
        interpreted > nominal * (1.0 + kFeedbackBandFraction)) {
        ++anomaly_streak;
        // Only a run of kFeedbackTrustLossThreshold consecutive anomalies before trust clears the
        // convergence count; sparse anomalies leave it alone.
        if (!trusted && anomaly_streak >= kFeedbackTrustLossThreshold) convergence_count = 0;
        // A lock that is not yet trusted is provisional: any rejection returns discovery to searching.
        if (!trusted && discovery == FeedbackDiscovery::kLocked) {
            discovery = FeedbackDiscovery::kUndiscovered;
            shift = 0;
            shift_factor = 1.0;
        }
        ++anomalies;
    } else {
        anomaly_streak = 0;
        if (smoothed_hz < 1.0) {
            smoothed_hz = interpreted;
        } else {
            smoothed_hz = 0.99 * smoothed_hz + 0.01 * interpreted;
        }
        rate_q16 = static_cast<int64_t>(smoothed_hz * 65536.0);
        if (!trusted) {
            ++convergence_count;
            if (convergence_count >= kFeedbackConvergenceThreshold) {
                trusted = true;
                out.trust_established = true;
            }
        }
    }
    return out;
}

FeedbackOutcome FeedbackTracker::Sample(int status, int actual, const uint8_t* buf, double nominal) {
    FeedbackOutcome out;
    if (status != 0) {
        ++anomalies;
        return out;
    }
    if (actual == 0) {
        ++empty_reaps;
        return out;
    }
    width_arrived = actual;
    if (actual != 3 && actual != 4) {
        ++anomalies;
        return out;
    }

    const double rate = DecodeFeedbackSample(buf, actual);
    double interpreted = (discovery == FeedbackDiscovery::kLocked) ? rate * shift_factor : rate;

    if (discovery == FeedbackDiscovery::kUndiscovered) {
        const int found = DiscoverFeedbackShift(rate, nominal);
        if (found != kNoShiftFound) {
            // A re-lock on a different shift discards the convergence credit and the smoothing seed that the
            // disproved interpretation earned; a re-lock on the same shift keeps them.
            if (found != convergence_shift) {
                convergence_count = 0;
                smoothed_hz = 0.0;
            }
            convergence_shift = found;
            discovery = FeedbackDiscovery::kLocked;
            shift = found;
            shift_factor = std::exp2(static_cast<double>(found));
            interpreted = rate * shift_factor;
            out.shift_locked = true;
        }
    }

    const FeedbackOutcome applied = Apply(interpreted, nominal);
    out.trust_established = applied.trust_established;
    return out;
}

}  // namespace libuac
