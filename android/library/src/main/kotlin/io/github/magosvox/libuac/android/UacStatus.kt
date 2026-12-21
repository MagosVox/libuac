// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

/** The transport's `uac_status`, by explicit code. */
public enum class UacStatus {
    OK,

    /** The configuration is inconsistent or out of range; nothing was touched. */
    CONFIG,

    /** The call is not valid in the stream's current state. */
    STATE,

    /** The descriptor could not be duplicated. */
    DUP,

    /** The alternate setting was refused; see [UacOpenException.openErrno]. */
    SET_INTERFACE,

    /** The URB slots could not be allocated. */
    ALLOC,

    /** The worker thread could not be created. */
    THREAD,

    /** [UacStream.stop], [UacStream.pause] or [UacStream.flush]: in-flight URBs did not drain. [UacStream.close] moves any URB the kernel has not returned to the process-wide retained list (see the README, Lifecycle). */
    DRAIN,

    /** A code this version of the library does not know. */
    UNKNOWN,
    ;

    internal companion object {
        fun fromCode(code: Int): UacStatus = when (code) {
            0 -> OK
            1 -> CONFIG
            2 -> STATE
            3 -> DUP
            4 -> SET_INTERFACE
            5 -> ALLOC
            6 -> THREAD
            7 -> DRAIN
            else -> UNKNOWN
        }
    }
}

/**
 * [UacStream.open] failed. When [status] is [UacStatus.SET_INTERFACE], [openErrno] is the errno of the
 * refused select, [attempts] the number of select attempts made (1 to 5, the range [StreamPolicy.setInterfaceAttempts] is held to), and [timeoutSeen] whether any
 * request of that open timed out, the alternate-0 request included. Otherwise they are 0, 0 and false.
 * A caller that re-walks the open can decide from these.
 */
public class UacOpenException(
    public val status: UacStatus,
    public val openErrno: Int,
    public val attempts: Int = 0,
    public val timeoutSeen: Boolean = false,
) : RuntimeException("uac_stream_open failed: $status (errno $openErrno)")
