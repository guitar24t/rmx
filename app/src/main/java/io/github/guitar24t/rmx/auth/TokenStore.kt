package io.github.guitar24t.rmx.auth

import android.content.Context
import androidx.core.content.edit

/**
 * Tokens live only in this app's private storage and are never logged.
 *
 * gssv = Xbox Live XSTS token for relying party http://gssv.xboxlive.com/, captured from the
 * xbox.com sign-in in [LoginActivity]. gs = xHome streaming token returned by /v2/login/user.
 */
class TokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("auth", Context.MODE_PRIVATE)

    var gssvToken: String?
        get() = prefs.getString("gssv", null)
        set(v) = prefs.edit { putString("gssv", v) }

    /** Epoch ms; 0 when the page didn't tell us. */
    var gssvExpiresAt: Long
        get() = prefs.getLong("gssv_exp", 0)
        set(v) = prefs.edit { putLong("gssv_exp", v) }

    var gsToken: String?
        get() = prefs.getString("gs", null)
        set(v) = prefs.edit { putString("gs", v) }

    var gsExpiresAt: Long
        get() = prefs.getLong("gs_exp", 0)
        set(v) = prefs.edit { putLong("gs_exp", v) }

    /** JSON array of regions from the xHome login response. */
    var regionsJson: String?
        get() = prefs.getString("regions", null)
        set(v) = prefs.edit { putString("regions", v) }

    /** Region base URI that last returned our consoles. */
    var serverBaseUri: String?
        get() = prefs.getString("server", null)
        set(v) = prefs.edit { putString("server", v) }

    /** Xbox Live token for http://xboxlive.com + its user hash: console control (restart). */
    var xblToken: String?
        get() = prefs.getString("xbl", null)
        set(v) = prefs.edit { putString("xbl", v) }

    var xblUserHash: String?
        get() = prefs.getString("xbl_uhs", null)
        set(v) = prefs.edit { putString("xbl_uhs", v) }

    var xblExpiresAt: Long
        get() = prefs.getLong("xbl_exp", 0)
        set(v) = prefs.edit { putLong("xbl_exp", v) }

    val hasXblToken: Boolean
        get() = !xblToken.isNullOrEmpty() && !xblUserHash.isNullOrEmpty() &&
            (xblExpiresAt == 0L || System.currentTimeMillis() < xblExpiresAt - 60_000)

    val hasGsToken: Boolean
        get() = !gsToken.isNullOrEmpty() && System.currentTimeMillis() < gsExpiresAt - 60_000

    val hasGssvToken: Boolean
        get() = !gssvToken.isNullOrEmpty() &&
            (gssvExpiresAt == 0L || System.currentTimeMillis() < gssvExpiresAt - 60_000)

    fun clear() = prefs.edit { clear() }
}
