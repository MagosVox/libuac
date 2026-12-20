// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.diagnostics.code
import io.github.magosvox.libuac.port.PortSession

/**
 * The result of [Uac1EndpointConfigurator.configurePostOpen].
 *
 * [readyToOpen] is false only when the rate was refused ([verification] then holds a
 * [RateVerdict.Refused]). [acceptedRateHz] is the requested rate after a verified or unverified
 * acceptance, and null when no SET_CUR was sent (the endpoint has no sampling frequency control)
 * or the rate was refused. [resultCode] is the SET_CUR transfer result, null when none was sent;
 * [verification] is null exactly then.
 */
public data class Uac1RateOutcome(
    public val readyToOpen: Boolean,
    public val resultCode: Int?,
    public val acceptedRateHz: Int?,
    public val verification: RateVerification?,
)

/**
 * UAC1 endpoint rate configuration. The caller claims the streaming interface (forced), waits
 * 60 ms and opens the transport, which selects the alt; run this after that open: the
 * Sampling Frequency Control addresses the isochronous endpoint, which exists only in an
 * operating alt (USB Audio 1.0 §3.7.2 and §5.2.3.2.3.1). The specification states no order; this
 * one matches the Linux driver, which selects the interface before it sets the endpoint rate for
 * UAC1 (`sound/usb/endpoint.c`, v7.3-rc7, lines 1504-1522).
 *
 * The decision is keyed on bit D0 of the class-specific endpoint descriptor's `bmAttributes`
 * (UAC1 Table 4-21), not on how many rates the alt lists:
 *
 * - D0 clear: the endpoint runs at the rate its alt fixed; nothing is sent.
 * - D0 set: always SET_CUR. A transfer that does not move all three bytes is a refusal.
 *   Otherwise the sequence pauses for the settle time and reads the rate back repeatedly until
 *   the verdict table in [seriesStep] and [deadlineVerdict] decides.
 *
 * A refusal is reported in the returned outcome; nothing is thrown. Blocking time is bounded:
 * SET_CUR (up to 1000 ms), the settle, the 500 ms read budget, one read that may straddle the
 * deadline (up to 1000 ms), and one 25 ms pause.
 */
public object Uac1EndpointConfigurator {

    public fun configurePostOpen(
        session: PortSession,
        plan: Uac1ClockPlan,
        settleMs: Long = ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS,
    ): Uac1RateOutcome {
        val endpointAddress = plan.endpointAddress
        val requestedRateHz = plan.requestedRateHz
        val endpoint = "0x${endpointAddress.toString(16)}"
        if (!plan.samplingFrequencyControl) {
            session.log(UacLogger.INFO, "UAC1 SET_CUR skipped: endpoint $endpoint has no sampling frequency control")
            return Uac1RateOutcome(readyToOpen = true, resultCode = null, acceptedRateHz = null, verification = null)
        }

        val setCurStart = session.clock.nowMs()
        val setCur = Uac1EndpointRate.setRate(session, endpointAddress, requestedRateHz)
        val setCurElapsedMs = session.clock.nowMs() - setCurStart
        val resultCode = setCur.code

        if (setCur !is ControlOutcome.Answered) {
            val kind = transferRefusalKind(setCurElapsedMs)
            session.log(UacLogger.ERROR, "UAC1 SET_CUR $kind: result=$resultCode after ${setCurElapsedMs}ms ($requestedRateHz Hz, endpoint $endpoint)")
            val verification = RateVerification(
                requestedRateHz = requestedRateHz,
                setCurResult = resultCode,
                setCurElapsedMs = setCurElapsedMs,
                settleMs = 0L,
                budgetMs = ConfiguratorDefaults.READ_SERIES_BUDGET_MS,
                intervalMs = ConfiguratorDefaults.READ_SERIES_INTERVAL_MS,
                reads = emptyList(),
                verdict = RateVerdict.Refused(kind, reportedHz = null),
            )
            return Uac1RateOutcome(false, resultCode, null, verification)
        }

        if (settleMs > 0L) {
            session.log(UacLogger.INFO, "UAC1 post-SET_CUR settle: ${settleMs}ms")
            session.sleeper.sleepMs(settleMs)
        }

        val seriesStart = session.clock.nowMs()
        val (reads, verdict) = runReadSeries(session, requestedRateHz, emptyList(), seriesStart) {
            Uac1EndpointRate.readRate(session, endpointAddress)
        }
        val verification = RateVerification(
            requestedRateHz = requestedRateHz,
            setCurResult = resultCode,
            setCurElapsedMs = setCurElapsedMs,
            settleMs = settleMs,
            budgetMs = ConfiguratorDefaults.READ_SERIES_BUDGET_MS,
            intervalMs = ConfiguratorDefaults.READ_SERIES_INTERVAL_MS,
            reads = reads,
            verdict = verdict,
        )
        session.log(UacLogger.INFO, "UAC1 rate verdict $verdict after ${reads.size} read(s) for $requestedRateHz Hz (endpoint $endpoint)")
        return when (verdict) {
            is RateVerdict.Refused -> Uac1RateOutcome(false, resultCode, null, verification)
            else -> Uac1RateOutcome(true, resultCode, requestedRateHz, verification)
        }
    }
}
