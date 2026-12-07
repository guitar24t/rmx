package io.github.guitar24t.rmx.xhome

import android.util.Log
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

class ExchangeException(val kind: String, val code: String, message: String) :
    Exception("$kind exchange failed: $code $message")

/** Stream resolution as the xHome service understands it: chosen by the reported client OS. */
enum class StreamResolution(val label: String, val osName: String) {
    P720("720p", "android"),
    P1080("1080p", "windows"),
    P1080_HQ("1080p HQ", "tizen"),
}

/**
 * One Remote Play session's REST side: start, state, configuration, SDP/ICE exchange,
 * keepalive and stop. All calls block; run them on Dispatchers.IO.
 *
 * Request shapes follow Greenlight's desktop client and Better xCloud's xHome interceptor.
 */
class XHomeSession(
    private val api: XHomeApi,
    baseUri: String,
    private val gsToken: String,
    private val resolution: StreamResolution,
) {
    private val base = baseUri.trimEnd('/')
    var sessionPath: String? = null
        private set
    var sessionId: String? = null
        private set

    private val headers: Map<String, String> = mapOf(
        "Accept" to "application/json",
        "X-Gssv-Client" to "XboxComBrowser",
        "X-MS-Device-Info" to deviceInfo(resolution.osName),
    )

    private var offerCount = 0

    private fun url(suffix: String) = "$base/${sessionPath ?: error("no session")}/$suffix"

    /**
     * Ends any sessions this account still has open (e.g. after a crash). The console's streaming
     * agent serves one client at a time, and a stale session leaves it "not listening".
     */
    fun endStaleSessions(): Int {
        val text = runCatching { api.get("$base/v5/sessions/home/active", gsToken, headers) }
            .onFailure { Log.w(TAG, "active sessions unavailable: ${it.message}") }
            .getOrNull() ?: return 0
        Log.i(TAG, "active sessions: ${text.take(500).ifBlank { "(empty response)" }}")
        if (text.isBlank()) return 0
        val list: JSONArray = when (val v = org.json.JSONTokener(text).nextValue()) {
            is JSONArray -> v
            is JSONObject -> v.optJSONArray("sessions") ?: v.optJSONArray("results") ?: JSONArray().put(v)
            else -> JSONArray()
        }
        var ended = 0
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val path = o.optString("sessionPath").trimStart('/')
            val id = o.optString("sessionId").ifEmpty { path.substringAfterLast('/') }
            if (id.isEmpty()) continue
            runCatching { api.delete("$base/v5/sessions/home/$id", gsToken, headers) }
                .onSuccess { ended++; Log.i(TAG, "ended stale session $id: HTTP $it") }
                .onFailure { Log.w(TAG, "couldn't end session $id: ${it.message}") }
        }
        return ended
    }

    fun start(serverId: String): JSONObject {
        val tzMinutes = -TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val body = JSONObject()
            .put("clientSessionId", "")
            .put("titleId", "")
            .put("systemUpdateGroup", "")
            .put(
                "settings", JSONObject()
                    .put("nanoVersion", "V3;WebrtcTransport.dll")
                    .put("enableOptionalDataCollection", false)
                    .put("enableTextToSpeech", false)
                    .put("highContrast", 0)
                    .put("locale", Locale.getDefault().toLanguageTag())
                    .put("useIceConnection", false)
                    .put("timezoneOffsetMinutes", tzMinutes)
                    .put("sdkType", "web")
                    .put("osName", resolution.osName)
            )
            .put("serverId", serverId)
            .put("fallbackRegionNames", JSONArray())
        val o = JSONObject(api.post("$base/v5/sessions/home/play", body.toString(), gsToken, headers))
        sessionPath = o.getString("sessionPath").trimStart('/')
        sessionId = o.optString("sessionId").ifEmpty { sessionPath!!.substringAfterLast('/') }
        Log.i(TAG, "session started: $sessionPath (state ${o.optString("state")})")
        return o
    }

    /** Current state JSON, or null while the service answers 204 (not ready). */
    fun state(): JSONObject? = api.get(url("state"), gsToken, headers).takeIf { it.isNotBlank() }?.let(::JSONObject)

    /** Console addresses and other stream settings; optional, so failures return null. */
    fun configuration(): JSONObject? = runCatching {
        api.get(url("configuration"), gsToken, headers).takeIf { it.isNotBlank() }?.let(::JSONObject)
    }.onFailure { Log.w(TAG, "configuration unavailable: ${it.message}") }.getOrNull()

    fun sendOffer(sdp: String) {
        val config = JSONObject()
            .put(
                "chatConfiguration", JSONObject()
                    .put("bytesPerSample", 2)
                    .put("expectedClipDurationMs", 20)
                    .put("format", JSONObject().put("codec", "opus").put("container", "webm"))
                    .put("numChannels", 1)
                    .put("sampleFrequencyHz", 24000)
            )
            .put("chat", versions(1, 1))
            .put("control", versions(1, 3))
            .put("input", versions(1, 8))
            .put("message", versions(1, 1))
        val body = JSONObject().put("messageType", "offer").put("sdp", sdp)
            .put("requestId", (++offerCount).toString()).put("configuration", config)
        api.post(url("sdp"), body.toString(), gsToken, headers)
    }

    /** Polls until the console's SDP answer arrives; returns the parsed exchangeResponse. */
    suspend fun awaitAnswer(timeoutMs: Long = 20_000): JSONObject =
        JSONObject(awaitExchange("sdp", timeoutMs))

    /** [candidates] are (sdpMid, sdpMLineIndex, "candidate:…") triples from libwebrtc. */
    fun sendIce(candidates: List<Triple<String, Int, String>>) {
        val list = JSONArray()
        candidates.forEach { (mid, index, sdp) ->
            list.put(JSONObject().put("candidate", sdp).put("sdpMLineIndex", index).put("sdpMid", mid))
        }
        val body = JSONObject().put("messageType", "iceCandidate").put("candidate", list)
        try {
            api.post(url("ice"), body.toString(), gsToken, headers)
        } catch (e: HttpException) {
            if (e.code !in 400..499) throw e
            // Some service versions want the list as a JSON string, like other exchange fields.
            Log.w(TAG, "ICE POST rejected (${e.code}); retrying with stringified candidates")
            body.put("candidate", list.toString())
            api.post(url("ice"), body.toString(), gsToken, headers)
        }
    }

    suspend fun awaitRemoteIce(timeoutMs: Long = 20_000): JSONArray =
        JSONArray(awaitExchange("ice", timeoutMs))

    fun keepalive() {
        api.post(url("keepalive"), "{}", gsToken, headers)
    }

    /** Ends the session on the service; logs and returns whether it succeeded. */
    fun stop(): Boolean {
        val id = sessionId ?: return true
        return runCatching { api.delete("$base/v5/sessions/home/$id", gsToken, headers) }
            .onSuccess { Log.i(TAG, "session $id ended: HTTP $it") }
            .onFailure { Log.w(TAG, "ending session $id failed: ${it.message}") }
            .isSuccess
    }

    /** For diagnostics: the session's state and the service's active-session list, as returned. */
    fun diagnostics(): String {
        val state = runCatching { api.get(url("state"), gsToken, headers) }.getOrElse { "error: ${it.message}" }
        val active = runCatching { api.get("$base/v5/sessions/home/active", gsToken, headers) }.getOrElse { "error: ${it.message}" }
        return "state=${state.take(600).ifBlank { "(empty)" }} active=${active.take(600).ifBlank { "(empty)" }}"
    }

    private suspend fun awaitExchange(kind: String, timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val text = api.get(url(kind), gsToken, headers)
            if (text.isNotBlank()) {
                val o = JSONObject(text)
                val exchange = if (o.isNull("exchangeResponse")) "" else o.optString("exchangeResponse")
                if (exchange.isNotEmpty()) return exchange
                // errorDetails is present with JSON nulls on success; only a real code is an error.
                o.optJSONObject("errorDetails")?.let { err ->
                    val code = if (err.isNull("code")) "" else err.optString("code")
                    if (code.isNotEmpty()) {
                        throw ExchangeException(kind, code, if (err.isNull("message")) "" else err.optString("message"))
                    }
                }
                Log.d(TAG, "$kind exchange pending: ${text.take(200)}")
            }
            delay(250)
        }
        throw IllegalStateException("Timed out waiting for the console's $kind")
    }

    private fun versions(min: Int, max: Int) = JSONObject().put("minVersion", min).put("maxVersion", max)

    companion object {
        private const val TAG = "RmxSession"

        /** Mirrors Better xCloud's generateMsDeviceInfo; os.name picks the stream resolution. */
        fun deviceInfo(osName: String): String = JSONObject()
            .put(
                "appInfo", JSONObject().put(
                    "env", JSONObject()
                        .put("clientAppId", "www.xbox.com")
                        .put("clientAppType", "browser")
                        .put("clientAppVersion", "26.1.97")
                        .put("clientSdkVersion", "10.3.7")
                        .put("httpEnvironment", "prod")
                        .put("sdkInstallId", "")
                )
            )
            .put(
                "dev", JSONObject()
                    .put("os", JSONObject().put("name", osName).put("ver", "22631.2715").put("platform", "desktop"))
                    .put("hw", JSONObject().put("make", "Microsoft").put("model", "unknown").put("sdktype", "web"))
                    .put("browser", JSONObject().put("browserName", "chrome").put("browserVersion", "140.0.3485.54"))
                    .put(
                        "displayInfo", JSONObject()
                            .put("dimensions", JSONObject().put("widthInPixels", 1920).put("heightInPixels", 1080))
                            .put("pixelDensity", JSONObject().put("dpiX", 1).put("dpiY", 1))
                    )
            )
            .toString()
    }
}
