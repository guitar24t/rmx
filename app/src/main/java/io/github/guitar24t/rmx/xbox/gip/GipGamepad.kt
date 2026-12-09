// SPDX-License-Identifier: GPL-3.0-or-later
// Based on xone's driver/gamepad.c and driver/common.c, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

import io.github.guitar24t.rmx.stream.GamepadState
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Everything the gamepad driver tracks about a controller's inputs: [pad] is what RMX gets;
 * [share] (Series controllers) has no GamepadState bit and is kept here only.
 */
internal class GipPadState {
    val pad = GamepadState()

    /** Guide button, from the virtual-key packet; mirrored into pad.buttons as NEXUS. */
    var guide = false

    /** Share button, parsed out of the input report; not mapped into [pad]. */
    var share = false
}

/** Input report parsing (gip_gamepad_op_input), free of Android APIs for unit tests. */
internal object GipGamepadInput {
    /** struct gip_gamepad_pkt_input: le16 buttons, trigger_left, trigger_right, stick_left_x/y, stick_right_x/y. */
    const val INPUT_LENGTH = 14

    /** The share button byte is at a fixed offset from the end of the packet. */
    const val SHARE_OFFSET = 18

    /** sizeof(struct gip_gamepad_pkt_dli): two u32 counters after the share byte. */
    const val DLI_LENGTH = 8

    const val TRIGGER_MAX = 1023f
    const val STICK_MAX = 32767f

    /** enum gip_gamepad_button -> GamepadState bits. Bits 0 and 1 (sync, unused) are not reported. */
    private val BUTTONS = intArrayOf(
        1 shl 2, GamepadState.MENU,
        1 shl 3, GamepadState.VIEW,
        1 shl 4, GamepadState.A,
        1 shl 5, GamepadState.B,
        1 shl 6, GamepadState.X,
        1 shl 7, GamepadState.Y,
        1 shl 8, GamepadState.DPAD_UP,
        1 shl 9, GamepadState.DPAD_DOWN,
        1 shl 10, GamepadState.DPAD_LEFT,
        1 shl 11, GamepadState.DPAD_RIGHT,
        1 shl 12, GamepadState.LEFT_SHOULDER,
        1 shl 13, GamepadState.RIGHT_SHOULDER,
        1 shl 14, GamepadState.LEFT_THUMB,
        1 shl 15, GamepadState.RIGHT_THUMB,
    )

    /**
     * Parses an input report into [state] (buttons keep NEXUS from [GipPadState.guide]). Returns 0,
     * or -EINVAL for a short report, in which case [state] is left unchanged.
     */
    fun parse(data: ByteArray, off: Int, len: Int, supportsShare: Boolean, supportsDli: Boolean, state: GipPadState): Int {
        if (len < INPUT_LENGTH) return GipErrno.EINVAL

        val buttons = GipProtocol.le16(data, off)

        // share button byte is always at fixed offset from end of packet
        if (supportsShare) {
            var shareOffset = SHARE_OFFSET
            if (supportsDli) shareOffset += DLI_LENGTH
            if (len < shareOffset) return GipErrno.EINVAL
            state.share = data[off + len - shareOffset].toInt() != 0
        }

        var b = if (state.guide) GamepadState.NEXUS else 0
        for (i in BUTTONS.indices step 2) if (buttons and BUTTONS[i] != 0) b = b or BUTTONS[i + 1]

        val pad = state.pad
        pad.buttons = b
        pad.leftTrigger = trigger(GipProtocol.le16(data, off + 2))
        pad.rightTrigger = trigger(GipProtocol.le16(data, off + 4))
        pad.leftX = stick(GipProtocol.s16(data, off + 6))
        pad.leftY = -stick(GipProtocol.s16(data, off + 8))
        pad.rightX = stick(GipProtocol.s16(data, off + 10))
        pad.rightY = -stick(GipProtocol.s16(data, off + 12))
        return 0
    }

    /** GIP triggers are 0..1023. */
    fun trigger(raw: Int): Float = (raw / TRIGGER_MAX).coerceIn(0f, 1f)

    /**
     * GIP sticks are signed 16-bit with +Y = up; RMX wants -1..1 with +Y = down, so Y is negated by
     * the caller. PORT: upstream reports ~y to evdev (-32768..32767, flat 128, fuzz 16); here the
     * value is scaled by 32767 (so RMX's encoder gets the raw value back exactly) and no flat/fuzz
     * is applied.
     */
    fun stick(raw: Int): Float = (raw / STICK_MAX).coerceIn(-1f, 1f)
}

/**
 * The gamepad driver (class "Windows.Xbox.Input.Gamepad"): probe powers the controller on, turns
 * the guide LED on, ends authentication and stops rumble; then input reports and the guide button
 * become [GipPadState] updates, status packets update the battery, and RMX's rumble requests
 * become rumble packets.
 *
 * PORT (scope): not ported: Elite paddles and the Elite Series 2 5.11 extra-data packet, the serial
 * number request, LED modes other than "on", the authentication handshake.
 */
