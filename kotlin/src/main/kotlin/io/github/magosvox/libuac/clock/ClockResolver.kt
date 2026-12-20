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

/** How the clock source behind a terminal was reached. */
internal enum class ClockResolutionPath {
    /** The terminal names the source directly. */
    DIRECT,

    /** Through one selector and no multiplier. */
    VIA_SELECTOR,

    /** Through at least one multiplier. */
    VIA_MULTIPLIER,

    /** Through two or more selectors and no multiplier. */
    MULTI_HOP,

    /** Every branch exceeded [ClockResolver.MAX_HOPS]. */
    DEPTH_FAIL,

    /** The entity graph loops and no source was reachable. */
    CYCLE,

    /** A branch ended at an entity that is not a clock. */
    UNKNOWN_ENTITY,

    /** The terminal has no clock link (UAC1, or an unknown terminal). */
    NOT_UAC2,
}

/**
 * The clock source driving a terminal.
 * [selectorControls] lists the selectors on the path, root to leaf; send them in that order
 * before setting the source's rate.
 */
internal data class ClockResolution(
    public val clockSourceId: Int?,
    public val path: ClockResolutionPath,
    public val selectorControls: List<SelectorControl>,
)

/**
 * Follows a terminal's clock link through selectors and multipliers to a Clock Source (UAC2
 * §4.7.2.2 to §4.7.2.4: a clock entity's input pin connects to another clock entity).
 *
 * The first input pin of a selector is tried first. A branch that loops, or whose hop count
 * (selectors plus multipliers passed) reaches [MAX_HOPS], is dropped and the search continues
 * with its siblings; only when no branch reaches a source is a failure reported.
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
            ?: return ClockResolution(null, ClockResolutionPath.NOT_UAC2, emptyList())
        val sources = function.entities.filterIsInstance<ClockSource>().associateBy { it.id }
        val multipliers = function.entities.filterIsInstance<ClockMultiplier>().associateBy { it.id }
        val selectors = function.entities.filterIsInstance<ClockSelector>().associateBy { it.id }

        val stack = ArrayDeque<Step>()
        val visited = mutableSetOf<Int>()
        var cycle = false
        var tooDeep = false
        stack.addLast(Step(start, emptyList(), 0))

        while (stack.isNotEmpty()) {
            val (entityId, path, multiplierHops) = stack.removeLast()
            if (path.size + multiplierHops >= MAX_HOPS) {
                tooDeep = true
                continue
            }
            if (!visited.add(entityId)) {
                cycle = true
                continue
            }
            val multiplier = multipliers[entityId]
            val selector = selectors[entityId]
            when {
                entityId in sources -> return ClockResolution(entityId, classify(path, multiplierHops), path)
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
        val failure = when {
            tooDeep -> ClockResolutionPath.DEPTH_FAIL
            cycle -> ClockResolutionPath.CYCLE
            else -> ClockResolutionPath.UNKNOWN_ENTITY
        }
        return ClockResolution(null, failure, emptyList())
    }

    /**
     * Walks from [terminalLink]'s clock link to a source choosing the input pin of each selector
     * with [pinFor] (1-based) instead of searching. A pin outside the selector's range, a loop, a
     * walk of [MAX_HOPS] hops or more, or an entity that is not a clock ends the walk with no source.
     */
    fun follow(function: AudioFunction, terminalLink: Int, pinFor: (ClockSelector) -> Int): ClockResolution {
        var id = clockLink(function, terminalLink)
            ?: return ClockResolution(null, ClockResolutionPath.NOT_UAC2, emptyList())
        val visited = mutableSetOf<Int>()
        val controls = mutableListOf<SelectorControl>()
        var multiplierHops = 0
        while (true) {
            if (controls.size + multiplierHops >= MAX_HOPS) {
                return ClockResolution(null, ClockResolutionPath.DEPTH_FAIL, emptyList())
            }
            if (!visited.add(id)) return ClockResolution(null, ClockResolutionPath.CYCLE, emptyList())
            val entity = function.entities.firstOrNull { it.id == id }
            when (entity) {
                is ClockSource -> return ClockResolution(id, classify(controls, multiplierHops), controls.toList())
                is ClockMultiplier -> {
                    id = entity.sourceId
                    multiplierHops++
                }
                is ClockSelector -> {
                    val pin = pinFor(entity)
                    if (pin !in 1..entity.sourceIds.size) {
                        return ClockResolution(null, ClockResolutionPath.UNKNOWN_ENTITY, emptyList())
                    }
                    controls += SelectorControl(entity.id, pin)
                    id = entity.sourceIds[pin - 1]
                }
                else -> return ClockResolution(null, ClockResolutionPath.UNKNOWN_ENTITY, emptyList())
            }
        }
    }

    private fun clockLink(function: AudioFunction, terminalLink: Int): Int? =
        when (val terminal = function.entities.firstOrNull { it.id == terminalLink }) {
            is InputTerminal -> terminal.clockSourceId
            is OutputTerminal -> terminal.clockSourceId
            else -> null
        }

    internal fun classify(selectors: List<SelectorControl>, multiplierHops: Int): ClockResolutionPath = when {
        selectors.isEmpty() && multiplierHops == 0 -> ClockResolutionPath.DIRECT
        multiplierHops > 0 -> ClockResolutionPath.VIA_MULTIPLIER
        selectors.size == 1 -> ClockResolutionPath.VIA_SELECTOR
        else -> ClockResolutionPath.MULTI_HOP
    }
}
