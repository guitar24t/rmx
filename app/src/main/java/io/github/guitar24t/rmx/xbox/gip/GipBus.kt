// SPDX-License-Identifier: GPL-3.0-or-later
// Based on xone's bus/bus.c, bus/bus.h and bus/protocol.c, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

import io.github.guitar24t.rmx.stream.GamepadState
import io.github.guitar24t.rmx.xbox.GipHost
import io.github.guitar24t.rmx.xbox.GipTransport
import io.github.guitar24t.rmx.xbox.XboxPadControl
import io.github.guitar24t.rmx.xbox.XboxPadListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/*
 * The GIP bus for RMX's Xbox Wireless Adapter driver: packet processing (header decoding, chunk
 * reassembly, acknowledgements, announce/identify/status/virtual-key/input dispatch), packet
 * sending, and binding identified clients to the gamepad driver by their announced class.
 *
 * Structure, as upstream:
 *  - one GipAdapter per wireless client of the adapter (upstream's dongle creates one gip_adapter
 *    per associated controller); its id is the transport's clientId, which is also RMX's padId;
 *  - up to 16 GipClients per adapter, addressed by the low 4 bits of the header options
 *    (client 0 is the controller itself; attachments would use other ids);
 *  - the data sequence counter and send lock are per adapter.
 *
 * Threading:
 *  - GipHost calls (packet processing, acknowledgements, input parsing, onPadState) run on the
 *    adapter's event thread;
 *  - client registration (the 700 ms delay, matching, the gamepad probe and its packets,
 *    onPadConnected), unregistration after a disconnect status (onPadDisconnected) and the rumble
 *    timers run on one "RmxGipWork" thread, like upstream's per-adapter ordered workqueue and timers;
 *  - per client, the driver lock serializes probe/remove with packet handlers, which only
 *    try-lock it (down_trylock) and drop the packet with -EBUSY when it is held;
 *  - listener calls are serialized by one lock, so they never overlap even across threads.
 */

/** Logging seam: android.util.Log on the device; JVM unit tests install [sink] so no Android stub is called. */
internal object GipLog {
    const val TAG_BUS = "RmxXboxGip"
    const val TAG_PAD = "RmxXboxPad"

    // android.util.Log priorities
    private const val DEBUG = 3
    private const val INFO = 4
    private const val WARN = 5
    private const val ERROR = 6

    @Volatile var sink: ((priority: Int, tag: String, msg: String) -> Unit)? = null

    fun d(tag: String, msg: String) = write(DEBUG, tag, msg)
    fun i(tag: String, msg: String) = write(INFO, tag, msg)
    fun w(tag: String, msg: String) = write(WARN, tag, msg)
    fun e(tag: String, msg: String) = write(ERROR, tag, msg)

    private fun write(priority: Int, tag: String, msg: String) {
        val s = sink
        if (s != null) s(priority, tag, msg) else android.util.Log.println(priority, tag, msg)
    }
}

/** struct gip_chunk_buffer (receive side): the header it was started with, minus ACK/CHUNK_START. */
internal class GipChunkBuffer(val command: Int, val length: Int) {
    val data = ByteArray(length)
}

/** struct gip_adapter: one per wireless client of the adapter. */
internal class GipAdapter(val id: Int) {
    val clients = AtomicReferenceArray<GipClient?>(GIP_MAX_CLIENTS)

    /** Serializes access to [dataSequence] and keeps packets in sequence order on the wire. */
    val sendLock = Any()

    /** u8, guarded by [sendLock]. */
    var dataSequence = 0

    companion object {
        const val GIP_MAX_CLIENTS = 16
    }
}

/** struct gip_client */
internal class GipClient(val id: Int, val adapter: GipAdapter) {
    /** drv_lock: held by probe/remove; packet handlers only try-lock it. */
    val drvLock = ReentrantLock()

    /** The bound driver (client->drv), guarded by [drvLock]. */
    var drv: GipGamepad? = null

    /** chunk_buf_out: reassembly of a chunked packet from the device. Event thread only. */
    var chunkBufIn: GipChunkBuffer? = null

