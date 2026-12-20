// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.port

/**
 * The only door to the device: control transfers and interface claims, as a host API
 * provides them. Calls block; the caller chooses the thread.
 */
public interface UsbControlPort {
    /**
     * Issues one control transfer and returns the byte count transferred, or a negative
     * value on failure. [buffer] may be null when [length] is 0.
     */
    public fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeoutMs: Int,
    ): Int

    /** Claims interface [number]; [force] detaches a kernel driver that holds it. */
    public fun claimInterface(number: Int, force: Boolean): Boolean

    /** Releases interface [number]. */
    public fun releaseInterface(number: Int)
}
