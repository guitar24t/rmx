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
import io.github.guitar24t.rmx.stream.H264Profile
import io.github.guitar24t.rmx.stream.StreamActivity
import io.github.guitar24t.rmx.stream.StreamPrefs
import io.github.guitar24t.rmx.xhome.StreamResolution
import io.github.guitar24t.rmx.xhome.Console
import io.github.guitar24t.rmx.xhome.HttpException
import io.github.guitar24t.rmx.xhome.Region
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val app get() = RmxApp.instance
    private lateinit var status: android.widget.TextView
    private lateinit var consoleList: LinearLayout
    private var silentAttempted = false

    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) refresh() else render("Not signed in.", emptyList())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refresh()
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
        fun labels() {
            resButton.text = "Quality: ${prefs.resolution.label}"
            profileButton.text = "H.264: ${prefs.profile.label}"
            displayButton.text = "TV mode: ${if (prefs.matchDisplay) "60 Hz while streaming" else "unchanged"}"
            statsButton.text = "Stats: ${if (prefs.showStats) "on" else "off"}"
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
        displayButton = tvButton("") { prefs.matchDisplay = !prefs.matchDisplay; labels() }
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
        labels()
        for (b in listOf(resButton, profileButton, displayButton, latencyButton, statsButton)) settings.addWithMargin(b, end = dp(16))
        root.addWithMargin(settings, bottom = dp(24))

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
        for (c in consoles) {
            val state = when {
                c.isOn -> "On"
                c.isStandby -> "Standby"
                else -> c.powerState
            }
            val b = tvButton("${c.deviceName}   ·   ${c.consoleType}   ·   $state") {
                startActivity(StreamActivity.intent(this, c.serverId, c.deviceName))
            }
            consoleList.addWithMargin(b, bottom = dp(12))
        }
        consoleList.getChildAt(0)?.requestFocus()
    }

    companion object {
        private const val TAG = "RmxMain"
    }
}
