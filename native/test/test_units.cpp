// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// Pure units: feedback decode, octave-shift discovery, trust, nominal packet sizing and DoP packing. The
// expected values are written here from the USB feedback formats and the mainline discovery window, or taken
// from the reference vectors in fixtures/reference_vectors.h; none is read from the code under test.
#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdlib>
#include <cstdint>
#include <set>
#include <string>
#include <vector>

#include "config.h"
#include "dop.h"
#include "feedback.h"
#include "packet_sizer.h"
#include "reference_helpers.h"
#include "set_interface_retry.h"
#include "uac_test.h"

using libuac::DecodeFeedbackSample;
using libuac::DiscoverFeedbackShift;
using libuac::FeedbackDiscovery;
using libuac::FeedbackTracker;
using libuac::kNoShiftFound;
using libuac::PacketSizer;

// ---------------------------------------------------------------------------------------------------------
// Feedback decode
// ---------------------------------------------------------------------------------------------------------

TEST(Decode_FourByte_IsSixteenSixteenPerMicroframe) {
    // 6.0 samples per microframe = 6 << 16 = 0x00060000, little endian.
    const uint8_t six[4] = {0x00, 0x00, 0x06, 0x00};
    CHECK_EQ(DecodeFeedbackSample(six, 4), 48000.0);
    const uint8_t b[4] = {0x33, 0x83, 0x05, 0x00};  // 0x00058333 = 361267
    CHECK_EQ(DecodeFeedbackSample(b, 4), 361267 * 8000.0 / 65536.0);
    const uint8_t one[4] = {0x01, 0x00, 0x00, 0x00};  // the least significant byte comes first
    CHECK_EQ(DecodeFeedbackSample(one, 4), 8000.0 / 65536.0);
    const uint8_t top[4] = {0x00, 0x00, 0x00, 0x01};
    CHECK_EQ(DecodeFeedbackSample(top, 4), 16777216.0 * 8000.0 / 65536.0);
}

TEST(Decode_ThreeByte_IsTenFourteenPerFrame) {
    // 44.1 samples per frame: raw = 44.1 * 16384 = 722534.4 -> 722534 = 0x0B0666.
    const uint8_t b[3] = {0x66, 0x06, 0x0B};
    CHECK_EQ(DecodeFeedbackSample(b, 3), 722534 * 1000.0 / 16384.0);
    CHECK(std::fabs(DecodeFeedbackSample(b, 3) - 44100.0) < 0.07);
    const uint8_t f[3] = {0x00, 0x00, 0x0C};  // 48.0 samples per frame: 48 << 14
    CHECK_EQ(DecodeFeedbackSample(f, 3), 48000.0);
}

TEST(Decode_RoundTripsTheReferenceEncoderWithinHalfAnLsb) {
    for (double rate : {44100.0, 48000.0, 88200.0, 96000.0, 176400.0, 192000.0}) {
        const auto e4 = ref::Encode(rate, 4);
        CHECK(std::fabs(DecodeFeedbackSample(e4.data(), 4) - rate) <= 8000.0 / 65536.0 / 2 + 1e-9);
        if (rate <= 48000.0) {
            const auto e3 = ref::Encode(rate, 3);
            CHECK(std::fabs(DecodeFeedbackSample(e3.data(), 3) - rate) <= 1000.0 / 16384.0 / 2 + 1e-9);
        }
    }
}

TEST(Decode_OtherLengthsAreZero) {
    const uint8_t buf[8] = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
    for (int len : {0, 1, 2, 5, 6, 8}) CHECK_EQ(DecodeFeedbackSample(buf, len), 0.0);
}

// ---------------------------------------------------------------------------------------------------------
// Octave-shift discovery: the candidate rate * 2^k, k in [-5, 5], nearest nominal inside [0.75, 1.5] * nominal
// ---------------------------------------------------------------------------------------------------------

TEST(Shift_TruthfulAndHalvedAndDoubledDevices) {
    CHECK_EQ(DiscoverFeedbackShift(48000.0, 48000.0), 0);
    CHECK_EQ(DiscoverFeedbackShift(24000.0, 48000.0), 1);   // device reports half
    CHECK_EQ(DiscoverFeedbackShift(96000.0, 48000.0), -1);  // device reports double
    CHECK_EQ(DiscoverFeedbackShift(12000.0, 48000.0), 2);
    CHECK_EQ(DiscoverFeedbackShift(1500.0, 48000.0), 5);  // 1500 * 32 = 48000
    CHECK_EQ(DiscoverFeedbackShift(1536000.0, 48000.0), -5);
}

TEST(Shift_WindowEdgesAndOutOfRange) {
    // The window is [0.75, 1.5] * nominal, edges included: 36000 and 72000 for 48 kHz.
    CHECK_EQ(DiscoverFeedbackShift(36000.0, 48000.0), 0);
    CHECK_EQ(DiscoverFeedbackShift(72000.0, 48000.0), -1);  // 72000 (k=0) and 36000 (k=-1) both inside; -1 is nearer
    CHECK_EQ(DiscoverFeedbackShift(35999.0, 48000.0), 1);   // k=0 is below the window; 71998 (k=1) is inside
    CHECK_EQ(DiscoverFeedbackShift(1000.0, 48000.0), kNoShiftFound);  // 1000 * 32 = 32000 < 36000
    CHECK_EQ(DiscoverFeedbackShift(0.0, 48000.0), kNoShiftFound);
    CHECK_EQ(DiscoverFeedbackShift(48000.0, 0.0), kNoShiftFound);
    CHECK_EQ(DiscoverFeedbackShift(48000.0, -1.0), kNoShiftFound);
}

TEST(Shift_NearestCandidateWins) {
    CHECK_EQ(DiscoverFeedbackShift(7000.0, 48000.0), 3);  // 7000 * 8 = 56000 is the only candidate inside
    CHECK_EQ(DiscoverFeedbackShift(22050.0, 44100.0), 1);
    CHECK_EQ(DiscoverFeedbackShift(40000.0, 48000.0), 0);
    CHECK_EQ(DiscoverFeedbackShift(60000.0, 48000.0), 0);
    CHECK_EQ(DiscoverFeedbackShift(70000.0, 48000.0), 0);
    CHECK_EQ(DiscoverFeedbackShift(37000.0, 48000.0), 0);
}

// ---------------------------------------------------------------------------------------------------------
// Trust state machine
// ---------------------------------------------------------------------------------------------------------

namespace {
libuac::FeedbackOutcome Feed(FeedbackTracker& t, double rate_hz, int width, double nominal) {
    const auto b = ref::Encode(rate_hz, width);
    return t.Sample(0, width, b.data(), nominal);
}
}  // namespace

TEST(Trust_EstablishedOnTheSixtyFourthInBandSample) {
    FeedbackTracker t;
    t.Reset();
    for (int i = 1; i <= 63; i++) {
        const auto o = Feed(t, 48000.0, 4, 48000.0);
        CHECK(!o.trust_established);
        CHECK(!t.trusted);
        CHECK_EQ(t.convergence_count, i);
    }
    const auto o = Feed(t, 48000.0, 4, 48000.0);
    CHECK(o.trust_established);
    CHECK(t.trusted);
    CHECK_EQ(t.convergence_count, 64);
    CHECK(!Feed(t, 48000.0, 4, 48000.0).trust_established);  // reported once
}

TEST(Trust_IsALatch_AnomaliesAfterTrustChangeNothingButTheCount) {
    FeedbackTracker t;
    t.Reset();
    for (int i = 0; i < 64; i++) Feed(t, 48000.0, 4, 48000.0);
    CHECK(t.trusted);
    const double held = t.smoothed_hz;
    for (int i = 0; i < 40; i++) Feed(t, 48000.0 * 1.05, 4, 48000.0);  // out of band
    CHECK(t.trusted);
    CHECK_EQ(t.anomalies, 40LL);
    CHECK_EQ(t.smoothed_hz, held);
    t.Reset();
    CHECK(!t.trusted);
}

TEST(Trust_FifteenAnomaliesKeepConvergenceSixteenClearIt) {
    FeedbackTracker t;
    t.Reset();
    for (int i = 0; i < 10; i++) Feed(t, 48000.0, 4, 48000.0);
    CHECK_EQ(t.convergence_count, 10);
    for (int i = 0; i < 15; i++) Feed(t, 48000.0 * 1.05, 4, 48000.0);
    CHECK_EQ(t.convergence_count, 10);
    CHECK_EQ(t.anomaly_streak, 15);
    Feed(t, 48000.0 * 1.05, 4, 48000.0);  // the sixteenth
    CHECK_EQ(t.convergence_count, 0);
    Feed(t, 48000.0, 4, 48000.0);  // an in-band sample ends the streak
    CHECK_EQ(t.anomaly_streak, 0);
    CHECK_EQ(t.convergence_count, 1);
}

TEST(Trust_BandIsPlusMinusTwoPercentOfNominal) {
    FeedbackTracker t;
    t.Reset();
    Feed(t, 48000.0 * 1.0199, 4, 48000.0);
    CHECK_EQ(t.anomalies, 0LL);
    CHECK_EQ(t.convergence_count, 1);
    Feed(t, 48000.0 * 1.0201, 4, 48000.0);
    CHECK_EQ(t.anomalies, 1LL);
    Feed(t, 48000.0 * 0.9801, 4, 48000.0);
    CHECK_EQ(t.anomalies, 1LL);
    Feed(t, 48000.0 * 0.9799, 4, 48000.0);
    CHECK_EQ(t.anomalies, 2LL);
}

TEST(Trust_DeliveryFaultsAreCountedAndMoveNothingElse) {
    FeedbackTracker t;
    t.Reset();
    const uint8_t junk[8] = {0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a, 0x5a};
    t.Sample(1, 4, junk, 48000.0);  // bad packet status
    CHECK_EQ(t.anomalies, 1LL);
    CHECK_EQ(t.width_arrived, 0);
    t.Sample(0, 0, junk, 48000.0);  // empty
    CHECK_EQ(t.empty_reaps, 1LL);
    CHECK_EQ(t.anomalies, 1LL);
    for (int len : {1, 2, 5, 8}) t.Sample(0, len, junk, 48000.0);  // odd arrival lengths
    CHECK_EQ(t.anomalies, 5LL);
    CHECK_EQ(t.width_arrived, 8);
    CHECK_EQ(t.anomaly_streak, 0);
    CHECK_EQ(t.convergence_count, 0);
    CHECK_EQ(t.smoothed_hz, 0.0);
}

TEST(Trust_WidthFollowsTheArrivedLengthNotTheDeclaredOne) {
    FeedbackTracker t;
    t.Reset();
    Feed(t, 44100.0, 3, 44100.0);
    CHECK_EQ(t.width_arrived, 3);
    Feed(t, 44100.0, 4, 44100.0);
    CHECK_EQ(t.width_arrived, 4);
    CHECK_EQ(t.convergence_count, 2);
}

