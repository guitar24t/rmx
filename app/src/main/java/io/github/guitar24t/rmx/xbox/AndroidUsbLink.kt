// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.guitar24t.rmx.xbox

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbRequest
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [UsbLink] on Android's USB host API (control transfers and bulk endpoints).
 *
 * IN endpoints keep several asynchronous reads queued (see [InReader]); OUT writes are
 * serialized per endpoint to keep their order.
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

    /**
     * One IN endpoint's queued reads. Like the kernel driver's URB pools, several reads stay
     * queued at all times, so the adapter always has somewhere to put data: with a single blocking
     * read, gaps between reads let its buffers back up, frames were lost, and the chip reported
     * connected controllers as lost.
     */
    private inner class InReader(
        val ep: UsbEndpoint,
        val bufferSize: Int,
        count: Int,
        val onData: (data: ByteArray, length: Int) -> Unit,
    ) {
        val slots = List(count) { Slot(this, UsbRequest(), ByteBuffer.allocateDirect(bufferSize)) }
        val scratch = ByteArray(bufferSize)
        var reads = 0L; var bytes = 0L; var empty = 0L; var requeueFailures = 0L
    }

    private class Slot(val reader: InReader, val request: UsbRequest, val buffer: ByteBuffer)

    private val inReaders = CopyOnWriteArrayList<InReader>()
    @Volatile private var reaper: Thread? = null

    /**
     * Starts queued reads on an IN endpoint. All endpoints are completed by one reaper thread (on
     * Android, completions are per connection), in order per endpoint; [onData] runs on it and must
     * not block. Read errors complete as empty reads and are simply re-queued, like the kernel
     * driver does; an unplug arrives as Android's USB-detached broadcast.
     */
    override fun startReading(
        endpointAddress: Int,
        bufferSize: Int,
        onData: (data: ByteArray, length: Int) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val ep = endpoints[endpointAddress] ?: throw IllegalArgumentException("no endpoint 0x%02x".format(endpointAddress))
        require(ep.direction == UsbConstants.USB_DIR_IN) { "endpoint 0x%02x isn't IN".format(endpointAddress) }
        val reader = InReader(ep, bufferSize, if (bufferSize >= 4096) BIG_READS else SMALL_READS, onData)
        for (slot in reader.slots) {
            if (!slot.request.initialize(connection, ep)) throw IOException("couldn't set up reads on 0x%02x".format(endpointAddress))
            slot.request.clientData = slot
        }
        inReaders += reader
        for (slot in reader.slots) queue(slot)
        synchronized(this) {
            if (reaper == null) {
                reaper = Thread(::reap, "RmxXboxUsbIn").apply { isDaemon = true; start() }
            }
        }
    }

    private fun queue(slot: Slot): Boolean {
        slot.buffer.clear()
        return slot.request.queue(slot.buffer)
    }

    private fun reap() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        var windowStart = SystemClock.uptimeMillis()
        while (!closed) {
            val request = try {
                connection.requestWait(REAP_TIMEOUT_MS)
            } catch (_: TimeoutException) {
                null
            } catch (t: Throwable) {
                if (!closed) Log.w(TAG, "requestWait failed: ${t.message}")
                SystemClock.sleep(10)
                null
            }
            val slot = request?.clientData as? Slot
            if (slot != null && !closed) {
                val r = slot.reader
                val n = slot.buffer.position()
                if (n > 0) {
                    r.reads++; r.bytes += n
                    slot.buffer.flip()
                    slot.buffer.get(r.scratch, 0, n)
                    try {
                        r.onData(r.scratch, n)
                    } catch (t: Throwable) {
                        Log.e(TAG, "IN 0x%02x handler failed".format(r.ep.address), t)
                    }
                } else {
                    r.empty++
                }
                if (!closed && !queue(slot)) r.requeueFailures++
            } else if (request == null && !closed) {
                // nothing completed in REAP_TIMEOUT_MS, or the connection hiccuped
            }
            val now = SystemClock.uptimeMillis()
            if (now - windowStart >= STATS_INTERVAL_MS) {
                for (r in inReaders) {
                    if (r.reads == 0L && r.empty == 0L && r.requeueFailures == 0L) continue
                    val line = "IN 0x%02x last %ds: %d reads, %d bytes, %d empty/failed, %d requeue failures"
                        .format(r.ep.address, (now - windowStart) / 1000, r.reads, r.bytes, r.empty, r.requeueFailures)
                    if (r.empty > 0 || r.requeueFailures > 0) XboxLog.w(TAG, line) else Log.d(TAG, line)
                    r.reads = 0; r.bytes = 0; r.empty = 0; r.requeueFailures = 0
                }
                windowStart = now
            }
        }
    }

    override fun close() {
        if (closed && reaper == null) return
        closed = true
        for (r in inReaders) for (slot in r.slots) runCatching { slot.request.cancel() }
        reaper?.let { if (it !== Thread.currentThread()) runCatching { it.join(REAP_TIMEOUT_MS * 3) } }
        reaper = null
        for (r in inReaders) for (slot in r.slots) runCatching { slot.request.close() }
        inReaders.clear()
        runCatching { connection.releaseInterface(iface) }
        runCatching { connection.close() }
    }

    override fun toString() = "XboxAdapter(%04x:%04x %s)".format(device.vendorId, device.productId, device.deviceName)

    companion object {
        private const val TAG = "RmxXboxUsb"
        private const val REAP_TIMEOUT_MS = 200L
        /** Reads kept queued: the wireless-data endpoint (32 KB reads) and the command endpoint. */
        private const val BIG_READS = 8
        private const val SMALL_READS = 4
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
