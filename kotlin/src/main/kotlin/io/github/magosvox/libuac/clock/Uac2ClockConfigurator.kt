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
 * [readyToOpen] is false when the rate was refused ([verdict] is [RateVerdict.Refused]) or when
 * the clock is declared to report validity and did not report valid ([clockValidPoll] is
 * [ClockValidPollResult.NOT_VALID] or [ClockValidPollResult.TIMED_OUT_UNKNOWN]).
 * [clockValidPoll] is null when no poll ran (the rate SET_CUR failed and was tolerated).
 */
public data class Uac2ClockOutcome(
    public val readyToOpen: Boolean,
    /** The clock source the rate was set on, after following the active selector pins. */
    public val clockSourceId: Int,
    /** The clock source's declared rate ranges, or why they could not be read. */
    public val rateRange: RateRange,
    /** The rate the clock ran at before SET_CUR, or null when it was not read plausibly. */
    public val baselineRateHz: Int?,
    /** The rate SET_CUR transfer result: bytes transferred, or a negative or claim failure. */
    public val resultCode: Int,
    public val verdict: RateVerdict,
    /** The last plausible rate read back after SET_CUR, or null when none was read. */
    public val readbackRateHz: Int?,
    public val clockValidPoll: ClockValidPollResult?,
    /** Selector SET_CUR requests sent, and how many of them failed. */
    public val selectorRequestsIssued: Int,
    public val selectorRequestsFailed: Int,
)

/**
 * UAC2 clock configuration, run before the streaming alt is selected. The order contract
 * (the Linux driver, `sound/usb/endpoint.c` lines 1522-1530: for UAC2 the clock rate is set
 * first and the alternate setting selected last) is:
 *
 * 1. each Clock Selector on the path is read; a host-programmable selector whose active pin
 *    differs from the first-pin path is set to that pin, any other selector is followed to its
 *    active pin (`sound/usb/clock.c` lines 326-420); the rate range and the current rate of the
 *    resulting clock source are read; then the rate SET_CUR is sent to that source;
 * 2. the settle pause ([ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS]);
 * 3. the rate readback, then the Clock Valid poll;
 * 4. the caller claims the streaming interface (forced) and selects the alt; the transport starts last.
 *
 * Each request is its own claim bracket on the Audio Control interface, under the port lock. The
 * settle pause is taken outside the lock.
 *
 * Rules, the same for every device ([ConfiguratorDefaults]):
 *
 * - A failed selector request is logged and the sequence goes on.
 * - A failed rate SET_CUR is tolerated, except when the rate range could not be read, the request
 *   differs from the baseline rate, and the failure is a negative result ([refuseUnverifiedStall]):
 *   then the rate is refused ([RefusalKind.TRANSFER_REFUSED]). A fixed-rate clock may stall the
 *   request, which is harmless when the clock already runs at the requested rate.
 * - A plausible readback ([RateReadback.isInformative]) that differs from the request is read
 *   again, as the UAC1 series reads ([runReadSeries]), before the rate is refused
 *   ([RefusalKind.REPORTED_DIFFERENT_RATE]). An implausible or failed readback is an absence,
 *   not an error.
 * - A clock that reports not valid, or declares the control and gives no usable answer within the
 *   budget, is not ready to open. A clock without the control is.
 */
public object Uac2ClockConfigurator {

    public fun configurePreOpen(
        session: PortSession,
        plan: Uac2ClockPlan,
        settleMs: Long = ConfiguratorDefaults.POST_SET_CUR_SETTLE_MS,
    ): Uac2ClockOutcome {
        val function = plan.function
        val ac = function.controlInterface
        val requested = plan.requestedRateHz
        val firstPath = ClockResolver.resolve(function, plan.terminalLink)
        val wantedPins = firstPath.selectorControls.associate { it.selectorEntityId to it.chosenSourceIndex }
        var selectorsIssued = 0
        var selectorsFailed = 0

        val followed = ClockResolver.follow(function, plan.terminalLink) { selector ->
            val wanted = wantedPins[selector.id]
            if (selector.sourceIds.size == 1) return@follow 1
            val active = (ClockSelectorControl.read(session, selector.id, ac) as? ControlOutcome.Answered)
                ?.value?.takeIf { it in 1..selector.sourceIds.size }
            if (selector.selectorControl == ControlPresence.HOST_PROGRAMMABLE && wanted != null && active != wanted) {
                selectorsIssued++
                if (ClockSelectorControl.write(session, SelectorControl(selector.id, wanted), ac) is ControlOutcome.Answered) {
                    wanted
                } else {
                    selectorsFailed++
                    session.log(UacLogger.WARN, "clock selector ${selector.id}: SET_CUR to pin $wanted failed")
                    active ?: wanted
                }
            } else {
                active ?: wanted ?: 1
            }
        }
        val sourceId = checkNotNull(followed.clockSourceId ?: firstPath.clockSourceId) {
            "plan names a terminal with no resolvable clock source"
        }
        val validityControl = function.entities.filterIsInstance<ClockSource>()
            .firstOrNull { it.id == sourceId }?.validityControl ?: ControlPresence.ABSENT

        val rateRange = RateRangeQuery.query(session, sourceId, ac)
        val baseline = (ClockSourceControl.readRate(session, sourceId, ac) as? ControlOutcome.Answered)
            ?.value?.takeIf { RateReadback.isInformative(it) }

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
            rateRange = rateRange,
            baselineRateHz = baseline,
            resultCode = resultCode,
            verdict = verdict,
            readbackRateHz = readback,
            clockValidPoll = poll,
            selectorRequestsIssued = selectorsIssued,
            selectorRequestsFailed = selectorsFailed,
        )

        if (refuseUnverifiedStall(rateRange is RateRange.Ranges, succeeded, resultCode, requested, baseline)) {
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
            val seriesStart = session.clock.nowMs()
            val first = ClockSourceControl.readRate(session, sourceId, ac)
            val firstRead = RateRead(
                rawHz = (first as? ControlOutcome.Answered)?.value,
                elapsedMs = session.clock.nowMs() - seriesStart,
                atMs = 0L,
            )
            when {
                !firstRead.informative -> {
                    session.log(UacLogger.WARN, "clock readback ${firstRead.rawHz} Hz is not plausible; treated as no report")
                }
                firstRead.rawHz == requested -> {
                    verdict = RateVerdict.Verified
                    readbackHz = firstRead.rawHz
                }
                else -> {
                    session.log(UacLogger.WARN, "clock readback ${firstRead.rawHz} Hz differs from the requested $requested Hz; reading again")
                    val (reads, seriesVerdict) = runReadSeries(session, requested, listOf(firstRead), seriesStart) {
                        ClockSourceControl.readRate(session, sourceId, ac)
                    }
                    verdict = seriesVerdict
                    readbackHz = reads.lastOrNull { it.informative }?.rawHz
                }
            }
            if (verdict is RateVerdict.Refused) return outcome(false, verdict, readbackHz)
        }

        var poll: ClockValidPollResult? = null
        if (succeeded) {
            poll = ClockSourceControl.pollValid(session, validityControl != ControlPresence.ABSENT, sourceId, ac)
            session.log(UacLogger.INFO, "clock valid poll: $poll")
        }
        val clockReady = poll != ClockValidPollResult.NOT_VALID && poll != ClockValidPollResult.TIMED_OUT_UNKNOWN
        return outcome(clockReady, verdict, readbackHz, poll)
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
