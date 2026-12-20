// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.port

/**
 * Request type bytes and request codes shared by the control sequences
 * (USB 2.0 §9.3 Table 9-2 for the bmRequestType fields; USB Audio 1.0 §A.9 and
 * USB Audio 2.0 Table A-14 for the request codes).
 */
internal object Requests {
    /** Host to device, class, interface. */
    const val OUT_INTERFACE: Int = 0x21

    /** Device to host, class, interface. */
    const val IN_INTERFACE: Int = 0xA1

    /** Host to device, class, endpoint. */
    const val OUT_ENDPOINT: Int = 0x22

    /** Device to host, class, endpoint. */
    const val IN_ENDPOINT: Int = 0xA2

    /** UAC2 CUR, and UAC1 SET_CUR. */
    const val SET_CUR: Int = 0x01

    /** UAC2 RANGE. */
    const val UAC2_RANGE: Int = 0x02

    /** UAC2 CUR read (same code as [SET_CUR]; the direction is in the request type). */
    const val UAC2_CUR: Int = 0x01

    const val UAC1_GET_CUR: Int = 0x81
    const val UAC1_GET_MIN: Int = 0x82
    const val UAC1_GET_MAX: Int = 0x83
    const val UAC1_GET_RES: Int = 0x84
}
