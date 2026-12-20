// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.port

import io.github.magosvox.libuac.diagnostics.ControlOutcome
import io.github.magosvox.libuac.diagnostics.UacLogger
import kotlin.concurrent.withLock

/**
 * One device port plus the sleeper, clock and logger every sequence needs.
 *
 * Every sequence that claims an interface, transfers and releases runs under a lock that belongs
 * to the [UsbControlPort] object, not to the session: any number of sessions made over one port
 * object share it, so their claims never interleave. Sleeps taken between brackets happen
 * outside the lock.
 */
public class PortSession @JvmOverloads public constructor(
    public val port: UsbControlPort,
    public val sleeper: Sleeper = Sleeper.SYSTEM,
    public val clock: Clock = Clock.SYSTEM,
    public val logger: UacLogger = UacLogger.NONE,
) {
    private val lock = PortLocks.of(port)

    /**
     * Claims interface [number] (forced), runs [block], then releases it, all under the port
     * lock. When the claim fails, [block] does not run and [onClaimFailed] supplies the result.
     */
    internal fun <T> bracket(
        number: Int,
        onClaimFailed: (ControlOutcome.ClaimFailed) -> T,
        block: () -> T,
    ): T = lock.withLock {
        val claimed = port.claimInterface(number, true)
        log(UacLogger.INFO, "claimInterface($number) = $claimed")
        if (!claimed) {
            log(UacLogger.WARN, "claimInterface($number) failed")
            return@withLock onClaimFailed(ControlOutcome.ClaimFailed(number))
        }
        try {
            block()
        } finally {
            port.releaseInterface(number)
            log(UacLogger.INFO, "releaseInterface($number)")
        }
    }

    /** Runs [block] under the port lock, for a request that needs no interface claim. */
    internal fun <T> locked(block: () -> T): T = lock.withLock(block)

    /** Runs one transfer through the port; the buffer length is the transfer length. */
    internal fun transfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray,
        timeoutMs: Int,
    ): Int = port.controlTransfer(requestType, request, value, index, buffer, buffer.size, timeoutMs)

    internal fun log(level: Int, message: String) {
        logger.log(level, message)
    }
}
