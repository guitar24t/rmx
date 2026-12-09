package io.github.guitar24t.rmx.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import io.github.guitar24t.rmx.BuildConfig
import io.github.guitar24t.rmx.RmxApp
import io.github.guitar24t.rmx.auth.LoginActivity
import io.github.guitar24t.rmx.stream.BufferMode
import io.github.guitar24t.rmx.stream.H264Profile
import io.github.guitar24t.rmx.stream.StreamActivity
import io.github.guitar24t.rmx.stream.StreamPrefs
import io.github.guitar24t.rmx.stream.TvMode
import io.github.guitar24t.rmx.stream.VideoPath
import io.github.guitar24t.rmx.xbox.XboxAdapter
import io.github.guitar24t.rmx.xbox.XboxPads
import io.github.guitar24t.rmx.xhome.StreamResolution
import android.app.AlertDialog
import io.github.guitar24t.rmx.xhome.Console
import io.github.guitar24t.rmx.xhome.ConsoleControl
import io.github.guitar24t.rmx.xhome.HttpException
import io.github.guitar24t.rmx.xhome.Region
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val app get() = RmxApp.instance
    private lateinit var status: android.widget.TextView
    private lateinit var consoleList: LinearLayout
    private var silentAttempted = false
    private lateinit var xboxStatus: android.widget.TextView
    private lateinit var xboxPair: android.widget.Button
    private val xboxTick = object : Runnable {
        override fun run() {
            val n = XboxPads.connectedCount
            xboxStatus.text = "Xbox adapter: ${XboxPads.status}" + if (n > 0) " · $n controller${if (n == 1) "" else "s"}" else ""
            xboxPair.text = if (XboxAdapter.isPairing) "Stop pairing" else "Pair controller"
            xboxPair.isEnabled = XboxAdapter.isRunning
            xboxStatus.postDelayed(this, 1_000)
        }
    }

    override fun onResume() {
        super.onResume()
        XboxAdapter.scan()
        xboxStatus.removeCallbacks(xboxTick)
        xboxStatus.post(xboxTick)
    }

    override fun onPause() {
        super.onPause()
        xboxStatus.removeCallbacks(xboxTick)
    }

    /** A restart waiting on a sign-in refresh (the console-control token wasn't captured yet). */
    private var pendingRestart: Pair<String, String>? = null
    private var lastConsoles: List<Console> = emptyList()

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val pending = pendingRestart
        pendingRestart = null
        when {
            r.resultCode != RESULT_OK -> render("Not signed in.", emptyList())
            pending != null -> restartConsole(pending.first, pending.second, retried = true)
            else -> refresh()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            XboxAdapter.scan() // USB access was just granted through the "open RMX?" prompt
            return
        }
        if (intent.action == ACTION_RESTART) {
            val id = intent.getStringExtra(EXTRA_SERVER_ID) ?: return
            restartConsole(id, intent.getStringExtra(EXTRA_NAME) ?: "Xbox")
            return
        }
        refresh()
    }

    private fun confirmRestart(c: Console) {
        AlertDialog.Builder(this)
            .setTitle("Restart ${c.deviceName}?")
            .setMessage("This fully restarts the console. Anything running on it, including suspended games, will be closed.")
            .setPositiveButton("Restart") { _, _ -> restartConsole(c.serverId, c.deviceName) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Power › Reboot through Xbox console control; refreshes sign-in once if the token is missing or rejected. */
    private fun restartConsole(serverId: String, name: String, retried: Boolean = false) {
        val tokens = app.tokens
        if (!tokens.hasXblToken) {
            if (retried) {
                status.text = "Couldn't get permission to control $name. Try Sign in, then Restart again."
                return
            }
            pendingRestart = serverId to name
            status.text = "Getting permission to control $name…"
            login.launch(LoginActivity.intent(this, silent = true))
            return
        }
        status.text = "Restarting $name…"
        lifecycleScope.launch {
            try {
                val cc = ConsoleControl(app.http, tokens.xblUserHash!!, tokens.xblToken!!)
                val device = cc.resolve(serverId, name)
                    ?: throw IllegalStateException("$name isn't in your account's console list")
                Log.i(TAG, "restart: xHome $serverId → XCCS ${device.id} '${device.name}' (${device.powerState})")
                cc.reboot(device.id)
                status.text = "$name is restarting. Give it about a minute, then pick it again."
                render(status.text.toString(), lastConsoles)
            } catch (e: HttpException) {
                Log.w(TAG, "restart failed", e)
                if ((e.code == 401 || e.code == 403) && !retried) {
                    tokens.xblToken = null
                    restartConsole(serverId, name, retried = false)
                } else {
                    status.text = "Couldn't restart $name: ${e.message}"
                }
            } catch (e: Exception) {
                Log.w(TAG, "restart failed", e)
                status.text = "Couldn't restart $name: ${e.message}"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(48)
        val root = column(pad)
        root.addWithMargin(label("RMX · Xbox Remote Play", 30f, bold = true), bottom = dp(4))
        root.addWithMargin(label("v${BuildConfig.VERSION_NAME} · native stream, hardware decode", 15f, muted = true), bottom = dp(24))

        val actions = row()
        actions.addWithMargin(tvButton("Refresh consoles") { refresh() }, end = dp(16))
        actions.addWithMargin(tvButton("Sign in") { login.launch(LoginActivity.intent(this, silent = false)) }, end = dp(16))
        actions.addWithMargin(tvButton("Diagnostics") { startActivity(Intent(this, DiagnosticsActivity::class.java)) }, end = dp(16))
        actions.addWithMargin(tvButton("Sign out") {
            LoginActivity.signOut(this)
            render("Signed out.", emptyList())
        })
        root.addWithMargin(actions, bottom = dp(16))

        val prefs = StreamPrefs(this)
        val settings = row()
        lateinit var resButton: android.widget.Button
        lateinit var profileButton: android.widget.Button
        lateinit var displayButton: android.widget.Button
        lateinit var statsButton: android.widget.Button
        lateinit var latencyButton: android.widget.Button
        lateinit var pathButton: android.widget.Button
        lateinit var bufferButton: android.widget.Button
        fun labels() {
            resButton.text = "Quality: ${prefs.resolution.label}"
            profileButton.text = "H.264: ${prefs.profile.label}"
            displayButton.text = "TV mode: ${prefs.tvMode.label}"
            statsButton.text = "Stats: ${if (prefs.showStats) "on" else "off"}"
            pathButton.text = "Video: ${prefs.videoPath.label}"
            bufferButton.text = "Buffer: ${if (prefs.videoPath == VideoPath.DIRECT) prefs.bufferMode.label else "n/a (direct only)"}"
            latencyButton.text = "Latency: ${listOfNotNull("LL decode".takeIf { prefs.lowLatencyDecode }, "TV game mode".takeIf { prefs.gameMode }).ifEmpty { listOf("standard") }.joinToString(" + ")}"
        }
        resButton = tvButton("") {
            val all = StreamResolution.entries
            prefs.resolution = all[(all.indexOf(prefs.resolution) + 1) % all.size]; labels()
        }
        profileButton = tvButton("") {
            val all = H264Profile.entries
            prefs.profile = all[(all.indexOf(prefs.profile) + 1) % all.size]; labels()
        }
        displayButton = tvButton("") {
            val all = TvMode.entries
            prefs.tvMode = all[(all.indexOf(prefs.tvMode) + 1) % all.size]; labels()
        }
        statsButton = tvButton("") { prefs.showStats = !prefs.showStats; labels() }
        latencyButton = tvButton("") {
            // Cycle: both on → decode only → game mode only → both off.
            val (ll, gm) = prefs.lowLatencyDecode to prefs.gameMode
            when {
                ll && gm -> { prefs.gameMode = false }
                ll -> { prefs.lowLatencyDecode = false; prefs.gameMode = true }
                gm -> { prefs.gameMode = false }
                else -> { prefs.lowLatencyDecode = true; prefs.gameMode = true }
            }
            labels()
        }
        pathButton = tvButton("") {
            val all = VideoPath.entries
            prefs.videoPath = all[(all.indexOf(prefs.videoPath) + 1) % all.size]; labels()
        }
        bufferButton = tvButton("") {
            val all = BufferMode.entries
            prefs.bufferMode = all[(all.indexOf(prefs.bufferMode) + 1) % all.size]; labels()
        }
        labels()
        for (b in listOf(resButton, profileButton, displayButton, latencyButton, statsButton)) settings.addWithMargin(b, end = dp(16))
        root.addWithMargin(settings, bottom = dp(16))
        val videoSettings = row()
        for (b in listOf(pathButton, bufferButton)) videoSettings.addWithMargin(b, end = dp(16))
        root.addWithMargin(videoSettings, bottom = dp(16))

        // Xbox Wireless Adapter (RMX's own driver; controllers work inside RMX).
        val xboxRow = row()
        xboxStatus = label("", 16f, muted = true)
        xboxPair = tvButton("") { XboxAdapter.setPairing(!XboxAdapter.isPairing) }
        xboxRow.addWithMargin(xboxPair, end = dp(16))
        xboxRow.addWithMargin(xboxStatus)
        root.addWithMargin(xboxRow, bottom = dp(24))

        status = label("", 18f, muted = true)
        root.addWithMargin(status, bottom = dp(16))
        consoleList = column()
        root.addView(consoleList)

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    private fun refresh() {
        val tokens = app.tokens
        if (!tokens.hasGsToken) {
            if (tokens.hasGssvToken) {
                exchangeAndList()
            } else if (!silentAttempted) {
                silentAttempted = true
                render("Refreshing Xbox sign-in…", emptyList())
                login.launch(LoginActivity.intent(this, silent = true))
            } else {
                render("Sign in with your Microsoft account to see your consoles.", emptyList())
            }
            return
        }
        render("Finding consoles…", emptyList())
        lifecycleScope.launch {
            try {
                val regions = Region.listFromJson(tokens.regionsJson)
                val (server, consoles) = app.api.consoles(tokens.gsToken!!, regions)
                tokens.serverBaseUri = server
                // Debug builds: `am start … --ez autostart true` streams the first console, for testing over adb.
                if (BuildConfig.DEBUG && intent.getBooleanExtra("autostart", false) && consoles.isNotEmpty()) {
                    intent.removeExtra("autostart")
                    val prefs = StreamPrefs(this@MainActivity)
                    if (intent.hasExtra("ll")) prefs.lowLatencyDecode = intent.getBooleanExtra("ll", true)
                    if (intent.hasExtra("gamemode")) prefs.gameMode = intent.getBooleanExtra("gamemode", true)
                    intent.getStringExtra("res")?.let { r -> StreamResolution.entries.firstOrNull { it.name == r }?.let { prefs.resolution = it } }
                    intent.getStringExtra("path")?.let { v -> VideoPath.entries.firstOrNull { it.name == v }?.let { prefs.videoPath = it } }
                    intent.getStringExtra("buffer")?.let { v -> BufferMode.entries.firstOrNull { it.name == v }?.let { prefs.bufferMode = it } }
                    intent.getStringExtra("tvmode")?.let { v -> TvMode.entries.firstOrNull { it.name == v }?.let { prefs.tvMode = it } }
                    startActivity(StreamActivity.intent(this@MainActivity, consoles[0].serverId, consoles[0].deviceName))
                }
                render(if (consoles.isEmpty()) "No consoles found. Enable Remote Play on your Xbox (Settings › Devices & connections › Remote features)." else "Pick a console:", consoles)
            } catch (e: HttpException) {
                if (e.code == 401 || e.code == 403) {
                    tokens.gsToken = null
                    refresh()
                } else {
                    render("Couldn't list consoles: ${e.message}", emptyList())
                }
            } catch (e: Exception) {
                Log.w(TAG, "console list failed", e)
                render("Couldn't list consoles: ${e.message}", emptyList())
            }
        }
    }

    private fun exchangeAndList() {
        render("Connecting to Remote Play…", emptyList())
        lifecycleScope.launch {
            val tokens = app.tokens
            try {
                val auth = app.api.login(tokens.gssvToken!!)
                tokens.gsToken = auth.gsToken
                tokens.gsExpiresAt = System.currentTimeMillis() + auth.expiresInSec * 1000
                tokens.regionsJson = Region.listToJson(auth.regions)
                refresh()
            } catch (e: Exception) {
                Log.w(TAG, "xHome login failed", e)
                tokens.gssvToken = null
                refresh()
            }
        }
    }

    private fun render(message: String, consoles: List<Console>) {
        status.text = message
        consoleList.removeAllViews()
        lastConsoles = consoles
        for (c in consoles) {
            val state = when {
                c.isOn -> "On"
                c.isStandby -> "Standby"
                else -> c.powerState
            }
            val line = row()
            line.addWithMargin(tvButton("${c.deviceName}   ·   ${c.consoleType}   ·   $state") {
                startActivity(StreamActivity.intent(this, c.serverId, c.deviceName))
            }, end = dp(16))
            line.addWithMargin(tvButton("Restart") { confirmRestart(c) })
            consoleList.addWithMargin(line, bottom = dp(12))
        }
        ((consoleList.getChildAt(0) as? LinearLayout)?.getChildAt(0))?.requestFocus()
    }

    companion object {
        private const val TAG = "RmxMain"
        const val ACTION_RESTART = "io.github.guitar24t.rmx.RESTART_CONSOLE"
        const val EXTRA_SERVER_ID = "serverId"
        const val EXTRA_NAME = "name"

        fun restartIntent(context: android.content.Context, serverId: String, name: String) =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_RESTART)
                .putExtra(EXTRA_SERVER_ID, serverId)
                .putExtra(EXTRA_NAME, name)
    }
}
