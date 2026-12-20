// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.diagnostics

/**
 * Receives one line of library diagnostics. The default, [NONE], discards everything.
 *
 * [level] uses the usual log priorities ([DEBUG], [INFO], [WARN], [ERROR]) so an
 * adapter can forward the call to any logging backend unchanged. Implementations must not
 * call back into the library.
 */
public fun interface UacLogger {
    public fun log(level: Int, message: String)

    public companion object {
        public const val DEBUG: Int = 3
        public const val INFO: Int = 4
        public const val WARN: Int = 5
        public const val ERROR: Int = 6

        /** A logger that discards every line. */
        public val NONE: UacLogger = UacLogger { _, _ -> }
    }
}
