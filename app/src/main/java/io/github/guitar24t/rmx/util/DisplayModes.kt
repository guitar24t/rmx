package io.github.guitar24t.rmx.util

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.abs

/**
 * Picks the TV output mode for streaming: the current resolution at the refresh rate closest to
 * 60 Hz (exactly 60.000 beats 59.94 for a 60 fps stream). The resolution is left alone: Remote
 * Play can send 1440p, and the display hardware scales it better than a 1080p round trip.
 * Requested per-window, so the TV goes back to normal when the stream ends.
 */
object DisplayModes {
    private fun display(context: Context): Display =
        (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)

    fun describe(context: Context): List<String> {
        val d = display(context)
        val active = d.mode
        return d.supportedModes
            .sortedWith(compareBy({ -it.physicalWidth }, { -it.refreshRate }))
            .map { m ->
                val mark = if (m.modeId == active.modeId) "→" else " "
                "$mark id=%-3d %dx%d @ %.3f Hz".format(m.modeId, m.physicalWidth, m.physicalHeight, m.refreshRate)
            }
    }

    fun bestStreamMode(context: Context): Display.Mode? {
        val d = display(context)
        val current = d.mode
        val sameRes = d.supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }
        return sameRes.minByOrNull { abs(it.refreshRate - 60f) }
    }

    fun apply(activity: Activity, mode: Display.Mode?) {
        val window = activity.window
        val attrs = window.attributes
        attrs.preferredDisplayModeId = mode?.modeId ?: 0
        window.attributes = attrs
    }
}
