package io.github.guitar24t.rmx.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * xHome input channel encoding, protocol v8 (layout from Greenlight's packet.ts).
 *
 * Every packet: u16 reportType | u32 sequence | f64 timestamp ms, little-endian, then the
 * sections whose flags are set. ClientMetadata goes once with sequence 0; every later packet
 * pre-increments the sequence.
 */
class InputEncoder {
    private var sequence = 0

    // Same clock as the frame report times, as Greenlight uses performance.now() throughout.
    private fun now(): Double = StreamClock.nowMs()

    private fun header(buf: ByteBuffer, type: Int, seq: Int) {
        buf.putShort(type.toShort())
        buf.putInt(seq)
        buf.putDouble(now())
    }

    fun clientMetadata(maxTouchpoints: Int = 1): ByteArray {
        val buf = ByteBuffer.allocate(HEADER + 1).order(ByteOrder.LITTLE_ENDIAN)
        header(buf, CLIENT_METADATA, 0)
        buf.put(maxTouchpoints.toByte())
        return buf.array()
    }

    /**
     * One input report: queued frame metadata (if any) followed by the full state of every pad
     * in [pads] (if any). Section order is fixed: Metadata, then Gamepad.
     */
    fun packet(metadata: List<FrameMetadata>, pads: Map<Int, GamepadState>): ByteArray {
        var type = 0
        var size = HEADER
        if (metadata.isNotEmpty()) { type = type or METADATA; size += 1 + METADATA_ENTRY * metadata.size }
        if (pads.isNotEmpty()) { type = type or GAMEPAD; size += 1 + GAMEPAD_ENTRY * pads.size }
        val buf = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        header(buf, type, ++sequence)
        if (metadata.isNotEmpty()) {
            buf.put(metadata.size.toByte())
            val now = u32(now())
            for (m in metadata) {
                buf.putInt(m.serverDataKey.toInt())
                buf.putInt(u32(m.arrivalMs))
                buf.putInt(u32(m.submittedMs))
                buf.putInt(u32(m.decodedMs))
                buf.putInt(u32(m.renderedMs))
                buf.putInt(now) // framePacketTime
                buf.putInt(now) // frameDateNow
            }
        }
        if (pads.isEmpty()) return buf.array()
        buf.put(pads.size.toByte())
        for ((index, s) in pads) {
            buf.put(index.toByte())
            buf.putShort(s.buttons.toShort())
            buf.putShort(axis(s.leftX))
            buf.putShort(axis(-s.leftY)) // protocol: up is positive
            buf.putShort(axis(s.rightX))
            buf.putShort(axis(-s.rightY))
            buf.putShort(trigger(s.leftTrigger))
            buf.putShort(trigger(s.rightTrigger))
            buf.putInt(1) // PhysicalPhysicality, LE
            buf.order(ByteOrder.BIG_ENDIAN).putInt(1).order(ByteOrder.LITTLE_ENDIAN) // VirtualPhysicality, BE as Greenlight sends it
        }
        return buf.array()
    }

    private fun u32(ms: Double): Int = (ms.toLong() and 0xFFFFFFFFL).toInt()

    private fun axis(v: Float): Short = (v * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()

    private fun trigger(v: Float): Short = when {
        v.isNaN() || v <= 0f -> 0
        v >= 1f -> 65535
        else -> (v * 65535f).toInt()
    }.toShort()

    companion object {
        const val HEADER = 14
        const val GAMEPAD_ENTRY = 23
        const val METADATA_ENTRY = 28

        const val METADATA = 1
        const val GAMEPAD = 2
        const val CLIENT_METADATA = 8
        const val SERVER_METADATA = 16
        const val VIBRATION = 128
    }
}

/** Rumble request from the console (v8: 13 bytes). Motor values are 0..100. */
data class Rumble(
    val gamepadIndex: Int,
    val leftMotor: Int,
    val rightMotor: Int,
    val leftTrigger: Int,
    val rightTrigger: Int,
    val durationMs: Int,
    val delayMs: Int,
    val repeat: Int,
) {
    companion object {
        fun parse(data: ByteBuffer): Rumble? {
            val b = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            if (b.remaining() < 13) return null
            val type = b.getShort(0).toInt() and 0xFFFF
            if (type and InputEncoder.VIBRATION == 0) return null
            if (b.get(2).toInt() != 0) return null // only FourMotorRumble is defined
            fun u8(i: Int) = b.get(i).toInt() and 0xFF
            fun u16(i: Int) = b.getShort(i).toInt() and 0xFFFF
            return Rumble(u8(3), u8(4), u8(5), u8(6), u8(7), u16(8), u16(10), u8(12))
        }
    }
}
