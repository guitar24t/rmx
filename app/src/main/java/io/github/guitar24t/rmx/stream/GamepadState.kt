package io.github.guitar24t.rmx.stream

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Protocol-neutral controller snapshot built from Android input events. The input channel
 * encodes it into xCloud/xHome gamepad frames.
 */
data class GamepadState(
    var buttons: Int = 0,
    /** 0..1 */
    var leftTrigger: Float = 0f,
    var rightTrigger: Float = 0f,
    /** -1..1, +y = down (Android convention); the encoder flips as the protocol needs. */
    var leftX: Float = 0f,
    var leftY: Float = 0f,
    var rightX: Float = 0f,
    var rightY: Float = 0f,
) {
    fun copyState() = copy()

    companion object {
        const val A = 1 shl 0
        const val B = 1 shl 1
        const val X = 1 shl 2
        const val Y = 1 shl 3
        const val DPAD_UP = 1 shl 4
        const val DPAD_DOWN = 1 shl 5
        const val DPAD_LEFT = 1 shl 6
        const val DPAD_RIGHT = 1 shl 7
        const val LEFT_SHOULDER = 1 shl 8
        const val RIGHT_SHOULDER = 1 shl 9
        const val LEFT_THUMB = 1 shl 10
        const val RIGHT_THUMB = 1 shl 11
        const val VIEW = 1 shl 12
        const val MENU = 1 shl 13
        const val NEXUS = 1 shl 14

        fun buttonFor(keyCode: Int): Int = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> A
            KeyEvent.KEYCODE_BUTTON_B -> B
            KeyEvent.KEYCODE_BUTTON_X -> X
            KeyEvent.KEYCODE_BUTTON_Y -> Y
            KeyEvent.KEYCODE_DPAD_UP -> DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> DPAD_RIGHT
            KeyEvent.KEYCODE_BUTTON_L1 -> LEFT_SHOULDER
            KeyEvent.KEYCODE_BUTTON_R1 -> RIGHT_SHOULDER
            KeyEvent.KEYCODE_BUTTON_THUMBL -> LEFT_THUMB
            KeyEvent.KEYCODE_BUTTON_THUMBR -> RIGHT_THUMB
            KeyEvent.KEYCODE_BUTTON_SELECT -> VIEW
            KeyEvent.KEYCODE_BUTTON_START -> MENU
            KeyEvent.KEYCODE_BUTTON_MODE -> NEXUS
            else -> 0
        }

        fun isGamepad(device: InputDevice?): Boolean {
            if (device == null) return false
            val s = device.sources
            return (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        }
    }
}

/**
 * Tracks one [GamepadState] per physical controller, in connection order (index 0..3), from
 * Android key and joystick events.
 */
class GamepadTracker(private val onChange: (index: Int, state: GamepadState) -> Unit) {
    private val slots = LinkedHashMap<Int, Int>() // deviceId -> gamepad index
    private val states = HashMap<Int, GamepadState>()

    val connectedIndices: Collection<Int> get() = slots.values

    fun indexFor(deviceId: Int): Int = slots.getOrPut(deviceId) {
        (0..3).firstOrNull { it !in slots.values } ?: 3
    }

    fun forget(deviceId: Int): Int? = slots.remove(deviceId)?.also { states.remove(it) }

    fun state(index: Int): GamepadState = states.getOrPut(index) { GamepadState() }

    /** Returns true if the event was a gamepad button we consumed. */
    fun onKey(event: KeyEvent): Boolean {
        if (!GamepadState.isGamepad(event.device)) return false
        val bit = GamepadState.buttonFor(event.keyCode)
        val index = indexFor(event.deviceId)
        val s = state(index)
        when (event.keyCode) {
            // Digital-only triggers (some pads report L2/R2 as keys only).
            KeyEvent.KEYCODE_BUTTON_L2 -> s.leftTrigger = if (event.action == KeyEvent.ACTION_DOWN) 1f else 0f
            KeyEvent.KEYCODE_BUTTON_R2 -> s.rightTrigger = if (event.action == KeyEvent.ACTION_DOWN) 1f else 0f
            else -> {
                if (bit == 0) return false
                s.buttons = if (event.action == KeyEvent.ACTION_DOWN) s.buttons or bit else s.buttons and bit.inv()
            }
        }
        if (event.repeatCount == 0) onChange(index, s)
        return true
    }

    fun onMotion(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE || !GamepadState.isGamepad(event.device)) return false
        val device = event.device
        val index = indexFor(event.deviceId)
        val s = state(index)
        fun axis(a: Int): Float {
            val range = device.getMotionRange(a, event.source) ?: return 0f
            val v = event.getAxisValue(a)
            return if (abs(v) <= range.flat) 0f else v
        }
        s.leftX = axis(MotionEvent.AXIS_X)
        s.leftY = axis(MotionEvent.AXIS_Y)
        s.rightX = axis(MotionEvent.AXIS_Z)
        s.rightY = axis(MotionEvent.AXIS_RZ)
        s.leftTrigger = maxOf(axis(MotionEvent.AXIS_LTRIGGER), axis(MotionEvent.AXIS_BRAKE)).coerceIn(0f, 1f)
        s.rightTrigger = maxOf(axis(MotionEvent.AXIS_RTRIGGER), axis(MotionEvent.AXIS_GAS)).coerceIn(0f, 1f)

        // Many pads report the d-pad as a hat axis instead of key events.
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val hatBits = GamepadState.DPAD_LEFT or GamepadState.DPAD_RIGHT or GamepadState.DPAD_UP or GamepadState.DPAD_DOWN
        if (device.getMotionRange(MotionEvent.AXIS_HAT_X, event.source) != null) {
            var b = s.buttons and hatBits.inv()
            if (hatX < -0.5f) b = b or GamepadState.DPAD_LEFT
            if (hatX > 0.5f) b = b or GamepadState.DPAD_RIGHT
            if (hatY < -0.5f) b = b or GamepadState.DPAD_UP
            if (hatY > 0.5f) b = b or GamepadState.DPAD_DOWN
            s.buttons = b
        }
        onChange(index, s)
        return true
    }
}