internal class GipGamepad(private val bus: GipBus, private val client: GipClient) {
    private val padId: Int get() = client.adapter.id

    /** Guarded by the client's driver lock (probe, packet handlers). */
    private val state = GipPadState()
    private var supportsShare = false
    private var supportsDli = false

    // struct gip_battery
    private var batteryType = -1
    private var batteryLevel = -1

    // struct gip_gamepad_rumble, guarded by rumbleLock
    private val rumbleLock = Any()
    private val rumblePkt = ByteArray(RUMBLE_LENGTH)
    private var rumbleLastNanos = 0L
    private var rumbleTimer: ScheduledFuture<*>? = null
    private var rumbleStop: ScheduledFuture<*>? = null
    private var rumbleGeneration = 0
    private var removed = false

    /** gip_gamepad_probe; called on the work thread with the client's driver lock held. */
    fun probe(): Int {
        var err = bus.setPowerMode(client, GipProtocol.PWR_ON)
        if (err != 0) return err

        // PORT (scope): gip_gamepad_query_paddles and the Elite Series 2 >= 5.11 extra-data packet
        // are skipped; they only matter for paddles.

        initBattery()

        err = initLed()
        if (err != 0) return err

        // PORT (scope): instead of gip_auth_start_handshake, send what upstream sends to skip the
        // handshake for devices that don't need it (gip_auth_send_complete), and what its gamepad
        // driver sent before the handshake existed. The handshake was added for wireless headsets;
        // gamepads sent input without it.
        err = bus.sendAuthenticateComplete(client)
        if (err != 0) return err

        // PORT (scope): gip_init_input's serial number request is skipped.
        initInput()
        GipLog.i(
            TAG, "${client.name}: gamepad probed: vendor=0x%04x, product=0x%04x, firmware=%s, share=%b"
                .format(client.vendor, client.product, client.fwVersion.joinToString("."), supportsShare)
        )
        return 0
    }

    /** gip_gamepad_remove; called with the client's driver lock held. */
    fun remove() {
        synchronized(rumbleLock) {
            removed = true
            rumbleTimer?.cancel(false)
            rumbleStop?.cancel(false)
            rumbleTimer = null
            rumbleStop = null
        }
        GipLog.i(TAG, "${client.name}: gamepad removed")
    }

    // ---------------------------------------------------------------- common.c

    /** gip_init_battery: nothing to register; the level is only kept for logging. */
    private fun initBattery() {
        batteryType = -1
        batteryLevel = -1
    }

    /** gip_init_led: default brightness, LED on. */
    private fun initLed(): Int {
        val err = bus.setLedMode(client, GipProtocol.LED_ON, LED_BRIGHTNESS_DEFAULT)
        if (err != 0) GipLog.e(TAG, "${client.name}: set brightness failed: $err")
        return err
    }

    /** gip_report_battery, logged when it changes. */
    fun opBattery(type: Int, level: Int): Int {
        if (type == batteryType && level == batteryLevel) return 0
        batteryType = type
        batteryLevel = level
        val status = if (type == GipProtocol.BATT_TYPE_NONE) "not charging" else "discharging"
        val capacity = when {
            type == GipProtocol.BATT_TYPE_NONE -> "unknown"
            level == GipProtocol.BATT_LEVEL_LOW -> "low"
            level == GipProtocol.BATT_LEVEL_NORMAL -> "normal"
            level == GipProtocol.BATT_LEVEL_HIGH -> "high"
            else -> "full"
        }
        val kind = when (type) {
            GipProtocol.BATT_TYPE_NONE -> "none"
            GipProtocol.BATT_TYPE_STANDARD -> "standard"
            GipProtocol.BATT_TYPE_KIT -> "kit"
            else -> "0x%02x".format(type)
        }
        GipLog.i(TAG, "${client.name}: battery: type=$kind, status=$status, capacity=$capacity")
        return 0
    }

    // ---------------------------------------------------------------- input

    /** gip_gamepad_init_input */
    private fun initInput() {
        supportsShare = client.hasInterface(GUID_SHARE)
        supportsDli = client.hasInterface(GUID_DLI)
        initRumble()
    }

    /** gip_gamepad_op_guide_button */
    fun opGuideButton(down: Boolean): Int {
        state.guide = down
        val pad = state.pad
        pad.buttons = if (down) pad.buttons or GamepadState.NEXUS else pad.buttons and GamepadState.NEXUS.inv()
        bus.notifyState(padId, pad.copyState())
        return 0
    }

    /** gip_gamepad_op_input */
    fun opInput(data: ByteArray, off: Int, len: Int): Int {
        val err = GipGamepadInput.parse(data, off, len, supportsShare, supportsDli, state)
        if (err != 0) return err
        bus.notifyState(padId, state.pad.copyState())
        return 0
    }

    // ---------------------------------------------------------------- rumble

