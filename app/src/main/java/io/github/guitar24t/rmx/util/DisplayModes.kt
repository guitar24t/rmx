package io.github.guitar24t.rmx.util

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.abs

/**
 * Picks the TV output mode for streaming. The stream is at most 1080p60, so the best mode keeps
 * the current resolution if it's 1080p or below, otherwise drops to 1080p, at the refresh rate
 * closest to 60 Hz. Requested per-window, so the TV goes back to normal when the stream ends.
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
        val modes = display(context).supportedModes
        val p1080 = modes.filter { it.physicalWidth == 1920 && it.physicalHeight == 1080 }
        val pool = p1080.ifEmpty { modes.toList() }
        // Exactly 60.00 beats 59.94 for a 60 fps stream; both beat everything else.
        return pool.minWithOrNull(compareBy({ abs(it.refreshRate - 60f) }, { -it.physicalWidth }))
    }

    fun apply(activity: Activity, mode: Display.Mode?) {
        val window = activity.window
        val attrs = window.attributes
        attrs.preferredDisplayModeId = mode?.modeId ?: 0
        window.attributes = attrs
    }
}
