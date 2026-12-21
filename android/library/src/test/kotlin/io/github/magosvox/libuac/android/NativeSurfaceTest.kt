// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Kotlin declarations of the JNI entry points and the exports of the C++ source name the same functions with the same shapes. */
class NativeSurfaceTest {
    @Test
    fun everyExternHasAnExportAndEveryExportHasAnExtern() {
        val kotlin = NativeSources.kotlinEntries.keys
        val cpp = NativeSources.jniEntries.keys
        assertTrue(kotlin.isNotEmpty())
        assertEquals(emptySet(), kotlin - cpp, "declared in Kotlin with no export")
        assertEquals(emptySet(), cpp - kotlin, "exported with no Kotlin declaration")
    }

    @Test
    fun matchingEntriesAgreeOnParametersAndReturn() {
        for ((name, entry) in NativeSources.kotlinEntries) {
            val exported = NativeSources.jniEntries.getValue(name)
            assertEquals(exported.parameters, entry.parameters, "$name parameters")
            assertEquals(exported.returns, entry.returns, "$name return")
        }
    }

    @Test
    fun theNewEntryPointsAreDeclared() {
        val names = NativeSources.kotlinEntries.keys
        for (
            name in listOf(
                "nativeRingWriteDop", "nativeSetPauseState", "nativeSetSilenceByte", "nativeSetSilencePattern",
                "nativeRequestTail", "nativeTailComplete", "nativePipelineBytes", "nativeInflightSourceBytes",
                "nativeInflightUrbs", "nativeCompletedSourceBytes",
            )
        ) {
            assertTrue(name in names, name)
        }
    }

    @Test
    fun theDopWriteTakesTheReverseFlagAsABoolean() {
        assertEquals(
            listOf("jlong", "jbyteArray", "jint", "jint", "jboolean"),
            NativeSources.kotlinEntries.getValue("nativeRingWriteDop").parameters,
        )
        assertEquals("jint", NativeSources.kotlinEntries.getValue("nativeRingWriteDop").returns)
    }

    @Test
    fun theOpenTakesNoSeparateSourceFrameSize() {
        assertEquals(listOf("jint", "jintArray", "jlong"), NativeSources.kotlinEntries.getValue("nativeOpen").parameters)
        assertEquals(listOf("jint", "jintArray", "jlong"), NativeSources.jniEntries.getValue("nativeOpen").parameters)
    }
}