TEST(Discovery_ArmedLocksAtTheNearestShiftAndAnInactiveTrackerNeverSearches) {
    FeedbackTracker armed;
    armed.Reset();
    armed.Arm();
    CHECK(armed.discovery == FeedbackDiscovery::kUndiscovered);
    Feed(armed, 24000.0, 4, 48000.0);
    CHECK(armed.discovery == FeedbackDiscovery::kLocked);
    CHECK_EQ(armed.shift, 1);
    CHECK_EQ(armed.shift_factor, 2.0);
    CHECK_EQ(armed.convergence_count, 1);

    FeedbackTracker inactive;
    inactive.Reset();
    Feed(inactive, 24000.0, 4, 48000.0);  // out of band at 48 kHz nominal, never shifted
    CHECK(inactive.discovery == FeedbackDiscovery::kInactive);
    CHECK_EQ(inactive.shift, 0);
    CHECK_EQ(inactive.anomalies, 1LL);
}

TEST(Discovery_ALockRejectedBeforeTrustFallsBackToSearching) {
    FeedbackTracker t;
    t.Reset();
    t.Arm();
    Feed(t, 24000.0, 4, 48000.0);
    CHECK(t.discovery == FeedbackDiscovery::kLocked);
    Feed(t, 1000.0, 4, 48000.0);  // no candidate; read at shift 1 it is 2000 Hz, out of band
    CHECK(t.discovery == FeedbackDiscovery::kUndiscovered);
    CHECK_EQ(t.shift, 0);
    CHECK_EQ(t.shift_factor, 1.0);
}

// ---------------------------------------------------------------------------------------------------------
// Nominal packet sizing
// ---------------------------------------------------------------------------------------------------------

namespace {
PacketSizer MakeSizer(int rate, int period, int bpf, int max_packet) {
    PacketSizer s;
    s.sample_rate_hz = rate;
    s.packet_rate_hz = period;
    s.bytes_per_frame = bpf;
    s.max_packet_bytes = max_packet;
    return s;
}
}  // namespace

TEST(Sizer_NominalSequencesFollowTheIntegerAccumulator) {
    // 44.1 kHz over 1000 packets/s: 44 frames, one 45-frame packet every tenth.
    PacketSizer fs = MakeSizer(44100, 1000, 4, 1023);
    std::vector<int> got;
    for (int i = 0; i < 20; i++) got.push_back(fs.Next(false, 0.0));
    std::vector<int> want(20, 176);
    want[9] = 180;
    want[19] = 180;
    CHECK(got == want);
    // 44.1 kHz at 8000 packets/s with 8-byte frames: 5.5125 frames, alternating 5 and 6 at first.
    PacketSizer hs = MakeSizer(44100, 8000, 8, 4096);
    std::vector<int> hgot;
    for (int i = 0; i < 6; i++) hgot.push_back(hs.Next(false, 0.0));
    CHECK((hgot == std::vector<int>{40, 48, 40, 48, 40, 48}));
}

TEST(Sizer_NoDriftOverAFullSecond) {
    for (int rate : {44100, 48000, 88200, 96000, 176400, 192000}) {
        PacketSizer s = MakeSizer(rate, 8000, 6, 4096);
        long long frames = 0;
        for (int i = 0; i < 8000; i++) frames += s.Next(false, 0.0) / 6;
        CHECK_EQ(frames, static_cast<long long>(rate));
    }
}

TEST(Sizer_ClampsToWholeFramesAndCounts) {
    // 88.2 kHz over 1000 packets/s with 6-byte frames wants 88 frames; the endpoint takes 300 bytes = 50 frames.
    PacketSizer s = MakeSizer(88200, 1000, 6, 300);
    for (int i = 0; i < 100; i++) CHECK_EQ(s.Next(false, 0.0), 300);
    CHECK_EQ(s.clamp_count, 100LL);
    CHECK(s.last_was_clamped);
    PacketSizer tiny = MakeSizer(48000, 1000, 8, 5);  // a maximum below one frame still sends one frame
    CHECK_EQ(tiny.Next(false, 0.0), 8);
}

TEST(Sizer_FeedbackPacedLengthsTrackTheDeviceRate) {
    PacketSizer s = MakeSizer(48000, 8000, 8, 4096);
    long long frames = 0;
    for (int i = 0; i < 8000; i++) frames += s.Next(true, 48004.8) / 8;
    CHECK(frames == 48004 || frames == 48005);
    PacketSizer n = MakeSizer(48000, 8000, 8, 4096);  // a smoothed rate of 1 Hz or less is not used
    CHECK_EQ(n.Next(true, 1.0), 6 * 8);  // 48000 / 8000 = 6 frames of 8 bytes
}

// ---------------------------------------------------------------------------------------------------------
// Reference vectors: the frozen text for the explicit-feedback and nominal paths, projected onto the fields
// the library keeps.
// ---------------------------------------------------------------------------------------------------------

namespace {

// The state line in the reference format. diagDevPpm and diagActive derive from the fields as the reference
// derives them (deviation of the smoothed rate from nominal, truncated, while trusted; drain flag).
std::string StateLine(const FeedbackTracker& t, int nominal, bool drain_active) {
    const long long ppm = t.trusted ? static_cast<long long>((t.smoothed_hz - static_cast<double>(nominal)) /
                                                             static_cast<double>(nominal) * 1e6)
                                    : 0;
    char b[640];
    std::snprintf(b, sizeof(b),
                  "trusted=%d conv=%d convShift=%d smoothed=%016llx disc=%d shift=%d factor=%016llx streak=%d width=%d "
                  "anom=%lld empty=%lld rateQ16=%lld diagTrusted=%lld diagConv=%lld diagDevPpm=%lld "
                  "diagActive=%lld diagRate=%lld diagWidth=%lld diagShift=%lld diagDisc=%lld",
                  t.trusted ? 1 : 0, t.convergence_count, t.convergence_shift,
                  static_cast<unsigned long long>(ref::DoubleBits(t.smoothed_hz)), static_cast<int>(t.discovery),
                  t.shift, static_cast<unsigned long long>(ref::DoubleBits(t.shift_factor)), t.anomaly_streak,
                  t.width_arrived, t.anomalies, t.empty_reaps, static_cast<long long>(t.rate_q16),
                  t.trusted ? 1LL : 0LL, static_cast<long long>(t.convergence_count), ppm, drain_active ? 1LL : 0LL,
                  static_cast<long long>(t.rate_q16), static_cast<long long>(t.width_arrived),
                  static_cast<long long>(t.shift), static_cast<long long>(static_cast<int>(t.discovery)));
    return b;
}

struct Rig {
    PacketSizer sizer;
    FeedbackTracker fb;
    int nominal = 0;
    Rig(int rate, int period, int bpf, int max_packet, bool discovery_permitted) {
        sizer.sample_rate_hz = rate;
        sizer.packet_rate_hz = period;
        sizer.bytes_per_frame = bpf;
        sizer.max_packet_bytes = max_packet;
        nominal = rate;
        fb.Reset();
        if (discovery_permitted) fb.Arm();
    }
    void Sample(int status, int len, const uint8_t* buf) {
        const auto o = fb.Sample(status, len, buf, static_cast<double>(nominal));
        if (o.trust_established) sizer.SeedAccumulatorFromRemainder();
    }
    std::string SizerLine(const std::string& name, int n) {
        ref::RunStats r;
        for (int i = 0; i < n; i++) r.Add(sizer.Next(fb.trusted, fb.smoothed_hz));
        return r.Line(name);
    }
};

struct Step {
    int status;
    int len;
    double rate;
};

// The scripted runs of the reference, restated. `permitted` is the reference's discovery flag per run, unless
// `force_armed` overrides it (the library arms discovery whenever the feedback drain is active).
std::vector<std::string> RunScripts(bool force_armed, std::vector<std::string>* step_snapshots_out = nullptr) {
    std::vector<std::string> out;
    auto run = [&](const char* name, int rate, int period, bool permitted, const std::vector<Step>& steps,
                   const std::vector<int>& print_at) {
        Rig rig(rate, period, 8, 4096, force_armed ? true : permitted);
        uint64_t h = ref::kFnvBasis;
        size_t pi = 0;
        for (size_t i = 0; i < steps.size(); i++) {
            const Step& s = steps[i];
            std::vector<uint8_t> buf =
                (s.len == 3 || s.len == 4) ? ref::Encode(s.rate, s.len) : std::vector<uint8_t>(8, 0x5a);
            rig.Sample(s.status, s.len, buf.data());
            const std::string snap = StateLine(rig.fb, rate, false);
            if (step_snapshots_out) step_snapshots_out->push_back(std::string(name) + " " + snap);
            for (char ch : snap) h = ref::Fnv(h, static_cast<uint64_t>(static_cast<unsigned char>(ch)));
            if (pi < print_at.size() && static_cast<int>(i) == print_at[pi]) {
                out.push_back(std::string("script ") + name + " step=" + std::to_string(i) + " " + snap);
                pi++;
            }
        }
        char tail[160];
        std::snprintf(tail, sizeof(tail), "script %s steps=%zu hash=%016llx", name, steps.size(),
                      static_cast<unsigned long long>(h));
        out.push_back(tail);
        out.push_back(rig.SizerLine(std::string(name) + "_after", 2000));
    };

    {
        std::vector<Step> v;
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 48000.0 * (1.0 + 1e-5 * (i % 7))});
        run("four_byte_in_band", 48000, 8000, false, v, {0, 62, 63, 69});
    }
    {
        std::vector<Step> v;
        for (int i = 0; i < 70; i++) v.push_back({0, 3, 44100.0 * (1.0 - 1e-5 * (i % 5))});
        run("three_byte_in_band", 44100, 1000, false, v, {0, 63, 69});
    }
    {
        std::vector<Step> v;
        v.push_back({1, 4, 48000.0});
        v.push_back({0, 0, 0.0});
        v.push_back({0, 2, 0.0});
        v.push_back({0, 5, 0.0});
        v.push_back({0, 8, 0.0});
        v.push_back({0, 4, 48000.0 * 1.05});
        v.push_back({0, 4, 48000.0 * 0.95});
        for (int i = 0; i < 20; i++) v.push_back({0, 4, 48000.0 * 1.03});
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 48000.0});
        for (int i = 0; i < 5; i++) v.push_back({0, 4, 48000.0 * 1.03});
        v.push_back({0, 4, 48000.0 * 1.0001});
        run("faults_then_converge", 48000, 8000, false, v, {0, 1, 2, 5, 6, 26, 95, 100, 101});
    }
    {
        std::vector<Step> v;
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 24000.0});
        v.push_back({0, 4, 24000.0 * 1.0002});
        run("discovery_octave_down", 48000, 8000, true, v, {0, 1, 63, 69, 70});
    }
    {
        std::vector<Step> v;
        for (int i = 0; i < 66; i++) v.push_back({0, 4, 48000.0 * (1.0 + 2e-5 * (i % 3))});
        run("discovery_truthful", 48000, 8000, true, v, {0, 63, 65});
    }
    {
        std::vector<Step> v;
        for (int i = 0; i < 10; i++) v.push_back({0, 4, 24000.0});
        for (int i = 0; i < 20; i++) v.push_back({0, 4, 1000.0});
        for (int i = 0; i < 70; i++) v.push_back({0, 4, 96000.0});
        run("discovery_relock", 48000, 8000, true, v, {0, 9, 10, 29, 30, 31, 99});
    }
    {
        std::vector<Step> v;
        for (int i = 0; i < 40; i++) v.push_back({0, 4, 7000.0});
        run("discovery_no_candidate", 48000, 8000, true, v, {0, 39});
    }
    return out;
}

