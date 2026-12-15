// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.guitar24t.rmx.xbox

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [UsbLink] on Android's USB host API (control transfers and bulk endpoints).
 *
 * Each IN endpoint gets its own reader thread doing blocking bulk reads in a loop, so a callback
 * that waits on another endpoint (a command waiting for its response) can't stall it. OUT writes
 * are serialized per endpoint to keep their order.
 */
class AndroidUsbLink private constructor(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val iface: UsbInterface,
) : UsbLink {
    override val productId: Int get() = device.productId

    private val endpoints: Map<Int, UsbEndpoint> =
        (0 until iface.endpointCount).map { iface.getEndpoint(it) }.associateBy { it.address }
    private val outLocks = ConcurrentHashMap<Int, Any>()
    private val readers = CopyOnWriteArrayList<Thread>()
    @Volatile private var closed = false
    @Volatile private var outFailures = 0L

    override fun controlIn(requestType: Int, request: Int, value: Int, index: Int, length: Int, timeoutMs: Int): ByteArray? {
        if (closed) return null
        val buf = ByteArray(length)
        val n = connection.controlTransfer(requestType, request, value, index, buf, length, timeoutMs)
        return if (n < 0) null else if (n == length) buf else buf.copyOf(n)
    }

    override fun controlOut(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray?, timeoutMs: Int): Boolean {
        if (closed) return false
        val n = connection.controlTransfer(requestType, request, value, index, data, data?.size ?: 0, timeoutMs)
        return n >= 0
    }

    override fun bulkOut(endpointAddress: Int, data: ByteArray, length: Int, timeoutMs: Int): Boolean {
        if (closed) return false
        val ep = endpoints[endpointAddress] ?: throw IllegalArgumentException("no endpoint 0x%02x".format(endpointAddress))
        synchronized(outLocks.getOrPut(endpointAddress) { Any() }) {
            var offset = 0
            while (offset < length) {
                val n = connection.bulkTransfer(ep, data, offset, length - offset, timeoutMs)
                if (n < 0) {
                    val failures = ++outFailures
                    if (failures == 1L || failures % 50 == 0L) {
                        XboxLog.w(TAG, "OUT 0x%02x write of %d B failed (%d failed writes so far)".format(endpointAddress, length, failures))
                    }
                    return false
                }
                offset += n
            }
            return true
        }
    }

    override fun startReading(
        endpointAddress: Int,
        bufferSize: Int,
        onData: (data: ByteArray, length: Int) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val ep = endpoints[endpointAddress] ?: throw IllegalArgumentException("no endpoint 0x%02x".format(endpointAddress))
        require(ep.direction == UsbConstants.USB_DIR_IN) { "endpoint 0x%02x isn't IN".format(endpointAddress) }
        val thread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val buf = ByteArray(bufferSize)
            // Read errors are normal on this adapter: like the kernel driver, just read again.
            // An unplug arrives as Android's USB-detached broadcast; close() ends the loop.
            var consecutiveQuick = 0
            var reads = 0L; var bytes = 0L; var quick = 0L; var timeouts = 0L
            var windowStart = SystemClock.uptimeMillis()
            while (!closed) {
                val started = SystemClock.uptimeMillis()
                val n = connection.bulkTransfer(ep, buf, bufferSize, READ_TIMEOUT_MS)
                val now = SystemClock.uptimeMillis()
                when {
                    n > 0 -> {
                        consecutiveQuick = 0
                        reads++; bytes += n
                        try {
                            onData(buf, n)
                        } catch (t: Throwable) {
                            Log.e(TAG, "IN 0x%02x handler failed".format(endpointAddress), t)
                        }
                    }
                    n == 0 -> consecutiveQuick = 0
                    // -1 is both "timed out" and "failed"; failures return at once, timeouts don't.
                    now - started < READ_TIMEOUT_MS / 4 -> {
                        quick++
                        if (++consecutiveQuick > 3) SystemClock.sleep(minOf(consecutiveQuick, 20).toLong())
                    }
                    else -> { timeouts++; consecutiveQuick = 0 }
                }
                if (now - windowStart >= STATS_INTERVAL_MS) {
                    if (reads > 0 || quick > 0) {
                        val line = "IN 0x%02x last %ds: %d reads, %d bytes, %d failed, %d timeouts"
                            .format(endpointAddress, (now - windowStart) / 1000, reads, bytes, quick, timeouts)
                        if (quick > 0) XboxLog.w(TAG, line) else Log.d(TAG, line)
                    }
                    reads = 0; bytes = 0; quick = 0; timeouts = 0
                    windowStart = now
                }
            }
        }, "RmxXboxUsbIn%02x".format(endpointAddress))
        thread.isDaemon = true
        readers += thread
        thread.start()
    }

    override fun close() {
        if (closed && readers.isEmpty()) return
        closed = true
        for (t in readers) if (t !== Thread.currentThread()) runCatching { t.join(READ_TIMEOUT_MS * 2L) }
        readers.clear()
        runCatching { connection.releaseInterface(iface) }
        runCatching { connection.close() }
    }

    override fun toString() = "XboxAdapter(%04x:%04x %s)".format(device.vendorId, device.productId, device.deviceName)

    companion object {
        private const val TAG = "RmxXboxUsb"
        private const val READ_TIMEOUT_MS = 200
        private const val STATS_INTERVAL_MS = 5_000L

        /** Opens the adapter's vendor interface; the caller must already hold USB permission. */
        fun open(device: UsbDevice, connection: UsbDeviceConnection): AndroidUsbLink {
            val iface = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC }
                ?: throw IOException("no vendor-specific interface on %04x:%04x".format(device.vendorId, device.productId))
            if (!connection.claimInterface(iface, true)) {
                connection.close()
                throw IOException("couldn't claim the adapter's interface")
            }
            val link = AndroidUsbLink(device, connection, iface)
            Log.i(TAG, "opened $link, endpoints: " + link.endpoints.values.joinToString {
                "0x%02x %s %dB".format(it.address, if (it.type == UsbConstants.USB_ENDPOINT_XFER_BULK) "bulk" else "type${it.type}", it.maxPacketSize)
            })
            return link
        }
    }
}
