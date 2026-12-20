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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A claim, release or control transfer as the connection saw it. */
internal sealed interface Call {
    data class Claim(val interfaceId: Int, val force: Boolean) : Call
    data class Release(val interfaceId: Int) : Call
    data class Control(
        val requestType: Int, val request: Int, val value: Int, val index: Int,
        val buffer: ByteArray?, val length: Int, val timeout: Int,
    ) : Call
}

@Implements(UsbInterface::class)
internal class ShadowFakeInterface {
    var interfaceId: Int = -1

    @Implementation
    fun getId(): Int = interfaceId
}

@Implements(UsbDevice::class)
internal class ShadowFakeDevice {
    var interfaces: List<UsbInterface> = emptyList()

    @Implementation
    fun getInterfaceCount(): Int = interfaces.size

    @Implementation
    fun getInterface(index: Int): UsbInterface = interfaces[index]
}

@Implements(UsbDeviceConnection::class)
internal class ShadowFakeConnection {
    val calls = mutableListOf<Call>()
    var claimResult = true
    var transferResult = 0

    @Implementation
    fun claimInterface(intf: UsbInterface, force: Boolean): Boolean {
        calls += Call.Claim(Shadow.extract<ShadowFakeInterface>(intf).interfaceId, force)
        return claimResult
    }

    @Implementation
    fun releaseInterface(intf: UsbInterface): Boolean {
        calls += Call.Release(Shadow.extract<ShadowFakeInterface>(intf).interfaceId)
        return true
    }

    @Implementation
    fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray?, length: Int, timeout: Int): Int {
        calls += Call.Control(requestType, request, value, index, buffer, length, timeout)
        return transferResult
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowFakeInterface::class, ShadowFakeDevice::class, ShadowFakeConnection::class])
class AndroidUsbControlPortTest {
    private fun fakeInterface(id: Int, alt: Int = 0): UsbInterface {
        val intf = create(UsbInterface::class.java)
        Shadow.extract<ShadowFakeInterface>(intf).interfaceId = id
        return intf
    }

    private fun fakeDevice(vararg ids: Int): UsbDevice {
        val device = create(UsbDevice::class.java)
        Shadow.extract<ShadowFakeDevice>(device).interfaces = ids.map { fakeInterface(it) }
        return device
    }

    private fun fakeConnection(): UsbDeviceConnection = create(UsbDeviceConnection::class.java)

    private fun <T> create(type: Class<T>): T {
        val unsafe = ReflectionHelpers.getStaticField<sun.misc.Unsafe>(sun.misc.Unsafe::class.java, "theUnsafe")
        @Suppress("UNCHECKED_CAST")
        val obj = unsafe.allocateInstance(type) as T
        ReflectionHelpers.callInstanceMethod<Any>(obj, "\$\$robo\$init")
        return obj
    }

    private fun calls(connection: UsbDeviceConnection) = Shadow.extract<ShadowFakeConnection>(connection).calls

    @Test
    fun forceClaimIsForwardedAndNumberIsMappedToItsInterface() {
        val connection = fakeConnection()
        val port = AndroidUsbControlPort(fakeDevice(0, 1, 2), connection)

        assertTrue(port.claimInterface(2, true))
        assertTrue(port.claimInterface(1, false))

        assertEquals(listOf<Call>(Call.Claim(2, true), Call.Claim(1, false)), calls(connection))
    }

    @Test
    fun aFailedClaimIsReportedAsFalse() {
        val connection = fakeConnection()
        Shadow.extract<ShadowFakeConnection>(connection).claimResult = false
        val port = AndroidUsbControlPort(fakeDevice(1), connection)
        assertFalse(port.claimInterface(1, true))
    }

    @Test
    fun anInterfaceTheDeviceDoesNotHaveIsAFailedClaimAndReachesNoConnection() {
        val connection = fakeConnection()
        val port = AndroidUsbControlPort(fakeDevice(0, 1), connection)
        assertFalse(port.claimInterface(9, true))
        port.releaseInterface(9)
        assertEquals(emptyList(), calls(connection))
    }

    @Test
    fun releaseMapsTheNumberToItsInterface() {
        val connection = fakeConnection()
        val port = AndroidUsbControlPort(fakeDevice(3, 4), connection)
        port.releaseInterface(4)
        assertEquals(listOf<Call>(Call.Release(4)), calls(connection))
    }

    @Test
    fun theFirstInterfaceCarryingTheNumberIsUsed() {
        // Each alternate setting of an interface is its own UsbInterface with the same id; a claim covers all.
        val connection = fakeConnection()
        val device = create(UsbDevice::class.java)
        val first = fakeInterface(5, alt = 0)
        val second = fakeInterface(5, alt = 1)
        Shadow.extract<ShadowFakeDevice>(device).interfaces = listOf(first, second)
        val port = AndroidUsbControlPort(device, connection)
        assertTrue(port.claimInterface(5, true))
        assertEquals(listOf<Call>(Call.Claim(5, true)), calls(connection))
    }

    @Test
    fun controlTransferForwardsEveryArgumentAndReturnsTheCount() {
        val connection = fakeConnection()
        Shadow.extract<ShadowFakeConnection>(connection).transferResult = 4
        val port = AndroidUsbControlPort(fakeDevice(1), connection)
        val buffer = byteArrayOf(1, 2, 3, 4)

        val n = port.controlTransfer(0xA1, 0x81, 0x0100, 0x0201, buffer, 4, 250)

        assertEquals(4, n)
        val call = calls(connection).single() as Call.Control
        assertEquals(0xA1, call.requestType)
        assertEquals(0x81, call.request)
        assertEquals(0x0100, call.value)
        assertEquals(0x0201, call.index)
        assertContentEquals(buffer, call.buffer)
        assertEquals(4, call.length)
        assertEquals(250, call.timeout)
    }

    @Test
    fun aNegativeTransferResultPassesThroughAndANullBufferIsAllowed() {
        val connection = fakeConnection()
        Shadow.extract<ShadowFakeConnection>(connection).transferResult = -1
        val port = AndroidUsbControlPort(fakeDevice(1), connection)
        assertEquals(-1, port.controlTransfer(0x21, 0x01, 0, 0, null, 0, 100))
        assertEquals(null, (calls(connection).single() as Call.Control).buffer)
    }
}
