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
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import io.github.guitar24t.rmx.xbox.XboxNavigator
import io.github.guitar24t.rmx.xbox.XboxPadListener
import io.github.guitar24t.rmx.xbox.XboxPads
import io.github.guitar24t.rmx.xhome.HttpException
import io.github.guitar24t.rmx.xhome.XHomeSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/**
 * Full-screen Remote Play stream: xHome session setup, native WebRTC with hardware decode
 * straight onto a SurfaceView (or libwebrtc's GL renderer, for comparison), unbatched
 * controller input, rumble, and an optional stats overlay.
 *
 * Exit: Back on the remote, hold Back on a controller, or LB+RB+View+Menu together.
 */
class StreamActivity : ComponentActivity(), StreamClient.Listener, InputManager.InputDeviceListener {
    private val app get() = RmxApp.instance
    private lateinit var prefs: StreamPrefs
    private lateinit var root: FrameLayout
    /** libwebrtc's GL renderer ([VideoPath.WEBRTC]). */
    private var renderer: SurfaceViewRenderer? = null
    /** MediaCodec renders here directly ([VideoPath.DIRECT]). */
    private var surfaceView: SurfaceView? = null
    private val surfaceReady = CompletableDeferred<Surface>()
    private var direct: DirectVideoTarget? = null
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private val egl: EglBase = EglBase.create()
    private val handler = Handler(Looper.getMainLooper())
    private val statsFormatter = StatsFormatter()
    private val tracker = GamepadTracker(
        onAttach = { index, deviceId ->
            val name = if (GamepadTracker.externalPadId(deviceId) != null) "Xbox Wireless Adapter controller" else InputDevice.getDevice(deviceId)?.name
            Log.i(TAG, "controller '$name' → gamepad $index")
            if (channelsReady) client?.announceGamepad(index, true)
        },
        onChange = { _, _ -> sendPads() },
    )

