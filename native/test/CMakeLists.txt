# SPDX-License-Identifier: MPL-2.0
# Copyright (C) 2026 MagosVox
# This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

# Host tests (LIBUAC_HOST_TESTS=ON). A self-contained harness, no external framework.
#   uac_unit_tests    the pure units against the reference vectors (no stream, no shim)
#   uac_stream_tests  the stream source against a scripted usbfs, descriptor table and source
# Floating-point flags are the compiler defaults: the reference vectors compare doubles bit for bit, so no
# fast-math is used and no FMA contraction beyond the compiler's default for the target.

add_executable(uac_unit_tests main.cpp test_units.cpp)
target_link_libraries(uac_unit_tests PRIVATE uac_core)
target_include_directories(uac_unit_tests PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}" "${PROJECT_SOURCE_DIR}/src")
libuac_warnings(uac_unit_tests)
add_test(NAME units COMMAND uac_unit_tests)
set_tests_properties(units PROPERTIES TIMEOUT 120)

if(TARGET uac_stream_host)
  add_executable(uac_stream_tests main.cpp test_stream.cpp)
  target_link_libraries(uac_stream_tests PRIVATE uac_stream_host)
  target_include_directories(uac_stream_tests PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}" "${LIBUAC_HOST_SHIM_DIR}" "${PROJECT_SOURCE_DIR}/src")
  find_package(Threads REQUIRED)
  target_link_libraries(uac_stream_tests PRIVATE Threads::Threads)
  libuac_warnings(uac_stream_tests)
  add_test(NAME stream COMMAND uac_stream_tests)
  set_tests_properties(stream PROPERTIES TIMEOUT 270)
endif()

# The source ring of the Android join, driven on the host: uac_jni.cpp is compiled into the test as it stands, against
# the stand-in <jni.h>, <android/log.h> and <sys/ioctl.h> in jni_shim/. Needs the Android join's sources beside native/.
set(LIBUAC_JNI_SOURCE_DIR "${PROJECT_SOURCE_DIR}/../android/library/src/main/cpp" CACHE PATH "Directory holding uac_jni.cpp")
if(EXISTS "${LIBUAC_JNI_SOURCE_DIR}/uac_jni.cpp")
  add_executable(uac_ring_tests main.cpp test_ring.cpp)
  target_include_directories(uac_ring_tests PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/jni_shim" "${CMAKE_CURRENT_SOURCE_DIR}" "${LIBUAC_HOST_SHIM_DIR}" "${LIBUAC_JNI_SOURCE_DIR}" "${PROJECT_SOURCE_DIR}/include")
  find_package(Threads REQUIRED)
  target_link_libraries(uac_ring_tests PRIVATE Threads::Threads)
  add_test(NAME ring COMMAND uac_ring_tests)
  set_tests_properties(ring PROPERTIES TIMEOUT 30)
endif()
