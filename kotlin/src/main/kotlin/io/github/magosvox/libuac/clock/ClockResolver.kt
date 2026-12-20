// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.clock

import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.ClockMultiplier
import io.github.magosvox.libuac.descriptor.ClockSelector
import io.github.magosvox.libuac.descriptor.ClockSource
import io.github.magosvox.libuac.descriptor.InputTerminal
import io.github.magosvox.libuac.descriptor.OutputTerminal

/**
 * One Clock Selector request: select input pin [chosenSourceIndex] (1-based) of the selector
 * [selectorEntityId] (UAC2 §5.2.5.2.1, Clock Selector Control).
 */
internal data class SelectorControl(
    public val selectorEntityId: Int,
    public val chosenSourceIndex: Int,
)

/**
 * The clock source driving a terminal.
 * [selectorControls] lists the selectors on the path, root to leaf; send them in that order
 * before setting the source's rate.
 */
internal data class ClockResolution(
    public val clockSourceId: Int?,
    public val selectorControls: List<SelectorControl>,
)

/**
 * Follows a terminal's clock link through selectors and multipliers to a Clock Source (UAC2
 * §4.7.2.2 to §4.7.2.4: a clock entity's input pin connects to another clock entity).
 *
 * The first input pin of a selector is tried first. A branch that loops, or whose hop count
 * (selectors plus multipliers passed) reaches [MAX_HOPS], is dropped and the search continues
 * with its siblings; a terminal with no branch that reaches a source resolves to no source.
 */
internal object ClockResolver {
    /**
     * A branch is dropped when the selectors and multipliers passed on it total [MAX_HOPS] or
     * more, so the longest path that resolves has [MAX_HOPS] - 1 hops.
     */
    const val MAX_HOPS: Int = 8

    private data class Step(val entityId: Int, val selectors: List<SelectorControl>, val multiplierHops: Int)

    fun resolve(function: AudioFunction, terminalLink: Int): ClockResolution {
        val start = clockLink(function, terminalLink)
            ?: return ClockResolution(null, emptyList())
        val sources = function.entities.filterIsInstance<ClockSource>().associateBy { it.id }
        val multipliers = function.entities.filterIsInstance<ClockMultiplier>().associateBy { it.id }
        val selectors = function.entities.filterIsInstance<ClockSelector>().associateBy { it.id }

        val stack = ArrayDeque<Step>()
        val visited = mutableSetOf<Int>()
        stack.addLast(Step(start, emptyList(), 0))

        while (stack.isNotEmpty()) {
            val (entityId, path, multiplierHops) = stack.removeLast()
            if (path.size + multiplierHops >= MAX_HOPS) {
                continue
            }
            if (!visited.add(entityId)) {
                continue
            }
            val multiplier = multipliers[entityId]
            val selector = selectors[entityId]
            when {
                entityId in sources -> return ClockResolution(entityId, path)
                multiplier != null -> stack.addLast(Step(multiplier.sourceId, path, multiplierHops + 1))
                selector != null ->
                    // Pushed in reverse so the first pin is popped first.
                    selector.sourceIds.indices.reversed().forEach { index ->
                        val control = SelectorControl(entityId, index + 1)
                        stack.addLast(Step(selector.sourceIds[index], path + control, multiplierHops))
                    }
                else -> Unit
            }
        }
        return ClockResolution(null, emptyList())
    }

    private fun clockLink(function: AudioFunction, terminalLink: Int): Int? =
        when (val terminal = function.entities.firstOrNull { it.id == terminalLink }) {
            is InputTerminal -> terminal.clockSourceId
            is OutputTerminal -> terminal.clockSourceId
            else -> null
        }
}