std::vector<std::string> UntrustedSizerLines() {
    struct Cfg {
        const char* name;
        int rate, period, bpf, max_packet, n;
    };
    const Cfg cfgs[] = {
        {"44100_hs_8b", 44100, 8000, 8, 4096, 4000},        {"48000_hs_8b", 48000, 8000, 8, 4096, 4000},
        {"96000_hs_6b", 96000, 8000, 6, 4096, 4000},        {"192000_hs_8b", 192000, 8000, 8, 4096, 4000},
        {"44100_fs_4b", 44100, 1000, 4, 1023, 4000},        {"48000_fs_4b", 48000, 1000, 4, 1023, 4000},
        {"88200_fs_6b_clamped", 88200, 1000, 6, 300, 4000}, {"176400_hs_12b_dsd", 176400, 8000, 12, 4096, 4000},
    };
    std::vector<std::string> out;
    for (const Cfg& c : cfgs) {
        Rig rig(c.rate, c.period, c.bpf, c.max_packet, false);
        const long long before = rig.sizer.clamp_count;
        out.push_back(rig.SizerLine(c.name, c.n));
        out.push_back(std::string("sizer ") + c.name + " clamps=" + std::to_string(rig.sizer.clamp_count - before));
    }
    return out;
}

std::vector<std::string> TrustedSizerLines(bool force_armed) {
    struct Cfg {
        const char* name;
        int rate, period, bpf, width;
        double scale;
    };
    const Cfg cfgs[] = {
        {"48000_hs_plus100ppm", 48000, 8000, 8, 4, 1.0001},
        {"44100_hs_minus80ppm", 44100, 8000, 8, 4, 0.99992},
        {"44100_fs_plus50ppm", 44100, 1000, 4, 3, 1.00005},
        {"96000_hs_exact", 96000, 8000, 6, 4, 1.0},
    };
    std::vector<std::string> out;
    for (const Cfg& c : cfgs) {
        Rig rig(c.rate, c.period, c.bpf, 4096, force_armed);
        const auto s = ref::Encode(c.rate * c.scale, c.width);
        for (int i = 0; i < 64; i++) rig.Sample(0, c.width, s.data());
        out.push_back(std::string("trusted ") + c.name + " " + StateLine(rig.fb, c.rate, false));
        out.push_back(rig.SizerLine(c.name, 8000));
    }
    return out;
}

void CompareSection(const char* section, const std::vector<std::string>& mine, const std::set<std::string>& dropped,
                    bool skip_hash_lines) {
    const std::vector<std::string> want = ref::Section(section);
    CHECK_EQ(mine.size(), want.size());
    const size_t n = mine.size() < want.size() ? mine.size() : want.size();
    for (size_t i = 0; i < n; i++) {
        if (skip_hash_lines && want[i].rfind("script ", 0) == 0 && want[i].find(" steps=") != std::string::npos) {
            continue;
        }
        const std::string d = ref::Diff(want[i], mine[i], dropped);
        if (!d.empty()) {
            ::uactest::Fail(__FILE__, __LINE__,
                            std::string("line ") + std::to_string(i) + " [" + section + "]" + d +
                                "\n      want: " + want[i] + "\n      got:  " + mine[i]);
        } else {
            ::uactest::Current().total_checks++;
        }
    }
}

}  // namespace

TEST(Vectors_UntrustedNominalSizer_EveryLineIdentical) {
    // Projected: all of it. The OUT packet-size lines carry n, sum, min, max, the hash of every length, the first
    // sixteen lengths and the clamp count; they must match the frozen text byte for byte.
    CompareSection("untrusted", UntrustedSizerLines(), {}, false);
}

TEST(Vectors_TrustedFeedbackSizer_StateAndSizerIdenticalWithDiscoveryInactive) {
    CompareSection("trusted", TrustedSizerLines(false), {}, false);
}

TEST(Vectors_TrustedFeedbackSizer_ArmedDiscoveryChangesOnlyTheDiscoveryFields) {
    // The library arms discovery whenever feedback is active; the reference left it off for these runs.
    // Dropped: disc, diagDisc. Everything else, the sizer lines included, must hold.
    CompareSection("trusted", TrustedSizerLines(true), {"disc", "diagDisc"}, false);
}

TEST(Vectors_ScriptedSamples_EveryLineAndEveryStepHashIdenticalWithTheReferenceDiscoverySettings) {
    // The printed steps, the per-script hash over every step's complete state, and the post-script sizer line.
    CompareSection("scripts", RunScripts(false), {}, false);
}

TEST(Vectors_ScriptedSamples_ArmedDiscoveryOnTheScriptsThatRanWithItOff) {
    // Dropped: disc, diagDisc and the per-script hash (it covers the dropped fields). Any other difference fails.
    CompareSection("scripts", RunScripts(true), {"disc", "diagDisc"}, true);
}

TEST(Vectors_ArmedAndInactiveAgreeAtEveryStepOutsideTheDiscoveryFields) {
    std::vector<std::string> inactive, armed;
    RunScripts(false, &inactive);
    RunScripts(true, &armed);
    CHECK_EQ(inactive.size(), armed.size());
    const size_t n = inactive.size() < armed.size() ? inactive.size() : armed.size();
    int diffs = 0;
    for (size_t i = 0; i < n; i++) {
        const std::string d = ref::Diff(inactive[i], armed[i], {"disc", "diagDisc"});
        if (!d.empty() && diffs++ < 5) {
            ::uactest::Fail(__FILE__, __LINE__,
                            "step " + std::to_string(i) + d + "\n      inactive: " + inactive[i] +
                                "\n      armed:    " + armed[i]);
        }
    }
    CHECK_EQ(diffs, 0);
}

// ---------------------------------------------------------------------------------------------------------
// DoP
// ---------------------------------------------------------------------------------------------------------

namespace {

uint8_t Rev(uint8_t v) {
    uint8_t r = 0;
    for (int i = 0; i < 8; i++) r = static_cast<uint8_t>((r << 1) | ((v >> i) & 1));
    return r;
}

// DoP 1.1 restated: a 24-bit word per channel, marker in the top byte (alternating 0x05, 0xFA per frame), the
// earlier DSD byte in bits 15..8 and the later in bits 7..0; S24_3LE puts the low byte first.
std::vector<uint8_t> ReferenceDop(const std::vector<uint8_t>& in, int frames, int ch, bool reverse, bool even_first) {
    std::vector<uint8_t> out;
    bool even = even_first;
    for (int f = 0; f < frames; f++) {
        for (int c = 0; c < ch; c++) {
            uint8_t earlier = in[static_cast<size_t>(f * 2 * ch + c)];
            uint8_t later = in[static_cast<size_t>(f * 2 * ch + ch + c)];
            if (reverse) {
                earlier = Rev(earlier);
                later = Rev(later);
            }
            const uint32_t word = (static_cast<uint32_t>(even ? 0x05 : 0xFA) << 16) |
                                  (static_cast<uint32_t>(earlier) << 8) | later;
            out.push_back(static_cast<uint8_t>(word & 0xFF));
            out.push_back(static_cast<uint8_t>((word >> 8) & 0xFF));
            out.push_back(static_cast<uint8_t>((word >> 16) & 0xFF));
        }
        even = !even;
    }
    return out;
}

std::vector<uint8_t> Bytes(int n, int seed) {
    std::vector<uint8_t> v;
    for (int i = 0; i < n; i++) v.push_back(static_cast<uint8_t>((i * 37 + seed * 11 + 5) & 0xFF));
    return v;
}

}  // namespace

TEST(Dop_PackLayoutOneFrameStereo) {
    const uint8_t in[4] = {0xA1, 0xB1, 0xA2, 0xB2};  // [c0_b0 c1_b0 c0_b1 c1_b1]
    uint8_t out[6] = {};
    bool even = true;
    CHECK_EQ(libuac::PackDop(in, 1, 2, false, &even, out), 6);
    const uint8_t want[6] = {0xA2, 0xA1, 0x05, 0xB2, 0xB1, 0x05};  // per channel [later, earlier, marker]
    CHECK(std::memcmp(out, want, 6) == 0);
    CHECK(!even);
}

TEST(Dop_MarkerAlternatesEveryFrameAndAcrossCalls) {
    const std::vector<uint8_t> in = Bytes(2 * 2 * 7, 1);
    std::vector<uint8_t> out(7 * 6);
    bool even = true;
    libuac::PackDop(in.data(), 3, 2, false, &even, out.data());
    CHECK(!even);  // three frames flipped it an odd number of times
    libuac::PackDop(in.data() + 3 * 4, 4, 2, false, &even, out.data() + 3 * 6);
    CHECK(!even);  // seven frames in all
    for (int f = 0; f < 7; f++) {
        const int m = (f % 2 == 0) ? 0x05 : 0xFA;
        CHECK_EQ(static_cast<int>(out[static_cast<size_t>(f * 6 + 2)]), m);
        CHECK_EQ(static_cast<int>(out[static_cast<size_t>(f * 6 + 5)]), m);
    }
}

TEST(Dop_StartingOddBeginsWithFA) {
    const uint8_t in[4] = {1, 2, 3, 4};
    uint8_t out[6] = {};
    bool even = false;
    libuac::PackDop(in, 1, 2, false, &even, out);
    CHECK_EQ(static_cast<int>(out[2]), 0xFA);
    CHECK(even);
}

TEST(Dop_MatchesTheRestatedFormatForChannelCountsAndBothByteOrders) {
    for (int ch : {1, 2, 3, 6}) {
        for (bool reverse : {false, true}) {
            const int frames = 9;
            const std::vector<uint8_t> in = Bytes(frames * 2 * ch, ch * 2 + (reverse));
            std::vector<uint8_t> out(static_cast<size_t>(frames * 3 * ch));
            bool even = true;
            CHECK_EQ(libuac::PackDop(in.data(), frames, ch, reverse, &even, out.data()), frames * 3 * ch);
            CHECK(out == ReferenceDop(in, frames, ch, reverse, true));
            CHECK(!even);
        }
    }
}

