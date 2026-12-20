// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.volume

import io.github.magosvox.libuac.descriptor.ControlPresence
import io.github.magosvox.libuac.descriptor.FeatureUnit
import io.github.magosvox.libuac.descriptor.FeatureUnitControl
import io.github.magosvox.libuac.diagnostics.ControlOutcome

/** What a Feature Unit offers for volume, after its descriptor and its range have been read. */
public enum class VolumeCapability {
    /** A usable Volume Control on the master channel only. */
    MASTER,

    /** Usable Volume Controls on individual channels but none on the master channel. */
    PER_CHANNEL,

    /** Usable Volume Controls on the master channel and on individual channels. */
    BOTH,

    /** The descriptor declares a Volume Control but its range is unusable or could not be read. */
    DEGENERATE,

    /** The descriptor declares no usable Volume Control. */
    ABSENT,
    ;

    /** True for [MASTER], [PER_CHANNEL] and [BOTH]. */
    internal val isUsable: Boolean get() = this == MASTER || this == PER_CHANNEL || this == BOTH

    /** True when left and right can be set apart ([PER_CHANNEL] and [BOTH]). */
    internal val supportsBalance: Boolean get() = this == PER_CHANNEL || this == BOTH
}

/**
 * The result of [VolumeController.classify].
 *
 * [outcome] is the wire outcome of the query that decided the verdict, or null when no query was
 * needed because the descriptor alone gave [VolumeCapability.ABSENT]. A degenerate verdict
 * carries the failure that caused it, so a caller can tell a device that answered with an unusable
 * range ([ControlOutcome.ResponseRejected]) from one that did not answer ([ControlOutcome.TransferFailed]).
 */
public data class VolumeClassification(
    public val featureUnitId: Int,
    public val capability: VolumeCapability,
    public val range: VolumeRange?,
    public val outcome: ControlOutcome<VolumeRange>?,
)

/** Which channels of a Feature Unit declare a usable Volume Control. */
internal data class ChannelModel(val masterPresent: Boolean, val perChannelCount: Int) {
    /** The capability before the range is read. */
    fun preRangeCapability(): VolumeCapability = when {
        masterPresent && perChannelCount > 0 -> VolumeCapability.BOTH
        masterPresent -> VolumeCapability.MASTER
        perChannelCount > 0 -> VolumeCapability.PER_CHANNEL
        else -> VolumeCapability.ABSENT
    }

    companion object {
        /**
         * Counts the channels that declare a Volume Control the host can use: UAC1 any set bit,
         * UAC2 only the host-programmable bit pair (a read-only control cannot be set).
         */
        fun of(unit: FeatureUnit): ChannelModel {
            fun usable(presence: ControlPresence?) =
                presence == ControlPresence.PRESENT || presence == ControlPresence.HOST_PROGRAMMABLE
            val volume = unit.channels.map { usable(it.controls[FeatureUnitControl.VOLUME]) }
            return ChannelModel(volume.firstOrNull() == true, volume.drop(1).count { it })
        }
    }
}
