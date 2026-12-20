// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.ClockSource
import io.github.magosvox.libuac.descriptor.ControlPresence
import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.diagnostics.code
import io.github.magosvox.libuac.port.PortSession

/**
 * The result of [Uac2ClockConfigurator.configurePreOpen].
 *
 * [readyToOpen] is false only when the rate was refused ([verdict] is [RateVerdict.Refused]). The
 * clock valid poll never changes it; [clockValidPoll] is for the caller to log. It is null when no
 * poll ran (the rate SET_CUR failed and was tolerated).
 */
public data class Uac2ClockOutcome(
    public val readyToOpen: Boolean,
    /** The clock source the rate was set on: the first-pin source behind the plan's terminal. */
    public val clockSourceId: Int,
    /** The rate SET_CUR transfer result: bytes transferred, or a negative or claim failure. */
    public val resultCode: Int,
    public val verdict: RateVerdict,
    /** The plausible rate read back after SET_CUR, or null when none was read. */
    public val readbackRateHz: Int?,
    public val clockValidPoll: ClockValidPollResult?,
    /** Selector SET_CUR requests sent, and how many of them failed. */
    public val selectorRequestsIssued: Int,
    public val selectorRequestsFailed: Int,
) {
    /**
     * True only when the clock read back exactly the requested rate. Pass it to the transport's
     * open call as the permission to interpret feedback by discovery: a discovered rate shift is
     * never the only evidence of the rate, so a session with no readback (every UAC1 session, or a
     * UAC2 clock that gave no plausible answer) is not permitted.
     */
    public val feedbackDiscoveryPermitted: Boolean
        get() = readbackRateHz != null && verdict is RateVerdict.Verified
}

/**
 * UAC2 clock configuration. The order of a stream start is:
 *
 * 0. the caller claims the streaming interface (forced) and waits 60 ms, so bandwidth held by a
 *    previous stream is released before the alt is selected;
 * 1. the selector requests: a Clock Selector Control SET_CUR for every selector on the plan's first-pin path from the
 *    terminal to the clock source, root first, including a selector with a single pin, all under
 *    one claim; the first refused request stops the sequence;
 * 2. the rate request: a Sampling Frequency Control SET_CUR to that first-pin clock source;
 * 3. the settle pause ([ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS]);
 * 4. one rate readback, then the Clock Valid poll;
 * 5. the caller opens the transport, which selects the alt, and starts it.
 *
 * The selector requests, the rate request and the readback are each a claim bracket on the Audio
 * Control interface under the port lock; the valid poll is one bracket, lock held across its pauses.
 * The settle pause is taken outside the lock.
 *
 * Rules, the same for every device ([ConfiguratorDefaults]):
 *
 * - A failed selector request is logged and the sequence goes on.
 * - A failed rate request is tolerated, except when [rateRangeKnown] is false, the request differs
 *   from [baselineRateHz], and the failure is a negative result ([refuseUnverifiedStall]): then
 *   the rate is refused ([RefusalKind.TRANSFER_REFUSED]). A fixed-rate clock may stall the
 *   request, which is harmless when the clock already runs at the requested rate.
 * - After a successful rate request the rate is read back once. A plausible readback ([RateReadback.isInformative])
 *   that differs from the request refuses the rate at once ([RefusalKind.REPORTED_DIFFERENT_RATE]).
 *   An implausible or failed readback is an absence, not an error.
 * - The Clock Valid poll is informational and never stops the open.
 *
 * The rate range is read separately with [Uac2ClockConfigurator.readRateRange].
 */
public object Uac2ClockConfigurator {

    /**
     * Reads the clock source behind [plan]'s terminal (the first-pin source) for its rate ranges.
     * Pass the answer to `planPlayback`, and `answer is RateRange.Ranges` as [configurePreOpen]'s
     * `rateRangeKnown`.
     */
    public fun readRateRange(session: PortSession, plan: Uac2ClockPlan): RateRange {
        val path = ClockResolver.resolve(plan.function, plan.terminalLink)
        val sourceId = checkNotNull(path.clockSourceId) { "plan names a terminal with no resolvable clock source" }
        return RateRangeQuery.query(session, sourceId, plan.function.controlInterface)
    }

    /**
     * The pre-session probe of a rate switch: a bare rate SET_CUR to the first-pin clock source, with
     * no selector requests, no settle pause and no readback. The rate is accepted when the transfer
     * returns 0 or more bytes; a refusal, a transfer error or a failed claim is a failure. After an
     * accepted probe [configurePreOpen] still runs and sends the rate again.
     */
    public fun probeRate(session: PortSession, plan: Uac2ClockPlan): Boolean {
        val path = ClockResolver.resolve(plan.function, plan.terminalLink)
        val sourceId = checkNotNull(path.clockSourceId) { "plan names a terminal with no resolvable clock source" }
        return ClockSourceControl.setRate(session, sourceId, plan.function.controlInterface, plan.requestedRateHz) is ControlOutcome.Answered
    }

