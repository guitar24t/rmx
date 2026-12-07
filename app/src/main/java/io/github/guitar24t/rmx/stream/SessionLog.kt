package io.github.guitar24t.rmx.stream

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * How the last Remote Play session ended, kept across app restarts. A session that's still
 * marked "running" at the next start was never ended: the app was killed or crashed, so no end
 * request reached the service. Written with commit() from IO threads so a kill right after
 * still leaves the record on disk.
 */
object SessionLog {
    private fun prefs(c: Context) = c.getSharedPreferences("session_log", Context.MODE_PRIVATE)
    private fun now() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    fun describePrevious(c: Context): String {
        val last = prefs(c).getString("last", null) ?: return "none recorded"
        return if (last.startsWith("running ")) "$last → never ended (app killed or crashed)" else last
    }

    fun started(c: Context, id: String) = write(c, "running $id since ${now()}")

    fun ended(c: Context, id: String, how: String) = write(c, "$how $id at ${now()}")

    private fun write(c: Context, value: String) {
        prefs(c).edit().putString("last", value).commit()
    }
}
