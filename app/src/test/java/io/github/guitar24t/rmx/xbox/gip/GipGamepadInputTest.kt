// SPDX-License-Identifier: GPL-3.0-or-later
// Tests for code based on xone's driver/gamepad.c, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

import io.github.guitar24t.rmx.stream.GamepadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GipGamepadInputTest {
    private val eps = 1e-6f

    @Test
    fun mapsButtonsTriggersAndSticks() {
        val s = GipPadState()
        // sync (bit 0) | MENU | A | DPAD_LEFT | right stick click
        val p = GipTestPackets.input(0x0001 or 0x0004 or 0x0010 or 0x0400 or 0x8000, 1023, 512, 32767, 32767, -32768, -16384)
        assertEquals(0, GipGamepadInput.parse(p, 0, p.size, false, false, s))
        val pad = s.pad
        assertEquals(GamepadState.MENU or GamepadState.A or GamepadState.DPAD_LEFT or GamepadState.RIGHT_THUMB, pad.buttons)
        assertEquals(1f, pad.leftTrigger, eps)
        assertEquals(512f / 1023f, pad.rightTrigger, eps)
        assertEquals(1f, pad.leftX, eps)
        assertEquals(-1f, pad.leftY, eps) // stick up -> RMX -Y
        assertEquals(-1f, pad.rightX, eps)
        assertEquals(16384f / 32767f, pad.rightY, eps) // stick down -> RMX +Y
    }

    @Test
    fun everyButtonBit() {
        val map = mapOf(
            0x0004 to GamepadState.MENU, 0x0008 to GamepadState.VIEW,
            0x0010 to GamepadState.A, 0x0020 to GamepadState.B, 0x0040 to GamepadState.X, 0x0080 to GamepadState.Y,
            0x0100 to GamepadState.DPAD_UP, 0x0200 to GamepadState.DPAD_DOWN,
            0x0400 to GamepadState.DPAD_LEFT, 0x0800 to GamepadState.DPAD_RIGHT,
            0x1000 to GamepadState.LEFT_SHOULDER, 0x2000 to GamepadState.RIGHT_SHOULDER,
            0x4000 to GamepadState.LEFT_THUMB, 0x8000 to GamepadState.RIGHT_THUMB,
        )
        for ((gip, rmx) in map) {
            val s = GipPadState()
            val p = GipTestPackets.input(gip, 0, 0, 0, 0, 0, 0)
            GipGamepadInput.parse(p, 0, p.size, false, false, s)
            assertEquals("GIP bit 0x%04x".format(gip), rmx, s.pad.buttons)
        }
        val s = GipPadState()
        val p = GipTestPackets.input(0x0003, 0, 0, 0, 0, 0, 0) // sync + unused: not reported
        GipGamepadInput.parse(p, 0, p.size, false, false, s)
        assertEquals(0, s.pad.buttons)
    }

    @Test
    fun keepsGuideFromVirtualKey() {
        val s = GipPadState().apply { guide = true }
        val p = GipTestPackets.input(0x0010, 0, 0, 0, 0, 0, 0)
        GipGamepadInput.parse(p, 0, p.size, false, false, s)
        assertEquals(GamepadState.NEXUS or GamepadState.A, s.pad.buttons)
    }

    @Test
    fun centeredSticksAreZero() {
        val s = GipPadState()
        val p = GipTestPackets.input(0, 0, 0, 0, 0, 0, 0)
        GipGamepadInput.parse(p, 0, p.size, false, false, s)
        assertEquals(0f, s.pad.leftX, 0f)
        assertEquals(0f, s.pad.leftY, 0f)
        assertEquals(0f, s.pad.rightX, 0f)
        assertEquals(0f, s.pad.rightY, 0f)
    }

    @Test
    fun shareButtonFromEndOfReport() {
        val s = GipPadState()
        val p = GipTestPackets.input(0, 0, 0, 0, 0, 0, 0, length = 44, share = true)
        assertEquals(0, GipGamepadInput.parse(p, 0, p.size, true, false, s))
        assertTrue(s.share)
        assertEquals(0, s.pad.buttons) // not mapped

        val dli = GipTestPackets.input(0, 0, 0, 0, 0, 0, 0, length = 44, share = true, shareOffset = 26)
        assertEquals(0, GipGamepadInput.parse(dli, 0, dli.size, true, true, s))
        assertTrue(s.share)
        assertEquals(0, GipGamepadInput.parse(dli, 0, dli.size, true, false, s)) // wrong offset without DLI
        assertFalse(s.share)
    }

    @Test
    fun shortReportsAreRejectedWithoutChangingState() {
        val s = GipPadState()
        val p = GipTestPackets.input(0x0010, 1023, 0, 0, 0, 0, 0)
        assertEquals(GipErrno.EINVAL, GipGamepadInput.parse(p, 0, 13, false, false, s))
        // a share-capable pad needs at least 18 bytes
        assertEquals(GipErrno.EINVAL, GipGamepadInput.parse(p, 0, p.size, true, false, s))
        assertEquals(0, s.pad.buttons)
        assertEquals(0f, s.pad.leftTrigger, 0f)
    }

    @Test
    fun parsesAtAnOffset() {
        val s = GipPadState()
        val p = GipTestPackets.input(0x0020, 0, 0, 100, 0, 0, 0)
        val buf = ByteArray(5) + p
        assertEquals(0, GipGamepadInput.parse(buf, 5, p.size, false, false, s))
        assertEquals(GamepadState.B, s.pad.buttons)
        assertEquals(100f / 32767f, s.pad.leftX, eps)
    }
}
