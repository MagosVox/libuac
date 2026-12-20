// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.diagnostics.UacLogger
import io.github.magosvox.libuac.port.PortSession
import io.github.magosvox.libuac.port.Requests

/**
 * The UAC1 endpoint Sampling Frequency Control (USB Audio 1.0 §5.2.3.2.3.1, Table 5-58): the
 * isochronous endpoint itself is the request target, so no interface claim is needed; the
 * interface that holds the endpoint is already claimed and selected when these are called.
 *
 *   SET_CUR: bmRequestType 0x22, bRequest 0x01, wValue 0x0100, wIndex = endpoint address, 3 bytes
 *   GET_CUR: bmRequestType 0xA2, bRequest 0x81, wValue 0x0100, wIndex = endpoint address, 3 bytes
 *
 * The three bytes are little endian, as the Linux driver reads and writes them
 * (`sound/usb/clock.c`, v7.3-rc7, lines 482-484 and 514).
 *
 * Both calls run under the port lock of the [PortSession].
 */
internal object Uac1EndpointRate {
    private const val SAMPLING_FREQ_CONTROL_WVALUE = 0x0100
    private const val BYTES = 3

    /** SET_CUR. Accepted only when all three bytes were transferred. */
    fun setRate(session: PortSession, endpointAddress: Int, rateHz: Int): ControlOutcome<Unit> {
        val data = encode(rateHz)
        val result = session.locked {
            session.transfer(
                Requests.OUT_ENDPOINT, Requests.SET_CUR, SAMPLING_FREQ_CONTROL_WVALUE, endpointAddress, data,
                ConfiguratorDefaults.UAC1_TRANSFER_TIMEOUT_MS,
            )
        }
        session.log(UacLogger.INFO, "UAC1 SET_CUR rate $rateHz Hz endpoint=0x${endpointAddress.toString(16)} result=$result")
        return if (result == BYTES) ControlOutcome.Answered(Unit, result) else ControlOutcome.TransferFailed(result)
    }

    /**
     * GET_CUR. The decoded value is returned as read, including 0 and implausibly large values;
     * applying a plausibility rule is the caller's job ([RateReadback]).
     */
    fun readRate(session: PortSession, endpointAddress: Int): ControlOutcome<Int> {
        val data = ByteArray(BYTES)
        val result = session.locked {
            session.transfer(
                Requests.IN_ENDPOINT, Requests.UAC1_GET_CUR, SAMPLING_FREQ_CONTROL_WVALUE, endpointAddress, data,
                ConfiguratorDefaults.UAC1_TRANSFER_TIMEOUT_MS,
            )
        }
        if (result != BYTES) {
            session.log(UacLogger.WARN, "UAC1 GET_CUR rate endpoint=0x${endpointAddress.toString(16)} result=$result")
            return ControlOutcome.TransferFailed(result)
        }
        return ControlOutcome.Answered(decode(data), result)
    }

    internal fun encode(rateHz: Int): ByteArray =
        byteArrayOf((rateHz and 0xFF).toByte(), ((rateHz shr 8) and 0xFF).toByte(), ((rateHz shr 16) and 0xFF).toByte())

    internal fun decode(data: ByteArray): Int =
        (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8) or ((data[2].toInt() and 0xFF) shl 16)
}

/** The rule that decides whether a rate readback is a report or an absence. */
internal object RateReadback {
    /**
     * A readback is informative when it is above zero and no higher than
     * [ConfiguratorDefaults.READBACK_CEILING_HZ]. A zero reading is treated as no report, as the
     * Linux driver does (`sound/usb/clock.c`, v7.3-rc7, lines 514-519). The specification's own
     * range includes 0, so this is a library rule, not a clause.
     */
    fun isInformative(valueHz: Int?): Boolean =
        valueHz != null && valueHz > 0 && valueHz <= ConfiguratorDefaults.READBACK_CEILING_HZ
}
