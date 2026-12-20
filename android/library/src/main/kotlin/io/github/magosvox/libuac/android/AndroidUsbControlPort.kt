// SPDX-License-Identifier: MPL-2.0
// Copyright (C) 2026 MagosVox
//
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package io.github.magosvox.libuac.android

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import io.github.magosvox.libuac.port.UsbControlPort

/**
 * A [UsbControlPort] over an open Android [UsbDeviceConnection].
 *
 * Control transfers go straight to [UsbDeviceConnection.controlTransfer]. An interface number is
 * mapped to the first [UsbInterface] of [device] that carries it (every alternate setting of an
 * interface appears as its own `UsbInterface` with the same id, and a claim covers all of them);
 * a number the device does not have is reported as a failed claim. [claimInterface] with `force`
 * set detaches a kernel driver that holds the interface.
 *
 * Make one instance per connection and share it: the library serializes claim, transfer and
 * release sequences with a lock that belongs to the port object, so two instances over one
 * connection would not exclude each other.
 */
public class AndroidUsbControlPort(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
) : UsbControlPort {

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeoutMs: Int,
    ): Int = connection.controlTransfer(requestType, request, value, index, buffer, length, timeoutMs)

    override fun claimInterface(number: Int, force: Boolean): Boolean {
        val usbInterface = interfaceFor(number) ?: return false
        return connection.claimInterface(usbInterface, force)
    }

    override fun releaseInterface(number: Int) {
        val usbInterface = interfaceFor(number) ?: return
        connection.releaseInterface(usbInterface)
    }

    private fun interfaceFor(number: Int): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val candidate = device.getInterface(i)
            if (candidate.id == number) return candidate
        }
        return null
    }
}
