// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// Test-side helpers that do not depend on the code under test: the feedback encoder, the FNV-1a hash and text
// renderer of the reference vectors, a plain re-statement of the Bresenham packet sizer, and a reader for the
// reference vector lines.
#pragma once

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <map>
#include <set>
#include <sstream>
#include <string>
#include <vector>

#include "fixtures/reference_vectors.h"

namespace ref {

inline uint64_t Fnv(uint64_t h, uint64_t v) {
    for (int i = 0; i < 8; i++) {
        h ^= (v >> (8 * i)) & 0xff;
        h *= 1099511628211ULL;
    }
    return h;
}
constexpr uint64_t kFnvBasis = 1469598103934665603ULL;

inline uint64_t DoubleBits(double d) {
    uint64_t b;
    std::memcpy(&b, &d, sizeof(b));
    return b;
}

// Bytes of an explicit feedback sample for a rate: 4 bytes 16.16 per microframe, or 3 bytes 10.14 per frame.
inline std::vector<uint8_t> Encode(double rate_hz, int width) {
    std::vector<uint8_t> out(static_cast<size_t>(width), 0);
    const uint32_t raw = (width == 4) ? static_cast<uint32_t>(std::llround(rate_hz / 8000.0 * 65536.0))
                                      : static_cast<uint32_t>(std::llround(rate_hz / 1000.0 * 16384.0));
    for (int i = 0; i < width; i++) out[static_cast<size_t>(i)] = static_cast<uint8_t>((raw >> (8 * i)) & 0xff);
    return out;
}

// The nominal packet length sequence, restated: exact integer accumulation of sample_rate / packet_rate frames,
// a zero-frame packet becomes one frame, a packet above the endpoint maximum is cut to whole frames.
struct NominalSizer {
    int rate, period, bpf, max_packet;
    int remainder = 0;
    long long clamps = 0;
    NominalSizer(int r, int p, int b, int m) : rate(r), period(p), bpf(b), max_packet(m) {}
    int Next() {
        const int num = remainder + rate;
        int frames = num / period;
        remainder = num % period;
        if (frames == 0) frames = 1;
        int len = frames * bpf;
        if (len > max_packet) {
            int mf = max_packet / bpf;
            if (mf < 1) mf = 1;
            len = mf * bpf;
            clamps++;
        }
        return len;
    }
};

// One run of packet lengths reduced to the reference text line.
struct RunStats {
    long long sum = 0;
    int mn = 1 << 30, mx = 0;
    uint64_t hash = kFnvBasis;
    std::string first;
    int n = 0;
    void Add(int len) {
        hash = Fnv(hash, static_cast<uint64_t>(len));
        sum += len;
        if (len < mn) mn = len;
        if (len > mx) mx = len;
        if (n < 16) first += std::to_string(len) + (n < 15 ? "," : "");
        n++;
    }
    std::string Line(const std::string& name) const {
        char buf[640];
        std::snprintf(buf, sizeof(buf), "sizer %s n=%d sum=%lld min=%d max=%d hash=%016llx first=%s", name.c_str(), n,
                      sum, mn, mx, static_cast<unsigned long long>(hash), first.c_str());
        return buf;
    }
};

// ---- the reference vector lines, by section ----
inline std::vector<std::string> Section(const char* name) {
    std::vector<std::string> out;
    bool in = false;
    const std::string marker = std::string("@@") + name;
    for (int i = 0; i < kReferenceVectorLineCount; i++) {
        const std::string l = kReferenceVectorLines[i];
        if (l.rfind("@@", 0) == 0) {
            in = (l == marker);
            continue;
        }
        if (in) out.push_back(l);
    }
    return out;
}

struct Parsed {
    std::string prefix;                      // the words before the first key=value token
    std::map<std::string, std::string> kv;
};

inline Parsed Parse(const std::string& line) {
    Parsed p;
    std::istringstream in(line);
    std::string tok;
    while (in >> tok) {
        const size_t eq = tok.find('=');
        if (eq == std::string::npos) {
            if (p.kv.empty()) p.prefix += (p.prefix.empty() ? "" : " ") + tok;
        } else {
            p.kv[tok.substr(0, eq)] = tok.substr(eq + 1);
        }
    }
    return p;
}

// Compares two lines on every key except `dropped`. Returns an empty string when they agree, else what differs.
inline std::string Diff(const std::string& want, const std::string& got, const std::set<std::string>& dropped) {
    const Parsed a = Parse(want), b = Parse(got);
    std::string why;
    if (a.prefix != b.prefix) why += " prefix[" + a.prefix + " vs " + b.prefix + "]";
    for (const auto& [k, v] : a.kv) {
        if (dropped.count(k)) continue;
        auto it = b.kv.find(k);
        if (it == b.kv.end()) {
            why += " " + k + "[missing]";
        } else if (it->second != v) {
            why += " " + k + "[" + v + " vs " + it->second + "]";
        }
    }
    for (const auto& [k, v] : b.kv) {
        if (!dropped.count(k) && !a.kv.count(k)) why += " " + k + "[extra]";
    }
    return why;
}

}  // namespace ref
