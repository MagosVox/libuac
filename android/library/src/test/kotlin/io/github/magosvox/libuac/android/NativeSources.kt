// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import java.io.File

/** Reads the repository's native sources, so the tests compare the Kotlin join against the C it joins. */
internal object NativeSources {
    private val root: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "native/include/libuac/uac_stream.h").isFile) dir = dir.parentFile
        checkNotNull(dir) { "the repository root (with native/include/libuac/uac_stream.h) was not found above ${File("").absolutePath}" }
    }

    val header: String by lazy { File(root, "native/include/libuac/uac_stream.h").readText() }
    val jni: String by lazy { File(root, "android/library/src/main/cpp/uac_jni.cpp").readText() }

    /** Every `NAME = value` enumerator of the header, by name. */
    val enumerators: Map<String, Int> by lazy {
        Regex("""\b(UAC_[A-Z0-9_]+)\s*=\s*(\d+)""").findAll(header).associate { it.groupValues[1] to it.groupValues[2].toInt() }
    }

    /** The members of `struct uac_stream_counters` after `struct_size`, in declaration order. */
    val counterNames: List<String> by lazy {
        val body = header.substringAfter("struct uac_stream_counters {").substringBefore("};")
        Regex("""int64_t\s+([a-z0-9_]+);""").findAll(body).map { it.groupValues[1] }.toList()
    }

    /** The enumerators of `enum CfgField` in the JNI source, in order, without the count. */
    val configFieldNames: List<String> by lazy {
        val body = jni.substringAfter("enum CfgField {").substringBefore("};")
        Regex("""\b(k[A-Za-z0-9]+)\b""").findAll(body).map { it.groupValues[1] }.filter { it != "kCfgFieldCount" }.toList()
    }

    val externs: String by lazy { File(root, "android/library/src/main/kotlin/io/github/magosvox/libuac/android/UacNative.kt").readText() }

    /** One JNI entry point as written in Kotlin (`external fun`) or in C++ (`Java_..._UacNative_name`): parameter and return types. */
    data class Entry(val name: String, val parameters: List<String>, val returns: String)

    private val kotlinToJni = mapOf(
        "Int" to "jint", "Long" to "jlong", "Boolean" to "jboolean", "IntArray" to "jintArray", "ByteArray" to "jbyteArray",
        "LongArray" to "jlongArray", "ByteBuffer" to "jobject", "Unit" to "void",
    )

    /** The `external fun` declarations of the Kotlin object, by name, with types already mapped to their JNI spelling. */
    val kotlinEntries: Map<String, Entry> by lazy {
        Regex("""external fun (native[A-Za-z0-9]+)\(([^)]*)\)(?::\s*([A-Za-z]+)\??)?""").findAll(externs).associate { m ->
            val params = m.groupValues[2].split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .map { kotlinToJni.getValue(it.substringAfter(':').trim().removeSuffix("?")) }
            m.groupValues[1] to Entry(m.groupValues[1], params, kotlinToJni.getValue(m.groupValues[3].ifEmpty { "Unit" }))
        }
    }

    /** The exported functions of the JNI source, by name, without the environment and class arguments. */
    val jniEntries: Map<String, Entry> by lazy {
        Regex("""JNIEXPORT\s+(\w+)\s+JNICALL\s+Java_io_github_magosvox_libuac_android_UacNative_(native[A-Za-z0-9]+)\(([^)]*)\)""")
            .findAll(jni).associate { m ->
                val params = m.groupValues[3].split(',').map { it.trim() }.filter { it.isNotEmpty() }.drop(2)
                    .map { it.trim().split(Regex("""\s+""")).first() }
                m.groupValues[2] to Entry(m.groupValues[2], params, m.groupValues[1])
            }
    }

    fun snakeToCamel(name: String): String =
        name.split('_').mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar { it.uppercase() } }.joinToString("")
}
