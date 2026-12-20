// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// A minimal self-registering test harness: TEST(name) { ... }, CHECK / CHECK_EQ / CHECK_STREQ.
// A failed check records the failure and continues; the process exits non-zero when any test failed.
// Usage: <binary> [substring-filter]
#pragma once

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <sstream>
#include <string>
#include <vector>

namespace uactest {

struct Case {
    const char* name;
    void (*fn)();
};

inline std::vector<Case>& Registry() {
    static std::vector<Case> r;
    return r;
}

struct Registrar {
    Registrar(const char* name, void (*fn)()) { Registry().push_back({name, fn}); }
};

struct State {
    int failed_checks = 0;
    int total_checks = 0;
};

inline State& Current() {
    static State s;
    return s;
}

inline void Fail(const char* file, int line, const std::string& what) {
    Current().failed_checks++;
    std::fprintf(stderr, "    FAIL %s:%d: %s\n", file, line, what.c_str());
}

template <typename A, typename B>
inline void CheckEq(const A& a, const B& b, const char* ea, const char* eb, const char* file, int line) {
    Current().total_checks++;
    if (!(a == b)) {
        std::ostringstream o;
        o << ea << " == " << eb << " (got " << a << " vs " << b << ")";
        Fail(file, line, o.str());
    }
}

inline int RunAll(int argc, char** argv) {
    const char* filter = argc > 1 ? argv[1] : nullptr;
    int ran = 0, failed = 0;
    for (const Case& c : Registry()) {
        if (filter && !std::strstr(c.name, filter)) continue;
        Current() = State{};
        const auto t0 = std::chrono::steady_clock::now();
        c.fn();
        const double ms =
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        ran++;
        if (Current().failed_checks) {
            failed++;
            std::fprintf(stderr, "[FAIL] %s (%d of %d checks failed, %.0f ms)\n", c.name,
                         Current().failed_checks, Current().total_checks, ms);
        } else {
            std::fprintf(stdout, "[ ok ] %s (%d checks, %.0f ms)\n", c.name, Current().total_checks, ms);
        }
    }
    std::fprintf(stdout, "%d tests run, %d passed, %d failed\n", ran, ran - failed, failed);
    return failed ? 1 : 0;
}

}  // namespace uactest

#define UAC_CAT2(a, b) a##b
#define UAC_CAT(a, b) UAC_CAT2(a, b)
#define TEST(name)                                                                      \
    static void UAC_CAT(test_fn_, name)();                                              \
    static ::uactest::Registrar UAC_CAT(test_reg_, name)(#name, &UAC_CAT(test_fn_, name)); \
    static void UAC_CAT(test_fn_, name)()

#define CHECK(cond)                                                    \
    do {                                                               \
        ::uactest::Current().total_checks++;                           \
        if (!(cond)) ::uactest::Fail(__FILE__, __LINE__, #cond);       \
    } while (0)
#define CHECK_EQ(a, b) ::uactest::CheckEq((a), (b), #a, #b, __FILE__, __LINE__)
#define CHECK_STREQ(a, b) ::uactest::CheckEq(std::string(a), std::string(b), #a, #b, __FILE__, __LINE__)
