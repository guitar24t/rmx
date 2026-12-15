// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * The Xbox Wireless Adapter: brings up the MT76 radio, pairs and associates controllers, and
 * carries GIP packets between them and RMX's GIP layer.
 *
 * Based on xone's transport/dongle.c (https://github.com/dlundqvist/xone), GPL-2.0-or-later:
 *   Copyright (C) 2021-2024 Severin von Wnuck-Lipinski <severinvonw@outlook.de> and contributors
 *
 * Not ported (not needed for gamepads in RMX): audio (GIP_BUF_AUDIO, audio queue), sysfs
 * attributes (pairing/active_clients/poweroff; replaced by the public API), suspend/resume/reset
 * and shutdown hooks, firmware file lookup and its retries (RMX passes the firmware in), and the
 * fw_override/override_mac module parameters.
 */
package io.github.guitar24t.rmx.xbox.transport

import android.util.Log
import io.github.guitar24t.rmx.xbox.XboxLog
import io.github.guitar24t.rmx.xbox.GipHost
import io.github.guitar24t.rmx.xbox.GipTransport
import io.github.guitar24t.rmx.xbox.UsbLink
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Driver for one Xbox Wireless Adapter on [usb], using [firmware] (the adapter firmware for its
 * product ID: mt76 header + ILM + DLM). Implements [GipTransport] for the GIP layer and reports
 * controllers to [host].
 *
 * **Client IDs.** A controller's clientId is its hardware slot, 0 until [MAX_CLIENTS] (the MT76
 * WCID minus 1). It is fixed from [GipHost.onClientAdded] to [GipHost.onClientRemoved]; after
 * that the slot can be given to another controller (with a new onClientAdded).
 *
 * **Threading.** [GipHost] is called only from the dongle's single event thread, in order (the
 * original's ordered event workqueue). The USB reader threads only parse what arrives and queue
 * work for the event thread, except for command responses, which they hand to the radio directly.
 * Delayed work (pairing timeout and channel scan, system workqueue items upstream) runs on one
 * timer thread; the handshake check runs on the event thread. [sendToClient] and [setEncryptionKey] may be called
 * from any thread. [start], [setPairing], [powerOffClients] and [stop] block and must not be
 * called from the event thread (i.e. not from inside a GipHost callback).
 */
