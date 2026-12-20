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
 * The data endpoint is the alt's first endpoint, as in the Linux `snd-usb-audio` driver
 * (`sound/usb/stream.c` lines 693-706). A feedback endpoint is paired as the driver pairs it
 * (`sound/usb/pcm.c` lines 356-410, v7.3-rc7):
 *
 * - Only a playback data endpoint with synchronisation type asynchronous or none is looked at;
 *   adaptive and synchronous endpoints take no feedback (pcm.c lines 361-364). UAC2 Table 4-33
 *   allows only asynchronous, adaptive and synchronous; type none is illegal for a data endpoint
 *   and is flagged [SpecViolationKind.SYNC_NONE].
 * - The alt's second endpoint is the candidate. It pairs when it is isochronous, names no
 *   `bSynchAddress` of its own, and the data endpoint's `bSynchAddress`, when it names one, is the
 *   candidate's address with the direction bit set (pcm.c lines 366-401). The 7-byte form of the
 *   descriptor has no `bSynchAddress` and counts as naming none.
 * - A candidate that does not pair is an invalid sync pipe for an asynchronous data endpoint
 *   ([UnsupportedCodes.INVALID_SYNC_PIPE]); for a type-none data endpoint the driver ignores it
 *   (pcm.c lines 387-388 and 400-401) and so does this function.
 * - A paired endpoint with usage type 10 is implicit feedback, which the library does not
 *   support ([UnsupportedCodes.IMPLICIT_FEEDBACK]; the driver sets its `implicit_fb` there, pcm.c
 *   lines 409-410).
 * - The driver does not check the paired endpoint's attributes or direction. This function pairs
 *   regardless and flags what the class specification forbids as
 *   [SpecViolationKind.FEEDBACK_ATTRIBUTES]: a paired endpoint that is not an IN endpoint, and
 *   attributes other than synchronisation type 00 with, for UAC2, usage type 01 (UAC2 Table 4-35;
 *   UAC1 Table 4-22).
 * - A data endpoint that declares usage type 10 is flagged [SpecViolationKind.DATA_ENDPOINT_USAGE]
 *   (UAC2 Table 4-33 gives that value to the IN endpoint of an implicit-feedback pair).
 *
 * The driver's per-device implicit-feedback tables are not consulted. The sibling-interface
 * implicit-feedback check, which needs the other interfaces, is made by the caller.
 */
internal object EndpointPairing {

    fun resolve(version: UacVersion, endpoints: List<Endpoint>): EndpointPath {
        val data = endpoints.firstOrNull() ?: return EndpointPath.Idle
        if (!data.isIsochronous) return EndpointPath.Unsupported(UnsupportedCodes.DATA_ENDPOINT_NOT_ISOCHRONOUS)
        if (data.isIn) {
            return EndpointPath.Streaming(data, StreamDirection.CAPTURE, Feedback.None, emptySet())
        }

        val flags = linkedSetOf<AltFlag>()
        if (data.usageType == Endpoint.USAGE_IMPLICIT_FEEDBACK) {
            flags += AltFlag.SpecViolation(SpecViolationKind.DATA_ENDPOINT_USAGE)
        }
        fun streaming(feedback: Feedback) = EndpointPath.Streaming(data, StreamDirection.PLAYBACK, feedback, flags.toSet())

        return when (data.syncType) {
            SyncType.ADAPTIVE, SyncType.SYNCHRONOUS -> streaming(Feedback.None)
            SyncType.NONE -> {
                flags += AltFlag.SpecViolation(SpecViolationKind.SYNC_NONE)
                val second = endpoints.getOrNull(1)
                if (second == null || !pairs(data, second)) streaming(Feedback.None) else paired(version, second, flags, ::streaming)
            }
            SyncType.ASYNCHRONOUS -> {
                val second = endpoints.getOrNull(1)
                when {
                    second == null -> {
                        flags += AltFlag.AsyncWithoutFeedback
                        streaming(Feedback.None)
                    }
                    !pairs(data, second) -> streaming(Feedback.Unsupported(UnsupportedCodes.INVALID_SYNC_PIPE))
                    else -> paired(version, second, flags, ::streaming)
                }
            }
        }
    }

    private fun paired(
        version: UacVersion,
        second: Endpoint,
        flags: MutableSet<AltFlag>,
        streaming: (Feedback) -> EndpointPath.Streaming,
    ): EndpointPath.Streaming {
        if (second.usageType == Endpoint.USAGE_IMPLICIT_FEEDBACK) {
            return streaming(Feedback.Unsupported(UnsupportedCodes.IMPLICIT_FEEDBACK))
        }
        val attributesOk = when (version) {
            UacVersion.UAC1 -> second.syncType == SyncType.NONE
            UacVersion.UAC2 -> second.syncType == SyncType.NONE && second.usageType == Endpoint.USAGE_FEEDBACK
        }
        if (!second.isIn || !attributesOk) flags += AltFlag.SpecViolation(SpecViolationKind.FEEDBACK_ATTRIBUTES)
        return streaming(Feedback.Explicit(second.address, second.wMaxPacketSizeRaw, second.bInterval, second.bRefresh))
    }

    /** True when [second] is an isochronous endpoint that [data]'s `bSynchAddress` allows. */
    private fun pairs(data: Endpoint, second: Endpoint): Boolean {
        if (!second.isIsochronous || (second.bSynchAddress ?: 0) != 0) return false
        val declared = data.bSynchAddress ?: 0
        return declared == 0 || second.address == (declared or 0x80)
    }
}
