// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

import io.github.magosvox.libuac.support.AnsweringRig
import io.github.magosvox.libuac.support.AnsweringRig.Ep
import io.github.magosvox.libuac.support.AnsweringRig.in81
import io.github.magosvox.libuac.support.AnsweringRig.out1
import io.github.magosvox.libuac.support.Desc
import io.github.magosvox.libuac.support.altOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-configuration scope the pairing rule reads (interface associations, AudioControl
 * interfaces, isochronous endpoints, strict frame fields) is a second read: it never changes the
 * merged model. The first AudioControl interface met is still the one function, and every format is
 * still read with its loose layout.
 */
class ConfigurationScopeTest {

    private val strayAc = Desc.blob(
        Desc.acInterface(3), Desc.acHeader1(listOf(1)),
        Desc.inputTerminal1(7), Desc.outputTerminal1(8, 0x0301, source = 7),
    )

    private fun duplex(vararg tail: ByteArray): ByteArray = AnsweringRig.device(
        AnsweringRig.iad(0, 3), AnsweringRig.ac2(0),
        AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
        AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4),
        *tail,
    )

    @Test
    fun `the first AudioControl interface still wins with a second one and an association in scope`() {
        val function = parseConfiguration(duplex(strayAc)).function!!
        assertEquals(0, function.controlInterface)
        assertEquals(UacVersion.UAC2, function.version)
        assertEquals(0x0200, function.bcdAdc)
        assertTrue("the second AudioControl interface's units leaked", function.entities.none { it.id == 7 || it.id == 8 })
        assertEquals(setOf(1, 2), function.streams.map { it.interfaceNumber }.toSet())
    }

    @Test
    fun `the merged model is the same with and without the association descriptor and the extra interface`() {
        val plain = AnsweringRig.device(
            AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4),
        )
        assertEquals(parseConfiguration(plain).function, parseConfiguration(duplex()).function)
        assertEquals(parseConfiguration(plain).function, parseConfiguration(duplex(strayAc)).function)
    }

    @Test
    fun `an alt the pairing rule cannot size is still read with the loose layout`() {
        val raw = AnsweringRig.device(
            AnsweringRig.iad(0, 4), AnsweringRig.ac2(0),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            // FORMAT_TYPE type 2: no strict frame size, still a Typed format with the type kept.
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4, formatType = 2),
            // No AS_GENERAL: no strict channel count, the loose read assumes two channels.
            AnsweringRig.zeroAlt(3) + AnsweringRig.streamAlt(3, 1, 22, listOf(Ep(0x82, AnsweringRig.ISO_ASYNC_IMPLICIT_IN, 400, 1)), channels = 4, withGeneral = false),
        )
        val function = parseConfiguration(raw).function!!
        assertEquals(
            AltFormat.Typed(formatType = 2, channels = 4, channelsAssumed = false, subslotBytes = 4, bitResolution = 24, rates = null, rawData = false),
            function.altOf(2, 1)!!.format,
        )
        assertEquals(
            AltFormat.Typed(formatType = 1, channels = 2, channelsAssumed = true, subslotBytes = 4, bitResolution = 24, rates = null, rawData = false),
            function.altOf(3, 1)!!.format,
        )
        assertEquals(
            AltFormat.Typed(formatType = 1, channels = 2, channelsAssumed = false, subslotBytes = 4, bitResolution = 24, rates = null, rawData = false),
            function.altOf(1, 1)!!.format,
        )
    }

    // The strict frame fields are read only once the function is known to be UAC2, in descriptor order.
    @Test
    fun `frame fields met before the AudioControl header declares UAC2 are not read`() {
        val before = AnsweringRig.device(
            AnsweringRig.iad(0, 3),
            AnsweringRig.zeroAlt(1) + AnsweringRig.streamAlt(1, 1, 42, listOf(out1)),
            AnsweringRig.zeroAlt(2) + AnsweringRig.streamAlt(2, 1, 22, listOf(in81), channels = 4),
            AnsweringRig.ac2(0),
        )
        val unread = parseConfiguration(before).scopes.single().alt(2, 1)!!
        assertEquals(0, unread.frameBytes)
        val after = parseConfiguration(duplex()).scopes.single().alt(2, 1)!!
        assertEquals(16, after.frameBytes)
    }
}
