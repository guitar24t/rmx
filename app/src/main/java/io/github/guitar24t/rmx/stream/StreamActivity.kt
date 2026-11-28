package io.github.guitar24t.rmx.stream

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.github.guitar24t.rmx.RmxApp
import io.github.guitar24t.rmx.util.DisplayModes
import io.github.guitar24t.rmx.xhome.HttpException
import io.github.guitar24t.rmx.xhome.XHomeSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/**
 * Full-screen Remote Play stream: xHome session setup, native WebRTC with hardware decode into
 * a SurfaceView, controller input, rumble, and an optional stats overlay.
 *
 * Exit: Back on the remote, hold Back on a controller, or LB+RB+View+Menu together.
 */
class StreamActivity : ComponentActivity(), StreamClient.Listener, InputManager.InputDeviceListener {
    private val app get() = RmxApp.instance
    private lateinit var prefs: StreamPrefs
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private val egl: EglBase = EglBase.create()
    private val handler = Handler(Looper.getMainLooper())
    private val statsFormatter = StatsFormatter()
    private val tracker = GamepadTracker(
        onAttach = { index, deviceId ->
            Log.i(TAG, "controller '${InputDevice.getDevice(deviceId)?.name}' → gamepad $index")
            if (channelsReady) client?.announceGamepad(index, true)
        },
        onChange = { _, _ -> sendPads() },
    )

