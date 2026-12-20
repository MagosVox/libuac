// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

/** The entity with identifier [id], or null. */
internal fun AudioFunction.entity(id: Int): AcEntity? = entities.firstOrNull { it.id == id }

/** The alt [altSetting] of streaming interface [interfaceNumber], or null. */
internal fun AudioFunction.alt(interfaceNumber: Int, altSetting: Int): StreamAlt? =
    streams.firstOrNull { it.interfaceNumber == interfaceNumber }?.alts?.firstOrNull { it.altSetting == altSetting }

/**
 * The Feature Units on the signal path of the terminal [terminalLink] (an alt's `bTerminalLink`),
 * nearest the far end of the path first.
 *
 * For a playback alt, [terminalLink] names the USB streaming Input Terminal; the path runs from it
 * to every Output Terminal it feeds, and the units found are those lying between. For a capture
 * alt it names the USB streaming Output Terminal and the units found are all those upstream of it.
 * Resolution works per function, so identifiers in other functions never match.
 */
public fun AudioFunction.featureUnitsFor(terminalLink: Int): List<FeatureUnit> {
    val terminal = entity(terminalLink) ?: return emptyList()
    val found = LinkedHashMap<Int, FeatureUnit>()
    when (terminal) {
        is InputTerminal -> entities.filterIsInstance<OutputTerminal>()
            .filter { feeds(it.id, terminal.id) }
            .forEach { collect(it.id, onlyUnitsFedBy = terminal.id, into = found) }
        is OutputTerminal -> collect(terminal.id, onlyUnitsFedBy = null, into = found)
        else -> Unit
    }
    return found.values.toList()
}

private fun AudioFunction.sourcesOf(id: Int): List<Int> = when (val e = entity(id)) {
    is OutputTerminal -> listOf(e.sourceId)
    is FeatureUnit -> listOf(e.sourceId)
    is SignalUnit -> e.sourceIds
    else -> emptyList()
}

/** True when walking upstream from [start] reaches [target]; safe on cycles. */
private fun AudioFunction.feeds(start: Int, target: Int): Boolean {
    val seen = mutableSetOf<Int>()
    val pending = ArrayDeque(listOf(start))
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (id == target) return true
        if (seen.add(id)) pending.addAll(sourcesOf(id))
    }
    return false
}

/** Walks upstream from [start] breadth first, adding each Feature Unit met (nearest first). */
private fun AudioFunction.collect(start: Int, onlyUnitsFedBy: Int?, into: MutableMap<Int, FeatureUnit>) {
    val seen = mutableSetOf<Int>()
    val pending = ArrayDeque(sourcesOf(start))
    while (pending.isNotEmpty()) {
        val id = pending.removeFirst()
        if (!seen.add(id)) continue
        val unit = entity(id)
        if (unit is FeatureUnit && (onlyUnitsFedBy == null || feeds(id, onlyUnitsFedBy))) into.putIfAbsent(id, unit)
        pending.addAll(sourcesOf(id))
    }
}
