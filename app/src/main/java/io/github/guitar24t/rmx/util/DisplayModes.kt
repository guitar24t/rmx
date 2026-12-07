package io.github.guitar24t.rmx.util

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import io.github.guitar24t.rmx.stream.TvMode
import kotlin.math.abs

/**
 * Picks the TV output mode for streaming (see [TvMode]): the current resolution or 1080p, at the
 * refresh rate closest to 60 Hz. Requested per-window, so the TV goes back to normal when the
 * stream ends.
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

    fun bestStreamMode(context: Context, tvMode: TvMode): Display.Mode? {
        val d = display(context)
        val (w, h) = when (tvMode) {
            TvMode.UNCHANGED -> return null
            TvMode.NATIVE_60 -> d.mode.physicalWidth to d.mode.physicalHeight
            TvMode.P1080_60 -> 1920 to 1080
        }
        return d.supportedModes
            .filter { it.physicalWidth == w && it.physicalHeight == h }
            .minByOrNull { abs(it.refreshRate - 60f) }
    }

    fun apply(activity: Activity, mode: Display.Mode?) {
        val window = activity.window
        val attrs = window.attributes
        attrs.preferredDisplayModeId = mode?.modeId ?: 0
        window.attributes = attrs
    }
}