TEST(Dop_ReverseBitsReversesEveryPayloadByteAndNothingElse) {
    std::vector<uint8_t> in(256);  // every byte value
    for (size_t i = 0; i < in.size(); i++) in[i] = static_cast<uint8_t>(i);
    const int frames = static_cast<int>(in.size() / 4);
    std::vector<uint8_t> msb(static_cast<size_t>(frames * 6)), lsb(static_cast<size_t>(frames * 6));
    bool e1 = true, e2 = true;
    libuac::PackDop(in.data(), frames, 2, false, &e1, msb.data());
    libuac::PackDop(in.data(), frames, 2, true, &e2, lsb.data());
    for (size_t i = 0; i < msb.size(); i++) {
        if (i % 3 == 2) {
            CHECK_EQ(static_cast<int>(lsb[i]), static_cast<int>(msb[i]));  // the marker is untouched
        } else {
            CHECK_EQ(static_cast<int>(lsb[i]), static_cast<int>(Rev(msb[i])));
        }
    }
}

TEST(Dop_CallsSplitAnywhereGiveTheSameBytes) {
    const int frames = 16, ch = 2;
    const std::vector<uint8_t> in = Bytes(frames * 2 * ch, 9);
    std::vector<uint8_t> whole(static_cast<size_t>(frames * 3 * ch));
    bool even = true;
    libuac::PackDop(in.data(), frames, ch, false, &even, whole.data());
    for (int split = 1; split < frames; split++) {
        std::vector<uint8_t> parts(whole.size());
        bool e = true;
        libuac::PackDop(in.data(), split, ch, false, &e, parts.data());
        libuac::PackDop(in.data() + split * 2 * ch, frames - split, ch, false, &e, parts.data() + split * 3 * ch);
        CHECK(parts == whole);
    }
}

TEST(Dop_IdlePatternIsTwoFramesMarkersAlternateAndPayloadIsTheIdleByteGiven) {
    // DOP_MSB idles 0x69 and DOP_LSB idles 0x96 (the stream passes kDsdIdleMsb / kDsdIdleLsb).
    for (int ch : {1, 2, 3, 4, 8}) {
        for (uint8_t idle : {libuac::kDsdIdleMsb, libuac::kDsdIdleLsb}) {
            std::vector<uint8_t> p(static_cast<size_t>(6 * ch));
            libuac::BuildDopIdlePattern(ch, idle, p.data());
            for (int f = 0; f < 2; f++) {
                for (int c = 0; c < ch; c++) {
                    const size_t o = static_cast<size_t>(f * 3 * ch + c * 3);
                    CHECK_EQ(static_cast<int>(p[o]), static_cast<int>(idle));
                    CHECK_EQ(static_cast<int>(p[o + 1]), static_cast<int>(idle));
                    CHECK_EQ(static_cast<int>(p[o + 2]), f == 0 ? 0x05 : 0xFA);
                }
            }
        }
    }
    CHECK_EQ(static_cast<int>(Rev(0x69)), 0x96);
    CHECK_EQ(static_cast<int>(libuac::kDsdIdleMsb), 0x69);
    CHECK_EQ(static_cast<int>(libuac::kDsdIdleLsb), 0x96);
}

// ---------------------------------------------------------------------------------------------------------
// The SET_INTERFACE retry unit
// ---------------------------------------------------------------------------------------------------------

namespace {
constexpr int kRetryAttempts = 5;  // a caller's attempt cap; the library has no default
struct RetryTrace {
    libuac::SetInterfaceRetryResult result{};
    int calls = 0;
    std::vector<int> sleeps_us;
};
RetryTrace Drive(int cap, const std::vector<int>& script, bool timeout_seen = false) {
    RetryTrace t;
    t.result = libuac::RunSetInterfaceWithRetry(
        cap,
        [&]() -> int {
            const size_t i = static_cast<size_t>(t.calls++);
            return i < script.size() ? script[i] : script.back();
        },
        [&](int us) { t.sleeps_us.push_back(us); }, timeout_seen);
    return t;
}
}  // namespace

TEST(Retry_ScheduleIsFiveTenTwentyFortyMsAndNeverSleepsAfterTheLastAttempt) {
    const RetryTrace t = Drive(kRetryAttempts, {EBUSY});
    CHECK(!t.result.ok);
    CHECK_EQ(t.calls, 5);
    CHECK((t.sleeps_us == std::vector<int>{5000, 10000, 20000, 40000}));
    CHECK_EQ(t.result.last_errno, static_cast<int>(EBUSY));
    CHECK_EQ(t.result.attempts, 5);
    CHECK_EQ(kRetryAttempts, 5);
    CHECK_EQ(libuac::SetInterfaceBackoffUs(3, EPROTO), 40000);
    CHECK_EQ(libuac::SetInterfaceBackoffUs(4, EPROTO), 40000);  // an index past the table holds at 40 ms
    CHECK_EQ(libuac::SetInterfaceBackoffUs(0, EPROTO), 5000);
}

TEST(Retry_EveryTransientErrnoRetriesAndFirstTrySuccessNeverSleeps) {
    for (int e : {EPROTO, EPIPE, EIO, EBUSY, ENOSPC, ENOMEM}) {
        const RetryTrace t = Drive(kRetryAttempts, {e, 0});
        CHECK(t.result.ok);
        CHECK_EQ(t.calls, 2);
        CHECK((t.sleeps_us == std::vector<int>{5000}));
    }
    const RetryTrace first = Drive(kRetryAttempts, {0});
    CHECK(first.result.ok);
    CHECK_EQ(first.calls, 1);
    CHECK(first.sleeps_us.empty());
}

TEST(Retry_EintrWaitsNothingFatalStopsAtOnceTimeoutRetriesOnce) {
    const RetryTrace intr = Drive(kRetryAttempts, {EINTR, EINTR, 0});
    CHECK(intr.result.ok);
    CHECK_EQ(intr.calls, 3);
    CHECK(intr.sleeps_us.empty());

    const RetryTrace fatal = Drive(kRetryAttempts, {EINVAL});
    CHECK(!fatal.result.ok);
    CHECK_EQ(fatal.calls, 1);
    CHECK(fatal.sleeps_us.empty());

    const RetryTrace tmo = Drive(kRetryAttempts, {ETIMEDOUT});
    CHECK(!tmo.result.ok);
    CHECK_EQ(tmo.calls, 2);
    CHECK(tmo.result.timeout_seen);

    const RetryTrace seeded = Drive(kRetryAttempts, {ETIMEDOUT}, true);
    CHECK_EQ(seeded.calls, 1);
}


TEST(Feedback_FourByteValueIsTheWholeThirtyTwoBits_NoMask) {
    const uint8_t dirty[4] = {0x00, 0x00, 0x06, 0xF0};
    CHECK_EQ(DecodeFeedbackSample(dirty, 4), 0xF0060000u * 8000.0 / 65536.0);
    const uint8_t all[4] = {0xFF, 0xFF, 0xFF, 0xFF};
    CHECK_EQ(DecodeFeedbackSample(all, 4), 0xFFFFFFFFu * 8000.0 / 65536.0);
    const uint8_t b3[3] = {0xFF, 0xFF, 0xFF};
    CHECK_EQ(DecodeFeedbackSample(b3, 3), 0xFFFFFFu * 1000.0 / 16384.0);
}

TEST(Feedback_ReservedBitsPutAFourByteValueOutOfBand_AnAnomaly) {
    libuac::FeedbackTracker t;
    t.Reset();
    t.Arm();
    const uint8_t b[4] = {0x00, 0x00, 0x06, 0xA0};
    for (int i = 0; i < 64; i++) t.Sample(0, 4, b, 48000.0);
    CHECK(!t.trusted);
    CHECK_EQ(t.anomalies, 64LL);
    CHECK_EQ(t.convergence_count, 0);
}

TEST(Feedback_ZeroValueIsAnAnomalyThroughTheBandTest_AndSixteenInARowClearProgress) {
    libuac::FeedbackTracker t;
    t.Reset();
    t.Arm();
    const uint8_t v[4] = {0x00, 0x00, 0x06, 0x00};
    for (int i = 0; i < 10; i++) t.Sample(0, 4, v, 48000.0);
    CHECK_EQ(t.convergence_count, 10);
    const uint8_t zero4[4] = {0, 0, 0, 0};
    const uint8_t zero3[3] = {0, 0, 0};
    t.Sample(0, 4, zero4, 48000.0);
    CHECK_EQ(t.anomalies, 1LL);
    CHECK_EQ(t.anomaly_streak, 1);
    CHECK_EQ(t.empty_reaps, 0LL);  // it did arrive: not an empty packet
    CHECK_EQ(t.width_arrived, 4);
    CHECK_EQ(t.convergence_count, 10);  // sparse anomalies leave progress alone
    t.Sample(0, 3, zero3, 48000.0);
    CHECK_EQ(t.anomalies, 2LL);
    for (int i = 0; i < 14; i++) t.Sample(0, 4, zero4, 48000.0);
    CHECK_EQ(t.anomalies, 16LL);
    CHECK_EQ(t.convergence_count, 0);  // sixteen anomalies in a row cleared it
    CHECK(!t.trusted);
}

TEST(Feedback_ZeroValueNeverTrustsAndNeverLocks) {
    libuac::FeedbackTracker t;
    t.Reset();
    t.Arm();
    const uint8_t zero[4] = {0, 0, 0, 0};
    for (int i = 0; i < 200; i++) t.Sample(0, 4, zero, 48000.0);
    CHECK(!t.trusted);
    CHECK(t.discovery == libuac::FeedbackDiscovery::kUndiscovered);
    CHECK_EQ(t.anomalies, 200LL);
}

// ---------------------------------------------------------------------------------------------------------
// Configuration: what is refused, and what is clamped or read as given
// ---------------------------------------------------------------------------------------------------------

namespace {
int NoAvail(void*) { return 0; }
void NoPull(void*, uint8_t*, int) {}

uac_stream_config GoodConfig() {
    uac_stream_config c{};
    c.struct_size = sizeof(uac_stream_config);
    c.packet_rate_hz = 8000;
    c.bytes_per_interval = 192;
    c.interface_number = 1;
    c.alt_setting = 1;
    c.endpoint_address = 0x01;
    c.sync = UAC_SYNC_ADAPTIVE;
    c.sample_rate_hz = 48000;
    c.channels = 2;
    c.subslot_bytes = 4;
    c.frame_bytes = 8;
    c.domain = UAC_DOMAIN_PCM;
    c.max_inflight_ms = 100;
    c.available = &NoAvail;
    c.pull = &NoPull;
    return c;
}
}  // namespace

TEST(Config_AGoodConfigurationIsAccepted) {
    const uac_stream_config c = GoodConfig();
    CHECK(libuac::ValidateConfig(c) == nullptr);
}

