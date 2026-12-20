// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.port

/** Pauses the calling thread. Injected so sequences run instantly under test. */
public fun interface Sleeper {
    public fun sleepMs(ms: Long)

    public companion object {
        /** Sleeps with [Thread.sleep]. */
        public val SYSTEM: Sleeper = Sleeper { Thread.sleep(it) }
    }
}

/** A monotonic millisecond reader. Injected so timed sequences run deterministically under test. */
public fun interface Clock {
    public fun nowMs(): Long

    public companion object {
        /** Reads [System.nanoTime] in milliseconds. */
        public val SYSTEM: Clock = Clock { System.nanoTime() / 1_000_000L }
    }
}
