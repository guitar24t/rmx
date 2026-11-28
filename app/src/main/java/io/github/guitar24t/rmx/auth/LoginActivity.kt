package io.github.guitar24t.rmx.auth

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.github.guitar24t.rmx.RmxApp
import io.github.guitar24t.rmx.xhome.Region
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONTokener
import java.time.Instant

/**
 * Signs in on Microsoft's own xbox.com pages (we never see the password) and lifts the
 * Xbox Live gssv token out of the page's localStorage, the same place Better xCloud reads it.
 * The WebView is used only here; streaming itself is fully native.
 *
 * With [EXTRA_SILENT], the page loads behind a progress screen so an existing Microsoft session
 * can refresh the token without user input; it shows the page if a real sign-in is needed.
 */
class LoginActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false
    private var exchanging = false
    private var silent = false
    private var startedAt = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        silent = intent.getBooleanExtra(EXTRA_SILENT, false)
        startedAt = System.currentTimeMillis()

        web = WebView(this)
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = true
            // Microsoft's sign-in rejects some embedded-browser user agents; present as desktop Edge.
            userAgentString = DESKTOP_UA
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = false
        }

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xE60E1210.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            text = "Checking Xbox sign-in…"
        }
        val root = FrameLayout(this).apply {
            addView(web, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(root)
        if (!silent) status.visibility = View.GONE

        web.loadUrl(START_URL)
        handler.postDelayed(poller, 1500)
    }

    private val poller = object : Runnable {
        override fun run() {
            if (finished) return
            if (!exchanging) web.evaluateJavascript(EXTRACT_JS, ::onExtract)
            // A silent refresh that hasn't produced a token quickly needs the user.
            if (silent && status.visibility == View.VISIBLE &&
                System.currentTimeMillis() - startedAt > SILENT_TIMEOUT_MS
            ) {
                status.visibility = View.GONE
            }
            handler.postDelayed(this, 1500)
        }
    }

    private fun onExtract(raw: String?) {
        if (finished || exchanging || raw == null || raw == "null") return
        // evaluateJavascript hands back a JSON-encoded value; our script returns a JSON string.
        val inner = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return
        val o = runCatching { JSONObject(inner) }.getOrNull() ?: return
        if (o.has("error")) {
            // SecurityError is expected while the page is on login.live.com (no xbox.com storage there).
            val err = o.optString("error")
            if (!err.startsWith("SecurityError")) Log.w(TAG, "token extract error: $err")
            return
        }
        val token = o.optString("token").takeIf { it.isNotEmpty() } ?: return
        val exp = parseExp(o.optString("exp"))
        Log.i(TAG, "gssv token found (source=${o.optString("src")}, exp=$exp)")
        o.optJSONObject("xbl")?.let { x ->
            val t = x.optString("token")
            val uhs = x.optString("uhs")
            if (t.isNotEmpty() && uhs.isNotEmpty()) {
                RmxApp.instance.tokens.apply {
                    xblToken = t
                    xblUserHash = uhs
                    xblExpiresAt = parseExp(x.optString("exp"))
                }
                Log.i(TAG, "xboxlive.com token found (console control)")
            }
        }
        exchange(token, exp)
    }

    private fun parseExp(v: String?): Long =
        v?.takeIf { it.isNotEmpty() && it != "null" }?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L

    private fun exchange(gssv: String, exp: Long) {
        exchanging = true
        status.text = "Signed in. Connecting to Remote Play…"
        status.visibility = View.VISIBLE
        lifecycleScope.launch {
            val app = RmxApp.instance
            try {
                val auth = app.api.login(gssv)
                app.tokens.apply {
                    gssvToken = gssv
                    gssvExpiresAt = exp
                    gsToken = auth.gsToken
                    gsExpiresAt = System.currentTimeMillis() + auth.expiresInSec * 1000
                    regionsJson = Region.listToJson(auth.regions)
                }
                finished = true
                setResult(Activity.RESULT_OK)
                finish()
            } catch (e: Exception) {
                Log.w(TAG, "xHome login failed", e)
                status.text = "Remote Play login failed: ${e.message}\nRetrying…"
                handler.postDelayed({ exchanging = false }, 5000)
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    companion object {
        private const val TAG = "RmxLogin"
        const val EXTRA_SILENT = "silent"
        private const val SILENT_TIMEOUT_MS = 20_000L
        private const val START_URL = "https://www.xbox.com/en-US/play/consoles"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/142.0.0.0 Safari/537.36 Edg/142.0.0.0"

        fun intent(context: Context, silent: Boolean) =
            Intent(context, LoginActivity::class.java).putExtra(EXTRA_SILENT, silent)

        /** Forget the Microsoft session and every stored token. */
        fun signOut(context: Context) {
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            RmxApp.instance.tokens.clear()
        }

        /**
         * Returns {token, exp, src, xbl?} as a JSON string: the gssv token (Remote Play) and,
         * when present, the http://xboxlive.com token with its user hash (console control).
         */
        private val EXTRACT_JS = """
            (function () {
              try {
                var now = Date.now();
                var gssv = null, xbl = null;
                var raw = localStorage.getItem('xboxcom_xbl_user_info');
                if (raw) {
                  var info = JSON.parse(raw);
                  var t = info && info.tokens && info.tokens['http://gssv.xboxlive.com/'];
                  if (t && t.token) gssv = { token: t.token, exp: t.expiration || t.NotAfter || null, src: 'xboxcom_xbl_user_info' };
                }
                for (var i = 0; i < localStorage.length; i++) {
                  var key = localStorage.key(i);
                  if (key.indexOf('Auth.User.') !== 0) continue;
                  var user = JSON.parse(localStorage.getItem(key));
                  var tokens = (user && user.tokens) || [];
                  for (var j = 0; j < tokens.length; j++) {
                    var tk = tokens[j];
                    var d = tk.tokenData || {};
                    if (!d.token || (d.expiration && new Date(d.expiration).getTime() <= now)) continue;
                    var rp = tk.relyingParty || '';
                    if (!gssv && rp.indexOf('gssv.xboxlive.com') >= 0) gssv = { token: d.token, exp: d.expiration || null, src: 'Auth.User' };
                    if (!xbl && rp === 'http://xboxlive.com' && d.userHash) xbl = { token: d.token, uhs: d.userHash, exp: d.expiration || null };
                  }
                }
                if (!gssv) return null;
                gssv.xbl = xbl;
                return JSON.stringify(gssv);
              } catch (e) {
                return JSON.stringify({ error: String(e) });
              }
            })();
        """.trimIndent()
    }
}
