// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.support

import io.github.magosvox.libuac.descriptor.AudioFunction
import io.github.magosvox.libuac.descriptor.StreamAlt

/** The alt [altSetting] of streaming interface [interfaceNumber], or null. */
internal fun AudioFunction.altOf(interfaceNumber: Int, altSetting: Int): StreamAlt? =
    streams.firstOrNull { it.interfaceNumber == interfaceNumber }?.alts?.firstOrNull { it.altSetting == altSetting }
