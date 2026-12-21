// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * sys_posix.cpp -- the POSIX system layer and the default uac_stream_open.
 *
 * Not part of a host-test build: those supply their own uac_sys_ops through uac_stream_open_sys.
 */

#include "uac_sys.h"

#include <cerrno>

#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>

namespace {

// A failure that leaves errno 0 reads as EINVAL, so it can never look like success.
int NegErrno() { return errno != 0 ? -errno : -EINVAL; }

int PosixIoctl(void*, int fd, unsigned long request, void* arg) {
    errno = 0;
    const int r = ::ioctl(fd, request, arg);
    return r < 0 ? NegErrno() : r;
}

int PosixDup(void*, int fd) {
    errno = 0;
    const int r = ::dup(fd);
    return r < 0 ? NegErrno() : r;
}

int PosixClose(void*, int fd) {
    errno = 0;
    const int r = ::close(fd);
    return r < 0 ? NegErrno() : 0;
}

int PosixThreadId(void*) { return static_cast<int>(::syscall(SYS_gettid)); }

int PosixSetPriority(void*, int tid, int nice) {
    errno = 0;
    const int r = ::setpriority(PRIO_PROCESS, static_cast<id_t>(tid), nice);
    return r < 0 ? NegErrno() : 0;
}

const uac_sys_ops kPosixOps = {PosixIoctl, PosixDup, PosixClose, nullptr, PosixThreadId, PosixSetPriority, nullptr,
                               nullptr, nullptr};

}  // namespace

extern "C" uac_status uac_stream_open(const uac_stream_config* config, int usbfs_fd, uac_stream** out) {
    return uac_stream_open_sys(config, usbfs_fd, &kPosixOps, out);
}
