// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.plan

import io.github.magosvox.libuac.clock.ClockResolver
import io.github.magosvox.libuac.clock.RateRange
import io.github.magosvox.libuac.descriptor.AltFormat
import io.github.magosvox.libuac.descriptor.EndpointPath
import io.github.magosvox.libuac.descriptor.UacConfiguration
import io.github.magosvox.libuac.descriptor.UacVersion

/**
 * Whether a stream may switch the clock to the source's own rate.
 *
 * - [UAC1_PROVISIONAL]: a UAC1 device whose alts list the rate. The rate is set after the open
 *   (`Uac1EndpointConfigurator`); there is no pre-open probe.
 * - [UAC2_PROVISIONAL]: a UAC2 device whose rate range was read and lists the rate. Probe the
 *   clock first ([io.github.magosvox.libuac.clock.Uac2ClockConfigurator.probeRate]).
 * - [BASELINE_LOCKED]: stay at the scan baseline.
 */
public enum class RateSwitchMode { UAC1_PROVISIONAL, UAC2_PROVISIONAL, BASELINE_LOCKED }

/**
 * Decides the [RateSwitchMode] for a source at [sourceRateHz]. [refused] is the set of rates this
 * connection's clock has refused a probe: the caller keeps one set per connection, adds a rate to
 * it on a refused probe, and clears it only when the device is attached again. The rules, first
 * match wins:
 *
 * 1. the source rate is in [refused]: [RateSwitchMode.BASELINE_LOCKED];
 * 2. it equals [scanRateHz]: BASELINE_LOCKED;
 * 3. no alt lists it: BASELINE_LOCKED;
 * 4. the device is UAC1: [RateSwitchMode.UAC1_PROVISIONAL];
 * 5. [rateRange] is a successful read: [RateSwitchMode.UAC2_PROVISIONAL];
 * 6. otherwise BASELINE_LOCKED.
 *
 * An alt lists a rate by the same rule as [planPlayback] (a UAC2 alt needs its clock to resolve and
 * the rate to be in the admitted set of [rateRange]; null or unreadable means the standard set).
 * No device is known to switch or known to refuse in advance, so there are no further rules.
 *
 * The rate to request: the source's rate unless the mode is BASELINE_LOCKED; under
 * [FidelityPolicy.WIDE] always the scan baseline, with no mode asked for. Native DSD requests its
 * own rate and does not use this function.
 *
 * Flow for a UAC2 stream: request the rate above; with UAC2_PROVISIONAL plan at that rate, probe
 * the clock with `Uac2ClockConfigurator.probeRate`; on a refusal add the rate to [refused], plan
 * again at [scanRateHz] with BASELINE_LOCKED and go on. After an accepted probe
 * `configurePreOpen` still sets the rate again.
 */
public fun rateSwitchMode(
    configuration: UacConfiguration,
    sourceRateHz: Int,
    scanRateHz: Int,
    refused: Set<Int>,
    rateRange: RateRange? = null,
): RateSwitchMode {
    if (sourceRateHz in refused) return RateSwitchMode.BASELINE_LOCKED
    if (sourceRateHz == scanRateHz) return RateSwitchMode.BASELINE_LOCKED
    val function = configuration.function ?: return RateSwitchMode.BASELINE_LOCKED
    val uac2Rates = admittedRatesOf(rateRange)
    val advertised = profiles(configuration).any { (alt, format) ->
        val clockOk = function.version != UacVersion.UAC2 ||
            alt.terminalLink?.let { ClockResolver.resolve(function, it).clockSourceId } != null
        clockOk && listsRate(format, sourceRateHz, uac2Rates, dsd = false)
    }
    return when {
        !advertised -> RateSwitchMode.BASELINE_LOCKED
        function.version == UacVersion.UAC1 -> RateSwitchMode.UAC1_PROVISIONAL
        rateRange is RateRange.Ranges -> RateSwitchMode.UAC2_PROVISIONAL
        else -> RateSwitchMode.BASELINE_LOCKED
    }
}

/** The alts that carry a playback data endpoint and a format, in descriptor order. */
private fun profiles(configuration: UacConfiguration) =
    configuration.function?.streams.orEmpty().flatMap { it.alts }.mapNotNull { alt ->
        val format = alt.format as? AltFormat.Typed
        if (alt.path is EndpointPath.Streaming && format != null) alt to format else null
    }

/**
 * The rate the device was probed at when it was attached, found once and kept for the connection;
 * it is the rate a stream falls back to. Null means the device cannot be planned at all (no alt
 * plans at the probe rate): refuse to play, do not substitute the request's rate.
 *
 * The probe rate comes from the first alt that has a playback data endpoint and a format, in
 * descriptor order: 48000, else 44100, else 96000, else the lowest listed rate of at least 32000,
 * else the lowest listed, else the start of a continuous range, else 48000. The alt's channel
 * count is used (2 when it has none). The baseline is the rate of the plan [planPlayback] makes for
 * that request under [FidelityPolicy.WIDE].
 */
public fun scanBaseline(configuration: UacConfiguration, rateRange: RateRange? = null): Int? {
    val (alt, format) = profiles(configuration).firstOrNull() ?: return null
    val function = configuration.function ?: return null
    val uac2Rates = admittedRatesOf(rateRange)
    val rates = format.rates
    val listed: Set<Int> = if (rates == null) {
        if (alt.terminalLink?.let { ClockResolver.resolve(function, it).clockSourceId } != null) uac2Rates else emptySet()
    } else {
        rates.discrete.toSet() + (rates.continuous?.let { continuousExpansion(it.first, it.last) } ?: emptyList())
    }
    val probeRate = when {
        48000 in listed -> 48000
        44100 in listed -> 44100
        96000 in listed -> 96000
        else -> listed.filter { it >= 32000 }.minOrNull() ?: listed.minOrNull() ?: rates?.continuous?.first ?: 48000
    }
    val channels = format.channels.takeIf { it > 0 } ?: 2
    val result = planPlayback(configuration, PlaybackRequest(probeRate, channels), FidelityPolicy.WIDE, rateRange)
    return (result as? PlaybackPlanResult.Planned)?.plan?.sampleRateHz
}
