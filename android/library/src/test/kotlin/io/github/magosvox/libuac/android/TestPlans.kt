// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import io.github.magosvox.libuac.clock.Uac1ClockPlan
import io.github.magosvox.libuac.descriptor.SyncType
import io.github.magosvox.libuac.geometry.UsbSpeed
import io.github.magosvox.libuac.plan.AnsweringWitness
import io.github.magosvox.libuac.plan.PlannedFeedback
import io.github.magosvox.libuac.plan.PlaybackPlan

/** Plans with a distinct value in every field, so a swapped or dropped field shows. */
internal object TestPlans {
    fun plan(
        speed: UsbSpeed = UsbSpeed.HIGH,
        sync: SyncType = SyncType.ASYNCHRONOUS,
        feedback: PlannedFeedback? = PlannedFeedback(endpointAddress = 0x86, packetSize = 3, maxPacketBytes = 4, bInterval = 4),
        subslotBytes: Int = 4,
        channels: Int = 2,
        rawData: Boolean = false,
        answering: AnsweringWitness? = null,
    ): PlaybackPlan = PlaybackPlan(
        speed = speed,
        bInterval = 1,
        packetRateHz = 8000,
        maxPacketBytes = 1234,
        interfaceNumber = 7,
        altSetting = 5,
        endpointAddress = 0x0B,
        sync = sync,
        feedback = feedback,
        answering = answering,
        sampleRateHz = 96000,
        channels = channels,
        subslotBytes = subslotBytes,
        bitResolution = subslotBytes * 8,
        frameBytes = subslotBytes * channels,
        rawData = rawData,
        flags = emptySet(),
        clock = Uac1ClockPlan(endpointAddress = 0x0B, samplingFrequencyControl = true, requestedRateHz = 96000),
    )
}