TEST(Config_TheFewRefusalsAreTheOnlyOnes) {
    {
        uac_stream_config c = GoodConfig();
        for (uint32_t bad : {0u, 1u, static_cast<uint32_t>(sizeof(c)) - 1, static_cast<uint32_t>(sizeof(c)) + 1}) {
            c.struct_size = bad;
            CHECK(libuac::ValidateConfig(c) != nullptr);
        }
    }
    for (int bad_domain : {-1, 5, 9}) {
        uac_stream_config c = GoodConfig();
        c.domain = bad_domain;
        CHECK(libuac::ValidateConfig(c) != nullptr);
    }
    {
        uac_stream_config c = GoodConfig();
        c.available = nullptr;
        CHECK(libuac::ValidateConfig(c) != nullptr);
        c = GoodConfig();
        c.pull = nullptr;
        CHECK(libuac::ValidateConfig(c) != nullptr);
    }
    for (int fb : {0, -1, -8}) {
        uac_stream_config c = GoodConfig();
        c.frame_bytes = fb;
        CHECK(libuac::ValidateConfig(c) != nullptr);
    }
    {
        uac_stream_config c = GoodConfig();
        c.bytes_per_interval = 7;  // below one 8-byte frame
        CHECK(libuac::ValidateConfig(c) != nullptr);
        c.bytes_per_interval = 8;
        CHECK(libuac::ValidateConfig(c) == nullptr);
    }
    for (int domain : {UAC_DOMAIN_DOP_MSB, UAC_DOMAIN_DOP_LSB}) {
        uac_stream_config c = GoodConfig();
        c.domain = domain;
        c.channels = 2;
        c.subslot_bytes = 3;
        c.frame_bytes = 6;
        CHECK(libuac::ValidateConfig(c) == nullptr);
        c.frame_bytes = 8;  // not 3 * channels
        CHECK(libuac::ValidateConfig(c) != nullptr);
        c.frame_bytes = 6;
        c.channels = 0;
        CHECK(libuac::ValidateConfig(c) != nullptr);
    }
}

TEST(Config_EveryOtherCheckIsGone_TheValuesAreReadAsGiven) {
    // None of these is refused: the transport reads each value as given.
    const auto accepted = [](void (*mutate)(uac_stream_config&)) {
        uac_stream_config c = GoodConfig();
        mutate(c);
        CHECK(libuac::ValidateConfig(c) == nullptr);
    };
    accepted([](uac_stream_config& c) { c.packet_rate_hz = 0; });
    accepted([](uac_stream_config& c) { c.packet_rate_hz = 3000; });
    accepted([](uac_stream_config& c) { c.sample_rate_hz = 0; });
    accepted([](uac_stream_config& c) { c.sample_rate_hz = 7999; });  // below the packet rate
    accepted([](uac_stream_config& c) { c.sample_rate_hz = -5; });
    accepted([](uac_stream_config& c) { c.channels = 0; });
    accepted([](uac_stream_config& c) { c.channels = 1000; });
    accepted([](uac_stream_config& c) { c.subslot_bytes = 5; });
    accepted([](uac_stream_config& c) { c.subslot_bytes = 0; });  // informational; frame_bytes is what is used
    accepted([](uac_stream_config& c) { c.bytes_per_interval = 4000; });
    accepted([](uac_stream_config& c) { c.interface_number = 256; });
    accepted([](uac_stream_config& c) { c.alt_setting = 0; });
    accepted([](uac_stream_config& c) { c.endpoint_address = 0x81; });
    accepted([](uac_stream_config& c) { c.endpoint_address = 0; });
    accepted([](uac_stream_config& c) { c.sync = 9; });
    accepted([](uac_stream_config& c) { c.max_inflight_ms = 0; });
    accepted([](uac_stream_config& c) { c.max_inflight_ms = 5000; });
    accepted([](uac_stream_config& c) { c.feedback_endpoint_address = 0x81; c.feedback_size_hint = 7; });
    accepted([](uac_stream_config& c) { c.sync = UAC_SYNC_ASYNC; c.feedback_endpoint_address = 0x01; c.feedback_max_packet_bytes = -3; });
    accepted([](uac_stream_config& c) { c.sample_rate_hz = 8000; c.frame_bytes = 1000000; c.bytes_per_interval = 1000000; });
}

TEST(Config_NormalizeClampsWhereTheReferenceImplementationClamps) {
    uac_stream_config c = GoodConfig();
    c.max_inflight_ms = 0;
    c.packet_rate_hz = 0;
    c.sync = 0x1D;  // low two bits: 1
    libuac::Normalize(&c);
    CHECK_EQ(c.max_inflight_ms, 1);
    CHECK_EQ(c.packet_rate_hz, 1);
    CHECK_EQ(c.sync, 1);
    c.max_inflight_ms = -40;
    c.packet_rate_hz = -8000;
    libuac::Normalize(&c);
    CHECK_EQ(c.max_inflight_ms, 1);
    CHECK_EQ(c.packet_rate_hz, 1);
    c.max_inflight_ms = 101;
    libuac::Normalize(&c);
    CHECK_EQ(c.max_inflight_ms, 100);
    c.max_inflight_ms = 37;
    c.packet_rate_hz = 2000;
    libuac::Normalize(&c);
    CHECK_EQ(c.max_inflight_ms, 37);  // in range: untouched
    CHECK_EQ(c.packet_rate_hz, 2000);
}

TEST(Config_DeriveFeedbackRequestIsTheDescriptorSizeClampedToFourElseTheHint) {
    struct Case {
        int mps, hint, want;
    };
    const Case cases[] = {{4, 4, 4}, {3, 3, 3}, {0, 4, 4}, {0, 3, 3}, {8, 4, 4}, {8, 3, 4}, {2, 4, 2}, {1, 3, 1}, {0, 9, 4}, {0, 0, 4}};
    for (const Case& cs : cases) {
        uac_stream_config c = GoodConfig();
        c.sync = UAC_SYNC_ASYNC;
        c.feedback_endpoint_address = 0x81;
        c.feedback_max_packet_bytes = cs.mps;
        c.feedback_size_hint = cs.hint;
        libuac::Normalize(&c);
        const libuac::Derived d = libuac::Derive(c);
        CHECK(d.feedback_active);
        CHECK_EQ(d.feedback_packet_bytes, cs.want);
    }
}

TEST(Config_DeriveFeedbackIsOnlyForAsyncWithAnAddressAboveZero) {
    for (int sync : {0, 1, 2, 3}) {
        for (int addr : {-1, 0, 0x81}) {
            uac_stream_config c = GoodConfig();
            c.sync = sync;
            c.feedback_endpoint_address = addr;
            c.feedback_size_hint = 4;
            libuac::Normalize(&c);
            const libuac::Derived d = libuac::Derive(c);
            CHECK_EQ(d.feedback_active, sync == UAC_SYNC_ASYNC && addr > 0);
            if (!d.feedback_active) CHECK_EQ(d.feedback_packet_bytes, 0);
        }
    }
}

TEST(Config_DeriveDiscoveryIsPermittedOnlyByExactlyOne) {
    for (int permitted : {-1, 0, 1, 2, 255}) {
        uac_stream_config c = GoodConfig();
        c.sync = UAC_SYNC_ASYNC;
        c.feedback_endpoint_address = 0x81;
        c.feedback_size_hint = 4;
        c.feedback_discovery_permitted = permitted;
        libuac::Normalize(&c);
        CHECK_EQ(libuac::Derive(c).feedback_discovery, permitted == 1);
    }
}

TEST(Config_DeriveIdleByteByDomain_PcmZero_DsdAndDopMsb69_DsdAndDopLsb96) {
    const struct { int domain; int idle; } cases[] = {{UAC_DOMAIN_PCM, 0x00},      {UAC_DOMAIN_DSD_MSB, 0x69},
                                                      {UAC_DOMAIN_DSD_LSB, 0x96},  {UAC_DOMAIN_DOP_MSB, 0x69},
                                                      {UAC_DOMAIN_DOP_LSB, 0x96}};
    for (const auto& cs : cases) {
        uac_stream_config c = GoodConfig();
        c.domain = cs.domain;
        if (cs.domain >= UAC_DOMAIN_DOP_MSB) { c.frame_bytes = 6; c.subslot_bytes = 3; }
        libuac::Normalize(&c);
        CHECK_EQ(static_cast<int>(libuac::Derive(c).idle_byte), cs.idle);
    }
}

TEST(Config_DeriveSizesTheQueueFromTheClampedValuesAndNeverOverflows) {
    uac_stream_config c = GoodConfig();
    c.sample_rate_hz = 0;  // read as 1 Hz
    c.frame_bytes = 1000000;
    c.bytes_per_interval = 1000000;
    libuac::Normalize(&c);
    const libuac::Derived d = libuac::Derive(c);
    CHECK(d.max_inflight_bytes >= 2000000);
    CHECK(d.queue_depth >= 40);
}

// ---------------------------------------------------------------------------------------------------------
// Open settings and the capture description in the configuration
// ---------------------------------------------------------------------------------------------------------

TEST(Config_OpenSettingsZeroMeansNoWaitOneAttemptNoBounce_AndNormalizeClampsThem) {
    for (int attempts : {-7, -1, 0, 1}) {
        uac_stream_config c = GoodConfig();
        c.set_interface_attempts = attempts;
        libuac::Normalize(&c);
        CHECK_EQ(c.set_interface_attempts, 1);   // below 1 reads as 1
    }
    uac_stream_config c = GoodConfig();
    c.set_interface_attempts = 9;
    c.post_select_delay_ms = 250;
    c.force_alt0_bounce = 0;
    libuac::Normalize(&c);
    CHECK_EQ(c.set_interface_attempts, 9);       // only a floor: nothing above is cut
    CHECK_EQ(c.post_select_delay_ms, 250);
    CHECK_EQ(c.force_alt0_bounce, 0);
    CHECK(libuac::ValidateConfig(c) == nullptr);
    // No upper cap: the largest values pass through Normalize unchanged, with no overflow.
    c.set_interface_attempts = 0x7fffffff;
    c.post_select_delay_ms = 0x7fffffff;
    libuac::Normalize(&c);
    CHECK_EQ(c.set_interface_attempts, 0x7fffffff);
    CHECK_EQ(c.post_select_delay_ms, 0x7fffffff);
}

TEST(Config_CaptureFieldsAreNeverRefused_AnyValueIsAccepted) {
    const auto accepted = [](void (*mutate)(uac_stream_config&)) {
        uac_stream_config c = GoodConfig();
        mutate(c);
        CHECK(libuac::ValidateConfig(c) == nullptr);
    };
    accepted([](uac_stream_config& c) { c.capture_interface_number = -1; });
    accepted([](uac_stream_config& c) { c.capture_interface_number = 70000; });
    accepted([](uac_stream_config& c) { c.capture_max_packet_size = -4; });
    accepted([](uac_stream_config& c) { c.capture_bytes_per_frame = 0x7fffffff; });
    accepted([](uac_stream_config& c) { c.answering_permitted = 12; });
}

