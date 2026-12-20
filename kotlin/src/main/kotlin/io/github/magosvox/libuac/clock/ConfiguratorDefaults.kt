// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

/**
 * The values the clock sequences run with. They are the same for every device: the library keeps
 * no per-device table, so there is nothing to look a device up in.
 */
public object ConfiguratorDefaults {
    /** Pause after a successful rate SET_CUR, before the readback, so the clock can settle. */
    public const val POST_SET_CUR_SETTLE_MS: Long = 50L

    /** The Clock Valid poll: longest time spent, and the pause between polls. */
    public const val CLOCK_VALID_POLL_BUDGET_MS: Long = 500L
    public const val CLOCK_VALID_POLL_INTERVAL_MS: Long = 25L

    /** The UAC1 readback series: longest time spent after the settle, and the pause between reads. */
    public const val READ_SERIES_BUDGET_MS: Long = 500L
    public const val READ_SERIES_INTERVAL_MS: Long = 25L

    /** Safety cap on UAC1 reads; the time budget ends the series first at the values above. */
    public const val READ_SERIES_MAX_READS: Int = ((READ_SERIES_BUDGET_MS / READ_SERIES_INTERVAL_MS) * 4).toInt()

    /**
     * A failed UAC1 SET_CUR that blocked at least this long is reported as no response; a
     * failure that returned sooner is reported as a refusal. The value sits 100 ms below
     * the UAC1 transfer timeout (1000 ms). This is an inference from elapsed time: most host APIs return
     * the same negative count for a stall, a timeout and a disconnect.
     */
    public const val NO_RESPONSE_ELAPSED_FLOOR_MS: Long = 900L

    /**
     * A readback is trusted only when it is above zero and no higher than this ceiling. Zero and
     * negative values mean the device gave no report; larger values cannot be a rate this library
     * would have requested.
     */
    public const val READBACK_CEILING_HZ: Int = 6_000_000

    /** Transfer timeouts, in milliseconds. */
    internal const val RANGE_TIMEOUT_MS: Int = 1000
    internal const val SET_CUR_TIMEOUT_MS: Int = 1000
    internal const val SELECTOR_TIMEOUT_MS: Int = 1000
    internal const val READBACK_TIMEOUT_MS: Int = 250
    internal const val CLOCK_VALID_TIMEOUT_MS: Int = 250
    internal const val UAC1_TRANSFER_TIMEOUT_MS: Int = 1000
}
