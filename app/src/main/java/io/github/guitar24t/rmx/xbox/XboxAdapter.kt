// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.guitar24t.rmx.xbox

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.guitar24t.rmx.RmxApp
import io.github.guitar24t.rmx.xbox.firmware.DongleFirmware
import io.github.guitar24t.rmx.xbox.gip.GipBus
import io.github.guitar24t.rmx.xbox.transport.Dongle
import java.util.concurrent.Executors

/**
 * Runs RMX's Xbox Wireless Adapter driver for the whole app: finds the adapter, asks for USB
 * access, downloads its firmware from Microsoft (cached), and starts the radio and the
 * controller protocol. Controllers are reported through [XboxPads]; they work inside RMX only.
 */
object XboxAdapter {
    private const val TAG = "RmxXbox"
    private const val VENDOR = 0x045e
    private val PRODUCTS = setOf(0x02e6, 0x02fe, 0x02f9, 0x091e)
    private const val ACTION_PERMISSION = "io.github.guitar24t.rmx.XBOX_USB_PERMISSION"

    private class Running(val device: UsbDevice, val link: AndroidUsbLink, val dongle: Dongle, val bus: GipBus)

    /** How long RMX may be out of sight before its controllers are powered off and the radio stops. */
    private const val IDLE_GRACE_MS = 10_000L
    private val HANDSHAKE_WORDS = Regex("announce|identify|chunk|registered|probed|removed|initialized|status|already")