namespace {
// A complete capture description beside GoodConfig's playback endpoint (interface 1, asynchronous, no feedback).
uac_stream_config AnsweringConfig() {
    uac_stream_config c = GoodConfig();
    c.sync = UAC_SYNC_ASYNC;
    c.feedback_endpoint_address = 0;
    c.capture_interface_number = 2;
    c.capture_alt_setting = 1;
    c.capture_endpoint_address = 0x82;
    c.capture_max_packet_size = 48;
    c.capture_bytes_per_frame = 6;
    c.answering_permitted = 1;
    return c;
}
}  // namespace

TEST(Answering_GeometryIsCompleteOnlyWhenEveryConditionHolds_ExactlyOnePermits) {
    {
        const uac_stream_config c = AnsweringConfig();
        CHECK(libuac::AnsweringGeometryComplete(c));
    }
    const struct {
        const char* what;
        void (*mutate)(uac_stream_config&);
    } incomplete[] = {
        {"permission 0", [](uac_stream_config& c) { c.answering_permitted = 0; }},
        {"permission 2", [](uac_stream_config& c) { c.answering_permitted = 2; }},
        {"permission -1", [](uac_stream_config& c) { c.answering_permitted = -1; }},
        {"explicit feedback endpoint", [](uac_stream_config& c) { c.feedback_endpoint_address = 0x81; }},
        {"adaptive data endpoint", [](uac_stream_config& c) { c.sync = UAC_SYNC_ADAPTIVE; }},
        {"synchronous data endpoint", [](uac_stream_config& c) { c.sync = UAC_SYNC_SYNCHRONOUS; }},
        {"no capture interface", [](uac_stream_config& c) { c.capture_interface_number = -1; }},
        {"capture interface is the playback interface", [](uac_stream_config& c) { c.capture_interface_number = 1; }},
        {"capture alternate 0", [](uac_stream_config& c) { c.capture_alt_setting = 0; }},
        {"capture endpoint without bit 7", [](uac_stream_config& c) { c.capture_endpoint_address = 0x02; }},
        {"frame size 0", [](uac_stream_config& c) { c.capture_bytes_per_frame = 0; }},
        {"packet holds less than a frame", [](uac_stream_config& c) { c.capture_max_packet_size = 5; }},
        {"packet above 3072", [](uac_stream_config& c) { c.capture_max_packet_size = 3073; }},
    };
    for (const auto& cs : incomplete) {
        uac_stream_config c = AnsweringConfig();
        cs.mutate(c);
        libuac::Normalize(&c);
        if (libuac::AnsweringGeometryComplete(c)) ::uactest::Fail(__FILE__, __LINE__, std::string("complete: ") + cs.what);
    }
    // The edges that stay complete: a packet of exactly one frame, exactly 3072 bytes, a sync value read through
    // its low two bits.
    {
        uac_stream_config c = AnsweringConfig();
        c.capture_max_packet_size = 6;
        CHECK(libuac::AnsweringGeometryComplete(c));
        c.capture_max_packet_size = 3072;
        CHECK(libuac::AnsweringGeometryComplete(c));
        c.sync = 5;
        libuac::Normalize(&c);
        CHECK(libuac::AnsweringGeometryComplete(c));
    }
}

TEST(Answering_CaptureUrbIsSixteenMillisecondsOfPackets_OneToOneHundredTwentyEight) {
    CHECK_EQ(libuac::CapturePacketsPerUrb(8000), 128);   // high speed, bInterval 1
    CHECK_EQ(libuac::CapturePacketsPerUrb(4000), 64);
    CHECK_EQ(libuac::CapturePacketsPerUrb(1000), 16);    // full speed
    CHECK_EQ(libuac::CapturePacketsPerUrb(500), 8);
    CHECK_EQ(libuac::CapturePacketsPerUrb(62), 1);       // 62 * 16 / 1000 = 0.99: at least one
    CHECK_EQ(libuac::CapturePacketsPerUrb(1), 1);
    CHECK_EQ(libuac::CapturePacketsPerUrb(16000), 128);  // clamped at the usbfs ceiling
    CHECK_EQ(libuac::CapturePacketsPerUrb(0), 1);
}

// ---------------------------------------------------------------------------------------------------------
// The capture window rule and the capture path through the tracker and the sizer
// ---------------------------------------------------------------------------------------------------------

namespace {

using libuac::CapturePacket;
using libuac::CaptureWindowVerdict;

// A device that sends capture frames at a steady rate. Packet p of the stream carries
// floor((p + 1) * rate / packetRate) - floor(p * rate / packetRate) frames, so consecutive windows are contiguous.
class CaptureDevice {
public:
    CaptureDevice(double rate_hz, int packet_rate_hz) : rate_(rate_hz), period_(packet_rate_hz) {}
    int NextFrames() {
        const long long hi = static_cast<long long>(std::floor((index_ + 1) * rate_ / period_));
        const long long lo = static_cast<long long>(std::floor(index_ * rate_ / period_));
        index_++;
        return static_cast<int>(hi - lo);
    }
    std::vector<int> Window(int packets) {
        std::vector<int> w(static_cast<size_t>(packets));
        for (int& f : w) f = NextFrames();
        return w;
    }
private:
    double rate_;
    int period_;
    long long index_ = 0;
};

// The smoothing after n in-band samples of the same value, starting from `seed`: the 0.99 / 0.01 recurrence.
double SmoothedAfter(double seed, double sample, int n) {
    double v = seed;
    for (int i = 0; i < n; i++) v = 0.99 * v + 0.01 * sample;
    return v;
}

constexpr int kBpf = 6;  // bytes of one capture frame in these tests

std::vector<CapturePacket> Whole(const std::vector<int>& frames_per_packet) {
    std::vector<CapturePacket> w;
    for (int f : frames_per_packet) w.push_back({0, f * kBpf});
    return w;
}

// What the stream does with a window: the tracker applies the verdict (the same function the stream calls), and a
// trust grant re-seeds the sizer's accumulator.
struct Answering {
    FeedbackTracker fb;
    PacketSizer sizer;
    bool started = false;
    int rate;
    int pps;

    // The state the open leaves: smoothing at the nominal rate, rate_q16 0.
    Answering(int sample_rate, int packet_rate, int playback_bpf) : rate(sample_rate), pps(packet_rate) {
        fb.Reset();
        fb.smoothed_hz = static_cast<double>(sample_rate);
        sizer.sample_rate_hz = sample_rate;
        sizer.packet_rate_hz = packet_rate;
        sizer.bytes_per_frame = playback_bpf;
        sizer.max_packet_bytes = 1 << 16;
    }
    CaptureWindowVerdict Take(const std::vector<CapturePacket>& w) {
        const auto r = libuac::EvaluateCaptureWindow(w.data(), static_cast<int>(w.size()), kBpf, rate, pps, started);
        const auto o = fb.ApplyWindow(r, static_cast<double>(rate), &started);
        if (o.trust_established) sizer.SeedAccumulatorFromRemainder();
        return r.verdict;
    }
    CaptureWindowVerdict TakeFrames(const std::vector<int>& frames) { return Take(Whole(frames)); }
    // Packet lengths the sizer gives next, as a list.
    std::vector<int> Sizes(int n) {
        std::vector<int> v;
        for (int i = 0; i < n; i++) v.push_back(sizer.Next(fb.trusted, fb.smoothed_hz));
        return v;
    }
};

long long SumOf(const std::vector<int>& v) {
    long long s = 0;
    for (int x : v) s += x;
    return s;
}

}  // namespace

TEST(Window_ThePureRuleAtItsBoundaries) {
    // 128 packets at 8000 packets/s and 48000 Hz: 768 frames expected, and the band is 1 + 0.001 * 768 = 1.768.
    const auto verdict_of = [](int good_packets, int total_frames) {
        // good_packets packets carry the frames between them (equal split plus the remainder in the first ones);
        // the rest carry an error status.
        std::vector<CapturePacket> w(128, CapturePacket{-71, 36});
        for (int p = 0; p < good_packets; p++) {
            const int f = total_frames / good_packets + (p < total_frames % good_packets ? 1 : 0);
            w[static_cast<size_t>(p)] = CapturePacket{0, f * kBpf};
        }
        return libuac::EvaluateCaptureWindow(w.data(), 128, kBpf, 48000, 8000, true);
    };
    // Fewer than half the packets good is a delivery fault; exactly half is enough.
    CHECK(verdict_of(63, 378).verdict == CaptureWindowVerdict::kDeliveryFault);
    CHECK(verdict_of(64, 384).verdict == CaptureWindowVerdict::kSample);
    CHECK(verdict_of(0, 0).verdict == CaptureWindowVerdict::kDeliveryFault);
    // The band, on a full window of 128 good packets: 768 frames expected.
    for (int frames : {767, 768, 769}) CHECK(verdict_of(128, frames).verdict == CaptureWindowVerdict::kSample);
    for (int frames : {766, 770}) CHECK(verdict_of(128, frames).verdict == CaptureWindowVerdict::kBandFault);
    // The rate of a sample: good frames per good packet, at the packet rate.
    CHECK(std::fabs(verdict_of(128, 769).rate_hz - 769.0 / 128.0 * 8000.0) < 1e-6);
    CHECK(std::fabs(verdict_of(64, 384).rate_hz - 384.0 / 64.0 * 8000.0) < 1e-6);
    // A packet whose length is not a whole number of frames is not good, and neither is an errored one.
    {
        std::vector<CapturePacket> w(128, CapturePacket{0, 6 * kBpf});
        w[0] = CapturePacket{0, 40};         // 40 is not a multiple of 6
        w[1] = CapturePacket{-71, 6 * kBpf}; // errored
        const auto r = libuac::EvaluateCaptureWindow(w.data(), 128, kBpf, 48000, 8000, true);
        CHECK(r.verdict == CaptureWindowVerdict::kSample);  // 126 good packets of 6 frames: 756 against 756 expected
        CHECK(std::fabs(r.rate_hz - 48000.0) < 1e-6);
    }
}

TEST(Window_ABeforeStartWindowNeedsEveryPacketGoodAndNonEmpty_AfterStartANonFullOneIsJudgedByTheBand) {
    std::vector<CapturePacket> w(128, CapturePacket{0, 6 * kBpf});
    CHECK(libuac::EvaluateCaptureWindow(w.data(), 128, kBpf, 48000, 8000, false).verdict == CaptureWindowVerdict::kSample);
    w[5] = CapturePacket{0, 0};  // one empty packet
    CHECK(libuac::EvaluateCaptureWindow(w.data(), 128, kBpf, 48000, 8000, false).verdict == CaptureWindowVerdict::kEmptyReap);
    CHECK(libuac::EvaluateCaptureWindow(w.data(), 128, kBpf, 48000, 8000, true).verdict == CaptureWindowVerdict::kBandFault);
    w[5] = CapturePacket{-71, 6 * kBpf};  // one errored packet: 127 good, full length elsewhere
    CHECK(libuac::EvaluateCaptureWindow(w.data(), 128, kBpf, 48000, 8000, false).verdict == CaptureWindowVerdict::kEmptyReap);
}

