// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
// This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy of the MPL was not distributed with this file, You can obtain one at https://mozilla.org/MPL/2.0/.

/*
 * uac_sys.h -- the operating-system calls the stream makes, as a table a test can replace. Internal.
 *
 * uac_stream_open uses the POSIX table of this build. uac_stream_open_sys takes any table. The table is copied
 * at open; the pointers it holds must outlive the stream.
 *
 * Every function returns 0 or a positive value on success and a negative errno value on failure; none sets the
 * global errno. ioctl's arg is the pointer the real call takes (usbdevfs_urb**, usbdevfs_urb*,
 * usbdevfs_setinterface*).
 */
#ifndef LIBUAC_UAC_SYS_H
#define LIBUAC_UAC_SYS_H

#include <stddef.h>

#include "libuac/uac_stream.h"

#ifdef __cplusplus
extern "C" {
#endif

/* uac_stream_open_sys is for host tests and stays out of a shared library's exports. */
#if defined(__GNUC__)
#define UAC_SYS_HIDDEN __attribute__((visibility("hidden")))
#else
#define UAC_SYS_HIDDEN
#endif

typedef struct uac_sys_ops {
    int (*ioctl)(void* user, int fd, unsigned long request, void* arg);
    int (*dup)(void* user, int fd);        /* the new descriptor, or a negative errno */
    int (*close)(void* user, int fd);
    void (*sleep_us)(void* user, int microseconds);  /* NULL: std::this_thread::sleep_for */
    int (*thread_id)(void* user);          /* the calling thread's OS id; NULL: uac_stream_worker_tid reports -1 */
    int (*set_priority)(void* user, int tid, int nice);  /* nice value for thread tid; result ignored; NULL: none */
    void* user;
    /* Failure-injection seams; NULL: the default. */
    void* (*alloc)(void* user, size_t bytes);  /* zeroed memory that free(3) releases, or NULL when none is available;
                                                  NULL: calloc. Every URB and buffer the stream allocates comes from
                                                  here and is released with free(3), never through this table. */
    int (*thread_start)(void* user);       /* called before the worker thread is created; a negative errno refuses it
                                              (start returns UAC_ERR_THREAD); NULL: always allowed */
} uac_sys_ops;

/* Returns UAC_ERR_CONFIG when sys lacks ioctl, dup or close. */
UAC_SYS_HIDDEN uac_status uac_stream_open_sys(const uac_stream_config* config, int usbfs_fd, const uac_sys_ops* sys,
                               uac_stream** out);

#ifdef __cplusplus
}
#endif
#endif