    private var client: StreamClient? = null
    private var session: XHomeSession? = null
    private var keepaliveJob: Job? = null
    private var channelsReady = false
    private var padPackets = 0L
    /** Controller event delivery delay (kernel event timestamp → our handler), keys and sticks apart. */
    private class DispatchStats {
        var events = 0
        var batched = 0
        var msTotal = 0L
        var msMax = 0L
        fun add(delay: Long, isBatched: Boolean) {
            events++
            if (isBatched) batched++
            msTotal += delay
            if (delay > msMax) msMax = delay
        }
        fun take(label: String, showBatched: Boolean): String? {
            if (events == 0) return null
            val text = "$label %.1f/%d ms".format(msTotal.toDouble() / events, msMax) +
                if (showBatched) " (batched %.0f%%)".format(100.0 * batched / events) else ""
            events = 0; batched = 0; msTotal = 0; msMax = 0
            return text
        }
    }
    private val keyDispatch = DispatchStats()
    private val stickDispatch = DispatchStats()
    private var idleWarned = false
    private var firstFrameSeen = false
    private var restartsLeft = 1
    private var stallRestartsLeft = MAX_STALL_RESTARTS
    private var stallNoticed = false
    private var ended = false
    private var menu: AlertDialog? = null
    private val consoleName by lazy { intent.getStringExtra(EXTRA_NAME) ?: "Xbox" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = StreamPrefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // No text input here: without this the window is an IME target, and ViewRootImpl hands
        // every key and joystick event to the keyboard app (Gboard) and waits for it before we
        // see it.
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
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
        if (prefs.tvMode != TvMode.UNCHANGED) {
            val mode = DisplayModes.bestStreamMode(this, prefs.tvMode)
            Log.i(TAG, "display mode → ${mode?.physicalWidth}x${mode?.physicalHeight}@${mode?.refreshRate}")
            DisplayModes.apply(this, mode)
        }

        val video: View = if (prefs.videoPath == VideoPath.DIRECT) {
            SurfaceView(this).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        surfaceReady.complete(holder.surface)
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) {}
                })
            }.also { surfaceView = it }
        } else {
            SurfaceViewRenderer(this).apply {
                init(egl.eglBaseContext, rendererEvents)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                // Let the display hardware scale the decoded frame instead of the GPU.
                setEnableHardwareScaler(true)
            }.also { renderer = it }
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
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            // Focusable so it can hold focus and ask for unbatched controller events.
            isFocusable = true
            isFocusableInTouchMode = true
            addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(statusView, FrameLayout.LayoutParams(-1, -1))
            addView(statsView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(24, 24, 24, 24)
            })
        }
        setContentView(root)
        requestUnbufferedInput()

        (getSystemService(Context.INPUT_SERVICE) as InputManager).registerInputDeviceListener(this, handler)
        XboxPads.listener = xboxPads
        handler.post(statsTick)
        handler.post(stallCheck)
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
            Log.i(TAG, "previous session: ${SessionLog.describePrevious(app)}")
            val stale = withContext(Dispatchers.IO) { s.endStaleSessions() }
            if (stale > 0) {
                status("Closed $stale old session(s). Starting Remote Play…")
                delay(2_000)
            }
            withContext(Dispatchers.IO) {
                s.start(serverId)
                s.sessionId?.let { SessionLog.started(app, it) }
            }
            waitForProvisioned(s)
            val config = withContext(Dispatchers.IO) { s.configuration() }
            Log.i(TAG, "console addresses: ${RemoteCandidates.consoleAddresses(config).keys}")

            status("Connecting…")
            val target = if (prefs.videoPath == VideoPath.DIRECT) {
                val surface = withTimeoutOrNull(5_000) { surfaceReady.await() }
                    ?: throw IllegalStateException("the video surface never appeared")
                DirectVideoTarget(
                    surface,
                    PlayoutBuffer(prefs.bufferMode),
                    onSize = { w, h -> runOnUiThread { fitVideo(w, h) } },
                    onFirstFrame = { onFirstFrame() },
                )
            } else null
            direct = target
            val c = StreamClient(this, egl, renderer, target, prefs, this)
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
            // After a brief interruption video is usually already back: don't put up a
            // "waiting" message that nothing would clear (only a stream's first frame did).
            PeerConnection.PeerConnectionState.CONNECTED ->
                if (!firstFrameSeen) status("Connected. Waiting for video…")
                else if (!stallNoticed) statusView.visibility = View.GONE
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
        sendPads()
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
            session?.let { s -> Log.w(TAG, "no-video diagnostics: " + withContext(Dispatchers.IO) { s.diagnostics() }) }
            if (restartsLeft-- > 0) {
                Log.w(TAG, "still no video; restarting the session")
                status("No video from $consoleName. Restarting the stream…")
                restartSession()
            } else {
                end("$consoleName connected but didn't send any video.\nGo back and use Restart next to the console, then try again.")
            }
        }
    }

    /**
     * Video that stops mid-stream. Short stalls happen in normal use and recover by themselves, so
     * nothing happens for [STALL_NOTICE_MS]; then RMX says so and asks for a keyframe (often how
     * a stream resumes anyway). Only after [STALL_RESTART_MS] without a single frame is the stream
     * considered stuck and the session restarted (at most [MAX_STALL_RESTARTS] times); if video
     * still doesn't come back, the no-video watchdog ends the stream with its message.
     */
    private val stallCheck = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 1_000)
            val c = client ?: return
            val last = c.lastFrameAtMs
            if (ended || !channelsReady || last == 0.0) return
            // Frames are flowing in this session (after a restart, too, on either video path).
            if (!firstFrameSeen) {
                firstFrameSeen = true
                statusView.visibility = View.GONE
            }
            val idle = StreamClock.nowMs() - last
            when {
                idle >= STALL_RESTART_MS -> {
                    Log.w(TAG, "no video for %.0f s".format(idle / 1000))
                    if (stallRestartsLeft-- > 0) {
                        status("Video from $consoleName stopped. Restarting the stream…")
                        stallNoticed = false
                        lifecycleScope.launch { restartSession() }
                    } else {
                        end("$consoleName stopped sending video.\nGo back and use Restart next to the console, then try again.")
                    }
                }
                idle >= STALL_NOTICE_MS && !stallNoticed -> {
                    stallNoticed = true
                    Log.w(TAG, "video stalled for %.0f s; requesting a keyframe".format(idle / 1000))
                    status("Video paused, waiting for $consoleName…")
                    c.requestKeyframe(ifr = true)
                }
                idle < STALL_NOTICE_MS && stallNoticed -> {
                    stallNoticed = false
                    Log.i(TAG, "video resumed")
                    statusView.visibility = View.GONE
                }
            }
        }
    }

    private suspend fun restartSession() {
        keepaliveJob?.cancel()
        channelsReady = false
        firstFrameSeen = false // the new session's no-video watchdog must look for its own frames
        client?.close()
        client = null
        val old = session
        session = null
        withContext(Dispatchers.IO) { old?.let { endSession(it, "restart") } }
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

    /**
     * Android normally batches joystick motion (sticks, triggers, hat d-pads) and delivers it
     * once per display refresh: up to ~16 ms of added delay. Ask for every event as soon as it
     * arrives, as Moonlight does. Only counts for the focused view's chain, so the root holds
     * focus, and it's re-applied whenever the window gets focus back (after menus/dialogs).
     */
    private fun requestUnbufferedInput() {
        if (Build.VERSION.SDK_INT < 30) return
        if (!root.isFocused) root.requestFocus()
        // Reset first: an unchanged value isn't propagated up to the window again.
        root.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_NONE)
        root.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_JOYSTICK or InputDevice.SOURCE_CLASS_BUTTON)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) requestUnbufferedInput()
    }

    /** Input is event-driven: every controller change goes out right away (see StreamClient's queue). */
    private fun sendPads() {
        val c = client ?: return
        if (idleWarned && tracker.connectedIndices.any { tracker.state(it).buttons != 0 }) {
            idleWarned = false
            statusView.visibility = View.GONE
        }
        if (!channelsReady || menu != null) return
        val pads = tracker.connectedIndices.associateWith { tracker.state(it) }
        c.queueGamepads(pads)
        if (++padPackets % 300 == 1L) Log.d(TAG, "pad change #$padPackets: ${pads.mapValues { "btn=0x${Integer.toHexString(it.value.buttons)} lx=${"%.2f".format(it.value.leftX)}" }} packets sent=${c.packetsSent}")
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
        if (fromPad) keyDispatch.add(SystemClock.uptimeMillis() - event.eventTime, false)
        // Logged after the event is handled (and sent), not before.
        if (event.repeatCount == 0) handler.post {
            Log.d(TAG, "key ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action} dev=${event.deviceId} '${event.device?.name}' pad=$fromPad")
        }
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

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (tracker.onMotion(event)) {
            // A batched event carries the older samples as history; its first sample is the oldest.
            val oldest = if (event.historySize > 0) event.getHistoricalEventTime(0) else event.eventTime
            stickDispatch.add(SystemClock.uptimeMillis() - oldest, event.historySize > 0)
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    /** Since the last call: average/max delivery delay (keys, sticks) and share of batched stick events. */
    private fun takeDispatchStats(): String {
        val parts = listOfNotNull(keyDispatch.take("keys", false), stickDispatch.take("sticks", true))
        return if (parts.isEmpty()) "delivery: no controller events" else "delivery " + parts.joinToString(" · ")
    }

    override fun onInputDeviceAdded(deviceId: Int) {} // announced on first input instead

    override fun onInputDeviceRemoved(deviceId: Int) {
        tracker.forget(deviceId)?.let { client?.announceGamepad(it, false) }
    }

    override fun onInputDeviceChanged(deviceId: Int) {}

    /** Adapter controllers currently driving a dialog instead of the stream (UI thread). */
    private val navigatingPads = HashSet<Int>()

    /** Controllers on the Xbox Wireless Adapter (RMX's own driver); events arrive on its thread. */
    private val xboxPads = object : XboxPadListener {
        override fun onPadConnected(padId: Int, name: String) = runOnUiThread {
            tracker.indexFor(GamepadTracker.externalDeviceId(padId))
        }

        override fun onPadState(padId: Int, state: GamepadState) = runOnUiThread {
            // A dialog over the stream (RMX's menu, a console prompt) or the end screen has
            // focus: the controller drives it like a remote instead of the console.
            if (ended || !hasWindowFocus()) {
                navigatingPads += padId
                XboxNavigator.onPadState(padId, state)
                return@runOnUiThread
            }
            if (navigatingPads.remove(padId)) XboxNavigator.release(padId)
            tracker.externalState(padId, state)
            if (state.buttons and MENU_COMBO == MENU_COMBO) showMenu()
        }

        override fun onPadDisconnected(padId: Int) = runOnUiThread {
            tracker.forget(GamepadTracker.externalDeviceId(padId))?.let { client?.announceGamepad(it, false) }
        }
    }

    private fun rumble(r: Rumble) {
        val deviceId = tracker.deviceFor(r.gamepadIndex) ?: return
        GamepadTracker.externalPadId(deviceId)?.let { padId ->
            XboxPads.control?.rumble(padId, r.leftMotor, r.rightMotor, r.leftTrigger, r.rightTrigger, r.durationMs)
            return
        }
        val device = InputDevice.getDevice(deviceId) ?: return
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

    private var dispatchSummary = ""

    private val statsTick = object : Runnable {
        override fun run() {
            val visible = statsView.visibility == View.VISIBLE
            val logNow = ++statsTicks % 10 == 0 // a stats line in logcat every 10 s, overlay or not
            if (visible || logNow) {
                // Dispatch stats cover the last overlay second, or the last 10 s when only logging.
                dispatchSummary = takeDispatchStats()
                val c = client
                val target = direct
                val extras = listOfNotNull(
                    if (target != null) "render: direct · ${target.buffer.describe()}" else "render: WebRTC GL renderer",
                    target?.describeDisplay(),
                    c?.let { "input: ${it.inputStats.describe()}" },
                    dispatchSummary,
                )
                val size = target?.takeIf { it.width > 0 }?.let { it.width to it.height }
                c?.stats { report ->
                    val text = statsFormatter.format(report, size, extras)
                    if (logNow) Log.i(TAG, "stats: " + text.replace('\n', '|'))
                    if (visible) runOnUiThread { statsView.text = text }
                }
            }
            handler.postDelayed(this, 1_000)
        }
    }

    /** Any thread. */
    private fun onFirstFrame() {
        runOnUiThread {
            firstFrameSeen = true
            if (!ended) statusView.visibility = View.GONE
        }
        client?.stats { report ->
            statsFormatter.format(report)
            Log.i(TAG, "first frame; decoder = ${statsFormatter.lastDecoder}")
        }
    }

    /** Direct path: size the SurfaceView to the video's aspect ratio, centered (letterboxed). */
    private fun fitVideo(w: Int, h: Int) {
        val v = surfaceView ?: return
        val cw = root.width
        val ch = root.height
        if (w <= 0 || h <= 0 || cw <= 0 || ch <= 0) return
        val scale = minOf(cw.toFloat() / w, ch.toFloat() / h)
        v.layoutParams = FrameLayout.LayoutParams((w * scale).toInt(), (h * scale).toInt(), Gravity.CENTER)
        Log.i(TAG, "video ${w}x$h → view ${(w * scale).toInt()}x${(h * scale).toInt()}")
    }

    private val rendererEvents = object : RendererCommon.RendererEvents {
        override fun onFirstFrameRendered() = onFirstFrame()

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
        keepaliveJob?.cancel()
        channelsReady = false
        client?.close()
        client = null
        val s = session
        session = null
        if (s?.sessionId != null) app.appScope.launch { endSession(s, "closed") }
    }

    /** IO thread: ends the session on the service and records how it ended. */
    private fun endSession(s: XHomeSession, reason: String) {
        val id = s.sessionId ?: return
        val ok = s.stop()
        SessionLog.ended(app, id, if (ok) "ended cleanly ($reason)" else "end request failed ($reason)")
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app (Home, screensaver) ends the stream rather than holding the console.
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        if (XboxPads.listener === xboxPads) XboxPads.listener = null
        handler.removeCallbacksAndMessages(null)
        (getSystemService(Context.INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(this)
        teardown()
        renderer?.release()
        egl.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RmxStreamUi"
        const val EXTRA_SERVER_ID = "serverId"
        const val EXTRA_NAME = "name"
        private const val MENU_HOLD_MS = 800L
        private const val STALL_NOTICE_MS = 8_000.0
        private const val STALL_RESTART_MS = 20_000.0
        private const val MAX_STALL_RESTARTS = 2
        private const val MENU_COMBO = GamepadState.LEFT_SHOULDER or GamepadState.RIGHT_SHOULDER or
            GamepadState.VIEW or GamepadState.MENU

        fun intent(context: Context, serverId: String, name: String) =
            Intent(context, StreamActivity::class.java)
                .putExtra(EXTRA_SERVER_ID, serverId)
                .putExtra(EXTRA_NAME, name)
    }
}