class Dongle(
    private val usb: UsbLink,
    private val firmware: ByteArray,
    private val host: GipHost,
    /** Radio channel to use (0 = automatic); see [Mt76Radio.preferredChannel]. */
    preferredChannel: Int = 0,
) : GipTransport {

    /** Human-readable status (pairing on/off, controller joined/left, errors); any thread. */
    @Volatile var onStatus: ((String) -> Unit)? = null

    /**
     * Called once if reading from the adapter stops (unplugged, USB failure); any thread. The
     * owner should then [stop] the dongle (which then doesn't try to power off controllers).
     */
    @Volatile var onUsbError: ((Throwable) -> Unit)? = null

    /**
     * Called (once, on the event thread) when the adapter stopped answering for
     * [WEDGE_RESTART_MS]: its firmware needs a restart, see [checkHealth].
     */
    @Volatile var onWedged: (() -> Unit)? = null

    /**
     * Optional: powers off one client through the GIP layer (upstream's gip_power_off_adapter(): a GIP
     * power-off to the client's GIP client 0, with the GIP layer's sequence number). Called on the
     * event thread. If null, the dongle sends that GIP packet itself, with its own sequence number.
     */
    @Volatile var clientPowerOff: ((clientId: Int) -> Boolean)? = null

    /** Whether pairing is on (the beacon advertises pairing and the LED blinks). */
    val pairing: Boolean get() = pairingOn

    /** Number of associated controllers. */
    val clientCount: Int get() = clientCounter.get()

    private class Client(val wcid: Int, val address: ByteArray) {
        val slot: Int get() = wcid - 1
        @Volatile var encryptionEnabled = false
        var associatedAt = 0L
        /** The GIP parser created state, i.e. the handshake has started (event thread). */
        var gipStarted = false
        /** Tells this association apart from later ones in the same slot. */
        var assocId = 0
        /** Logged once per association: its data arrived without the chip's slot tag. */
        @Volatile var untaggedLogged = false
    }

    private enum class State { NEW, STARTING, READY, FAILED, STOPPED }

    private val radio = Mt76Radio(usb).also { it.preferredChannel = preferredChannel }

    /** The radio channel in use, 0 until the radio is initialized. */
    val channel: Int get() = radio.channel?.index ?: 0

    private val stateLock = Any()
    @Volatile private var state = State.NEW
    private val stopping = AtomicBoolean()
    private val usbFailed = AtomicBoolean()
    /** Set by stop(): data from the IN endpoints is ignored (upstream kills the IN URBs). */
    @Volatile private var inputStopped = false

    @Volatile private var eventThread: Thread? = null
    @Volatile private var timerThread: Thread? = null
    private val events: ExecutorService = Executors.newSingleThreadExecutor(ThreadFactory { r ->
        Thread(r, "RmxXboxDongleEvents").also { it.isDaemon = true; eventThread = it }
    })
    private val timers = ScheduledThreadPoolExecutor(1, ThreadFactory { r ->
        Thread(r, "RmxXboxDongleTimers").also { it.isDaemon = true; timerThread = it }
    }).apply { removeOnCancelPolicy = true }

    /** Serializes pairing changes (upstream's pairing_lock). */
    private val pairingLock = Any()
    @Volatile private var pairingOn = false
    @Volatile private var lastWlanRx = 0L
    private var pairingScanIdx = 0 // guarded by pairingLock

    /** Guards [clients]; the slots are only changed on the event thread. */
    private val clientsLock = Any()
    private val clients = arrayOfNulls<Client>(MAX_CLIENTS)
    private val clientCounter = AtomicInteger()
    private var lastAssocId = 0 // event thread
    /** Slots freed behind the chip's back, see slotReaped() (event thread). */
    private val reaped = BooleanArray(MAX_CLIENTS)
    private val reapedAt = LongArray(MAX_CLIENTS)
    private val disconnectLock = ReentrantLock()
    private val disconnected = disconnectLock.newCondition()

    private var fallbackGipSeq = 0 // event thread

    private val pairingWork = DelayedWork(onEventThread = false) { pairingTimeout() }
    private val pairingScanWork = DelayedWork(onEventThread = false) { pairingScan() }
    private val handshakeWork = DelayedWork(onEventThread = true) { handshakeCheck() }
    private val healthWork = DelayedWork(onEventThread = true) { checkHealth() }
    private var unhealthySince = 0L // event thread; 0 = healthy
    private var wedgeReported = false // event thread

    // ---- Public API ----

    /**
     * Loads the firmware, starts reading the IN endpoints, initializes the radio and turns pairing
     * on, so that controllers nearby connect without a button press. Blocks for a few seconds.
     *
     * Throws IOException on failure; call [stop] afterwards. If the adapter was cold (firmware not
     * yet loaded) it may drop off USB and re-enumerate right after the firmware starts; start()
     * then fails, and a new Dongle on a new UsbLink for the re-attached device should work (it
     * finds the firmware running and only resets it).
     */
    @Throws(IOException::class)
    fun start() {
        synchronized(stateLock) {
            check(state == State.NEW) { "Dongle.start() can only be called once" }
            state = State.STARTING
        }
        try {
            loadAndInit()
        } catch (e: Exception) {
            synchronized(stateLock) { if (state == State.STARTING) state = State.FAILED }
            val err = e as? IOException ?: IOException(e)
            status("Adapter failed: ${err.message}")
            throw err
        }
    }

    /**
     * Turns pairing on (for 60 s) or off, like the adapter's button. Returns false if the adapter
     * isn't ready or the change failed.
     */
    fun setPairing(enabled: Boolean): Boolean {
        // PORT: the original sysfs pairing attribute doesn't check the firmware state; RMX can
        // call this before start() has finished, when the radio can't take it yet.
        if (state != State.READY) return false
        return try {
            togglePairing(enabled)
            true
        } catch (e: IOException) {
            Log.e(TAG, "setPairing: failed: ${e.message}")
            status("Pairing change failed: ${e.message}")
            false
        }
    }

    /**
     * Tells every controller to power off, waits up to 5 s for them to disconnect, then turns
     * pairing off. Returns false if the adapter isn't ready or not all controllers left in time.
     */
    fun powerOffClients(): Boolean {
        if (state != State.READY) return false

        runOnEventThread(PWR_OFF_TIMEOUT_MS) {
            for (slot in 0 until MAX_CLIENTS) powerOffClient(slot)
        }
        if (Thread.currentThread() === eventThread) {
            Log.w(TAG, "powerOffClients: called on the event thread, can't wait for disconnects")
            return false
        }
        // can time out if a new client connects
        if (!awaitNoClients(PWR_OFF_TIMEOUT_MS)) {
            Log.d(TAG, "powerOffClients: timed out waiting for clients to disconnect")
            return false
        }
        return try {
            togglePairing(false)
            true
        } catch (e: IOException) {
            Log.e(TAG, "powerOffClients: disable pairing failed: ${e.message}")
            false
        }
    }

    /**
     * Powers off the controllers (unless the adapter is gone), stops the event and timer threads,
     * removes the remaining clients from the GIP layer and closes [usb]. Idempotent.
     */
    /**
     * [powerOff] = false skips telling the controllers to power off and suspending the radio:
     * for a restart of a wedged adapter, where the controllers should simply reconnect.
     */
    fun stop(powerOff: Boolean = true) {
        if (!stopping.compareAndSet(false, true)) return
        Log.d(TAG, "stop")

        // If the adapter was unplugged, the clients can't be told to power off, and waiting for
        // them to disconnect would only take PWR_OFF_TIMEOUT_MS.
        if (state == State.READY && !usbFailed.get() && powerOff) {
            if (!powerOffClients()) {
                XboxLog.d(TAG, "stop: power off failed")
                // The adapter stays powered: make the firmware forget controllers that didn't
                // leave, or the next start inherits them (losses reported for an empty slot,
                // the controller's address in two slots).
                val left = synchronized(clientsLock) { clients.filterNotNull() }
                for (client in left) {
                    try {
                        radio.removeClient(client.wcid)
                    } catch (e: Exception) {
                        XboxLog.w(TAG, "stop: removing wcid ${client.wcid} failed: ${e.message}")
                    }
                }
            }
            // Radio off while RMX isn't using the adapter: no beacon for controllers to find, LED
            // off. Needs the command endpoint, so before input stops.
            try {
                radio.setLedMode(LED_OFF)
                radio.suspendRadio()
            } catch (e: Exception) {
                XboxLog.w(TAG, "stop: suspending the radio failed: ${e.message}")
            }
        }

        // stop the producers of events, let pending events (which can arm the handshake check)
        // finish, then cancel the delayed work
        inputStopped = true
        runOnEventThread(FLUSH_TIMEOUT_MS) {}
        handshakeWork.cancel()
        healthWork.cancel()
        pairingWork.cancel()
        pairingScanWork.cancel()

        // the chip goes away with the adapter, only the GIP side needs to hear about it
        runOnEventThread(FLUSH_TIMEOUT_MS) {
            for (slot in 0 until MAX_CLIENTS) {
                val client = synchronized(clientsLock) { clients[slot].also { clients[slot] = null } } ?: continue
                callHost("onClientRemoved") { host.onClientRemoved(client.slot) }
            }
            clientCounter.set(0)
        }

        synchronized(stateLock) { state = State.STOPPED }
        pairingOn = false

        events.shutdown()
        timers.shutdownNow()
        val current = Thread.currentThread()
        if (current !== eventThread) events.awaitTermination(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (current !== timerThread) timers.awaitTermination(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)

        usb.close()
        status("Adapter stopped")
    }

    // ---- GipTransport ----

    /**
     * Wraps [packet] in the adapter's DMA header, a TXWI and an 802.11 QoS data header for the
     * client and writes it to the OUT endpoint (upstream's get_buffer + submit_buffer + prep_packet).
     */
    override fun sendToClient(clientId: Int, packet: ByteArray): Boolean {
        if (clientId !in 0 until MAX_CLIENTS) return false
        val client = synchronized(clientsLock) { clients[clientId] } ?: return false
        if (packet.size > MAX_PACKET_LEN) {
            Log.e(TAG, "sendToClient: packet too long (${packet.size} > $MAX_PACKET_LEN)")
            return false
        }

        // command header + WCID data + TXWI + QoS header + padding, then the packet, then up to 3
        // bytes of padding and the trailer (see prepPacket and Mt76Radio.prepMessage)
        val msg = PacketBuffer.alloc(MT_CMD_HDR_LEN + DATA_HEADROOM + packet.size + 3 + MT_CMD_HDR_LEN)
        msg.reserve(MT_CMD_HDR_LEN + DATA_HEADROOM)
        msg.putData(packet)
        prepPacket(client, msg, QUEUE_DATA)

        // PORT: upstream submits one of 12 OUT URBs asynchronously (-ENOSPC when none is idle); this
        // is a blocking bulk write on the caller's thread instead.
        val ok = radio.sendMessage(msg)
        // always fails on adapter removal
        if (!ok) Log.d(TAG, "sendToClient: submit failed")
        return ok
    }

    override fun setEncryptionKey(clientId: Int, key: ByteArray): Boolean {
        if (clientId !in 0 until MAX_CLIENTS) return false
        val client = synchronized(clientsLock) { clients[clientId] } ?: return false
        return try {
            radio.setClientKey(client.wcid, key)
            true
        } catch (e: IOException) {
            Log.e(TAG, "setEncryptionKey: wcid=${client.wcid}: ${e.message}")
            false
        }
    }

    private fun prepPacket(client: Client, msg: PacketBuffer, queue: Int) {
        val packetLen = msg.len

        // frame is sent from AP (DS); encrypt it on transmission once encryption is on
        var fc = IEEE80211_FTYPE_DATA or IEEE80211_STYPE_QOS_DATA or IEEE80211_FCTL_FROMDS
        if (client.encryptionEnabled) fc = fc or IEEE80211_FCTL_PROTECTED

        msg.push(2)
        // duration is the time required to transmit (in us); seq_ctrl and qos_ctrl stay 0
        writeHdr3Addr(msg.buf, msg.push(IEEE80211_QOS_HDR_LEN), fc, 144, client.address, radio.address, radio.address)
        // wait for acknowledgment
        writeTxwi(
            msg.buf, msg.push(MT_TXWI_SIZE),
            flags = fieldPrep(MT_TXWI_FLAGS_MPDU_DENSITY, IEEE80211_HT_MPDU_DENSITY_4),
            rate = fieldPrep(MT_RXWI_RATE_PHY, MT_PHY_TYPE_OFDM),
            ackCtl = MT_TXWI_ACK_CTL_REQ,
            wcid = client.wcid - 1,
            lenCtl = IEEE80211_QOS_HDR_LEN + packetLen,
        )
        val o = msg.push(8)
        msg.buf[o + 2] = queue.toByte()
        msg.buf[o + 3] = (client.wcid - 1).toByte()

        radio.prepCommand(msg, 0)
    }

    // ---- Start-up ----

    private fun checkNotStopping() {
        if (stopping.get()) throw IOException("stopped")
    }

    private fun loadAndInit() {
        // like mainline mt76: WLAN core reset and power domain up before the firmware
        try {
            XboxLog.d(TAG, "power state before start: ${radio.powerState()}")
            radio.powerOnWlan()
        } catch (e: IOException) {
            XboxLog.w(TAG, "loadAndInit: WLAN power-on failed: ${e.message}")
        }
        status("Loading adapter firmware")
        var err: IOException? = null
        for (i in 0 until FW_LOAD_TRIES) {
            checkNotStopping()
            try {
                radio.loadFirmware(firmware)
                err = null
                break
            } catch (e: IOException) {
                err = e
                Thread.sleep(1000)
            }
        }
        if (err != null) {
            Log.e(TAG, "loadAndInit: load firmware failed: ${err.message}")
            throw err
        }
        checkNotStopping()

        // PORT: upstream keeps 12 IN URBs submitted per endpoint; UsbLink has one reader thread per
        // endpoint. Command responses arrive here, so this must run before initRadio().
        usb.startReading(EP_IN_CMD, LEN_CMD_PKT, ::onUsbData, ::usbReadFailed)
        usb.startReading(EP_IN_WLAN, LEN_WLAN_PKT, ::onUsbData, ::usbReadFailed)

        status("Initializing adapter radio")
        for (i in 0 until RADIO_INIT_TRIES) {
            checkNotStopping()
            try {
                radio.initRadio()
                err = null
                break
            } catch (e: Mt76Exception) {
                err = e
                // PORT: upstream retries on -ETIMEDOUT only, which includes bulk transfer timeouts;
                // UsbLink reports those as plain failures (EIO), so retry on those as well.
                if (e.errno != ETIMEDOUT && e.errno != EIO) break
                Log.d(TAG, "loadAndInit: init radio timed out, retrying (${i + 1}/$RADIO_INIT_TRIES)")
                Thread.sleep(500)
            }
        }
        if (err != null) {
            Log.e(TAG, "loadAndInit: init radio failed: ${err.message}")
            throw err
        }

        synchronized(stateLock) {
            checkNotStopping()
            state = State.READY
        }

        // initRadio() ends with pairing off, and it stays off: already-paired controllers reconnect
        // like that (their association requests are addressed to the adapter). The kernel driver
        // turns pairing on here so new controllers are picked up at boot, but RMX restarts the
        // adapter every time it comes on screen, and a pairing window each time (wider RX filter,
        // channel scan whenever no controller is connected) made reconnecting controllers drop
        // and chase the channel. Pairing is RMX's Pair button or the adapter's button.
        status("Adapter ready")
        healthWork.mod(HEALTH_INTERVAL_MS)
    }

    /**
     * Health watchdog. Sometimes, usually right after a controller associates, the adapter's
     * firmware stops working: every register read returns the same placeholder, the controller's
     * frames stop arriving (or arrive untagged), and the controller keeps associating again while
     * its handshake never completes. It can recover by itself on the next loss, or stay like that
     * for good; a firmware restart always fixes it. Event thread.
     */
    private fun checkHealth() {
        if (state != State.READY || stopping.get()) return
        val healthy = try {
            radio.registersAnswer()
        } catch (e: Exception) {
            false
        }
        val now = now()
        if (healthy) {
            if (unhealthySince != 0L) XboxLog.i(TAG, "health: adapter answering again after ${now - unhealthySince} ms")
            unhealthySince = 0L
        } else if (unhealthySince == 0L) {
            unhealthySince = now
            XboxLog.w(TAG, "health: adapter stopped answering register reads")
            logPowerState("when it stopped answering")
            // If the firmware took the chip into a power-saving state, this brings it back.
            val woke = try {
                radio.wakeRadio()
                radio.registersAnswer()
            } catch (e: Exception) {
                XboxLog.w(TAG, "health: RADIO_ON failed: ${e.message}")
                false
            }
            if (woke) {
                XboxLog.i(TAG, "health: RADIO_ON brought the adapter back")
                unhealthySince = 0L
            } else {
                XboxLog.w(TAG, "health: still not answering after RADIO_ON")
            }
        } else if (now - unhealthySince >= WEDGE_RESTART_MS && !wedgeReported) {
            wedgeReported = true
            XboxLog.w(TAG, "health: adapter unresponsive for ${now - unhealthySince} ms, restarting its firmware")
            try {
                onWedged?.invoke()
            } catch (e: Exception) {
                Log.e(TAG, "onWedged failed", e)
            }
            return
        }
        healthWork.mod(if (unhealthySince != 0L) UNHEALTHY_INTERVAL_MS else HEALTH_INTERVAL_MS)
    }

    // ---- Pairing ----

    private fun findChannelIdx(): Int {
        val chan = radio.channel ?: return 0
        return radio.channels.indexOfFirst { it.index == chan.index }.coerceAtLeast(0)
    }

    @Throws(IOException::class)
    private fun togglePairing(enable: Boolean) {
        synchronized(pairingLock) {
            // pairing is already enabled/disabled
            if (pairingOn == enable) return

            radio.setPairing(enable)
            val led = when {
                enable -> LED_BLINK
                clientCounter.get() > 0 -> LED_ON
                else -> LED_OFF
            }
            radio.setLedMode(led)

            XboxLog.d(TAG, "togglePairing: enabled=$enable")
            pairingOn = enable

            if (enable) {
                lastWlanRx = now()
                pairingScanIdx = findChannelIdx()
                pairingWork.mod(PAIRING_TIMEOUT_MS)
                pairingScanWork.mod(PAIR_SCAN_INTERVAL_MS)
            } else {
                pairingScanWork.cancel()
            }
        }
        status(if (enable) "Pairing on" else "Pairing off")
    }

    private fun pairingTimeout() {
        try {
            togglePairing(false)
        } catch (e: IOException) {
            Log.e(TAG, "pairingTimeout: disable pairing failed: ${e.message}")
        }
    }

    private fun pairingScan() {
        synchronized(pairingLock) {
            if (!pairingOn) return

            // Once a controller has sent an association request, the adapter and the controller
            // are on the same channel. Switching channels while a client is connecting or active
            // breaks the GIP handshake: the controller keeps transmitting on the old channel while
            // the adapter listens on the new one. Keep the channel while any slot is occupied, and
            // while frames from controllers keep arriving.
            if (clientCounter.get() == 0 && now() - lastWlanRx >= PAIR_SCAN_INTERVAL_MS) {
                val nextIdx = (pairingScanIdx + 1) % NUM_CHANNELS
                val chan = radio.channels[nextIdx]
                val prev = radio.channel?.index ?: 0
                try {
                    radio.switchChannel(chan)
                    radio.channel = chan
                    XboxLog.d(TAG, "pairingScan: channel switch $prev -> ${chan.index}")
                } catch (e: IOException) {
                    Log.d(TAG, "pairingScan: switch failed: ${e.message}")
                }
                pairingScanIdx = nextIdx
                lastWlanRx = now()
            }
            pairingScanWork.mod(PAIR_SCAN_INTERVAL_MS)
        }
    }

    // ---- Clients (event thread) ----

    /*
     * A slot that was freed without the chip reporting the client gone (by the handshake check, or
     * after a failed association) isn't reused for a short while if another slot is free. The chip
     * only learns about the removal from a command that isn't acknowledged, so it may still report
     * a loss of the old client. Such an event carries only the WCID: if the slot had been reused
     * in the meantime, it would be taken for a loss of the new client. This narrows that window,
     * assuming the chip reports any such loss soon after the removal.
     */
    private fun slotReaped(i: Int): Boolean {
        if (!reaped[i]) return false
        val now = now()
        if (now >= reapedAt[i] && now <= reapedAt[i] + REAP_QUARANTINE_MS) return true
        reaped[i] = false
        return false
    }

    private fun markReaped(i: Int) {
        // from when the chip may have seen the removal
        reapedAt[i] = now()
        reaped[i] = true
    }

    @Throws(IOException::class)
    private fun createClient(addr: ByteArray): Client {
        // find a free WCID, preferably one that wasn't freed just now
        var slot = -1
        synchronized(clientsLock) {
            for (i in 0 until MAX_CLIENTS) {
                if (clients[i] == null && !slotReaped(i)) {
                    slot = i
                    break
                }
            }
            if (slot < 0) slot = clients.indexOfFirst { it == null }
        }
        if (slot < 0) throw Mt76Exception(ENOSPC, "no free client slot")

        val client = Client(slot + 1, addr.copyOf())
        // upstream: gip_create_adapter()
        callHost("onClientAdded") { host.onClientAdded(slot) }
        return client
    }

    /** Tears down a client that has already been taken out of [clients]; returns the last error. */
    private fun freeClient(client: Client): IOException? {
        // upstream: gip_destroy_adapter()
        callHost("onClientRemoved") { host.onClientRemoved(client.slot) }

        var err: IOException? = null
        try {
            radio.removeClient(client.wcid)
        } catch (e: IOException) {
            Log.e(TAG, "freeClient: remove failed: ${e.message}")
            err = e
        }

        // turn off the LED if all clients have disconnected
        if (clientCounter.decrementAndGet() == 0 && !pairingOn) {
            err = try {
                radio.setLedMode(LED_OFF)
                null
            } catch (e: IOException) {
                e
            }
        }
        status("Controller left (slot ${client.slot}, ${macToString(client.address)})")

        disconnectLock.withLock { disconnected.signalAll() }
        return err
    }

    /*
     * A controller can associate and then never start the GIP handshake (e.g. the channel changed
     * under it, or the adapter dropped its frames). Nothing ever removes such a half-open client:
     * its slot stays occupied, which also freezes the pairing channel scan, so the controller can
     * neither reconnect nor re-pair. Drop clients for which the GIP parser hasn't created any state
     * within the timeout; the controller then associates again from scratch.
     *
     * Only clients without any GIP state are dropped: encryption is not a usable completion signal
     * (some devices skip authentication on purpose), and a client whose handshake has started is
     * evidently alive, so it is left to the normal disconnect path.
     *
     * This runs on the event thread, like everything that adds, removes or feeds clients, so no
     * data can reach a client after it has been picked for removal. Events queued for a client
     * before it was dropped carry its assocId and are ignored once its slot is reused. Loss events
     * the chip reports after the client was dropped can't be told apart that way, so the slot isn't
     * reused right away if it can be helped (slotReaped()).
     */
    private fun handshakeCheck() {
        if (state != State.READY) return

        val now = now()
        var next = 0L
        var hasNext = false

        for (i in 0 until MAX_CLIENTS) {
            var victim: Client? = null
            synchronized(clientsLock) {
                val client = clients[i]
                if (client != null && !client.gipStarted) {
                    val deadline = client.associatedAt + HANDSHAKE_TIMEOUT_MS
                    if (now < deadline) {
                        if (!hasNext || deadline < next) {
                            next = deadline
                            hasNext = true
                        }
                    } else {
                        clients[i] = null
                        victim = client
                    }
                }
            }
            val client = victim ?: continue

            XboxLog.w(TAG, "handshakeCheck: wcid=${client.wcid} never started the handshake, dropping it")
            freeClient(client)
            markReaped(i)
        }

        if (!hasNext) return
        // removing clients can take a while, so look at the clock again
        handshakeWork.queue((next - now()).coerceAtLeast(0))
    }

    /*
     * A controller that associates again while it has a slot has given up on that association. If
     * it never started the handshake on it, the slot is of no use, and the controller keeps
     * associating until the handshake check drops the client. Drop it right away instead, so that
     * the new association gets a fresh slot.
     */
    private fun dropAbandonedClient(i: Int): Boolean {
        val client = synchronized(clientsLock) {
            val client = clients[i] ?: return false
            if (client.gipStarted || now() < client.associatedAt + REASSOC_MIN_AGE_MS) return false
            clients[i] = null
            client
        }

        XboxLog.w(TAG, "dropAbandonedClient: wcid=${client.wcid} associated again before starting the handshake, dropping it")
        freeClient(client)
        markReaped(i)
        return true
    }

    @Throws(IOException::class)
    private fun addClient(addr: ByteArray) {
        // a controller that already has a slot
        for (i in 0 until MAX_CLIENTS) {
            val existing = synchronized(clientsLock) { clients[i] }
            if (existing == null || !existing.address.contentEquals(addr)) continue
            if (!dropAbandonedClient(i)) return
            break
        }

        val client = createClient(addr)
        client.associatedAt = now()
        // 0 means no client
        if (++lastAssocId == 0) lastAssocId = 1
        client.assocId = lastAssocId

        // Publish the client before the chip learns its WCID: from then on the chip can report a
        // disassociation or loss for it, and the RX path drops events for empty slots.
        synchronized(clientsLock) { clients[client.slot] = client }

        try {
            radio.associateClient(client.wcid, addr)
            verifyWcid(client, "after association")
        } catch (e: IOException) {
            synchronized(clientsLock) { clients[client.slot] = null }
            // the chip may have learned the WCID before the failure
            markReaped(client.slot)
            callHost("onClientRemoved") { host.onClientRemoved(client.slot) }
            throw e
        }

        clientCounter.incrementAndGet()

        // not fatal, the client is associated already
        if (!pairingOn) {
            try {
                radio.setLedMode(LED_ON)
            } catch (e: IOException) {
                XboxLog.w(TAG, "addClient: failed to turn on LED: ${e.message}")
            }
        }

        XboxLog.d(TAG, "addClient: wcid=${client.wcid}, address=${macToString(addr)}")
        status("Controller joined (slot ${client.slot}, ${macToString(addr)})")

        // Don't move a check that is already pending: it belongs to an older client with an
        // earlier deadline, and it reschedules itself for the later ones.
        handshakeWork.queue(HANDSHAKE_TIMEOUT_MS)
    }

    @Throws(IOException::class)
    private fun removeClient(wcid: Int, assocId: Int) {
        val client = synchronized(clientsLock) {
            // the slot may have been freed and reused since the event was queued
            val client = clients[wcid - 1]
            if (client == null || client.assocId != assocId) return
            clients[wcid - 1] = null
            client
        }
        XboxLog.d(TAG, "removeClient: wcid=$wcid, address=${macToString(client.address)}")
        freeClient(client)?.let { throw it }
    }

    @Throws(IOException::class)
    private fun pairClient(addr: ByteArray) {
        XboxLog.d(TAG, "pairClient: address=${macToString(addr)}")
        radio.pairClient(addr)
        togglePairing(false)
    }

    @Throws(IOException::class)
    private fun enableClientEncryption(wcid: Int, assocId: Int) {
        // the slot may have been freed and reused since the event was queued
        val client = synchronized(clientsLock) { clients[wcid - 1] }
        if (client == null || client.assocId != assocId) return

        Log.d(TAG, "enableClientEncryption: wcid=$wcid, address=${macToString(client.address)}")
        radio.sendClientCommand(wcid, client.address, CLIENT_ENABLE_ENCRYPTION, bytesOf(0x00, 0x00))
        client.encryptionEnabled = true
    }

    /** Called on the event thread with a QoS data frame's payload (one or more GIP packets). */
    private fun deliverQosData(wcid: Int, assocId: Int, data: ByteArray, off: Int, len: Int) {
        val client = synchronized(clientsLock) { clients[wcid - 1] }
        if (client == null || client.assocId != assocId) return

        callHost("onClientData") { host.onClientData(client.slot, data, off, len) }
        // even if a later packet in the buffer failed to parse
        if (!client.gipStarted) client.gipStarted = gipCreatesState(data, off, len)
    }

    /**
     * PORT: upstream asks the GIP adapter whether its parser has created any client state
     * (its dongle has_gip_state helper). [GipHost] has no such query, so this checks the condition
     * under which gip_process_buffer() creates that state: the buffer is longer than a minimal
     * header, and the first packet's header decodes and the packet fits.
     */
    private fun gipCreatesState(data: ByteArray, off: Int, len: Int): Boolean {
        if (len <= GIP_HDR_MIN_LENGTH) return false
        // command, options, sequence, then varint packet length and, if chunked, chunk offset
        var hdrLen = 3

        // gip_decode_varint() at hdrLen; adds the bytes it counts (as the parser does) to hdrLen
        fun decodeVarint(): Int {
            val avail = len - hdrLen
            var value = 0
            var i = 0
            while (i < 4 && i < avail) {
                val b = data[off + hdrLen + i].toInt() and 0xff
                value = value or ((b and 0x7f) shl (i * 7))
                if ((b and 0x80) == 0) break
                i++
            }
            hdrLen += i + 1
            return value
        }

        val packetLen = decodeVarint()
        if ((data[off + 1].toInt() and GIP_OPT_CHUNK) != 0) decodeVarint()
        return len >= hdrLen + packetLen
    }

    private fun powerOffClient(slot: Int) {
        val client = synchronized(clientsLock) { clients[slot] } ?: return
        val hook = clientPowerOff
        val ok = when {
            hook != null -> try {
                hook(slot)
            } catch (e: Exception) {
                Log.e(TAG, "powerOffClient: GIP layer failed", e)
                false
            }
            // gip_power_off_adapter() does nothing without GIP state either
            !client.gipStarted -> true
            else -> {
                // PORT: GIP_CMD_POWER(GIP_PWR_OFF) to GIP client 0, as gip_set_power_mode() builds
                // it, but with the dongle's own sequence number instead of the GIP layer's.
                fallbackGipSeq = fallbackGipSeq % 255 + 1
                sendToClient(slot, bytesOf(GIP_CMD_POWER, GIP_OPT_INTERNAL, fallbackGipSeq, 1, GIP_PWR_OFF))
            }
        }
        if (!ok) Log.d(TAG, "powerOffClient: slot $slot failed")
    }

    private fun awaitNoClients(timeoutMs: Long): Boolean = disconnectLock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (clientCounter.get() > 0) {
            if (remaining <= 0) return false
            remaining = disconnected.awaitNanos(remaining)
        }
        true
    }

    // ---- Events ----

    /** Runs [task] on the event thread; dropped once the dongle is stopping. */
    private fun post(task: () -> Unit) {
        try {
            events.execute {
                try {
                    task()
                } catch (e: Exception) {
                    Log.e(TAG, "event failed", e)
                }
            }
        } catch (e: RejectedExecutionException) {
            // stopped
        }
    }

    /** Upstream's events: handled on the event thread once the adapter is ready. */
    private fun queueEvent(name: String, body: () -> Unit) = post {
        // do not process events when the firmware is not ready
        if (state != State.READY) {
            Log.d(TAG, "handleEvent: firmware not loaded yet ($name)")
            return@post
        }
        Log.d(TAG, "handleEvent: $name")
        try {
            body()
        } catch (e: IOException) {
            Log.e(TAG, "handleEvent: handle event failed: ${e.message}")
        }
    }

    /** Runs [block] on the event thread and waits for it (or runs it here, if this is that thread). */
    private fun runOnEventThread(timeoutMs: Long, block: () -> Unit): Boolean {
        if (Thread.currentThread() === eventThread) {
            block()
            return true
        }
        return try {
            events.submit(Runnable { block() }).get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "runOnEventThread: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /*
     * Events that act on a client by WCID carry the identity of the client that held the slot
     * when they were queued. The handshake check frees slots on the event thread, so by the time
     * such an event runs, the slot may hold a newer client that the event must not touch. An event
     * for an empty slot belongs to a client that is gone already: addClient() publishes a client
     * before the chip learns its WCID. A frame from another sender than the client in the slot is
     * stale as well. Frames name their sender ([addr]), chip events don't (null).
     */
    private fun getAssocId(wcid: Int, addr: ByteArray?): Int = synchronized(clientsLock) {
        val client = clients[wcid - 1]
        if (client != null && (addr == null || client.address.contentEquals(addr))) client.assocId else 0
    }

    // ---- Receive path (USB reader threads) ----

    private fun onUsbData(data: ByteArray, length: Int) {
        if (inputStopped) return
        processBuffer(data, length)
    }

    private fun usbReadFailed(t: Throwable) {
        if (!usbFailed.compareAndSet(false, true)) return
        XboxLog.w(TAG, "USB read stopped: ${t.message}")
        status("Adapter disconnected: ${t.message}")
        try {
            onUsbError?.invoke(t)
        } catch (e: Exception) {
            Log.e(TAG, "onUsbError failed", e)
        }
    }

    private fun processBuffer(data: ByteArray, len: Int): Int {
        if (len == 0) return 0
        // a copy: the reader reuses its buffer, and QoS payloads are handed to the event thread
        val err = processMessage(PacketBuffer.wrap(data.copyOf(len)))
        if (err != 0) XboxLog.w(TAG, "processBuffer: process failed: $err, packet:\n${hexDump(data, len)}")
        return err
    }

    private fun processMessage(msg: PacketBuffer): Int {
        // command header + trailer
        if (msg.len < MT_CMD_HDR_LEN * 2) return -EINVAL

        val info = msg.le32(0)
        val port = fieldGet(MT_RX_FCE_INFO_D_PORT, info)
        val seq = fieldGet(MT_RX_FCE_INFO_CMD_SEQ, info)
        val evt = fieldGet(MT_RX_FCE_INFO_EVT_TYPE, info)

        // response to a command sent with a sequence number
        if (port == MT_CPU_RX_PORT && seq != 0 && evt <= EVT_CMD_RETRY) {
            if (evt != EVT_CMD_DONE) Log.d(TAG, "processMessage: response $seq: event $evt")
            radio.handleResponse(seq)
            return 0
        }

        // ignore other messages with sequence number 1
        if (seq == 0x01) return 0

        // remove header + trailer
        msg.pull(MT_CMD_HDR_LEN)
        msg.trim(msg.len - MT_CMD_HDR_LEN)

        if (port == MT_WLAN_PORT) return processWlan(msg)
        if (port != MT_CPU_RX_PORT) return 0

        return when (evt) {
            EVT_BUTTON -> handleButton()
            EVT_PACKET_RX -> processWlan(msg)
            EVT_CLIENT_LOST -> handleLoss(msg)
            else -> 0
        }
    }

    private fun processWlan(frame: PacketBuffer): Int {
        if (frame.len < MT_RXWI_SIZE) return -EINVAL

        val rxinfo = frame.le32(0)
        val ctl = frame.le32(4)
        frame.pull(MT_RXWI_SIZE)
        val hdrLen = ieee80211HdrLen(frame)

        // 2 bytes of padding after the 802.11 header
        if ((rxinfo and MT_RXINFO_L2PAD) != 0) {
            if (frame.len < hdrLen + 2) return -EINVAL
            frame.buf.copyInto(frame.buf, frame.head + 2, frame.head, frame.head + hdrLen)
            frame.pull(2)
        }

        // drop frames where the RXWI claims more data than the USB transfer actually delivered
        // (commonly the chip's own beacon loopback)
        val mpduLen = fieldGet(MT_RXWI_CTL_MPDU_LEN, ctl)
        if (mpduLen > frame.len) return 0
        frame.trim(mpduLen)

        return processFrame(frame, hdrLen, fieldGet(MT_RXWI_CTL_WCID, ctl))
    }

    private fun processFrame(frame: PacketBuffer, hdrLen: Int, wcid: Int): Int {
        // ignore invalid frames
        if (frame.len < hdrLen || hdrLen < IEEE80211_HDR_3ADDR_LEN) return 0

        val b = frame.buf
        val fc = frame.le16(0)
        val addr1 = frame.head + 4
        val addr2 = frame.head + 10
        frame.pull(hdrLen)

        return when (fc and (IEEE80211_FCTL_FTYPE or IEEE80211_FCTL_STYPE)) {
            IEEE80211_FTYPE_DATA or IEEE80211_STYPE_QOS_DATA -> handleQosData(frame, wcid, b, addr2)
            IEEE80211_FTYPE_MGMT or IEEE80211_STYPE_ASSOC_REQ -> when {
                // The channel scan can trigger spurious association frames carrying multicast or
                // all-zero source addresses; a real controller always uses a valid unicast address.
                // Accepting invalid addresses exhausts the client table.
                !isValidEtherAddr(b, addr2) -> 0
                // Controllers address their association requests to the adapter. Requests for
                // another adapter nearby would otherwise take one of our client slots.
                !macEquals(b, addr1, radio.address) -> 0
                else -> handleAssociation(b.copyOfRange(addr2, addr2 + ETH_ALEN))
            }
            IEEE80211_FTYPE_MGMT or IEEE80211_STYPE_DISASSOC ->
                handleDisassociation(wcid, b.copyOfRange(addr2, addr2 + ETH_ALEN))
            IEEE80211_FTYPE_MGMT or WLAN_RESERVED ->
                handleClientCommand(frame, wcid, b.copyOfRange(addr2, addr2 + ETH_ALEN))
            else -> 0
        }
    }

    // Diagnostics: QoS data frames per 5 s, delivered vs dropped (and why), for the driver log.
    private var qosWindowStart = now()
    private var qosDelivered = 0
    private var qosBadWcid = 0
    private var qosNoClient = 0
    private var qosLastDrop = ""

    private fun countQos(delivered: Boolean, why: String, wcid: Int, hdr: ByteArray, addr2: Int) {
        if (delivered) qosDelivered++ else {
            if (why == "wcid") qosBadWcid++ else qosNoClient++
            qosLastDrop = "wcid=$wcid from ${macToString(hdr.copyOfRange(addr2, addr2 + ETH_ALEN))}"
        }
        val t = now()
        if (t - qosWindowStart >= 5_000) {
            if (qosBadWcid + qosNoClient > 0 || qosDelivered > 0 && synchronized(clientsLock) { clients.any { it != null } }) {
                XboxLog.d(TAG, "qos data last 5s: delivered=$qosDelivered, dropped bad wcid=$qosBadWcid, " +
                    "dropped no matching client=$qosNoClient${if (qosLastDrop.isNotEmpty()) " (last: $qosLastDrop)" else ""}")
            }
            qosWindowStart = t; qosDelivered = 0; qosBadWcid = 0; qosNoClient = 0; qosLastDrop = ""
        }
    }

    private fun handleQosData(frame: PacketBuffer, chipWcid: Int, hdr: ByteArray, addr2: Int): Int {
        var wcid = chipWcid
        val assocId = synchronized(clientsLock) {
            var client = if (wcid in 1..MAX_CLIENTS) clients[wcid - 1] else null
            // Data left over from a previous client in this slot isn't ours.
            if (client != null && !macEquals(hdr, addr2, client.address)) client = null
            if (client == null) {
                // The chip tags a frame with the slot (WCID) whose address it matches. Seen on
                // hardware: after some associations it tagged every frame from the controller as
                // unknown (255), so the GIP handshake never started and the controller kept
                // re-associating. A registered controller's address is as good an identifier as
                // the tag (the tag is checked against it anyway), so match by address.
                val slot = clients.indexOfFirst { it != null && macEquals(hdr, addr2, it.address) }
                if (slot < 0) {
                    countQos(false, if (wcid in 1..MAX_CLIENTS) "client" else "wcid", wcid, hdr, addr2)
                    return 0
                }
                client = clients[slot]!!
                if (!client.untaggedLogged) {
                    client.untaggedLogged = true
                    val c = client
                    post {
                        dumpWcidTable()
                        verifyWcid(c, "after untagged data")
                    }
                    val fc = (hdr[addr2 - 10].toInt() and 0xff) or ((hdr[addr2 - 9].toInt() and 0xff) shl 8)
                    XboxLog.w(TAG, "qos data from ${macToString(client.address)} tagged wcid=$wcid, matched slot ${client.slot} " +
                        "by address (fc=0x%04x, protected=%b, len=%d)".format(fc, fc and 0x4000 != 0, frame.len))
                }
                wcid = client.wcid
            }
            countQos(true, "", wcid, hdr, addr2)
            // Active data traffic is the strongest sign that we are on the right channel: keep
            // the pairing scan from moving away while a controller is mid-handshake.
            if (pairingOn) lastWlanRx = now()
            client.assocId
        }

        // PORT: upstream calls gip_process_buffer() right here in the URB completion, under
        // clients_lock. GipHost must be called on the event thread, so the payload (in this
        // message's own copy) goes there, in order with the add/remove events; the event thread
        // checks the slot still holds this client. Not holding clientsLock while calling into the
        // GIP layer avoids lock-order deadlocks with sendToClient() from other threads.
        val data = frame.buf
        val off = frame.head
        val len = frame.len
        post { deliverQosData(wcid, assocId, data, off, len) }
        return 0
    }

    private fun hex(b: ByteArray) = b.joinToString(":") { "%02x".format(it) }

    /**
     * Reads [client]'s address-table entry back from the chip and rewrites it if it doesn't hold
     * the controller's address: the chip tags a controller's frames with its slot only when that
     * entry matches, and untagged controllers lose their power-save buffering and handshake.
     * Event thread.
     */
    private fun verifyWcid(client: Client, whenText: String) {
        try {
            // a wedged adapter answers every read with a placeholder: nothing to compare then
            if (!radio.registersAnswer()) {
                XboxLog.w(TAG, "wcid ${client.wcid} check $whenText: adapter isn't answering register reads")
                if (unhealthySince == 0L) healthWork.mod(0) // start recovering now
                return
            }
            val entry = radio.readWcidAddr(client.wcid)
            if (entry.copyOf(ETH_ALEN).contentEquals(client.address)) return
            XboxLog.w(TAG, "wcid ${client.wcid} address entry $whenText reads ${hex(entry)}, expected ${macToString(client.address)}; rewriting")
            logPowerState("with a bad address entry")
            radio.rewriteWcidAddr(client.wcid, client.address)
            XboxLog.w(TAG, "wcid ${client.wcid} address entry after rewrite: ${hex(radio.readWcidAddr(client.wcid))}")
        } catch (e: Exception) {
            XboxLog.w(TAG, "verifyWcid(${client.wcid}) failed: ${e.message}")
        }
    }

    private var lastPowerLogAt = 0L

    /** When a stale firmware client was last removed, per WCID (see [handleLoss]). USB reader thread. */
    private val staleRemovedAt = LongArray(MAX_CLIENTS + 1) { Long.MIN_VALUE / 2 }

    /** Diagnostics: the chip's power state (at most once a second, losses come in bursts). Event thread. */
    private fun logPowerState(whenText: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastPowerLogAt < 1_000) return
        lastPowerLogAt = now
        try {
            XboxLog.w(TAG, "power state $whenText: ${radio.powerState()}")
        } catch (e: Exception) {
            XboxLog.w(TAG, "power state $whenText: read failed: ${e.message}")
        }
    }

    /** Diagnostics: the chip's first address-table entries. Event thread. */
    private fun dumpWcidTable() {
        try {
            val entries = (0..4).joinToString(" | ") { "$it=${hex(radio.readWcidAddr(it))}" }
            XboxLog.w(TAG, "wcid address table: $entries")
        } catch (e: Exception) {
            XboxLog.w(TAG, "dumpWcidTable failed: ${e.message}")
        }
    }

    private fun handleAssociation(addr: ByteArray): Int {
        if (pairingOn) lastWlanRx = now()
        queueEvent("ADD_CLIENT") { addClient(addr) }
        return 0
    }

    private fun handleDisassociation(wcid: Int, addr: ByteArray?): Int {
        if (wcid == 0 || wcid > MAX_CLIENTS) return 0
        val assocId = getAssocId(wcid, addr)
        if (assocId == 0) return 0
        queueEvent("REMOVE_CLIENT") { removeClient(wcid, assocId) }
        return 0
    }

    private fun handleClientCommand(frame: PacketBuffer, wcid: Int, addr: ByteArray): Int {
        if (frame.len < 2 || frame[0] != WLAN_RESERVED) return -EINVAL

        when (frame[1]) {
            CLIENT_PAIR_REQ -> {
                if (pairingOn) lastWlanRx = now()
                queueEvent("PAIR_CLIENT") { pairClient(addr) }
            }
            CLIENT_ENABLE_ENCRYPTION -> {
                if (wcid == 0 || wcid > MAX_CLIENTS) return -EINVAL
                val assocId = getAssocId(wcid, addr)
                if (assocId == 0) return 0
                queueEvent("ENABLE_ENCRYPTION") { enableClientEncryption(wcid, assocId) }
            }
        }
        return 0
    }

    private fun handleButton(): Int {
        Log.i(TAG, "adapter pair button pressed")
        // Refresh lastWlanRx right away so the pairing scan doesn't switch channels between now
        // and the event thread turning pairing on.
        if (pairingOn) lastWlanRx = now()
        queueEvent("ENABLE_PAIRING") { togglePairing(true) }
        return 0
    }

    private fun handleLoss(msg: PacketBuffer): Int {
        if (msg.len < 1) return -EINVAL
        val wcid = msg[0]
        if (wcid == 0 || wcid > MAX_CLIENTS) return 0
        XboxLog.d(TAG, "handleLoss: wcid=$wcid")
        post { logPowerState("on loss of wcid $wcid") }
        if (getAssocId(wcid, null) == 0) {
            // The firmware still tracks a client RMX doesn't have (one left over from before a
            // restart, or a removal that failed): it reports it lost every second until told to
            // forget it, and keeps its slot state alive. Remove it, at most every few seconds.
            val now = now()
            if (now - staleRemovedAt[wcid] >= STALE_REMOVE_INTERVAL_MS) {
                staleRemovedAt[wcid] = now
                queueEvent("REMOVE_STALE_CLIENT") {
                    if (getAssocId(wcid, null) != 0) return@queueEvent
                    XboxLog.w(TAG, "handleLoss: firmware still tracks wcid $wcid, which has no client; removing it")
                    radio.removeClient(wcid)
                }
            }
            return 0
        }
        return handleDisassociation(wcid, null)
    }

    // ---- Helpers ----

    private inline fun callHost(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "GIP layer failed in $what", e)
        }
    }

    private fun status(message: String) {
        try {
            onStatus?.invoke(message)
        } catch (e: Exception) {
            Log.e(TAG, "onStatus failed", e)
        }
    }

    /**
     * Linux's delayed_work on [timers]: armed at most once (queue), re-armed (mod) or disarmed
     * (cancel); the body runs on the timer thread, or on the event thread if [onEventThread].
     * PORT: cancel doesn't wait for a running body (cancel_delayed_work_sync); stop() waits for
     * the executors to terminate instead.
     */
    private inner class DelayedWork(private val onEventThread: Boolean, private val body: () -> Unit) {
        private var generation = 0L
        private var pending = false
        private var timer: ScheduledFuture<*>? = null

        /** queue_delayed_work: does nothing if already pending. */
        @Synchronized fun queue(delayMs: Long) {
            if (!pending) arm(delayMs)
        }

        /** mod_delayed_work: (re)arms with the new delay. */
        @Synchronized fun mod(delayMs: Long) {
            timer?.cancel(false)
            arm(delayMs)
        }

        /** cancel_delayed_work. */
        @Synchronized fun cancel() {
            timer?.cancel(false)
            timer = null
            pending = false
            generation++
        }

        private fun arm(delayMs: Long) {
            val gen = ++generation
            pending = true
            timer = try {
                timers.schedule(Runnable { fire(gen) }, delayMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
            } catch (e: RejectedExecutionException) {
                pending = false
                null
            }
        }

        private fun fire(gen: Long) {
            if (!onEventThread) {
                run(gen)
                return
            }
            try {
                events.execute { run(gen) }
            } catch (e: RejectedExecutionException) {
                // stopped
            }
        }

        private fun run(gen: Long) {
            synchronized(this) {
                // re-armed or cancelled since
                if (gen != generation || !pending) return
                pending = false
                timer = null
            }
            try {
                body()
            } catch (e: Exception) {
                Log.e(TAG, "delayed work failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "RmxXboxDongle"

        /** Controller slots (client IDs 0 until MAX_CLIENTS). */
        const val MAX_CLIENTS = 16
        private const val STALE_REMOVE_INTERVAL_MS = 5_000L
        private const val HEALTH_INTERVAL_MS = 2_000L
        private const val UNHEALTHY_INTERVAL_MS = 1_000L
        private const val WEDGE_RESTART_MS = 4_000L

        private const val LEN_CMD_PKT = 0x0654
        private const val LEN_WLAN_PKT = 0x8400

        private const val PAIRING_TIMEOUT_MS = 60_000L
        /** A client that hasn't sent any GIP data by now is considered dead. */
        private const val HANDSHAKE_TIMEOUT_MS = 30_000L
        /** How long a slot freed behind the chip's back is preferably not reused. */
        private const val REAP_QUARANTINE_MS = 1_000L
        /** An association repeated sooner than this may just be a retransmission. */
        private const val REASSOC_MIN_AGE_MS = 1_000L
        private const val PAIR_SCAN_INTERVAL_MS = 2_000L
        private const val PWR_OFF_TIMEOUT_MS = 5_000L
        private const val FW_LOAD_TRIES = 5
        private const val RADIO_INIT_TRIES = 3
        /** How long stop() waits for the event thread to drain. */
        private const val FLUSH_TIMEOUT_MS = 5_000L

        private const val QUEUE_DATA = 0x00
        /** WCID data + TXWI + QoS header + padding in front of a GIP packet. */
        private const val DATA_HEADROOM = 8 + MT_TXWI_SIZE + IEEE80211_QOS_HDR_LEN + 2
        /** The room upstream's get_buffer() leaves for a GIP packet. */
        private const val MAX_PACKET_LEN = LEN_CMD_PKT - DATA_HEADROOM

        /* GIP, for gipCreatesState() and the power-off fallback (upstream bus/protocol.c) */
        private const val GIP_HDR_MIN_LENGTH = 3
        private const val GIP_OPT_INTERNAL = 0x20
        private const val GIP_OPT_CHUNK = 0x80
        private const val GIP_CMD_POWER = 0x05
        private const val GIP_PWR_OFF = 0x04

        /** PORT: upstream dumps the whole packet; long WLAN buffers are cut here. */
        private const val HEX_DUMP_MAX = 256

        private fun now() = System.nanoTime() / 1_000_000L

        private fun hexDump(data: ByteArray, len: Int): String {
            val n = minOf(len, HEX_DUMP_MAX)
            val sb = StringBuilder(n * 3 + 8)
            for (i in 0 until n) {
                if (i > 0) sb.append(if (i % 16 == 0) '\n' else ' ')
                sb.append("%02x".format(data[i].toInt() and 0xff))
            }
            if (len > n) sb.append(" ... ($len bytes)")
            return sb.toString()
        }
    }
}
