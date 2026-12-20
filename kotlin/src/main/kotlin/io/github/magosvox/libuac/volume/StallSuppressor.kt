// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.magosvox.libuac.volume

/**
 * Counts volume write failures so a caller can stop sending to a unit that keeps refusing, and
 * tells a dead left or right channel from a dead unit. Kept in memory only: nothing is stored.
 *
 * - Unit level: [recordOutcome] counts consecutive failures; at [threshold] failures in a row
 *   [isSuppressed] turns true and stays true until [reset]. A success before the threshold
 *   restarts the count. Once suppressed, further outcomes are ignored.
 * - Per channel: [recordPerChannelOutcome] counts each side's consecutive failures. When one side
 *   has failed [threshold] times in a row while the other has not failed since its last success, it
 *   returns that side's [DeadChannelSignal] once; the signal is raised again only after that side
 *   has succeeded and then failed again.
 *
 * Not synchronized beyond volatile fields: one writer at a time is assumed.
 */
public class StallSuppressor(private val threshold: Int = DEFAULT_THRESHOLD) {

    public companion object {
        /** Consecutive failures that suppress a unit. */
        public const val DEFAULT_THRESHOLD: Int = 3
    }

    /** Which side of a stereo pair has stopped answering. */
    public enum class DeadChannelSignal { LEFT_DEAD, RIGHT_DEAD }

    @Volatile
    private var consecutiveFailures: Int = 0

    /** True once [threshold] consecutive failures have been recorded. */
    @Volatile
    public var isSuppressed: Boolean = false
        private set

    @Volatile
    private var leftConsecutiveFailures: Int = 0

    @Volatile
    private var rightConsecutiveFailures: Int = 0

    @Volatile
    private var leftDeadLogged: Boolean = false

    @Volatile
    private var rightDeadLogged: Boolean = false

    /** Records one per-channel write: [okL] for the left side, [okR] for the right. */
    public fun recordPerChannelOutcome(okL: Boolean, okR: Boolean): DeadChannelSignal? {
        if (okL) {
            leftConsecutiveFailures = 0
            leftDeadLogged = false
        } else {
            leftConsecutiveFailures++
        }
        if (okR) {
            rightConsecutiveFailures = 0
            rightDeadLogged = false
        } else {
            rightConsecutiveFailures++
        }
        if (leftConsecutiveFailures >= threshold && rightConsecutiveFailures == 0 && !leftDeadLogged) {
            leftDeadLogged = true
            return DeadChannelSignal.LEFT_DEAD
        }
        if (rightConsecutiveFailures >= threshold && leftConsecutiveFailures == 0 && !rightDeadLogged) {
            rightDeadLogged = true
            return DeadChannelSignal.RIGHT_DEAD
        }
        return null
    }

    /**
     * Records the result of [VolumeController.setLevel]: the per-channel outcome first (when both
     * channels were written), then the unit-level outcome. Returns the dead-channel signal, if any.
     */
    public fun record(write: VolumeWrite): DeadChannelSignal? {
        val signal = if (write.left != null && write.right != null) recordPerChannelOutcome(write.left, write.right) else null
        recordOutcome(write.any)
        return signal
    }

    /** Records one unit-level write. Ignored once suppressed. */
    public fun recordOutcome(succeeded: Boolean) {
        if (isSuppressed) return
        if (succeeded) {
            consecutiveFailures = 0
        } else {
            consecutiveFailures++
            if (consecutiveFailures >= threshold) isSuppressed = true
        }
    }

    /** Clears every count and the suppression. */
    public fun reset() {
        consecutiveFailures = 0
        isSuppressed = false
        leftConsecutiveFailures = 0
        rightConsecutiveFailures = 0
        leftDeadLogged = false
        rightDeadLogged = false
    }
}
