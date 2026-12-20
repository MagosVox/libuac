// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.magosvox.libuac.volume

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

/**
 * How many device steps one volume gesture moves, and the panel arithmetic that goes with it.
 * Pure functions of a [VolumeRange]; the library stores nothing, so a caller that wants a step
 * count remembered between sessions keeps it itself and passes it to [resolveN].
 *
 * A step count N moves the volume by N times the range's resolution. N is held between [nMin]
 * (a gesture of at least 0.1 dB) and [nMax] (no more than the range holds, and no more than
 * [DEFAULT_COARSE_CAP_DB] unless another cap is given), and defaults to the count nearest
 * [NOMINAL_GESTURE_DB].
 */
public object VolumeSteps {
    /** The gesture size the default step count aims for, in dB. */
    public const val NOMINAL_GESTURE_DB: Float = 1.2f

    /** The largest gesture the default cap allows, in dB. */
    public const val DEFAULT_COARSE_CAP_DB: Float = 6.0f

    /** The smallest gesture a step count may give, in dB. */
    public const val FINE_FLOOR_DB: Float = 0.1f

    /** The largest step count: the whole range or the cap, whichever is smaller; at least 1. */
    public fun nMax(range: VolumeRange, coarseCapDb: Float = DEFAULT_COARSE_CAP_DB): Int {
        val span = range.maxDb - range.usableMinDb
        val byRange = floor(span / range.resDb).toInt()
        val byCap = ceil(coarseCapDb / range.resDb).toInt()
        return minOf(byRange, byCap).coerceAtLeast(1)
    }

    /** The smallest step count: the fewest steps that reach [FINE_FLOOR_DB]; at least 1. */
    public fun nMin(range: VolumeRange): Int = ceil(FINE_FLOOR_DB / range.resDb).toInt().coerceAtLeast(1)

    /** The step count nearest [NOMINAL_GESTURE_DB], held between [nMin] and [nMax]. */
    public fun defaultN(range: VolumeRange, coarseCapDb: Float = DEFAULT_COARSE_CAP_DB): Int {
        val raw = round(NOMINAL_GESTURE_DB / range.resDb).toInt()
        val lo = minOf(nMin(range), nMax(range, coarseCapDb))
        return raw.coerceIn(lo, nMax(range, coarseCapDb))
    }

    /** True when the range leaves no choice of step count ([nMax] is not above [nMin]). */
    public fun collapsed(range: VolumeRange, coarseCapDb: Float = DEFAULT_COARSE_CAP_DB): Boolean =
        nMax(range, coarseCapDb) <= nMin(range)

    /** The size of one gesture of [n] steps, in dB. */
    public fun stepDb(range: VolumeRange, n: Int): Float = n * range.resDb

    /** The number of gesture positions across the range for [n] steps; at least 2. */
    public fun panelMaxVolume(range: VolumeRange, n: Int): Int {
        val span = range.maxDb - range.usableMinDb
        return round(span / (n * range.resDb)).toInt().coerceAtLeast(2)
    }

    /** The gesture position of [db], 0..[panelMaxVolume]. */
    public fun panelCurrentVolume(db: Float, range: VolumeRange, n: Int): Int {
        val idx = round((db - range.usableMinDb) / (n * range.resDb)).toInt()
        return idx.coerceIn(0, panelMaxVolume(range, n))
    }

    /** The volume of gesture position [idx], kept inside the range. */
    public fun stepIndexToDb(idx: Int, range: VolumeRange, n: Int): Float {
        val db = range.usableMinDb + idx * n * range.resDb
        return db.coerceIn(range.usableMinDb, range.maxDb)
    }

    /**
     * The step count to use: [remembered] (or the default) held between [nMin] and [nMax]. With no
     * [range] it is [remembered] or 1, at least 1.
     */
    public fun resolveN(
        remembered: Int?,
        range: VolumeRange?,
        coarseCapDb: Float = DEFAULT_COARSE_CAP_DB,
    ): Int {
        if (range == null) return (remembered ?: 1).coerceAtLeast(1)
        val hi = nMax(range, coarseCapDb)
        val lo = minOf(nMin(range), hi)
        return (remembered ?: defaultN(range, coarseCapDb)).coerceIn(lo, hi)
    }

    /** Decimal places to show a level at: 2 for a resolution finer than 0.1 dB, else 1. */
    public fun labelDecimals(resDb: Float): Int = if (resDb < 0.1f) 2 else 1
}