    /** gip_gamepad_init_rumble: stop rumble (required for some exotic gamepads to start input). */
    private fun initRumble() {
        synchronized(rumbleLock) {
            rumblePkt.fill(0)
            rumblePkt[RUMBLE_MOTORS] = (MOTOR_R or MOTOR_L or MOTOR_RT or MOTOR_LT).toByte()
            rumblePkt[RUMBLE_DURATION] = 0xff.toByte()
            rumblePkt[RUMBLE_REPEAT] = 0xeb.toByte()
            sendRumbleLocked()
        }
    }

    /**
     * gip_gamepad_queue_rumble, with RMX's strengths (0..100, the packet's own scale) for all four
     * motors. The packet keeps upstream's duration 0xff / repeat 0xeb ("keep going"), and the effect
     * length is timed here: PORT: upstream leaves that to the kernel's memless force-feedback layer,
     * which plays the effect with zero magnitudes when it ends; [durationMs] = 0 stops at once.
     */
    fun queueRumble(left: Int, right: Int, leftTrigger: Int, rightTrigger: Int, durationMs: Int) {
        synchronized(rumbleLock) {
            if (removed) return
            rumbleStop?.cancel(false)
            rumbleStop = null
            val generation = ++rumbleGeneration
            val on = durationMs > 0
            rumblePkt[RUMBLE_LEFT] = (if (on) left.coerceIn(0, RUMBLE_MAX) else 0).toByte()
            rumblePkt[RUMBLE_RIGHT] = (if (on) right.coerceIn(0, RUMBLE_MAX) else 0).toByte()
            rumblePkt[RUMBLE_LEFT_TRIGGER] = (if (on) leftTrigger.coerceIn(0, RUMBLE_MAX) else 0).toByte()
            rumblePkt[RUMBLE_RIGHT_TRIGGER] = (if (on) rightTrigger.coerceIn(0, RUMBLE_MAX) else 0).toByte()
            armRumbleTimerLocked()
            if (on) {
                rumbleStop = bus.schedule(TimeUnit.MILLISECONDS.toNanos(durationMs.toLong())) { endRumble(generation) }
            }
        }
    }

    /** The effect's duration has passed: play it with zero magnitudes, unless a newer request replaced it. */
    private fun endRumble(generation: Int) {
        synchronized(rumbleLock) {
            if (removed || generation != rumbleGeneration) return
            rumbleStop = null
            rumblePkt[RUMBLE_LEFT] = 0
            rumblePkt[RUMBLE_RIGHT] = 0
            rumblePkt[RUMBLE_LEFT_TRIGGER] = 0
            rumblePkt[RUMBLE_RIGHT_TRIGGER] = 0
            armRumbleTimerLocked()
        }
    }

    /** Delay rumble to work around a firmware bug: at most one packet per RUMBLE_DELAY. */
    private fun armRumbleTimerLocked() {
        if (rumbleTimer != null) return // timer_pending: the pending send picks up the new values
        val delay = (rumbleLastNanos + RUMBLE_DELAY_NANOS - System.nanoTime()).coerceAtLeast(0L)
        rumbleTimer = bus.schedule(delay) {
            synchronized(rumbleLock) {
                rumbleTimer = null
                if (!removed) sendRumbleLocked()
            }
        }
    }

    /** gip_gamepad_send_rumble */
    private fun sendRumbleLocked() {
        val err = bus.sendRumble(client, rumblePkt.copyOf())
        if (err != 0) GipLog.d(TAG, "${client.name}: send rumble failed: $err")
        rumbleLastNanos = System.nanoTime()
    }

    companion object {
        private const val TAG = GipLog.TAG_PAD

        const val NAME = "Microsoft Xbox Controller"
        const val CLASS = "Windows.Xbox.Input.Gamepad"

        private const val LED_BRIGHTNESS_DEFAULT = 20

        private val RUMBLE_DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(10)
        private const val RUMBLE_MAX = 100

        // enum gip_gamepad_motor
        private const val MOTOR_R = 1 shl 0
        private const val MOTOR_L = 1 shl 1
        private const val MOTOR_RT = 1 shl 2
        private const val MOTOR_LT = 1 shl 3

        // struct gip_gamepad_pkt_rumble: u8 unknown, motors, left_trigger, right_trigger, left, right, duration, delay, repeat
        const val RUMBLE_LENGTH = 9
        private const val RUMBLE_MOTORS = 1
        private const val RUMBLE_LEFT_TRIGGER = 2
        private const val RUMBLE_RIGHT_TRIGGER = 3
        private const val RUMBLE_LEFT = 4
        private const val RUMBLE_RIGHT = 5
        private const val RUMBLE_DURATION = 6
        private const val RUMBLE_REPEAT = 8

        val GUID_SHARE = GipProtocol.guid(0xecddd2feL, 0xd387, 0x4294, 0xbd, 0x96, 0x1a, 0x71, 0x2e, 0x3d, 0xc7, 0x7d)
        val GUID_DLI = GipProtocol.guid(0x87f2e56bL, 0xc3bb, 0x49b1, 0x82, 0x65, 0xff, 0xff, 0xf3, 0x77, 0x99, 0xee)
    }
}
