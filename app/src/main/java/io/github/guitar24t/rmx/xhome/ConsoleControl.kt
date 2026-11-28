package io.github.guitar24t.rmx.xhome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Xbox console control (XCCS, the Xbox app's "remote management"): the service that can wake,
 * turn off or restart a console. Request shapes follow xbox-webapi-node's smartglass provider (MIT).
 *
 * Auth is an Xbox Live token for relying party http://xboxlive.com, sent as
 * `XBL3.0 x=<userHash>;<token>`; it's captured at sign-in along with the Remote Play token.
 */
class ConsoleControl(private val http: OkHttpClient, private val userHash: String, private val token: String) {

    data class Device(val id: String, val name: String, val powerState: String)

    suspend fun devices(): List<Device> = withContext(Dispatchers.IO) {
        val o = JSONObject(call(Request.Builder().url("$BASE/lists/devices?queryCurrentDevice=false&includeStorageDevices=true").get()))
        val list = o.optJSONArray("result") ?: JSONArray()
        (0 until list.length()).map {
            val d = list.getJSONObject(it)
            Device(d.optString("id"), d.optString("name"), d.optString("powerState"))
        }
    }

    suspend fun reboot(consoleId: String) = command(consoleId, "Power", "Reboot")

    suspend fun command(consoleId: String, type: String, command: String) = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("destination", "Xbox")
            .put("type", type)
            .put("command", command)
            .put("sessionId", UUID.randomUUID().toString())
            .put("sourceId", "com.microsoft.smartglass")
            .put("parameters", JSONArray())
            .put("linkedXboxId", consoleId)
        val o = JSONObject(call(Request.Builder().url("$BASE/commands").post(body.toString().toRequestBody(JSON))))
        val status = o.optJSONObject("status")
        val code = status?.optString("errorCode").orEmpty()
        if (code.isNotEmpty() && code != "OK") {
            throw IllegalStateException("$type/$command refused: $code ${status?.optString("errorMessage").orEmpty()}".trim())
        }
    }

    /** XCCS ids are the console's live id; match the xHome serverId first, then the name. */
    suspend fun resolve(serverId: String, name: String): Device? {
        val all = devices()
        return all.firstOrNull { it.id.equals(serverId, true) } ?: all.firstOrNull { it.name == name }
    }

    private fun call(builder: Request.Builder): String {
        val req = builder
            .header("Authorization", "XBL3.0 x=$userHash;$token")
            .header("x-xbl-contract-version", "4")
            .header("skillplatform", "RemoteManagement")
            .header("Accept-Language", "en-US")
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw HttpException(resp.code, text)
            return text
        }
    }

    companion object {
        private const val BASE = "https://xccs.xboxlive.com"
        private val JSON = "application/json".toMediaType()
    }
}
