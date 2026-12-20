// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.AudioFunction

/** What a configurator needs to set the stream's sampling rate; built by `planPlayback`. */
public sealed interface ClockPlan {
    /** The sampling rate to configure, in Hz. */
    public val requestedRateHz: Int
}

/**
 * A UAC2 stream: the rate is set on the clock source behind the stream's terminal. The clock
 * path is resolved from [function] and [terminalLink] when the configurator runs, because the
 * active input pin of a selector is read from the device then.
 */
public data class Uac2ClockPlan(
    public val function: AudioFunction,
    public val terminalLink: Int,
    override val requestedRateHz: Int,
) : ClockPlan

/**
 * A UAC1 stream: the rate is set on the data endpoint when [samplingFrequencyControl] (bit D0 of
 * the class-specific endpoint descriptor) is set, and not at all otherwise.
 */
public data class Uac1ClockPlan(
    public val endpointAddress: Int,
    public val samplingFrequencyControl: Boolean,
    override val requestedRateHz: Int,
) : ClockPlan
