// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.guitar24t.rmx.xbox

import android.app.Instrumentation
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import io.github.guitar24t.rmx.stream.GamepadState
import kotlin.math.abs

/**
 * Lets Xbox Wireless Adapter controllers drive RMX's own screens (menus, dialogs, sign-in): their
 * input becomes key events injected into RMX's focused window. D-pad or left stick = arrows (with
 * auto-repeat), A = select, B = back. Apps may inject into their own windows without any special
 * permission; while RMX isn't in front ([enabled] false) nothing is sent.
 */
object XboxNavigator {
    private const val TAG = "RmxXboxNav"
    private const val REPEAT_DELAY_MS = 400L
    private const val REPEAT_INTERVAL_MS = 100L
    private const val STICK_ON = 0.6f
    private const val STICK_OFF = 0.4f

    /** True while one of RMX's activities is resumed. */
    @Volatile var enabled = false

    private val thread = HandlerThread("RmxXboxNav").apply { start() }
    private val handler = Handler(thread.looper)
    private val instrumentation = Instrumentation()

    // Navigator thread only.
    private val pressed = HashMap<Int, Set<Int>>()  // padId -> key codes held
    private val stick = HashMap<Int, Int>()         // padId -> key code the left stick holds, or 0
    private val repeats = HashMap<Int, Runnable>()  // key code -> its auto-repeat
    private val downTimes = HashMap<Int, Long>()

    /** Any thread. */
    fun onPadState(padId: Int, state: GamepadState) {
        val copy = state.copyState()
        handler.post { update(padId, copy) }
    }

    /** Any thread: lifts everything [padId] holds (it disconnected or a stream took over). */
    fun release(padId: Int) {
        handler.post { update(padId, GamepadState()) }
    }

    private fun update(padId: Int, s: GamepadState) {
        val keys = HashSet<Int>()
        if (s.buttons and GamepadState.DPAD_UP != 0) keys += KeyEvent.KEYCODE_DPAD_UP
        if (s.buttons and GamepadState.DPAD_DOWN != 0) keys += KeyEvent.KEYCODE_DPAD_DOWN
        if (s.buttons and GamepadState.DPAD_LEFT != 0) keys += KeyEvent.KEYCODE_DPAD_LEFT
        if (s.buttons and GamepadState.DPAD_RIGHT != 0) keys += KeyEvent.KEYCODE_DPAD_RIGHT
        if (s.buttons and GamepadState.A != 0) keys += KeyEvent.KEYCODE_DPAD_CENTER
        if (s.buttons and GamepadState.B != 0) keys += KeyEvent.KEYCODE_BACK
        stickKey(padId, s).takeIf { it != 0 }?.let { keys += it }

        val before = pressed[padId] ?: emptySet()
        for (k in before - keys) up(k)
        for (k in keys - before) down(k)
        pressed[padId] = keys
    }

    /** Left stick as a d-pad, with hysteresis so it doesn't flicker around the threshold. */
    private fun stickKey(padId: Int, s: GamepadState): Int {
        val held = stick[padId] ?: 0
        val x = s.leftX
        val y = s.leftY // +y = down
        fun strength(key: Int) = when (key) {
            KeyEvent.KEYCODE_DPAD_UP -> -y
            KeyEvent.KEYCODE_DPAD_DOWN -> y
            KeyEvent.KEYCODE_DPAD_LEFT -> -x
            KeyEvent.KEYCODE_DPAD_RIGHT -> x
            else -> 0f
        }
        val key = when {
            held != 0 && strength(held) > STICK_OFF -> held
            maxOf(abs(x), abs(y)) < STICK_ON -> 0
            abs(x) > abs(y) -> if (x > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            else -> if (y > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        }
        stick[padId] = key
        return key
    }

    private fun down(code: Int) {
        val t = SystemClock.uptimeMillis()
        downTimes[code] = t
        send(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_BACK) return
        var count = 0
        val repeat = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                send(KeyEvent(downTimes[code] ?: now, now, KeyEvent.ACTION_DOWN, code, ++count))
                handler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        repeats[code] = repeat
        handler.postDelayed(repeat, REPEAT_DELAY_MS)
    }

    private fun up(code: Int) {
        repeats.remove(code)?.let(handler::removeCallbacks)
        val t = SystemClock.uptimeMillis()
        send(KeyEvent(downTimes.remove(code) ?: t, t, KeyEvent.ACTION_UP, code, 0))
    }

    private fun send(event: KeyEvent) {
        if (!enabled) return
        val source = if (event.keyCode == KeyEvent.KEYCODE_BACK) InputDevice.SOURCE_KEYBOARD else InputDevice.SOURCE_DPAD
        val e = KeyEvent(event.downTime, event.eventTime, event.action, event.keyCode, event.repeatCount,
            0, KeyEvent.KEYCODE_UNKNOWN, 0, 0, source)
        try {
            // Blocks until dispatched; this thread exists for that. Only RMX's own windows accept it.
            instrumentation.sendKeySync(e)
        } catch (t: Throwable) {
            Log.d(TAG, "key ${KeyEvent.keyCodeToString(event.keyCode)} not delivered: ${t.message}")
        }
    }
}
