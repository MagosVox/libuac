# SPDX-License-Identifier: MPL-2.0
# Copyright (C) 2026 MagosVox
#
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

# The native library registers its entry points by name.
-keepclasseswithmembernames class io.github.magosvox.libuac.android.UacNative {
    native <methods>;
}
