// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * feedback.h -- decoding of explicit feedback packets, octave-shift discovery and the trust state machine.
 *
 * Pure: no operating-system or USB headers.
 */
#ifndef LIBUAC_FEEDBACK_H
#define LIBUAC_FEEDBACK_H

#include <cstdint>

namespace libuac {

constexpr int kFeedbackConvergenceThreshold = 64;  // in-band samples before trust
constexpr int kFeedbackTrustLossThreshold = 16;    // consecutive pre-trust anomalies that clear convergence progress
constexpr double kFeedbackBandFraction = 0.02;     // accepted band around nominal: +-2%
constexpr int kFeedbackMaxShift = 5;               // octave candidates 2^-5 .. 2^+5
constexpr int kNoShiftFound = -1000000;            // DiscoverFeedbackShift: outside [-5, 5]
// Largest fractional clock error a capture window can lawfully show: +-500 ppm for the host plus +-500 ppm for the
// device crystal.
constexpr double kCaptureWindowClockErrorFraction = 0.001;

enum class FeedbackDiscovery : int { kInactive = 0, kUndiscovered = 1, kLocked = 2 };

/**
 * Decodes a feedback packet by the length that arrived: 4 bytes are the
 * USB 2.0 5.12.4.2 16.16 samples-per-microframe value (all 32 bits), rate = raw / 2^16 * 8000 Hz; 3 bytes are the 10.14
 * samples-per-frame value, rate = raw / 2^14 * 1000 Hz. Any other length returns 0.0 (the tracker never calls
 * with one).
 */
double DecodeFeedbackSample(const uint8_t* buf, int len);

/**
 * Searches the candidates rate * 2^k, k in [-5, +5] with k = 0 examined first, for the one nearest
 * nominal_hz that lies inside [0.75 * nominal, 1.5 * nominal] (the window of Linux sound/usb/endpoint.c).
 * Returns kNoShiftFound when none does.
 */
int DiscoverFeedbackShift(double rate_hz, double nominal_hz);

/** One packet of a completed capture URB: its status and the length that arrived. */
struct CapturePacket {
    int status;
    int actual;
};

enum class CaptureWindowVerdict : int {
    kDeliveryFault,  // fewer than half the packets were good: counted as an anomaly, nothing else moves
    kEmptyReap,      // before sampling starts, a window with a bad or empty packet: counted as an empty reap
    kBandFault,      // the frame count is outside what the clocks allow: counted as an anomaly, nothing else moves
    kSample          // rate_hz is one rate sample
};

struct CaptureWindowResult {
    CaptureWindowVerdict verdict;
    double rate_hz;  // frames per second over the good packets; set only for kSample
};

/**
 * Judges one completed capture URB of `count` packets. A packet is good when its status is 0 and its length is a
 * whole number of capture frames; only good packets enter either sum, so an errored packet never counts as zero
 * frames. Fewer than half good is a delivery fault. Until sampling has started (`started` false) the window must
 * have every packet good and non-empty, else it is an empty reap, so a device that starts mid-window does not seed
 * the smoothing low. Then the window's frame count must lie within 1 + kCaptureWindowClockErrorFraction * expected
 * frames of sample_rate_hz * good_packets / packet_rate_hz (the start window included), else it is a band fault.
 * Otherwise rate_hz = good frames / good packets * packet_rate_hz. The caller applies the counters, marks sampling
 * started on the first kSample and feeds rate_hz to FeedbackTracker::ApplyRate. The payload is never read.
 * bytes_per_frame and packet_rate_hz must be above 0.
 */
CaptureWindowResult EvaluateCaptureWindow(const CapturePacket* packets, int count, int bytes_per_frame,
                                          int sample_rate_hz, int packet_rate_hz, bool started);

/** What one sample changed that the caller must act on. */
struct FeedbackOutcome {
    bool trust_established = false;  // the caller re-seeds the packet sizer's accumulator
    bool shift_locked = false;       // a shift was locked by this sample (see FeedbackTracker::shift)
};

/**
 * Feedback state for one stream: counters, the discovered octave shift, the smoothed device rate and the
 * trust latch. Trust, once granted, holds until the next Reset or ResetTrust.
 */
struct FeedbackTracker {
    // Counters.
    long long anomalies = 0;
    long long empty_reaps = 0;
    int width_arrived = 0;        // byte length of the last non-empty packet

    // Trust and rate.
    bool trusted = false;
    int anomaly_streak = 0;
    int convergence_count = 0;
    int convergence_shift = 0;    // the shift under which convergence_count accrued
    double smoothed_hz = 0.0;
    int64_t rate_q16 = 0;         // smoothed_hz * 65536

    // Discovery.
    FeedbackDiscovery discovery = FeedbackDiscovery::kInactive;
    int shift = 0;
    double shift_factor = 1.0;    // 2^shift

    /** Clears everything: a fresh start for a new open. */
    void Reset();

    /**
     * Clears trust, the anomaly streak, convergence and its shift, the smoothed rate and rate_q16, discovery (back
     * to inactive, shift 0) and width_arrived, and keeps the counters anomalies and empty_reaps. This is the one
     * way trust is lost within an open, when the capture source is disarmed.
     */
    void ResetTrust();

    /**
     * Takes one decoded rate in Hz (a capture window's, or an explicit sample after the shift) through the band,
     * smoothing, convergence and trust steps, as Sample does for its own. A rate outside +-2% of nominal_hz is an
     * anomaly. The first in-band rate seeds the smoothing only when smoothed_hz is below 1 Hz.
     */
    FeedbackOutcome ApplyRate(double rate_hz, double nominal_hz) { return Apply(rate_hz, nominal_hz); }

    /**
     * Applies the verdict of EvaluateCaptureWindow: a delivery fault or band fault counts an anomaly, an empty reap
     * counts an empty reap, and a sample sets *started (the first one starts sampling) and goes through ApplyRate.
     * Returns what ApplyRate returned; the other verdicts return an empty outcome.
     */
    FeedbackOutcome ApplyWindow(const CaptureWindowResult& window, double nominal_hz, bool* started);

    /**
     * Marks discovery as searching. Called only when feedback URBs will be read and the caller permits the octave
     * search. Without it discovery stays inactive: no shift is searched and every sample is read as it arrived.
     */
    void Arm() { discovery = FeedbackDiscovery::kUndiscovered; }

    /**
     * Takes one completed feedback packet: status is the packet's status, actual its arrived length.
     * A nonzero status counts an anomaly. An empty packet counts an empty reap. A length other than 3 or 4
     * counts an anomaly and nothing else (a delivery fault, not a value fault). Otherwise the value, zero included, is decoded,
     * shifted by the locked octave shift (or searched, while undiscovered), and fed to the band, smoothing,
     * convergence and trust steps; a zero value falls outside the band and counts an anomaly. nominal_hz is the stream's sample rate.
     */
    FeedbackOutcome Sample(int status, int actual, const uint8_t* buf, double nominal_hz);

 private:
    FeedbackOutcome Apply(double interpreted_hz, double nominal_hz);
};

}  // namespace libuac

#endif
