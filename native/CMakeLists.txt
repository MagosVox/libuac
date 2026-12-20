# SPDX-License-Identifier: MPL-2.0
# Copyright (C) 2026 MagosVox
# This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

cmake_minimum_required(VERSION 3.22)
project(libuac LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(LIBUAC_HOST_TESTS
       "Host build: the pure units and the usbdevfs stream source against a header shim, no POSIX layer, plus test/"
       OFF)

function(libuac_warnings target)
  if(CMAKE_CXX_COMPILER_ID STREQUAL "MSVC" AND NOT CMAKE_CXX_COMPILER_FRONTEND_VARIANT STREQUAL "GNU")
    target_compile_options(${target} PRIVATE /W4)
  else()
    target_compile_options(${target} PRIVATE -Wall -Wextra)
  endif()
endfunction()

# Pure units: no operating-system or USB headers.
add_library(uac_core STATIC
  src/config.cpp
  src/dop.cpp
  src/feedback.cpp
  src/packet_sizer.cpp)
add_library(libuac::core ALIAS uac_core)
target_include_directories(uac_core PUBLIC include PRIVATE src)
libuac_warnings(uac_core)

if(LIBUAC_HOST_TESTS)
  # The stream source against the shim that stands in for <linux/usbdevice_fs.h>.
  set(LIBUAC_HOST_SHIM_DIR "${CMAKE_CURRENT_SOURCE_DIR}/test/shim" CACHE PATH "Directory holding linux/usbdevice_fs.h for host builds")
  if(EXISTS "${LIBUAC_HOST_SHIM_DIR}/linux/usbdevice_fs.h")
    add_library(uac_stream_host STATIC src/stream.cpp)
    add_library(libuac::stream_host ALIAS uac_stream_host)
    target_include_directories(uac_stream_host PUBLIC include PRIVATE src "${LIBUAC_HOST_SHIM_DIR}")
    target_link_libraries(uac_stream_host PUBLIC uac_core)
    libuac_warnings(uac_stream_host)
  else()
    message(STATUS "libuac: no ${LIBUAC_HOST_SHIM_DIR}/linux/usbdevice_fs.h; the host stream target is skipped")
  endif()
  if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/test/CMakeLists.txt")
    enable_testing()
    add_subdirectory(test)
  endif()
else()
  # The whole library, over the system's <linux/usbdevice_fs.h>.
  add_library(uac src/stream.cpp src/sys_posix.cpp)
  add_library(libuac::uac ALIAS uac)
  target_include_directories(uac PUBLIC include PRIVATE src)
  target_link_libraries(uac PRIVATE uac_core)
  libuac_warnings(uac)
endif()
