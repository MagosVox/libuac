// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

// Host-build stand-in for <linux/usbdevice_fs.h>: only the structures and request numbers the stream uses,
// laid out as the Linux usbfs ABI lays them out. The request numbers follow the Linux _IO/_IOR/_IOW encoding
// so the tests can tell the four calls apart; they are never passed to an operating system.
#pragma once

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

struct usbdevfs_iso_packet_desc {
    unsigned int length;
    unsigned int actual_length;
    unsigned int status;
};

struct usbdevfs_urb {
    unsigned char type;
    unsigned char endpoint;
    int status;
    unsigned int flags;
    void* buffer;
    int buffer_length;
    int actual_length;
    int start_frame;
    union {
        int number_of_packets;
        unsigned int stream_id;
    };
    int error_count;
    unsigned int signr;
    void* usercontext;
    struct usbdevfs_iso_packet_desc iso_frame_desc[];
};

struct usbdevfs_setinterface {
    unsigned int interface;
    unsigned int altsetting;
};

#define USBDEVFS_URB_ISO_ASAP 0x02
#define USBDEVFS_URB_TYPE_ISO 0
#define USBDEVFS_URB_TYPE_INTERRUPT 1
#define USBDEVFS_URB_TYPE_CONTROL 2
#define USBDEVFS_URB_TYPE_BULK 3

#define USBDEVFS_IOC_DIR_NONE_ 0UL
#define USBDEVFS_IOC_DIR_WRITE_ 1UL
#define USBDEVFS_IOC_DIR_READ_ 2UL
#define USBDEVFS_IOC_(dir, nr, size) (((dir) << 30) | ((unsigned long)(size) << 16) | ((unsigned long)'U' << 8) | (nr))

#define USBDEVFS_SETINTERFACE USBDEVFS_IOC_(USBDEVFS_IOC_DIR_READ_, 4, sizeof(struct usbdevfs_setinterface))
#define USBDEVFS_SUBMITURB USBDEVFS_IOC_(USBDEVFS_IOC_DIR_READ_, 10, sizeof(struct usbdevfs_urb))
#define USBDEVFS_DISCARDURB USBDEVFS_IOC_(USBDEVFS_IOC_DIR_NONE_, 11, 0)
#define USBDEVFS_REAPURBNDELAY USBDEVFS_IOC_(USBDEVFS_IOC_DIR_WRITE_, 13, sizeof(void*))

#ifdef __cplusplus
}
#endif
