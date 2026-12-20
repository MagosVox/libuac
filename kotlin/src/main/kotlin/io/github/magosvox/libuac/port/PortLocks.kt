// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.port

import java.lang.ref.WeakReference
import java.util.concurrent.locks.ReentrantLock

/**
 * One lock per [UsbControlPort] object, found by reference identity, so every [PortSession]
 * made over the same port shares it. A port that is no longer referenced elsewhere is dropped
 * from the table together with its lock.
 */
internal object PortLocks {
    private class Entry(port: UsbControlPort, val lock: ReentrantLock) {
        val port = WeakReference(port)
    }

    private val entries = ArrayList<Entry>()

    fun of(port: UsbControlPort): ReentrantLock = synchronized(entries) {
        entries.removeAll { it.port.get() == null }
        entries.firstOrNull { it.port.get() === port }?.lock
            ?: ReentrantLock().also { entries.add(Entry(port, it)) }
    }
}
