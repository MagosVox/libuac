// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.port.PortSession

/**
 * What was observed after a UAC1 endpoint was asked for a sampling frequency, and the verdict.
 *
 * USB Audio 1.0 §5.2.3.2.3.1 (Table 5-58): a device that cannot honour the requested rate rounds
 * it to the nearest rate it supports and reports the rounded setting when queried with GET_CUR.
 * That readback is the only report of the accepted value the specification defines for this
 * control; a SET_CUR that transferred its three bytes says only that the request arrived.
 */
public data class RateVerification(
    public val requestedRateHz: Int,
    /** The SET_CUR transfer result: 3 means the request transferred. */
    public val setCurResult: Int,
    /** Milliseconds the SET_CUR transfer blocked. */
    public val setCurElapsedMs: Long,
    /** The pause taken before the first read; 0 when SET_CUR failed and no pause was taken. */
    public val settleMs: Long,
    public val budgetMs: Long,
    public val intervalMs: Long,
    /** The reads, in order. Empty when the SET_CUR transfer failed. */
    public val reads: List<RateRead>,
    public val verdict: RateVerdict,
) {
    /** The last plausible value read, or null when no read was plausible. */
    public val finalInformativeHz: Int?
        get() = reads.lastOrNull { it.informative }?.rawHz

    /** Milliseconds the read series occupied: the last read's start plus its own duration. */
    public val seriesElapsedMs: Long
        get() = reads.lastOrNull()?.let { it.atMs + it.elapsedMs } ?: 0L
}

/** One GET_CUR observation. */
public data class RateRead(
    /** The decoded three-byte value, or null when the transfer returned fewer than three bytes. */
    public val rawHz: Int?,
    public val elapsedMs: Long,
    /** Milliseconds after the series started at which the read was issued. */
    public val atMs: Long,
) {
    /** True when this read is a report ([RateReadback.isInformative]); false means absence. */
    public val informative: Boolean get() = RateReadback.isInformative(rawHz)
}

/** How the SET_CUR and read series ended. */
public sealed interface RateVerdict {
    /** Two consecutive plausible reads matched the request, or the last plausible read matched at the deadline (UAC2: a single read matched). */
    public data object Verified : RateVerdict

    /** SET_CUR transferred and no plausible value was ever read; the caller may proceed, knowing nothing confirmed the rate. */
    public data object UnverifiedAccept : RateVerdict

    /** The sequence must not proceed. [reportedHz] is the device's report for [RefusalKind.REPORTED_DIFFERENT_RATE]. */
    public data class Refused(public val kind: RefusalKind, public val reportedHz: Int?) : RateVerdict
}

/** Why a rate request was refused. */
public enum class RefusalKind {
    /** The SET_CUR failed after blocking about its whole timeout: the device did not answer. Inferred from elapsed time. */
    NO_RESPONSE,

    /** The SET_CUR failed promptly: a stall, a short transfer, or a host-side error. */
    TRANSFER_REFUSED,

    /** The device reported a plausible rate other than the one requested. */
    REPORTED_DIFFERENT_RATE,
}

/** What the series loop does after each read. */
internal sealed interface SeriesStep {
    data object Continue : SeriesStep
    data class Stop(val verdict: RateVerdict) : SeriesStep
}

/**
 * The online half of the verdict table, applied after each read over the whole series so far
 * ([reads] ends with the read just taken):
 *
 * 1. Absence (null, zero, or above the ceiling) never forms a verdict and never revokes one.
 * 2. A plausible mismatch before any match means the device has not committed yet: continue.
 * 3. A plausible mismatch after a match refuses at once.
 * 4. Two plausible reads in a row that both match verify; absence between them does not break the run.
 */
internal fun seriesStep(requestedRateHz: Int, reads: List<RateRead>): SeriesStep {
    val latest = reads.lastOrNull() ?: return SeriesStep.Continue
    if (!latest.informative) return SeriesStep.Continue
    val informative = reads.filter { it.informative }
    val latestMatches = latest.rawHz == requestedRateHz
    val earlierMatch = informative.dropLast(1).any { it.rawHz == requestedRateHz }
    return when {
        !latestMatches && earlierMatch ->
            SeriesStep.Stop(RateVerdict.Refused(RefusalKind.REPORTED_DIFFERENT_RATE, latest.rawHz))
        latestMatches && informative.size >= 2 && informative[informative.size - 2].rawHz == requestedRateHz ->
            SeriesStep.Stop(RateVerdict.Verified)
        else -> SeriesStep.Continue
    }
}

/**
 * The verdict at the deadline (or at the read cap, which is treated the same): the last
 * plausible read decides. A match verifies, a mismatch refuses, and no plausible read at all is
 * [RateVerdict.UnverifiedAccept].
 */
internal fun deadlineVerdict(requestedRateHz: Int, reads: List<RateRead>): RateVerdict {
    val last = reads.lastOrNull { it.informative } ?: return RateVerdict.UnverifiedAccept
    return if (last.rawHz == requestedRateHz) {
        RateVerdict.Verified
    } else {
        RateVerdict.Refused(RefusalKind.REPORTED_DIFFERENT_RATE, last.rawHz)
    }
}

/** Classifies a failed SET_CUR by how long it blocked. */
internal fun transferRefusalKind(setCurElapsedMs: Long): RefusalKind =
    if (setCurElapsedMs >= ConfiguratorDefaults.NO_RESPONSE_ELAPSED_FLOOR_MS) {
        RefusalKind.NO_RESPONSE
    } else {
        RefusalKind.TRANSFER_REFUSED
    }

/**
 * Reads the rate back with [read] until [seriesStep] or the budget ends the series, and returns
 * every read with the verdict. [initial] holds reads already taken for this series (UAC2 takes
 * one before deciding to re-read); [seriesStart] is the clock time at which the first of them was
 * issued. Reads are spaced by [ConfiguratorDefaults.READ_SERIES_INTERVAL_MS] and the series ends
 * at [ConfiguratorDefaults.READ_SERIES_BUDGET_MS] after [seriesStart]. The read cap only guards a
 * clock that never advances and ends the series exactly as the deadline does.
 */
internal fun runReadSeries(
    session: PortSession,
    requestedRateHz: Int,
    initial: List<RateRead>,
    seriesStart: Long,
    read: () -> ControlOutcome<Int>,
): Pair<List<RateRead>, RateVerdict> {
    val reads = initial.toMutableList()
    val deadline = seriesStart + ConfiguratorDefaults.READ_SERIES_BUDGET_MS
    while (true) {
        if (reads.isNotEmpty()) {
            when (val step = seriesStep(requestedRateHz, reads)) {
                is SeriesStep.Stop -> return reads to step.verdict
                SeriesStep.Continue -> Unit
            }
            if (reads.size >= ConfiguratorDefaults.READ_SERIES_MAX_READS) break
            session.sleeper.sleepMs(ConfiguratorDefaults.READ_SERIES_INTERVAL_MS)
            if (session.clock.nowMs() >= deadline) break
        }
        val issuedAt = session.clock.nowMs()
        val value = (read() as? ControlOutcome.Answered)?.value
        reads += RateRead(rawHz = value, elapsedMs = session.clock.nowMs() - issuedAt, atMs = issuedAt - seriesStart)
    }
    return reads to deadlineVerdict(requestedRateHz, reads)
}
