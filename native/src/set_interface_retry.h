// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * set_interface_retry.h -- bounded retry of the SET_INTERFACE request that selects an alternate setting.
 *
 * Header-only and free of Linux and USB headers. The request and the sleep are passed in, so a host test can
 * script both.
 *
 * A first-try success issues exactly one request and never sleeps; every wait and every further request
 * follows a refusal.
 *
 * Which refusals retry (ClassifySetInterfaceErrno). Mainline Linux (sound/usb/endpoint.c, endpoint_set_interface)
 * retries a refused select up to five times with steps of 5 to 80 ms; this walk makes at most the caller's number
 * of attempts, waiting 5/10/20/40 ms and then 40 ms again before each retry. The transient errnos (EPROTO,
 * EINTR, EPIPE, EIO, EBUSY, ENOSPC, ENOMEM) retry on this schedule,
 * ETIMEDOUT retries at most once per walk (each timed-out attempt costs the kernel's whole control timeout), and
 * every other errno stops at once. EINTR is an interruption, not a device fault, and waits 0 ms.
 *
 * Backoff before retry k (k = 0..3) is 5, 10, 20, 40 ms; a later retry waits 40 ms.
 *
 * The alternate-0 bounce that precedes the select spends the walk's one timeout allowance only if it timed
 * out; the caller then passes timeout_already_seen = true and the first ETIMEDOUT in the loop ends the call,
 * so a walk costs at most two kernel control timeouts.
 */
#ifndef LIBUAC_SET_INTERFACE_RETRY_H
#define LIBUAC_SET_INTERFACE_RETRY_H

#include <cerrno>
#include <functional>

namespace libuac {

enum class SetInterfaceErrnoClass { kTransient, kTimeout, kFatal };

/** Classifies the errno of a refused SET_INTERFACE: retry freely, retry once, or stop. */
inline SetInterfaceErrnoClass ClassifySetInterfaceErrno(int err) {
    switch (err) {
        case EPROTO:
        case EINTR:
        case EPIPE:
        case EIO:
        case EBUSY:
        case ENOSPC:
        case ENOMEM:
            return SetInterfaceErrnoClass::kTransient;
        case ETIMEDOUT:
            return SetInterfaceErrnoClass::kTimeout;
        default:
            return SetInterfaceErrnoClass::kFatal;
    }
}

/** The outcome of one RunSetInterfaceWithRetry call. last_errno is 0 on success. */
struct SetInterfaceRetryResult {
    bool ok;
    int last_errno;
    int attempts;
    bool timeout_seen;  // true if the caller seeded it or any attempt in this call returned ETIMEDOUT
};

/** Microseconds to wait before retry number retry_index (counted from 0) after errno err; EINTR waits none. */
inline int SetInterfaceBackoffUs(int retry_index, int err) {
    if (err == EINTR) return 0;
    if (retry_index < 0) retry_index = 0;
    if (retry_index > 3) return 40000;
    return 5000 << retry_index;
}

/**
 * Runs the select with at most attempt_cap attempts (a cap below 1 counts as 1). ioctl_fn returns 0 on
 * success, otherwise the positive errno. sleep_us_fn is called only with a positive wait, only between
 * attempts (never after the last). timeout_already_seen seeds timeout_seen.
 */
inline SetInterfaceRetryResult RunSetInterfaceWithRetry(int attempt_cap,
                                                        const std::function<int()>& ioctl_fn,
                                                        const std::function<void(int)>& sleep_us_fn,
                                                        bool timeout_already_seen = false) {
    if (attempt_cap < 1) attempt_cap = 1;
    SetInterfaceRetryResult result{false, 0, 0, timeout_already_seen};
    for (int attempt = 0; attempt < attempt_cap; ++attempt) {
        result.attempts = attempt + 1;
        const int err = ioctl_fn();
        if (err == 0) {
            result.ok = true;
            result.last_errno = 0;
            return result;
        }
        result.last_errno = err;
        const SetInterfaceErrnoClass cls = ClassifySetInterfaceErrno(err);
        if (cls == SetInterfaceErrnoClass::kFatal) return result;
        if (cls == SetInterfaceErrnoClass::kTimeout) {
            if (result.timeout_seen) return result;
            result.timeout_seen = true;
        }
        if (attempt + 1 < attempt_cap) {
            const int wait_us = SetInterfaceBackoffUs(attempt, err);
            if (wait_us > 0) sleep_us_fn(wait_us);
        }
    }
    return result;
}

}  // namespace libuac

#endif
