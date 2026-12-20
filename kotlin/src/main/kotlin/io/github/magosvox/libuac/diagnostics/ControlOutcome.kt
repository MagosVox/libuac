// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.diagnostics

/**
 * What a control request put on the wire and what came back, reported with every result that
 * depends on a device answer.
 *
 * - [Answered]: the device answered completely and the answer was accepted.
 * - [ResponseRejected]: the device answered with the expected length, and the content is
 *   unusable (for example a degenerate range).
 * - [TransferFailed]: the transfer returned a negative count, or fewer bytes than the answer
 *   needs (a stall, a timeout and a disconnect all arrive as a negative count through most host
 *   APIs, so they are not told apart).
 * - [ClaimFailed]: the interface could not be claimed, so nothing was sent.
 */
public sealed interface ControlOutcome<out T> {

    /** The device answered completely; [value] is the decoded answer. */
    public data class Answered<out T>(
        public val value: T,
        public val bytesTransferred: Int,
    ) : ControlOutcome<T>

    /** An outcome that carries no usable value. */
    public sealed interface Failure : ControlOutcome<Nothing>

    /** A complete answer whose content was refused; [reason] says why. */
    public data class ResponseRejected(
        public val bytesTransferred: Int,
        public val reason: String,
    ) : Failure

    /** The transfer itself failed; [result] is the value the port returned. */
    public data class TransferFailed(public val result: Int) : Failure

    /** Interface [interfaceNumber] could not be claimed; no transfer was issued. */
    public data class ClaimFailed(public val interfaceNumber: Int) : Failure
}

/** The byte count or negative result behind any outcome; a failed claim reads as -1. */
public val ControlOutcome<*>.code: Int
    get() = when (this) {
        is ControlOutcome.Answered -> bytesTransferred
        is ControlOutcome.ResponseRejected -> bytesTransferred
        is ControlOutcome.TransferFailed -> result
        is ControlOutcome.ClaimFailed -> -1
    }

/** True when the device answered completely and the answer was accepted. */
public val ControlOutcome<*>.isAnswered: Boolean get() = this is ControlOutcome.Answered
