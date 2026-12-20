// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

/**
 * Decides what the endpoints of one alternate setting add up to.
 *
 * - Endpoints that are not isochronous are skipped.
 * - The data endpoint is the last OUT isochronous endpoint whose usage type is not feedback (1). An
 *   alt with endpoints but none of those is [UnsupportedCodes.NO_OUT_DATA_ENDPOINT]: it has no
 *   playback profile.
 * - The feedback endpoint is the last IN isochronous endpoint whose usage type is feedback (1) or
 *   implicit feedback (2). An IN endpoint with usage type 0 is never taken as feedback.
 * - UAC1 only: an asynchronous data endpoint that names a `bSynchAddress` (nonzero, 9-byte form;
 *   [synchAddress]) takes as feedback the IN isochronous endpoint of the alt whose address is exactly
 *   that value, in place of the usage-type choice. When no such endpoint exists the usage-type
 *   choice stands.
 * - The feedback endpoint's `bInterval` is read as at least 1.
 * - The feedback endpoint is kept whatever the data endpoint's synchronization type is; only an
 *   asynchronous data endpoint is paced by it (see `planPlayback`).
 * - A data endpoint of synchronization type none is flagged [AltFlag.SyncNone] (UAC2
 *   Table 4-33 allows only asynchronous, adaptive and synchronous).
 */
internal object EndpointPairing {

    fun resolve(endpoints: List<Endpoint>, synchAddress: Int?): EndpointPath {
        if (endpoints.isEmpty()) return EndpointPath.Idle
        val data = endpoints.lastOrNull { it.isIsochronous && !it.isIn && it.usageType != Endpoint.USAGE_FEEDBACK }
            ?: return EndpointPath.Unsupported(UnsupportedCodes.NO_OUT_DATA_ENDPOINT)

        val inIso = endpoints.filter { it.isIsochronous && it.isIn }
        var feedbackEndpoint = inIso.lastOrNull {
            it.usageType == Endpoint.USAGE_FEEDBACK || it.usageType == Endpoint.USAGE_IMPLICIT_FEEDBACK
        }
        if (synchAddress != null && data.syncType == SyncType.ASYNCHRONOUS) {
            inIso.lastOrNull { it.address == synchAddress }?.let { feedbackEndpoint = it }
        }
        val feedback = feedbackEndpoint?.let {
            Feedback.Explicit(it.address, it.wMaxPacketSizeRaw, it.bInterval.coerceAtLeast(1), it.bRefresh)
        } ?: Feedback.None

        val flags = linkedSetOf<AltFlag>()
        if (data.syncType == SyncType.NONE) flags += AltFlag.SyncNone
        if (data.syncType == SyncType.ASYNCHRONOUS && feedback == Feedback.None) flags += AltFlag.AsyncWithoutFeedback
        return EndpointPath.Streaming(data, feedback, flags)
    }
}