    private lateinit var app: Context
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "RmxXboxAdapter") }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var inForeground = true
    private val idleStop = Runnable { stop("paused while RMX isn't open") }
    @Volatile private var running: Running? = null
    @Volatile private var starting = false

    val isRunning: Boolean get() = running != null

    /**
     * 5 GHz channels the adapter can be fixed to; 0 = automatic. Only the channels the adapter's
     * channel table marks for scanning (36, 44, 149, 157): a paired controller looks for its
     * adapter there, and doesn't find it on 40, 48, 153, 161 or 165.
     */
    val CHANNELS = listOf(0, 36, 44, 149, 157)

    /** The channel setting (0 = automatic), kept across restarts; takes effect on [restart]. */
    var channelSetting: Int
        get() = app.getSharedPreferences("xbox", Context.MODE_PRIVATE).getInt("channel", 0)
        set(v) = app.getSharedPreferences("xbox", Context.MODE_PRIVATE).edit().putInt("channel", v).apply()

    /** The channel the radio is on, 0 when not running. */
    val channelInUse: Int get() = running?.dongle?.channel ?: 0

    /** Stops the adapter (controllers power off) and starts it again with the current settings. */
    fun restart() {
        if (running != null) stop("restarting")
        scan()
    }
    val isPairing: Boolean get() = running?.dongle?.pairing == true

    fun init(context: Context) {
        app = context.applicationContext
        XboxLog.init(app)
        // GIP layer: handshake steps and problems go to the persistent log, the rest to logcat only.
        io.github.guitar24t.rmx.xbox.gip.GipLog.sink = { priority, tag, msg ->
            if (priority >= Log.INFO || HANDSHAKE_WORDS.containsMatchIn(msg)) XboxLog.write(priority, tag, msg)
            else XboxLog.logcat(priority, tag, msg)
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scan()
    }

    /**
     * RMX came on screen: cancel a pending idle stop and (re)start the adapter. A restarted
     * adapter needs about 2 s; controllers reconnect when their guide button is pressed.
     */
    fun onAppForeground() {
        inForeground = true
        main.removeCallbacks(idleStop)
        scan()
    }

    /**
     * RMX left the screen (Home, another app, TV standby): after [IDLE_GRACE_MS] power off the
     * controllers and stop the radio, so they don't stay on, draining their batteries, for an
     * app nobody is using. Android may keep RMX's process alive for a long time.
     */
    fun onAppBackground() {
        inForeground = false
        main.removeCallbacks(idleStop)
        main.postDelayed(idleStop, IDLE_GRACE_MS)
    }

    /** Looks for an adapter and starts it (asking for USB access first if needed). */
    @Synchronized
    fun scan() {
        if (running != null || starting || !inForeground) return
        val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = usb.deviceList.values.firstOrNull { it.vendorId == VENDOR && it.productId in PRODUCTS }
        if (device == null) {
            status("no adapter")
            return
        }
        if (usb.hasPermission(device)) start(device) else {
            status("waiting for USB permission")
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags)
            usb.requestPermission(device, pi)
        }
    }

    fun setPairing(enabled: Boolean) {
        val r = running ?: return
        worker.execute { runCatching { r.dongle.setPairing(enabled) }.onFailure { Log.w(TAG, "pairing toggle failed", it) } }
    }

    private fun start(device: UsbDevice) {
        starting = true
        worker.execute {
            try {
                status("downloading firmware")
                val firmware = DongleFirmware.obtain(app, device.productId, RmxApp.instance.http)
                val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
                val connection = usb.openDevice(device) ?: throw IllegalStateException("couldn't open the adapter")
                val link = AndroidUsbLink.open(device, connection)
                status("starting radio")
                lateinit var bus: GipBus
                val channel = channelSetting
                if (channel != 0) XboxLog.i(TAG, "using fixed channel $channel")
                val dongle = Dongle(link, firmware, preferredChannel = channel, host = object : GipHost {
                    override fun onClientAdded(clientId: Int) = bus.onClientAdded(clientId)
                    override fun onClientData(clientId: Int, data: ByteArray, offset: Int, length: Int) =
                        bus.onClientData(clientId, data, offset, length)
                    override fun onClientRemoved(clientId: Int) = bus.onClientRemoved(clientId)
                })
                bus = GipBus(dongle, XboxPads)
                dongle.onStatus = { status(it) }
                dongle.onUsbError = { e -> Log.w(TAG, "adapter USB error: ${e.message}"); stop("adapter disconnected") }
                // Wedged firmware: restart the adapter without powering the controllers off, so
                // they reconnect by themselves once its beacon is back.
                dongle.onWedged = {
                    main.post {
                        val now = SystemClock.elapsedRealtime()
                        recoveries.removeAll { now - it > RECOVERY_WINDOW_MS }
                        recoveries.add(now)
                        if (recoveries.size > MAX_RECOVERIES) {
                            // restarting doesn't help this time: don't keep cycling the controllers
                            XboxLog.w(TAG, "adapter wedged ${recoveries.size} times in ${RECOVERY_WINDOW_MS / 1000} s, giving up")
                            stop("Adapter keeps failing: unplug it and plug it back in")
                        } else {
                            stop("adapter stopped responding, restarting", powerOff = false)
                            scan()
                        }
                    }
                }
                try {
                    dongle.start() // loads firmware, starts the radio, opens pairing
                } catch (t: Throwable) {
                    runCatching { bus.shutdown() }
                    runCatching { dongle.stop() } // also closes the USB link
                    // After a cold firmware load the adapter can drop off USB and re-attach;
                    // the attach broadcast restarts it, this catches the case where it doesn't.
                    worker.execute { Thread.sleep(3_000); scan() }
                    throw t
                }
                running = Running(device, link, dongle, bus)
                XboxPads.control = bus
                status("ready")
                Log.i(TAG, "adapter %04x running".format(device.productId))
                // RMX left the screen while this was starting: the idle stop found nothing to stop.
                if (!inForeground) main.post { if (!inForeground) stop("paused while RMX isn't open") }
            } catch (t: Throwable) {
                Log.e(TAG, "adapter start failed", t)
                status("error: ${t.message}")
            } finally {
                starting = false
            }
        }
    }

    /** When the adapter was last restarted because it stopped responding (main thread). */
    private val recoveries = ArrayDeque<Long>()
    private const val MAX_RECOVERIES = 3
    private const val RECOVERY_WINDOW_MS = 180_000L

    private fun stop(reason: String, powerOff: Boolean = true) {
        val r = running ?: return
        running = null
        XboxPads.control = null
        worker.execute {
            // Controller layer first, so its power-off packets still reach the controllers.
            runCatching { r.bus.shutdown(powerOff) }.onFailure { Log.w(TAG, "bus shutdown", it) }
            runCatching { r.dongle.stop(powerOff) }.onFailure { Log.w(TAG, "dongle stop", it) } // closes USB
            XboxPads.clear()
            status(reason)
        }
    }

    private fun status(text: String) {
        XboxPads.status = text
        XboxLog.i(TAG, "status: $text")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scan()
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (device != null && device.deviceName == running?.device?.deviceName) stop("adapter unplugged")
                ACTION_PERMISSION ->
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) scan()
                    else status("USB permission denied")
            }
        }
    }
}