    /**
     * @param baselineRateHz the connection's scan baseline (`scanBaseline`). Null is for native DSD
     *   only: it means the requested rate, which keeps the stall guard off. A null `scanBaseline`
     *   is not passed here; it refuses the stream.
     * @param rateRangeKnown false when the rate range could not be read; see the class rules.
     */
    public fun configurePreOpen(
        session: PortSession,
        plan: Uac2ClockPlan,
        settleMs: Long = ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS,
        baselineRateHz: Int? = null,
        rateRangeKnown: Boolean = true,
    ): Uac2ClockOutcome {
        val function = plan.function
        val ac = function.controlInterface
        val requested = plan.requestedRateHz
        val baseline = baselineRateHz ?: requested
        val path = ClockResolver.resolve(function, plan.terminalLink)
        val sourceId = checkNotNull(path.clockSourceId) { "plan names a terminal with no resolvable clock source" }
        val validityControl = function.entities.filterIsInstance<ClockSource>()
            .firstOrNull { it.id == sourceId }?.validityControl ?: ControlPresence.ABSENT

        val selectors = ClockSelectorControl.apply(session, path.selectorControls, ac)
        if (!selectors.ok) session.log(UacLogger.WARN, "clock selector sequence stopped: issued=${selectors.issued}")

        val setCur = ClockSourceControl.setRate(session, sourceId, ac, requested)
        val resultCode = setCur.code
        val succeeded = setCur is ControlOutcome.Answered

        fun outcome(
            ready: Boolean,
            verdict: RateVerdict,
            readback: Int? = null,
            poll: ClockValidPollResult? = null,
        ) = Uac2ClockOutcome(
            readyToOpen = ready,
            clockSourceId = sourceId,
            resultCode = resultCode,
            verdict = verdict,
            readbackRateHz = readback,
            clockValidPoll = poll,
            selectorRequestsIssued = selectors.issued,
            selectorRequestsFailed = selectors.failed,
        )

        if (refuseUnverifiedStall(rateRangeKnown, succeeded, resultCode, requested, baseline)) {
            session.log(UacLogger.ERROR, "SET_CUR failed with the rate range unknown (rc=$resultCode): $requested Hz is unverified (baseline=$baseline Hz)")
            return outcome(false, RateVerdict.Refused(RefusalKind.TRANSFER_REFUSED, null))
        }

        if (settleMs > 0L) {
            session.log(UacLogger.INFO, "post-SET_CUR settle: ${settleMs}ms")
            session.sleeper.sleepMs(settleMs)
        }

        var verdict: RateVerdict = RateVerdict.UnverifiedAccept
        var readbackHz: Int? = null
        if (succeeded) {
            val raw = (ClockSourceControl.readRate(session, sourceId, ac) as? ControlOutcome.Answered)?.value
            val plausible = raw?.takeIf { RateReadback.isInformative(it) }
            if (raw != null && plausible == null) {
                session.log(UacLogger.WARN, "clock readback $raw Hz is not plausible; treated as no report")
            }
            readbackHz = plausible
            if (plausible != null && plausible != requested) {
                session.log(UacLogger.ERROR, "clock readback $plausible Hz differs from the requested $requested Hz")
                return outcome(false, RateVerdict.Refused(RefusalKind.REPORTED_DIFFERENT_RATE, plausible), plausible)
            }
            if (plausible != null) verdict = RateVerdict.Verified
        }

        var poll: ClockValidPollResult? = null
        if (succeeded) {
            poll = ClockSourceControl.pollValid(session, validityControl != ControlPresence.ABSENT, sourceId, ac)
            session.log(UacLogger.INFO, "clock valid poll: $poll")
        }
        return outcome(true, verdict, readbackHz, poll)
    }

    /**
     * True when a failed SET_CUR on a clock whose rate range is unknown should refuse the rate:
     * a negative result and a rate that differs from the baseline (an unknown baseline differs).
     */
    internal fun refuseUnverifiedStall(
        rateRangeKnown: Boolean,
        setCurSucceeded: Boolean,
        setCurResultCode: Int,
        requestedRateHz: Int,
        baselineRateHz: Int?,
    ): Boolean = !rateRangeKnown && !setCurSucceeded && setCurResultCode < 0 && requestedRateHz != baselineRateHz
}