TEST(Window_ZeroLengthPacketsAreFaultsAndNeverLatchTrust) {
    for (int rate : {44100, 48000, 192000}) {
        for (int zeros : {1, 2}) {
            Answering a(rate, 8000, 8);
            CaptureDevice device(rate, 8000);
            CHECK(a.TakeFrames(device.Window(128)) == CaptureWindowVerdict::kSample);  // a clean first window starts the stream
            CHECK(a.started);
            const int convergence = a.fb.convergence_count;
            const double smoothed = a.fb.smoothed_hz;
            const int64_t published = a.fb.rate_q16;
            const long long anomalies = a.fb.anomalies;
            for (int u = 1; u <= 200; u++) {
                std::vector<int> w = device.Window(128);
                w[10] = 0;
                if (zeros == 2) w[70] = 0;
                CHECK(a.TakeFrames(w) == CaptureWindowVerdict::kBandFault);
                CHECK_EQ(a.fb.anomalies, anomalies + u);
            }
            CHECK_EQ(a.fb.convergence_count, convergence);  // no sample was taken
            CHECK_EQ(a.fb.smoothed_hz, smoothed);
            CHECK_EQ(a.fb.anomaly_streak, 0);
            CHECK(!a.fb.trusted);
            CHECK_EQ(a.fb.rate_q16, published);
            // Nominal sizing: one second of packets carries the nominal frame count.
            CHECK_EQ(SumOf(a.Sizes(8000)) / 8, static_cast<long long>(rate));
        }
    }
}

TEST(Window_ACoalescedZeroLengthPacketLeavesTheWindowAccepted) {
    Answering a(44100, 8000, 8);
    CaptureDevice device(44100.0, 8000);
    CHECK(a.TakeFrames(device.Window(128)) == CaptureWindowVerdict::kSample);
    const int convergence = a.fb.convergence_count;
    const long long anomalies = a.fb.anomalies;
    std::vector<int> w = device.Window(128);
    w[11] += w[10];
    w[10] = 0;
    CHECK(a.TakeFrames(w) == CaptureWindowVerdict::kSample);
    CHECK_EQ(a.fb.convergence_count, convergence + 1);
    CHECK_EQ(a.fb.anomalies, anomalies);
}

TEST(Window_LegitimateWindowsAreNeverRejected_TrustOnTheSixtyFourth) {
    // At 192 kHz a window is 3072 frames, 400 ppm is 1.23 frames, quantisation adds up to 1, and the band is
    // 1 + 0.001 * 3072 = 4.07 frames.
    for (int rate : {44100, 48000, 88200, 96000, 192000}) {
        for (double ppm : {+100.0, -100.0, +400.0, -400.0}) {
            Answering a(rate, 8000, 8);
            CaptureDevice device(rate * (1.0 + ppm * 1e-6), 8000);
            for (int u = 0; u < 300; u++) {
                CHECK(a.TakeFrames(device.Window(128)) == CaptureWindowVerdict::kSample);
                if (u == 62) CHECK(!a.fb.trusted);
                if (u == 63) CHECK(a.fb.trusted);
            }
            CHECK_EQ(a.fb.anomalies, 0LL);
            CHECK_EQ(a.fb.anomaly_streak, 0);
            CHECK_EQ(a.fb.convergence_count, 64);
        }
    }
}

TEST(Window_ASampleIsFormedFromGoodWholeFramePacketsOnly) {
    Answering a(44100, 8000, 8);
    CaptureDevice starter(44100.0, 8000);
    CHECK(a.TakeFrames(starter.Window(128)) == CaptureWindowVerdict::kSample);
    const double before = a.fb.smoothed_hz;
    const int convergence = a.fb.convergence_count;
    const long long anomalies = a.fb.anomalies;
    // 32 packets with an error status, 32 with a partial frame (40 bytes of 6-byte frames), 64 good packets
    // alternating 5 and 6 frames: the rate is 5.5 frames x 8000 = 44000 Hz.
    std::vector<CapturePacket> w(128);
    for (int p = 0; p < 32; p++) w[static_cast<size_t>(p)] = {-71, 36};
    for (int p = 32; p < 64; p++) w[static_cast<size_t>(p)] = {0, 40};
    for (int p = 64; p < 128; p++) w[static_cast<size_t>(p)] = {0, (p % 2 == 0) ? 30 : 36};
    CHECK(a.Take(w) == CaptureWindowVerdict::kSample);
    CHECK(std::fabs(a.fb.smoothed_hz - (0.99 * before + 0.01 * 44000.0)) < 1e-9);
    CHECK_EQ(a.fb.convergence_count, convergence + 1);
    CHECK_EQ(a.fb.anomalies, anomalies);
    CHECK_EQ(a.fb.anomaly_streak, 0);
}

TEST(Window_ExactlyHalfGoodIsASampleAndFewerThanHalfIsADeliveryFaultThatMovesOnlyItsCounter) {
    Answering a(48000, 8000, 8);
    CHECK(a.Take(std::vector<CapturePacket>(128, CapturePacket{0, 36})) == CaptureWindowVerdict::kSample);
    CaptureDevice device(48062.5, 8000);
    for (int u = 1; u < 11; u++) a.TakeFrames(device.Window(128));
    const int convergence = a.fb.convergence_count;
    const double smoothed = a.fb.smoothed_hz;
    const long long anomalies = a.fb.anomalies;
    const long long empty = a.fb.empty_reaps;
    const int streak = a.fb.anomaly_streak;
    const bool trusted = a.fb.trusted;

    std::vector<CapturePacket> w(128, CapturePacket{-71, 36});
    for (int p = 0; p < 63; p++) w[static_cast<size_t>(p)].status = 0;  // 63 good of 128
    CHECK(a.Take(w) == CaptureWindowVerdict::kDeliveryFault);
    CHECK_EQ(a.fb.anomalies, anomalies + 1);
    CHECK_EQ(a.fb.convergence_count, convergence);
    CHECK_EQ(a.fb.smoothed_hz, smoothed);
    CHECK_EQ(a.fb.anomaly_streak, streak);
    CHECK_EQ(a.fb.trusted, trusted);
    CHECK_EQ(a.fb.empty_reaps, empty);

    w.assign(128, CapturePacket{-71, 36});
    for (int p = 0; p < 64; p++) w[static_cast<size_t>(p)].status = 0;  // 64 good of 128
    CHECK(a.Take(w) == CaptureWindowVerdict::kSample);
    CHECK_EQ(a.fb.convergence_count, convergence + 1);
    CHECK_EQ(a.fb.anomalies, anomalies + 1);
}

TEST(Window_ADeliveryFaultNeverStartsTheStreamAndNeverMovesTrustOnceHeld) {
    Answering a(48000, 8000, 8);
    CHECK(a.Take(std::vector<CapturePacket>(128, CapturePacket{-71, 0})) == CaptureWindowVerdict::kDeliveryFault);
    CHECK(!a.started);
    CHECK_EQ(a.fb.convergence_count, 0);
    CHECK_EQ(a.fb.smoothed_hz, 48000.0);  // still the nominal seed
    CHECK_EQ(a.fb.anomalies, 1LL);

    CaptureDevice device(48062.5, 8000);
    for (int u = 0; u < 64; u++) a.TakeFrames(device.Window(128));
    CHECK(a.fb.trusted);
    const double held = a.fb.smoothed_hz;
    for (int u = 0; u < 5; u++) a.Take(std::vector<CapturePacket>(128, CapturePacket{-71, 0}));
    CHECK(a.fb.trusted);
    CHECK_EQ(a.fb.smoothed_hz, held);
    CHECK_EQ(a.fb.anomaly_streak, 0);
}

TEST(Window_SamplesStartAtTheFirstFullWindowAndAPartialFirstWindowMovesNothing) {
    Answering a(44100, 8000, 8);
    // Window 0: nothing sent for the first 10 packets. Read as a sample it would say 44250 Hz.
    std::vector<CapturePacket> w(128, CapturePacket{0, 36});
    for (int p = 0; p < 10; p++) w[static_cast<size_t>(p)].actual = 0;
    CHECK(a.Take(w) == CaptureWindowVerdict::kEmptyReap);
    CHECK(!a.started);
    CHECK_EQ(a.fb.smoothed_hz, 44100.0);
    CHECK_EQ(a.fb.convergence_count, 0);
    CHECK_EQ(a.fb.empty_reaps, 1LL);
    // Window 1: all packets full length but one has an error status: still not a full window.
    w.assign(128, CapturePacket{0, 36});
    w[100].status = -71;
    CHECK(a.Take(w) == CaptureWindowVerdict::kEmptyReap);
    CHECK(!a.started);
    CHECK_EQ(a.fb.smoothed_hz, 44100.0);
    // Window 2: every packet good and non-empty, 5.5 frames on average: sampling starts, at 44000 Hz.
    for (int p = 0; p < 128; p++) w[static_cast<size_t>(p)] = {0, (p % 2 == 0) ? 30 : 36};
    CHECK(a.Take(w) == CaptureWindowVerdict::kSample);
    CHECK(a.started);
    CHECK(std::fabs(a.fb.smoothed_hz - (0.99 * 44100.0 + 0.01 * 44000.0)) < 1e-9);
    CHECK_EQ(a.fb.convergence_count, 1);
}

TEST(Window_AnOutOfBandRateEarnsNoCreditAndTouchesNeitherDiscoveryNorTheStreak) {
    Answering a(48000, 8000, 8);
    CaptureDevice device(24000.0, 8000);  // half the nominal rate: an explicit sample of it would lock shift 1
    for (int u = 0; u < 20; u++) CHECK(a.TakeFrames(device.Window(128)) == CaptureWindowVerdict::kBandFault);
    CHECK(a.fb.discovery == FeedbackDiscovery::kInactive);
    CHECK_EQ(a.fb.shift, 0);
    CHECK_EQ(a.fb.shift_factor, 1.0);
    CHECK_EQ(a.fb.convergence_count, 0);
    CHECK_EQ(a.fb.anomaly_streak, 0);
    CHECK_EQ(a.fb.anomalies, 20LL);
}

