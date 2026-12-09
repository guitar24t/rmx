// SPDX-License-Identifier: GPL-3.0-or-later
// Based on xone (https://github.com/dlundqvist/xone), GPL-2.0-or-later,
// Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors.
package io.github.guitar24t.rmx.xbox

import io.github.guitar24t.rmx.stream.GamepadState

/*
 * Contracts between the layers of RMX's Xbox Wireless Adapter driver:
 *
 *   UsbLink  ->  Dongle (MT76 radio, pairing, clients)  ->  GipBus (controller protocol)  ->  XboxPadListener (RMX)
 *
 * The Dongle implements GipTransport and calls GipHost; the GipBus implements GipHost and
 * XboxPadControl and calls GipTransport and XboxPadListener.
 */

/** Raw USB access to the adapter; implemented on Android's UsbDeviceConnection. */
interface UsbLink {
    /** USB product ID (0x02e6, 0x02fe, 0x02f9 or 0x091e for vendor 0x045e). */
    val productId: Int

    /** Vendor/class control transfer, device-to-host. Returns the bytes read, or null on failure. */
    fun controlIn(requestType: Int, request: Int, value: Int, index: Int, length: Int, timeoutMs: Int = 1000): ByteArray?

    /** Control transfer, host-to-device. Returns true on success. */
    fun controlOut(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray?, timeoutMs: Int = 1000): Boolean

    /** Blocking bulk write to an OUT endpoint, by full address (e.g. 0x04). Thread-safe. */
    fun bulkOut(endpointAddress: Int, data: ByteArray, length: Int = data.size, timeoutMs: Int = 1000): Boolean

    /**
     * Starts continuous reads on an IN endpoint, by full address (e.g. 0x84, 0x85). [onData] runs on
     * a dedicated reader thread for that endpoint, in order; the array is reused after it returns.
     * [onError] is called once if reading stops (device unplugged, closed).
     */
    fun startReading(endpointAddress: Int, bufferSize: Int, onData: (data: ByteArray, length: Int) -> Unit, onError: (Throwable) -> Unit)

    /** Stops readers and releases the device. Idempotent. */
    fun close()
}

/** What the GIP layer needs from the adapter (data path only; no audio). */
interface GipTransport {
    /** Sends one complete GIP packet (header + payload) to a client. May be called from any thread. */
    fun sendToClient(clientId: Int, packet: ByteArray): Boolean

    /** Installs the session key for a client after authentication. */
    fun setEncryptionKey(clientId: Int, key: ByteArray): Boolean
}

/**
 * What the adapter calls on the GIP layer when a client joins, sends data, or leaves.
 * Called from the adapter's single event thread, in order.
 */
interface GipHost {
    fun onClientAdded(clientId: Int)
    fun onClientData(clientId: Int, data: ByteArray, offset: Int, length: Int)
    fun onClientRemoved(clientId: Int)
}

/**
 * Controller events for RMX. [GamepadState] uses RMX's conventions: button bits from
 * GamepadState's constants (guide = NEXUS), triggers 0..1, sticks -1..1 with +Y = down.
 * Called from the adapter's event thread.
 */
interface XboxPadListener {
    fun onPadConnected(padId: Int, name: String)
    fun onPadState(padId: Int, state: GamepadState)
    fun onPadDisconnected(padId: Int)
}

/** RMX -> controller. */
interface XboxPadControl {
    /** Motor strengths 0..100 (as the console's rumble reports), duration in ms (0 = stop). */
    fun rumble(padId: Int, leftMotor: Int, rightMotor: Int, leftTrigger: Int, rightTrigger: Int, durationMs: Int)
}
