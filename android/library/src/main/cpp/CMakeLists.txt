# SPDX-License-Identifier: MPL-2.0
# Copyright (C) 2026 MagosVox
# This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

cmake_minimum_required(VERSION 3.22)
project(libuac_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# The transport, built from the repository's native/ directory.
get_filename_component(LIBUAC_NATIVE_DIR "${CMAKE_CURRENT_LIST_DIR}/../../../../../native" ABSOLUTE)
add_subdirectory("${LIBUAC_NATIVE_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/libuac_native")

add_library(uac_jni SHARED uac_jni.cpp)
target_compile_options(uac_jni PRIVATE -Wall -Wextra)
target_link_libraries(uac_jni PRIVATE libuac::uac log)