TEST(Window_TheWidthGateBelongsToExplicitSamples_ACapturePacketOfAnyWholeFrameSizeIsReadByItsLength) {
    Answering a(48000, 8000, 8);
    // Two 6-byte frames per packet: 16000 Hz, outside the band; it reached the band test, not the width gate.
    CHECK(a.Take(std::vector<CapturePacket>(128, CapturePacket{0, 12})) == CaptureWindowVerdict::kBandFault);
    CHECK_EQ(a.fb.anomaly_streak, 0);
    CHECK_EQ(a.fb.anomalies, 1LL);
    CHECK(!a.started);
    // The same 12 bytes as an explicit arrival is a delivery fault: counted, the streak unmoved. The trust reset
    // between the two keeps the counters.
    a.fb.ResetTrust();
    const std::vector<uint8_t> twelve(12, 0);
    a.fb.Sample(0, 12, twelve.data(), 48000.0);
    CHECK_EQ(a.fb.anomaly_streak, 0);
    CHECK_EQ(a.fb.anomalies, 2LL);
}

TEST(Tracker_ResetTrustClearsTrustAndKeepsOnlyTheTwoCounters) {
    FeedbackTracker t;
    t.Reset();
    t.Arm();
    for (int i = 0; i < 64; i++) Feed(t, 24000.0, 4, 48000.0);  // a locked shift 1 and trust
    CHECK(t.trusted);
    CHECK(t.discovery == FeedbackDiscovery::kLocked);
    t.anomalies = 7;
    t.empty_reaps = 3;
    t.anomaly_streak = 5;
    t.ResetTrust();
    CHECK(!t.trusted);
    CHECK_EQ(t.anomaly_streak, 0);
    CHECK_EQ(t.convergence_count, 0);
    CHECK_EQ(t.convergence_shift, 0);
    CHECK_EQ(t.smoothed_hz, 0.0);
    CHECK_EQ(t.rate_q16, static_cast<int64_t>(0));
    CHECK_EQ(t.width_arrived, 0);
    CHECK(t.discovery == FeedbackDiscovery::kInactive);
    CHECK_EQ(t.shift, 0);
    CHECK_EQ(t.shift_factor, 1.0);
    CHECK_EQ(t.anomalies, 7LL);       // kept
    CHECK_EQ(t.empty_reaps, 3LL);     // kept
}

TEST(Tracker_ApplyRateIsTheBodySampleUses_BandSmoothingConvergenceTrust) {
    FeedbackTracker viaRate, viaSample;
    viaRate.Reset();
    viaSample.Reset();
    for (int i = 0; i < 70; i++) {
        const double rate = (i % 9 == 4) ? 48000.0 * 1.05 : 48004.8;  // some samples out of band
        const auto bytes = ref::Encode(rate, 4);
        const double decoded = DecodeFeedbackSample(bytes.data(), 4);
        const auto a = viaRate.ApplyRate(decoded, 48000.0);
        const auto b = viaSample.Sample(0, 4, bytes.data(), 48000.0);
        CHECK_EQ(a.trust_established, b.trust_established);
    }
    CHECK_EQ(viaRate.smoothed_hz, viaSample.smoothed_hz);
    CHECK_EQ(viaRate.rate_q16, viaSample.rate_q16);
    CHECK_EQ(viaRate.convergence_count, viaSample.convergence_count);
    CHECK_EQ(viaRate.anomalies, viaSample.anomalies);
    CHECK_EQ(viaRate.anomaly_streak, viaSample.anomaly_streak);
    CHECK_EQ(viaRate.trusted, viaSample.trusted);
    // A rate with no nominal to compare against is an anomaly.
    FeedbackTracker t;
    t.Reset();
    t.ApplyRate(48000.0, 0.0);
    CHECK_EQ(t.anomalies, 1LL);
}

// ---------------------------------------------------------------------------------------------------------
// The capture chain: tracker, trust and sizer together
// ---------------------------------------------------------------------------------------------------------

TEST(Chain_ACaptureRateSizesTheOutPacketsAtHighSpeed_ExactAnswersForAWindowOf769Frames) {
    Answering a(48000, 8000, 8);
    for (int len : a.Sizes(100)) CHECK_EQ(len, 48);  // before any sample: nominal, 6 frames of 8 bytes
    CaptureDevice device(48062.5, 8000);             // 769 frames per 128 packets
    for (int u = 0; u < 63; u++) {
        a.TakeFrames(device.Window(128));
        CHECK(!a.fb.trusted);
    }
    CHECK_EQ(a.fb.convergence_count, 63);
    for (int len : a.Sizes(200)) CHECK_EQ(len, 48);  // untrusted: the sizer stays on nominal
    a.TakeFrames(device.Window(128));
    CHECK(a.fb.trusted);
    const double expected = SmoothedAfter(48000.0, 48062.5, 64);
    CHECK(std::fabs(a.fb.smoothed_hz - expected) < 1e-9);
    CHECK_EQ(a.fb.rate_q16, static_cast<int64_t>(a.fb.smoothed_hz * 65536.0));
    CHECK_EQ(a.fb.anomaly_streak, 0);
    const std::vector<int> sizes = a.Sizes(128 * 50);
    for (int len : sizes) CHECK(len == 48 || len == 56);
    const double frames = static_cast<double>(SumOf(sizes) / 8);
    CHECK(std::fabs(frames - expected / 8000.0 * 128 * 50) <= 1.0);
    CHECK(frames > 6.0 * 128 * 50);  // above nominal: the device's rate is followed
}

TEST(Chain_ACaptureRateSizesTheOutPacketsAtFullSpeed) {
    Answering a(48000, 1000, 8);
    for (int len : a.Sizes(100)) CHECK_EQ(len, 384);  // 48 frames of 8 bytes
    CaptureDevice device(48062.5, 1000);              // 769 frames per 16 packets
    for (int u = 0; u < 64; u++) a.TakeFrames(device.Window(16));
    CHECK(a.fb.trusted);
    const double expected = SmoothedAfter(48000.0, 48062.5, 64);
    CHECK(std::fabs(a.fb.smoothed_hz - expected) < 1e-9);
    const std::vector<int> sizes = a.Sizes(16 * 50);
    CHECK(std::fabs(static_cast<double>(SumOf(sizes) / 8) - expected / 1000.0 * 16 * 50) <= 1.0);
}

TEST(Chain_AnOffsetRateWithUnevenWindowsIsFollowedWithinAFewFramesASecond) {
    Answering a(44100, 8000, 8);
    CaptureDevice device(44122.05, 8000);  // 500 ppm off nominal, inside the capture band
    for (int u = 0; u < 800; u++) a.TakeFrames(device.Window(128));  // 0.99^800 leaves under 0.1 Hz of the seed
    CHECK(a.fb.trusted);
    CHECK(std::fabs(static_cast<double>(SumOf(a.Sizes(8000)) / 8) - 44122.05) <= 5.0);
}

TEST(Chain_TheCaptureWayAndTheExplicitWayGiveTheSamePacketSequenceAndTrustTiming) {
    Answering cap(48000, 8000, 8);
    CaptureDevice device(48062.5, 8000);
    for (int u = 0; u < 64; u++) cap.TakeFrames(device.Window(128));
    CHECK(cap.fb.trusted);
    const std::vector<int> fromCapture = cap.Sizes(3000);

    // The explicit run starts from the same smoothing seed the capture run starts from.
    Answering ex(48000, 8000, 8);
    const std::vector<uint8_t> sample = ref::Encode(48062.5, 4);
    for (int i = 0; i < 64; i++) {
        const auto o = ex.fb.Sample(0, 4, sample.data(), 48000.0);
        if (o.trust_established) ex.sizer.SeedAccumulatorFromRemainder();
    }
    CHECK(ex.fb.trusted);
    CHECK_EQ(ex.fb.smoothed_hz, cap.fb.smoothed_hz);
    CHECK(ex.Sizes(3000) == fromCapture);
}

namespace {
struct Drift {
    int trusted_at_window = -1;
    long long worst_frames_after_trust = 0;  // largest |host frames - device frames|, counted from the trust point
};

// Per window the host sizes the OUT packets of the same packet periods, then the device's window is taken. From the
// window in which trust is granted, the host's frames sent and the device's frames delivered are counted.
Drift RunLongChain(int nominal_hz, double true_rate_hz, int windows, bool cold_seed) {
    Answering a(nominal_hz, 8000, 8);
    if (cold_seed) a.fb.smoothed_hz = 0.0;  // the smoothing starts from the first window alone
    CaptureDevice device(true_rate_hz, 8000);
    Drift d;
    long long host = 0, dev = 0;
    for (int u = 0; u < windows; u++) {
        const long long host_frames = SumOf(a.Sizes(128)) / 8;
        const std::vector<int> w = device.Window(128);
        long long dev_frames = 0;
        for (int f : w) dev_frames += f;
        a.TakeFrames(w);
        if (d.trusted_at_window < 0 && a.fb.trusted) d.trusted_at_window = u;
        if (d.trusted_at_window >= 0 && u > d.trusted_at_window) {
            host += host_frames;
            dev += dev_frames;
            d.worst_frames_after_trust = std::max(d.worst_frames_after_trust, std::llabs(host - dev));
        }
    }
    return d;
}
}  // namespace

// Hand figures: a 44.1 kHz device 100 ppm off is 4.41 Hz off nominal; with the smoothing seeded at nominal, the
// share of that error still unlearnt when trust is granted is 0.99^64 = 0.53, and it decays over about 100 windows
// of 16 ms, so the gap is at most 4.41 x 0.53 x 1.6 = 3.7 frames. At 88.2 kHz every figure doubles (7.5 frames).
// A smoothing started from the first window alone, whose 705-frame window reads 37.5 Hz low, would leave
// 37.5 x 0.53 x 1.6 = 32 frames.
TEST(Chain_TheHostStaysWithinAFewFramesOfTheDeviceAfterTrustAt44100) {
    for (double ppm : {+100.0, -100.0}) {
        const Drift d = RunLongChain(44100, 44100.0 * (1.0 + ppm * 1e-6), 2000, false);
        CHECK_EQ(d.trusted_at_window, 63);
        CHECK(d.worst_frames_after_trust <= 5);
    }
}

TEST(Chain_TheHostStaysWithinAFewFramesOfTheDeviceAfterTrustAt88200) {
    for (double ppm : {+100.0, -100.0}) {
        const Drift d = RunLongChain(88200, 88200.0 * (1.0 + ppm * 1e-6), 2000, false);
        CHECK_EQ(d.trusted_at_window, 63);
        CHECK(d.worst_frames_after_trust <= 10);
    }
}

TEST(Chain_ASmoothingStartedFromTheFirstWindowLeavesALargerGap) {
    const double true_rate = 44100.0 * (1.0 + 100e-6);
    const Drift seeded = RunLongChain(44100, true_rate, 2000, false);
    const Drift cold = RunLongChain(44100, true_rate, 2000, true);
    CHECK(cold.worst_frames_after_trust > 20);
    CHECK(cold.worst_frames_after_trust > 4 * seeded.worst_frames_after_trust);
}
