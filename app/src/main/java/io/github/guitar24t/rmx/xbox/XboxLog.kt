// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.guitar24t.rmx.xbox

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A small persistent log of the Xbox Wireless Adapter driver's key events (adapter start/stop,
 * pairing, channel changes, controllers joining/leaving, GIP handshake steps, USB errors), so an
 * intermittent disconnect can be diagnosed after the fact: Android's logcat rolls over quickly
 * and its "chatty" filter drops lines from apps that log a lot.
 *
 * Written to files/xbox/driver.log (rotated to driver.log.1 at [MAX_BYTES]); read it with
 * `adb shell run-as io.github.guitar24t.rmx cat files/xbox/driver.log`. Every line also goes to
 * logcat. Writes happen on a background thread.
 */
object XboxLog {
    private const val MAX_BYTES = 512 * 1024L
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "RmxXboxLog").apply { isDaemon = true } }
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var file: File? = null

    fun init(context: Context) {
        file = File(context.filesDir, "xbox/driver.log").also { it.parentFile?.mkdirs() }
    }

    fun d(tag: String, msg: String) = write(Log.DEBUG, tag, msg)
    fun i(tag: String, msg: String) = write(Log.INFO, tag, msg)
    fun w(tag: String, msg: String) = write(Log.WARN, tag, msg)

    /** Logcat only: for the GIP layer's routine debug lines. */
    fun logcat(priority: Int, tag: String, msg: String) {
        Log.println(priority, tag, msg)
    }

    fun write(priority: Int, tag: String, msg: String) {
        Log.println(priority, tag, msg)
        val f = file ?: return
        val line = "${time.format(Date())} ${"VDIWE".getOrElse(priority - 2) { '?' }} $tag: $msg\n"
        writer.execute {
            try {
                if (f.length() > MAX_BYTES) f.renameTo(File(f.path + ".1"))
                f.appendText(line)
            } catch (_: Exception) {
                // diagnostics only
            }
        }
    }
}