    // struct gip_hardware, from the announce packet (event thread; read by probe after registration is scheduled)
    var vendor = 0
    var product = 0
    var version = 0
    val fwVersion = IntArray(4)
    val hwVersion = IntArray(4)

    /** From the identify packet; null until identified. */
    @Volatile var classes: List<String>? = null
    @Volatile var interfaces: List<ByteArray> = emptyList()

    /** Set once the client has been removed (disconnect status or adapter teardown). */
    @Volatile var removed = false
    @Volatile var registration: ScheduledFuture<*>? = null

    // log-once flags (event thread)
    var authLogged = false
    val unknownCommandLogged = BooleanArray(256)

    val name: String get() = "${adapter.id}.$id"

    fun hasInterface(guid: ByteArray): Boolean = interfaces.any { it.contentEquals(guid) }
}

class GipBus internal constructor(
    private val transport: GipTransport,
    private val listener: XboxPadListener,
    private val registerDelayMs: Long,
) : GipHost, XboxPadControl {

    constructor(transport: GipTransport, listener: XboxPadListener) : this(transport, listener, REGISTER_DELAY_MS)

    private val adapters = ConcurrentHashMap<Int, GipAdapter>()
    private val pads = ConcurrentHashMap<Int, GipGamepad>()
    private val shut = AtomicBoolean(false)
    private val listenerLock = Any()

    @Volatile private var workThread: Thread? = null
    private val work = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "RmxGipWork").apply { isDaemon = true }.also { workThread = it }
    }.apply {
        executeExistingDelayedTasksAfterShutdownPolicy = false
        removeOnCancelPolicy = true
    }

    // ---------------------------------------------------------------- GipHost

    /** The dongle associated a controller: gip_create_adapter. */
    override fun onClientAdded(clientId: Int) {
        if (shut.get()) return
        val old = adapters.put(clientId, GipAdapter(clientId))
        if (old != null) {
            GipLog.w(TAG, "$clientId: adapter already exists, replacing it")
            destroyAdapter(old)
        }
        GipLog.d(TAG, "$clientId: adapter registered")
    }

    /** gip_process_buffer */
    override fun onClientData(clientId: Int, data: ByteArray, offset: Int, length: Int) {
        if (shut.get()) return
        val adap = adapters[clientId] ?: return
        val err = processBuffer(adap, data, offset, length)
        if (err != 0) GipLog.d(TAG, "$clientId: process buffer failed: $err")
    }

    /** The dongle dropped the controller: gip_destroy_adapter. */
    override fun onClientRemoved(clientId: Int) {
        val adap = adapters.remove(clientId) ?: return
        destroyAdapter(adap)
    }

    // ---------------------------------------------------------------- XboxPadControl

    override fun rumble(padId: Int, leftMotor: Int, rightMotor: Int, leftTrigger: Int, rightTrigger: Int, durationMs: Int) {
        if (shut.get()) return
        pads[padId]?.queueRumble(leftMotor, rightMotor, leftTrigger, rightTrigger, durationMs)
    }

    /**
     * Powers off every controller (gip_power_off_adapter), unbinds and forgets all clients
     * (reporting onPadDisconnected for bound pads) and stops the work thread. Call it before the
     * transport is closed so the power-off packets can go out, and not from inside an
     * [XboxPadListener] callback (it takes the per-client driver locks). Idempotent.
     */
    /** [powerOff] = false leaves the controllers on (a restart of the adapter they'll rejoin). */
    fun shutdown(powerOff: Boolean = true) {
        if (!shut.compareAndSet(false, true)) return
        if (powerOff) for (adap in adapters.values.toList()) powerOffAdapter(adap)
        for (id in adapters.keys.toList()) adapters.remove(id)?.let { destroyAdapter(it) }
        work.shutdown()
        if (Thread.currentThread() !== workThread) {
            try {
                if (!work.awaitTermination(1, TimeUnit.SECONDS)) work.shutdownNow()
            } catch (e: InterruptedException) {
                work.shutdownNow()
                Thread.currentThread().interrupt()
            }
        }
        GipLog.d(TAG, "shut down")
    }

    // ---------------------------------------------------------------- adapters and clients (bus.c)

    /** gip_power_off_adapter: power off the main client. */
    private fun powerOffAdapter(adap: GipAdapter): Int {
        val client = adap.clients.get(0) ?: return 0
        return setPowerMode(client, GipProtocol.PWR_OFF)
    }

    /** gip_destroy_adapter */
    private fun destroyAdapter(adap: GipAdapter) {
        // PORT: upstream flushes the client workqueue first, so a pending registration still
        // probes and is then removed; here a pending registration is cancelled instead.
        for (i in GipAdapter.GIP_MAX_CLIENTS - 1 downTo 0) {
            val client = adap.clients.getAndSet(i, null) ?: continue
            unregisterClient(client)
        }
        GipLog.d(TAG, "${adap.id}: adapter unregistered")
    }

    /** gip_get_client: clients are allocated when their first packet arrives. */
    private fun getClient(adap: GipAdapter, id: Int): GipClient {
        adap.clients.get(id)?.let { return it }
        val client = GipClient(id, adap)
        adap.clients.set(id, client)
        GipLog.d(TAG, "${adap.id}: initialized client $id")
        return client
    }

    /** gip_add_client: register after a delay (gip_register_client's msleep), then match and probe. */
    private fun addClient(client: GipClient) {
        try {
            client.registration = work.schedule(guarded("register ${client.name}") { registerClient(client) }, registerDelayMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // shutting down
        }
    }

    /** gip_remove_client: forget the client now, unbind it on the work thread. */
    private fun removeClient(client: GipClient) {
        client.adapter.clients.compareAndSet(client.id, client, null)
        client.removed = true
        try {
            work.execute(guarded("unregister ${client.name}") { unregisterClient(client) })
        } catch (e: RejectedExecutionException) {
            unregisterClient(client)
        }
    }

    /**
     * gip_register_client. Upstream sleeps 700 ms before registering: after wakeup from sleep some
     * gamepads are unresponsive if they are initialized too quickly.
     */
    private fun registerClient(client: GipClient) {
        if (shut.get()) return
        client.drvLock.withLock {
            if (client.removed) return
            GipLog.d(TAG, "${client.name}: registered")
            busProbe(client)
        }
    }

    /** gip_unregister_client */
    private fun unregisterClient(client: GipClient) {
        client.removed = true
        client.registration?.cancel(false)
        busRemove(client)
    }

    /** gip_bus_match + gip_bus_probe; called with the driver lock held. */
    private fun busProbe(client: GipClient) {
        if (client.drv != null) return
        val classes = client.classes ?: return
        // gip_bus_match: a driver matches if any announced class equals its class string
        if (GipGamepad.CLASS !in classes) {
            GipLog.i(TAG, "${client.name}: no driver for classes $classes, ignoring client")
            return
        }
        val padId = client.adapter.id
        val existing = pads[padId]
        if (existing != null) {
            // PORT: RMX identifies pads by the transport's clientId, so only one gamepad client per
            // wireless controller can be bound (upstream would bind every matching client).
            GipLog.w(TAG, "${client.name}: pad $padId already bound to another client, ignoring")
            return
        }
        val gamepad = GipGamepad(this, client)
        val err = gamepad.probe()
        if (err != 0) {
            GipLog.e(TAG, "${client.name}: gamepad probe failed: $err")
            return
        }
        client.drv = gamepad
        pads[padId] = gamepad
        notifyListener { onPadConnected(padId, GipGamepad.NAME) }
    }

    /** gip_bus_remove */
    private fun busRemove(client: GipClient) {
        client.drvLock.withLock {
            val drv = client.drv ?: return
            client.drv = null
            drv.remove()
            val padId = client.adapter.id
            pads.remove(padId, drv)
            notifyListener { onPadDisconnected(padId) }
        }
    }

    // ---------------------------------------------------------------- helpers for the driver

    internal fun notifyState(padId: Int, state: GamepadState) = notifyListener { onPadState(padId, state) }

    private inline fun notifyListener(crossinline call: XboxPadListener.() -> Unit) {
        synchronized(listenerLock) {
            try {
                listener.call()
            } catch (e: RuntimeException) {
                GipLog.e(TAG, "listener failed: $e")
            }
        }
    }

    /** Runs [task] on the work thread after [delayNanos]; null when shutting down. */
    internal fun schedule(delayNanos: Long, task: () -> Unit): ScheduledFuture<*>? =
        try {
            work.schedule(guarded("timer", task), delayNanos, TimeUnit.NANOSECONDS)
        } catch (e: RejectedExecutionException) {
            null
        }

    /** Work-thread tasks log their failures (the executor would keep them in an unread future). */
    private fun guarded(what: String, task: () -> Unit) = Runnable {
        try {
            task()
        } catch (e: Exception) {
            GipLog.e(TAG, "$what failed: $e")
        }
    }

    // ---------------------------------------------------------------- sending (protocol.c)

    /**
     * gip_send_pkt. PORT: packets longer than GIP_PKT_MAX_LENGTH are sent chunked upstream (with
     * the device acknowledging chunks); nothing this port sends is longer than 9 bytes, so the
     * outgoing chunk path is not ported and such a packet is refused.
     */
    private fun sendPkt(client: GipClient, hdr: GipHeader, data: ByteArray?): Int {
        if (hdr.packetLength > GipProtocol.PKT_MAX_LENGTH) {
            GipLog.e(TAG, "${client.name}: packet too long to send unchunked: ${hdr.packetLength}")
            return GipErrno.ENOSPC
        }
        return sendPktSimple(client, hdr, data)
    }

    /** gip_send_pkt_simple */
    private fun sendPktSimple(client: GipClient, hdr: GipHeader, data: ByteArray?): Int {
        val adap = client.adapter
        synchronized(adap.sendLock) {
            // sequence number is always greater than zero
            while (hdr.sequence == 0) {
                hdr.sequence = adap.dataSequence
                adap.dataSequence = (adap.dataSequence + 1) and 0xff
            }
            val pkt = GipProtocol.buildPacket(hdr, data)
            // PORT: get_buffer/ENOSPC: the transport owns the USB buffers.
            val ok = try {
                transport.sendToClient(adap.id, pkt)
            } catch (e: RuntimeException) {
                GipLog.e(TAG, "${client.name}: send failed: $e")
                false
            }
            if (!ok) {
                // always fails on adapter removal
                GipLog.d(TAG, "${client.name}: submit buffer failed")
                return GipErrno.EIO
            }
            return 0
        }
    }

    /** gip_acknowledge_pkt */
    private fun acknowledgePkt(client: GipClient, ack: GipHeader): Int {
        val buf = client.chunkBufIn
        val len = ack.chunkOffset + ack.packetLength
        val remaining = if (ack.options and GipProtocol.OPT_CHUNK != 0 && buf != null) buf.length - len else 0
        val hdr = GipHeader(
            command = GipProtocol.CMD_ACKNOWLEDGE,
            options = client.id or GipProtocol.OPT_INTERNAL,
            sequence = ack.sequence,
            packetLength = GipProtocol.ACK_LENGTH,
        )
        val pkt = GipProtocol.acknowledgePayload(ack.command, client.id or GipProtocol.OPT_INTERNAL, len, remaining)
        return sendPkt(client, hdr, pkt)
    }

    /** gip_request_identification */
    private fun requestIdentification(client: GipClient): Int =
        sendPkt(client, GipHeader(command = GipProtocol.CMD_IDENTIFY, options = client.id or GipProtocol.OPT_INTERNAL), null)

    /** gip_set_power_mode */
    internal fun setPowerMode(client: GipClient, mode: Int): Int {
        val pkt = GipProtocol.powerPayload(mode)
        return sendPkt(client, GipHeader(command = GipProtocol.CMD_POWER, options = client.id or GipProtocol.OPT_INTERNAL, packetLength = pkt.size), pkt)
    }

    /** gip_set_led_mode */
    internal fun setLedMode(client: GipClient, mode: Int, brightness: Int): Int {
        val pkt = GipProtocol.ledPayload(mode, brightness)
        return sendPkt(client, GipHeader(command = GipProtocol.CMD_LED, options = client.id or GipProtocol.OPT_INTERNAL, packetLength = pkt.size), pkt)
    }

    /** gip_auth_send_complete: gip_send_authenticate(client, {CONTROL, COMPLETE}, 2, acknowledge = false). */
    internal fun sendAuthenticateComplete(client: GipClient): Int {
        val pkt = GipProtocol.authCompletePayload()
        return sendPkt(client, GipHeader(command = GipProtocol.CMD_AUTHENTICATE, options = client.id or GipProtocol.OPT_INTERNAL, packetLength = pkt.size), pkt)
    }

    /** gip_send_rumble (a client command: no GIP_OPT_INTERNAL). */
    internal fun sendRumble(client: GipClient, pkt: ByteArray): Int =
        sendPkt(client, GipHeader(command = GipProtocol.CMD_RUMBLE, options = client.id, packetLength = pkt.size), pkt)

    // ---------------------------------------------------------------- receiving (protocol.c)

    /** gip_process_buffer: one buffer can hold several packets, possibly for different clients. */
    internal fun processBuffer(adap: GipAdapter, data: ByteArray, offset: Int, length: Int): Int {
        val hdr = GipHeader()
        var pos = offset
        var len = length
        while (len > GipProtocol.HDR_MIN_LENGTH) {
            val hdrLen = GipProtocol.decodeHeader(hdr, data, pos, len)
            if (len.toLong() < hdrLen.toLong() + hdr.packetLength) return GipErrno.EINVAL

            val client = getClient(adap, hdr.options and GipProtocol.HDR_CLIENT_ID)
            val err = processPkt(client, hdr, data, pos + hdrLen)
            if (err != 0) return err

            pos += hdrLen + hdr.packetLength
            len -= hdrLen + hdr.packetLength
        }
        return 0
    }

    /** gip_process_pkt */
    private fun processPkt(client: GipClient, hdr: GipHeader, data: ByteArray, off: Int): Int {
        if (hdr.options and GipProtocol.OPT_CHUNK_START != 0) {
            val err = initChunkBuffer(client, hdr)
            if (err != 0) return err
            hdr.chunkOffset = 0
        }

        if (hdr.options and GipProtocol.OPT_CHUNK != 0) return processPktChunked(client, hdr, data, off)

        if (hdr.options and GipProtocol.OPT_ACKNOWLEDGE != 0) {
            val err = acknowledgePkt(client, hdr)
            if (err != 0) return err
        }
        return dispatchPkt(client, hdr, data, off, hdr.packetLength)
    }

    /** gip_init_chunk_buffer (receive side): the first chunk's offset is the total length. */
    private fun initChunkBuffer(client: GipClient, hdr: GipHeader): Int {
        if (hdr.chunkOffset > GipProtocol.CHUNK_BUF_MAX_LENGTH) return GipErrno.EINVAL
        if (client.chunkBufIn != null) {
            GipLog.e(TAG, "${client.name}: init chunk buffer: already initialized (in)")
            client.chunkBufIn = null
        }
        val buf = GipChunkBuffer(hdr.command, hdr.chunkOffset)
        client.chunkBufIn = buf
        GipLog.d(TAG, "${client.name}: init chunk buffer[in]: command=0x%02x, length=0x%04x".format(buf.command, buf.length))
        return 0
    }

    /** gip_process_pkt_chunked */
    private fun processPktChunked(client: GipClient, hdr: GipHeader, data: ByteArray, off: Int): Int {
        val buf = client.chunkBufIn
        GipLog.d(
            TAG, "${client.name}: chunk: flags=[%s %s %s], offset=0x%04x, length=0x%04x".format(
                if (hdr.options and GipProtocol.OPT_CHUNK_START != 0) "Ini" else "...",
                if (hdr.options and GipProtocol.OPT_ACKNOWLEDGE != 0) "Ack" else "...",
                if (hdr.options and GipProtocol.OPT_INTERNAL != 0) "Sys" else "...",
                hdr.chunkOffset, hdr.packetLength,
            )
        )

        if (buf == null) {
            // older gamepads occasionally send spurious completions
            if (hdr.packetLength == 0) return 0
            GipLog.e(TAG, "${client.name}: chunk: buffer not allocated")
            return GipErrno.EPROTO
        }
        if (hdr.command != buf.command) {
            GipLog.e(TAG, "${client.name}: chunk: conflicting packet")
            return GipErrno.EALREADY
        }
        val len = hdr.chunkOffset + hdr.packetLength
        if (buf.length < len) {
            GipLog.e(TAG, "${client.name}: chunk: buffer too small")
            return GipErrno.EINVAL
        }

        if (hdr.packetLength != 0) {
            // acknowledge the last non-empty chunk even when the header doesn't ask for it
            val lastChunk = buf.length == len
            if (hdr.options and GipProtocol.OPT_ACKNOWLEDGE != 0 || lastChunk) {
                val err = acknowledgePkt(client, hdr)
                if (err != 0) return err
            }
            System.arraycopy(data, off, buf.data, hdr.chunkOffset, hdr.packetLength)
            return 0
        }

        // an empty chunk completes the transfer; detach the buffer first (handling can remove the client)
        client.chunkBufIn = null
        return dispatchPkt(client, hdr, buf.data, 0, buf.length)
    }

    /** gip_dispatch_pkt */
    private fun dispatchPkt(client: GipClient, hdr: GipHeader, data: ByteArray, off: Int, len: Int): Int {
        if (hdr.options and GipProtocol.OPT_INTERNAL != 0) {
            return when (hdr.command) {
                GipProtocol.CMD_ACKNOWLEDGE -> handleAcknowledge(len)
                GipProtocol.CMD_ANNOUNCE -> handleAnnounce(client, data, off, len)
                GipProtocol.CMD_STATUS -> handleStatus(client, data, off, len)
                GipProtocol.CMD_IDENTIFY -> handleIdentify(client, data, off, len)
                GipProtocol.CMD_AUTHENTICATE -> handleAuthenticate(client)
                GipProtocol.CMD_VIRTUAL_KEY -> handleVirtualKey(client, data, off, len)
                // PORT: audio control/samples, HID reports and extended (serial number) packets are
                // not used by RMX: they are acknowledged above if asked, then ignored.
                GipProtocol.CMD_AUDIO_CONTROL, GipProtocol.CMD_HID_REPORT,
                GipProtocol.CMD_AUDIO_SAMPLES, GipProtocol.CMD_EXTENDED -> 0
                else -> 0
            }
        }

        return when (hdr.command) {
            GipProtocol.CMD_INPUT -> handleInput(client, data, off, len)
            // PORT: firmware packets (Elite Series 2 >= 5.11 paddles) are ignored.
            GipProtocol.CMD_FIRMWARE -> 0
            else -> {
                if (!client.unknownCommandLogged[hdr.command]) {
                    client.unknownCommandLogged[hdr.command] = true
                    GipLog.d(TAG, "${client.name}: unknown hdr command: 0x%02x".format(hdr.command))
                }
                0
            }
        }
    }

    /**
     * gip_handle_pkt_acknowledge. PORT: the device acknowledges chunks of an outgoing chunked
     * packet; this port never sends one (see [sendPkt]), so there is never a transfer to continue.
     */
    private fun handleAcknowledge(len: Int): Int {
        if (len != GipProtocol.ACK_LENGTH) return GipErrno.EINVAL
        return 0
    }

    /** gip_handle_pkt_announce */
    private fun handleAnnounce(client: GipClient, data: ByteArray, off: Int, len: Int): Int {
        val pkt = GipProtocol.parseAnnounce(data, off, len) ?: return GipErrno.EINVAL
        if (client.vendor == 0 && client.product == 0 && client.version == 0) {
            client.vendor = pkt.vendor
            client.product = pkt.product
            client.version = ((pkt.fwVersion[0] shl 8) or pkt.fwVersion[1]) and 0xffff
            pkt.fwVersion.copyInto(client.fwVersion)
            pkt.hwVersion.copyInto(client.hwVersion)
        }
        GipLog.d(
            TAG, "${client.name}: announce: address=%s, vendor=0x%04x, product=0x%04x".format(
                pkt.address.joinToString(":") { "%02x".format(it.toInt() and 0xff) }, client.vendor, client.product,
            )
        )
        GipLog.d(
            TAG, "${client.name}: announce: firmware=${pkt.fwVersion.joinToString(".")}, hardware=${pkt.hwVersion.joinToString(".")}"
        )
        return requestIdentification(client)
    }

    /** gip_handle_pkt_status */
    private fun handleStatus(client: GipClient, data: ByteArray, off: Int, len: Int): Int {
        // some devices occasionally send larger status packets
        if (len < GipProtocol.STATUS_LENGTH) return GipErrno.EINVAL
        val status = data[off].toInt() and 0xff

        if (status and GipProtocol.STATUS_CONNECTED == 0) {
            GipLog.d(TAG, "${client.name}: status: disconnected")
            removeClient(client)
            return 0
        }

        val battType = (status and GipProtocol.BATT_TYPE_MASK) shr GipProtocol.BATT_TYPE_SHIFT
        val battLevel = status and GipProtocol.BATT_LEVEL_MASK

        if (!client.drvLock.tryLock()) return GipErrno.EBUSY
        try {
            return client.drv?.opBattery(battType, battLevel) ?: 0
        } finally {
            client.drvLock.unlock()
        }
    }

    /** gip_handle_pkt_identify */
    private fun handleIdentify(client: GipClient, data: ByteArray, off: Int, len: Int): Int {
        if (len < GipProtocol.IDENTIFY_LENGTH) return GipErrno.EINVAL

        if (client.classes != null) {
            GipLog.w(TAG, "${client.name}: identify: already identified")
            return 0
        }

        val info = try {
            GipProtocol.parseIdentify(data, off, len)
        } catch (e: GipParseException) {
            GipLog.e(TAG, "${client.name}: identify: ${e.what}: parse failed: ${e.code}")
            return e.code
        }

        GipLog.d(TAG, "${client.name}: identify: commands=${info.commandCount}, audio formats=${info.audioFormatCount}, hid descriptor=${info.hidDescriptorLength}")
        for ((major, minor) in info.firmwareVersions) GipLog.d(TAG, "${client.name}: identify: version=$major.$minor")
        GipLog.d(TAG, "${client.name}: identify: capabilities out=${hex(info.capabilitiesOut)}, in=${hex(info.capabilitiesIn)}")
        for (c in info.classes) GipLog.d(TAG, "${client.name}: identify: class=$c")
        for (g in info.interfaces) GipLog.d(TAG, "${client.name}: identify: guid=${GipProtocol.formatGuid(g)}")

        client.interfaces = info.interfaces
        client.classes = info.classes
        addClient(client)
        return 0
    }

    /**
     * gip_handle_pkt_authenticate. PORT: the authentication handshake is not ported. The gamepad
     * driver tells the controller authentication is complete instead (see GipGamepad.probe), so
     * handshake packets from the device are acknowledged (if asked) and ignored.
     */
    private fun handleAuthenticate(client: GipClient): Int {
        if (!client.authLogged) {
            client.authLogged = true
            GipLog.i(TAG, "${client.name}: authentication packet ignored (handshake not implemented)")
        }
        return 0
    }

    /** gip_handle_pkt_virtual_key: the guide button. */
    private fun handleVirtualKey(client: GipClient, data: ByteArray, off: Int, len: Int): Int {
        if (len != GipProtocol.VIRTUAL_KEY_LENGTH) return GipErrno.EINVAL
        val down = data[off].toInt() and 0xff
        val key = data[off + 1].toInt() and 0xff
        if (key != GipProtocol.VKEY_LEFT_WIN) return GipErrno.EINVAL

        if (!client.drvLock.tryLock()) return GipErrno.EBUSY
        try {
            return client.drv?.opGuideButton(down != 0) ?: 0
        } finally {
            client.drvLock.unlock()
        }
    }

    /** gip_handle_pkt_input */
    private fun handleInput(client: GipClient, data: ByteArray, off: Int, len: Int): Int {
        if (!client.drvLock.tryLock()) return GipErrno.EBUSY
        try {
            return client.drv?.opInput(data, off, len) ?: 0
        } finally {
            client.drvLock.unlock()
        }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val TAG = GipLog.TAG_BUS

        /** gip_register_client's msleep(700). */
        const val REGISTER_DELAY_MS = 700L
    }
}
