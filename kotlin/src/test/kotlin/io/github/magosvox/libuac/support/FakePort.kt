// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.support

import io.github.magosvox.libuac.port.Clock
import io.github.magosvox.libuac.port.PortSession
import io.github.magosvox.libuac.port.Sleeper
import io.github.magosvox.libuac.port.UsbControlPort

/** One control transfer as the port saw it. [data] is the buffer content at call time (OUT payload). */
internal data class Transfer(
    val requestType: Int,
    val request: Int,
    val value: Int,
    val index: Int,
    val length: Int,
    val timeoutMs: Int,
    val data: List<Int>,
) {
    val isIn: Boolean get() = requestType and 0x80 != 0
}

/** A fake clock advanced only by sleeps (and, optionally, by transfers), never by real time. */
internal class FakeTime {
    var now: Long = 0L
    val sleeps = mutableListOf<Long>()

    /** Appended to by every sleep, when wired to a [FakePort]'s event log. */
    var onSleep: (Long) -> Unit = {}
    var advanceOnSleep: Boolean = true

    val sleeper = Sleeper { ms ->
        sleeps.add(ms)
        onSleep(ms)
        if (advanceOnSleep) now += ms
    }
    val clock = Clock { now }
}

/**
 * A scripted [UsbControlPort]. Every call is appended to [events] in order, so tests can assert
 * the relative order of claims, transfers, releases and sleeps.
 *
 * [responder] fills the buffer of an IN transfer and returns the port's result; the default
 * answers every transfer with a negative count.
 */
internal class FakePort(
    val time: FakeTime = FakeTime(),
    var claimResult: Boolean = true,
    var transferAdvancesClockBy: Long = 0L,
    var responder: (Transfer, ByteArray?) -> Int = { _, _ -> -1 },
) : UsbControlPort {
    val transfers = mutableListOf<Transfer>()
    val claims = mutableListOf<Pair<Int, Boolean>>()
    val releases = mutableListOf<Int>()
    val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())

    init {
        time.onSleep = { events.add("sleep($it)") }
    }

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeoutMs: Int,
    ): Int {
        val t = Transfer(
            requestType, request, value, index, length, timeoutMs,
            buffer?.take(length)?.map { it.toInt() and 0xFF } ?: emptyList(),
        )
        transfers.add(t)
        events.add("xfer(0x${requestType.toString(16)},0x${request.toString(16)},0x${value.toString(16)},0x${index.toString(16)})")
        time.now += transferAdvancesClockBy
        return responder(t, buffer)
    }

    override fun claimInterface(number: Int, force: Boolean): Boolean {
        claims.add(number to force)
        events.add("claim($number,force=$force)")
        return claimResult
    }

    override fun releaseInterface(number: Int) {
        releases.add(number)
        events.add("release($number)")
    }

    fun session(logger: io.github.magosvox.libuac.diagnostics.UacLogger = io.github.magosvox.libuac.diagnostics.UacLogger.NONE) =
        PortSession(this, time.sleeper, time.clock, logger)
}

/** Copies [bytes] into the start of [buffer] (as many as fit) and returns the count copied. */
internal fun reply(buffer: ByteArray?, vararg bytes: Int): Int {
    val n = minOf(bytes.size, buffer?.size ?: 0)
    for (i in 0 until n) buffer!![i] = bytes[i].toByte()
    return n
}
