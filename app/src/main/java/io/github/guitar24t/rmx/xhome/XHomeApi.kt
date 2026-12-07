package io.github.guitar24t.rmx.xhome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class Region(val name: String, val baseUri: String, val isDefault: Boolean) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("baseUri", baseUri).put("isDefault", isDefault)

    companion object {
        fun fromJson(o: JSONObject) = Region(
            name = o.optString("name"),
            baseUri = o.optString("baseUri").trimEnd('/'),
            isDefault = o.optBoolean("isDefault"),
        )

        fun listFromJson(json: String?): List<Region> {
            if (json.isNullOrEmpty()) return emptyList()
            val a = JSONArray(json)
            return (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
        }

        fun listToJson(list: List<Region>): String =
            JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
    }
}

data class XhomeAuth(val gsToken: String, val regions: List<Region>, val expiresInSec: Long)

data class Console(
    val deviceName: String,
    val serverId: String,
    val powerState: String,
    val consoleType: String,
) {
    val isOn: Boolean get() = powerState == "On"
    val isStandby: Boolean get() = powerState == "ConnectedStandby"
}

class HttpException(val code: Int, val body: String) :
    Exception("HTTP $code: ${body.take(300)}")

/** REST calls to the xHome (Remote Play) streaming service. Cloud gaming endpoints are not used. */
class XHomeApi(private val http: OkHttpClient) {

    suspend fun login(gssvToken: String): XhomeAuth = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("offeringId", "xhome")
            .put("token", gssvToken)
            .toString()
        val o = JSONObject(post(LOGIN_URL, body, bearer = null))
        val regionsJson = o.getJSONObject("offeringSettings").getJSONArray("regions")
        XhomeAuth(
            gsToken = o.getString("gsToken"),
            regions = (0 until regionsJson.length()).map { Region.fromJson(regionsJson.getJSONObject(it)) },
            expiresInSec = o.optLong("durationInSeconds", 4 * 3600L),
        )
    }

    /**
     * Tries regions (default first) until one returns consoles, like Better xCloud's
     * RemotePlayManager. Returns the working base URI with the console list.
     */
    suspend fun consoles(gsToken: String, regions: List<Region>): Pair<String?, List<Console>> =
        withContext(Dispatchers.IO) {
            var lastError: Exception? = null
            for (region in regions.sortedByDescending { it.isDefault }) {
                try {
                    val o = JSONObject(get("${region.baseUri}/v6/servers/home?mr=50", gsToken))
                    val results = o.optJSONArray("results") ?: continue
                    if (results.length() == 0) continue
                    val list = (0 until results.length()).map {
                        val c = results.getJSONObject(it)
                        Console(
                            deviceName = c.optString("deviceName", "Xbox"),
                            serverId = c.getString("serverId"),
                            powerState = c.optString("powerState", "Unknown"),
                            consoleType = c.optString("consoleType", ""),
                        )
                    }
                    return@withContext region.baseUri to list
                } catch (e: HttpException) {
                    if (e.code == 401 || e.code == 403) throw e
                    lastError = e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (lastError != null && regions.isNotEmpty()) throw lastError
            null to emptyList()
        }

    // ---- HTTP helpers (blocking; call from Dispatchers.IO) ----

    internal fun get(url: String, bearer: String?, headers: Map<String, String> = emptyMap()): String {
        val req = Request.Builder().url(url).get().applyHeaders(bearer, headers).build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw HttpException(resp.code, text)
            return text
        }
    }

    internal fun post(url: String, json: String, bearer: String?, headers: Map<String, String> = emptyMap()): String {
        val req = Request.Builder().url(url)
            .post(json.toRequestBody(JSON))
            .applyHeaders(bearer, headers)
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw HttpException(resp.code, text)
            return text
        }
    }

    /** Returns the HTTP status (2xx); throws [HttpException] otherwise. */
    internal fun delete(url: String, bearer: String?, headers: Map<String, String> = emptyMap()): Int {
        val req = Request.Builder().url(url).delete().applyHeaders(bearer, headers).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpException(resp.code, resp.body.string())
            return resp.code
        }
    }

    private fun Request.Builder.applyHeaders(bearer: String?, headers: Map<String, String>): Request.Builder {
        bearer?.let { header("Authorization", "Bearer $it") }
        headers.forEach { (k, v) -> header(k, v) }
        return this
    }

    companion object {
        const val LOGIN_URL = "https://xhome.gssv-play-prod.xboxlive.com/v2/login/user"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
