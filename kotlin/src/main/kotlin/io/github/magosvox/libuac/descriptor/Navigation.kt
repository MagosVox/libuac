// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.descriptor

/** The entity with identifier [id], or null. */
internal fun AudioFunction.entity(id: Int): AcEntity? = entities.firstOrNull { it.id == id }

/**
 * The Feature Unit that carries the volume control: the first Output Terminal of a speaker type
 * (`wTerminalType` 0x03xx, Terminal Types 1.0 table 2) in descriptor order whose `bSourceID` names
 * a Feature Unit. The unit is the one immediately upstream of the terminal; mixers, selectors and
 * other units are not walked through. Null when no such terminal exists.
 */
public fun AudioFunction.volumeFeatureUnit(): FeatureUnit? =
    entities.filterIsInstance<OutputTerminal>()
        .filter { (it.terminalType and 0xFF00) == 0x0300 }
        .firstNotNullOfOrNull { terminal -> entity(terminal.sourceId) as? FeatureUnit }