    private var client: StreamClient? = null
    private var session: XHomeSession? = null
    private var keepaliveJob: Job? = null
    private var channelsReady = false
    private var padPackets = 0L
    private var idleWarned = false
    private var firstFrameSeen = false
    private var restartsLeft = 1
    private var ended = false
    private var menu: AlertDialog? = null
    private val consoleName by lazy { intent.getStringExtra(EXTRA_NAME) ?: "Xbox" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = StreamPrefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (prefs.gameMode && Build.VERSION.SDK_INT >= 30) {
            // HDMI Auto Low Latency Mode / game content type: the TV drops its picture processing.
            window.setPreferMinimalPostProcessing(true)
            Log.i(TAG, "minimal post-processing requested; display supports it: ${display?.isMinimalPostProcessingSupported}")
        }
        if (prefs.matchDisplay) {
            val mode = DisplayModes.bestStreamMode(this)
            Log.i(TAG, "display mode → ${mode?.physicalWidth}x${mode?.physicalHeight}@${mode?.refreshRate}")
            DisplayModes.apply(this, mode)
        }

        renderer = SurfaceViewRenderer(this).apply {
            init(egl.eglBaseContext, rendererEvents)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            // Let the display hardware scale the decoded frame instead of the GPU.
            setEnableHardwareScaler(true)
        }
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        statsView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundColor(0xA0000000.toInt())
            setPadding(18, 12, 18, 12)
            visibility = if (prefs.showStats) View.VISIBLE else View.GONE
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(renderer, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(statusView, FrameLayout.LayoutParams(-1, -1))
            addView(statsView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(24, 24, 24, 24)
            })
        })

        (getSystemService(Context.INPUT_SERVICE) as InputManager).registerInputDeviceListener(this, handler)
        handler.post(statsTick)
        lifecycleScope.launch { runSession() }
    }

    // ------------------------------------------------------------------ session

    private suspend fun runSession() {
        val serverId = intent.getStringExtra(EXTRA_SERVER_ID) ?: return end("No console selected.")
        val tokens = app.tokens
        val base = tokens.serverBaseUri
        val gs = tokens.gsToken
        if (!tokens.hasGsToken || base == null || gs == null) {
            return end("Your Xbox sign-in expired. Go back and refresh consoles.")
        }
        val s = XHomeSession(app.api, base, gs, prefs.resolution)
        session = s
        try {
            status("Starting Remote Play on $consoleName…")
            val stale = withContext(Dispatchers.IO) { s.endStaleSessions() }
            if (stale > 0) {
                status("Closed $stale old session(s). Starting Remote Play…")
                delay(2_000)
            }
            withContext(Dispatchers.IO) { s.start(serverId) }
            waitForProvisioned(s)
            val config = withContext(Dispatchers.IO) { s.configuration() }
            Log.i(TAG, "console addresses: ${RemoteCandidates.consoleAddresses(config).keys}")

            status("Connecting…")
            val c = StreamClient(this, egl, renderer, prefs, this)
            client = c
            val offer = c.createOffer()
            val answer = exchangeOffer(s, offer)
            Log.i(TAG, "SDP answer: status=${answer.opt("status")} control=${answer.opt("control")} input=${answer.opt("input")} message=${answer.opt("message")}")
            Log.i(TAG, "SDP answer media: " + answer.optString("sdp").lines()
                .filter { it.startsWith("m=") || it.matches(Regex("a=(sendrecv|sendonly|recvonly|inactive)")) || it.startsWith("a=fmtp") && "profile-level-id" in it }
                .joinToString(" | "))
            c.setAnswer(answer.getString("sdp"))

            val local = c.awaitLocalCandidates(2_500)
            Log.i(TAG, "sending ${local.size} local candidates")
            withContext(Dispatchers.IO) { s.sendIce(local.map { Triple(it.sdpMid, it.sdpMLineIndex, it.sdp) }) }
            val remoteRaw = withContext(Dispatchers.IO) { s.awaitRemoteIce() }
            val remote = RemoteCandidates.build(remoteRaw, RemoteCandidates.consoleAddresses(config), prefs.preferIpv6)
            Log.i(TAG, "remote candidates: ${remote.joinToString { it.sdp }}")
            c.addRemoteCandidates(remote)
            startKeepalive(s)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            Log.e(TAG, "session HTTP error", e)
            end(if (e.code == 401 || e.code == 403) "Xbox sign-in expired. Go back and refresh consoles." else "Remote Play error: ${e.message}")
        } catch (e: Throwable) {
            // Throwable, not Exception: native link errors must end up on screen, not crash.
            Log.e(TAG, "session failed", e)
            end("Couldn't start the stream: ${e.message}")
        }
    }

    /** The console's agent can take a moment to start listening after Provisioned; retry then. */
    private suspend fun exchangeOffer(s: XHomeSession, offer: String): org.json.JSONObject {
        var attempt = 0
        while (true) {
            try {
                withContext(Dispatchers.IO) { s.sendOffer(offer) }
                return withContext(Dispatchers.IO) { s.awaitAnswer() }
            } catch (e: io.github.guitar24t.rmx.xhome.ExchangeException) {
                if (e.code != "AgentNotListening" || ++attempt >= 8) throw e
                Log.w(TAG, "console not listening yet (attempt $attempt); retrying")
                status("Waiting for $consoleName to accept the stream… ($attempt)")
                delay(2_000)
            }
        }
    }

    private suspend fun waitForProvisioned(s: XHomeSession) {
        val deadline = SystemClock.elapsedRealtime() + 120_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val st = withContext(Dispatchers.IO) { s.state() }
            if (st != null) Log.i(TAG, "state: ${st.optString("state")}")
            when (val state = st?.optString("state")) {
                "Provisioned" -> return
                "Failed" -> {
                    val err = st.optJSONObject("errorDetails")
                    val msg = err?.optString("message").orEmpty()
                    throw IllegalStateException(
                        if ("WaitingForServerToRegister" in msg) "$consoleName isn't connected to Xbox network. Check that it's on (or in Sleep mode) with Remote features enabled."
                        else "${err?.optString("code")} $msg"
                    )
                }
                "ReadyToConnect" -> throw IllegalStateException(
                    "The service asked for an extra sign-in step (ReadyToConnect) that RMX doesn't support yet."
                )
                else -> status(if (state == null) "Waiting for $consoleName…" else "Waking $consoleName… ($state)")
            }
            delay(1_000)
        }
        throw IllegalStateException("$consoleName didn't become ready in time.")
    }

    private fun startKeepalive(s: XHomeSession) {
        keepaliveJob?.cancel()
        keepaliveJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(30_000)
                runCatching { s.keepalive() }.onFailure { Log.w(TAG, "keepalive failed: ${it.message}") }
            }
        }
    }

    // ------------------------------------------------------------------ StreamClient.Listener (webrtc thread)

    override fun onPeerState(state: PeerConnection.PeerConnectionState) = runOnUiThread {
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> status("Connected. Waiting for video…")
            PeerConnection.PeerConnectionState.DISCONNECTED -> status("Connection interrupted…")
            PeerConnection.PeerConnectionState.FAILED -> end("Lost the connection to $consoleName.")
            PeerConnection.PeerConnectionState.CLOSED -> end("$consoleName closed the stream.")
            else -> Unit
        }
    }

    override fun onChannelsReady() = runOnUiThread {
        channelsReady = true
        // Controllers that already sent input; others are announced on their first event.
        for (index in tracker.connectedIndices.distinct()) client?.announceGamepad(index, true)
        handler.post(inputTick)
        startVideoWatchdog()
    }

    /**
     * Some sessions (seen after the console woke from sleep) connect but never send video.
     * Ask for a keyframe at 5 s; at 12 s restart the session once.
     */
    private fun startVideoWatchdog() {
        lifecycleScope.launch {
            delay(5_000)
            if (firstFrameSeen || ended) return@launch
            Log.w(TAG, "no video 5 s after setup; requesting keyframe")
            status("Waiting for video from $consoleName…")
            client?.requestKeyframe(ifr = true)
            delay(7_000)
            if (firstFrameSeen || ended) return@launch
            if (restartsLeft-- > 0) {
                Log.w(TAG, "still no video; restarting the session")
                status("No video from $consoleName. Restarting the stream…")
                restartSession()
            } else {
                end("$consoleName connected but didn't send any video.\nGo back and use Restart next to the console, then try again.")
            }
        }
    }

    private suspend fun restartSession() {
        handler.removeCallbacks(inputTick)
        keepaliveJob?.cancel()
        channelsReady = false
        client?.close()
        client = null
        val old = session
        session = null
        withContext(Dispatchers.IO) { runCatching { old?.stop() } }
        delay(2_000)
        runSession()
    }

    override fun onServerDisconnect(reason: String) = runOnUiThread {
        end("$consoleName ended the stream ($reason).")
    }

    override fun onIdleWarning() {
        val s = session ?: return
        app.appScope.launch { runCatching { s.keepalive() } }
        // The console ends idle streams about 2 minutes after this warning unless it sees input.
        runOnUiThread { status("$consoleName thinks you're idle.\nPress any controller button to keep streaming.") }
        idleWarned = true
    }

    override fun onChannelsClosed() = runOnUiThread { end("$consoleName closed the stream.") }

    override fun onRumble(rumble: Rumble) = runOnUiThread { rumble(rumble) }

    override fun onDialog(title: String, text: String, respond: (Boolean) -> Unit) = runOnUiThread {
        tracker.releaseAll()
        AlertDialog.Builder(this)
            .setTitle(title.ifEmpty { consoleName })
            .setMessage(text)
            .setPositiveButton("OK") { _, _ -> respond(true) }
            .setNegativeButton("Cancel") { _, _ -> respond(false) }
            .setOnCancelListener { respond(false) }
            .show()
    }

    // ------------------------------------------------------------------ input

    private val inputTick = object : Runnable {
        override fun run() {
            sendPads()
            handler.postDelayed(this, 16)
        }
    }

    private fun sendPads() {
        val c = client ?: return
        if (idleWarned && tracker.connectedIndices.any { tracker.state(it).buttons != 0 }) {
            idleWarned = false
            statusView.visibility = View.GONE
        }
        if (!channelsReady || menu != null) return
        val pads = tracker.connectedIndices.associateWith { tracker.state(it) }
        c.queueGamepads(pads)
        if (++padPackets % 300 == 1L) Log.d(TAG, "pad tick #$padPackets: ${pads.mapValues { "btn=0x${Integer.toHexString(it.value.buttons)} lx=${"%.2f".format(it.value.leftX)}" }} packets sent=${c.packetsSent}")
    }

    private val showMenuRunnable = Runnable { showMenu() }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (ended) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
                if (event.action == KeyEvent.ACTION_UP) finish()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val fromPad = GamepadState.isGamepad(event.device)
        if (event.repeatCount == 0) Log.d(TAG, "key ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action} dev=${event.deviceId} '${event.device?.name}' pad=$fromPad")
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (!fromPad) {
                if (event.action == KeyEvent.ACTION_UP) showMenu()
                return true
            }
            // Controllers without a View button (e.g. SHIELD's) send Back: it acts as View,
            // and holding it opens the RMX menu.
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                tracker.setButton(event.deviceId, GamepadState.VIEW, true)
                handler.postDelayed(showMenuRunnable, MENU_HOLD_MS)
            } else if (event.action == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(showMenuRunnable)
                tracker.setButton(event.deviceId, GamepadState.VIEW, false)
            }
            return true
        }
        if (fromPad && tracker.onKey(event)) {
            val s = tracker.state(tracker.indexFor(event.deviceId))
            if (s.buttons and MENU_COMBO == MENU_COMBO) showMenu()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        tracker.onMotion(event) || super.dispatchGenericMotionEvent(event)

    override fun onInputDeviceAdded(deviceId: Int) {} // announced on first input instead

    override fun onInputDeviceRemoved(deviceId: Int) {
        tracker.forget(deviceId)?.let { client?.announceGamepad(it, false) }
    }

    override fun onInputDeviceChanged(deviceId: Int) {}

    private fun rumble(r: Rumble) {
        val device = tracker.deviceFor(r.gamepadIndex)?.let(InputDevice::getDevice) ?: return
        val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= 31) device.vibratorManager.defaultVibrator
        else @Suppress("DEPRECATION") device.vibrator
        if (!vibrator.hasVibrator()) return
        val strength = maxOf(r.leftMotor, r.rightMotor)
        if (strength == 0 || r.durationMs == 0) {
            vibrator.cancel()
            return
        }
        val amplitude = (strength * 255 / 100).coerceIn(1, 255)
        val effect = if (vibrator.hasAmplitudeControl()) VibrationEffect.createOneShot(r.durationMs.toLong(), amplitude)
        else VibrationEffect.createOneShot(r.durationMs.toLong(), VibrationEffect.DEFAULT_AMPLITUDE)
        vibrator.vibrate(effect)
    }

    // ------------------------------------------------------------------ menu, status, stats

    private fun showMenu() {
        if (menu != null || ended) return
        handler.removeCallbacks(showMenuRunnable)
        tracker.releaseAll()
        val statsLabel = if (statsView.visibility == View.VISIBLE) "Hide stats" else "Show stats"
        menu = AlertDialog.Builder(this)
            .setTitle(consoleName)
            .setItems(arrayOf("Resume", statsLabel, "Request keyframe", "Restart console", "Disconnect")) { _, which ->
                when (which) {
                    1 -> {
                        val show = statsView.visibility != View.VISIBLE
                        prefs.showStats = show
                        statsView.visibility = if (show) View.VISIBLE else View.GONE
                    }
                    2 -> client?.requestKeyframe(ifr = true)
                    3 -> confirmRestartConsole()
                    4 -> finish()
                }
            }
            .setOnDismissListener { menu = null }
            .show()
    }

    private var statsTicks = 0

    private fun confirmRestartConsole() {
        AlertDialog.Builder(this)
            .setTitle("Restart $consoleName?")
            .setMessage("Ends this stream and fully restarts the console. Anything running on it will be closed.")
            .setPositiveButton("Restart") { _, _ -> restartConsoleAndLeave() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun restartConsoleAndLeave() {
        val id = intent.getStringExtra(EXTRA_SERVER_ID) ?: return finish()
        startActivity(io.github.guitar24t.rmx.ui.MainActivity.restartIntent(this, id, consoleName))
        finish()
    }

    private val statsTick = object : Runnable {
        override fun run() {
            val visible = statsView.visibility == View.VISIBLE
            val logNow = ++statsTicks % 10 == 0 // a stats line in logcat every 10 s, overlay or not
            if (visible || logNow) {
                client?.stats { report ->
                    val text = statsFormatter.format(report)
                    if (logNow) Log.i(TAG, "stats: " + text.replace('\n', '|'))
                    if (visible) runOnUiThread { statsView.text = text }
                }
            }
            handler.postDelayed(this, 1_000)
        }
    }

    private val rendererEvents = object : RendererCommon.RendererEvents {
        override fun onFirstFrameRendered() {
            runOnUiThread {
                firstFrameSeen = true
                if (!ended) statusView.visibility = View.GONE
            }
            client?.stats { report ->
                statsFormatter.format(report)
                Log.i(TAG, "first frame; decoder = ${statsFormatter.lastDecoder}")
            }
        }

        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
            Log.i(TAG, "video ${width}x$height rot=$rotation")
        }
    }

    private fun status(text: String) {
        statusView.text = text
        statusView.visibility = View.VISIBLE
    }

    private fun toastStatus(text: String) {
        status(text)
        handler.postDelayed({ if (!ended) statusView.visibility = View.GONE }, 3_000)
    }

    /** Stop streaming and leave a message up; Back returns to the console list. */
    private fun end(message: String) {
        if (ended) return
        ended = true
        Log.i(TAG, "stream ended: $message")
        menu?.dismiss()
        status("$message\n\nPress Back to return.")
        teardown()
    }

    private fun teardown() {
        handler.removeCallbacks(inputTick)
        keepaliveJob?.cancel()
        channelsReady = false
        client?.close()
        client = null
        val s = session
        session = null
        if (s?.sessionId != null) app.appScope.launch {
            runCatching { s.stop() }.onFailure { Log.w(TAG, "session stop failed: ${it.message}") }
        }
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app (Home, screensaver) ends the stream rather than holding the console.
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        (getSystemService(Context.INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(this)
        teardown()
        renderer.release()
        egl.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RmxStreamUi"
        const val EXTRA_SERVER_ID = "serverId"
        const val EXTRA_NAME = "name"
        private const val MENU_HOLD_MS = 800L
        private const val MENU_COMBO = GamepadState.LEFT_SHOULDER or GamepadState.RIGHT_SHOULDER or
            GamepadState.VIEW or GamepadState.MENU

        fun intent(context: Context, serverId: String, name: String) =
            Intent(context, StreamActivity::class.java)
                .putExtra(EXTRA_SERVER_ID, serverId)
                .putExtra(EXTRA_NAME, name)
    }
}
