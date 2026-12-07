package io.github.guitar24t.rmx.stream

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One monotonic clock for every stream timestamp (input reports, decode, display scheduling). */
object StreamClock {
    /** System.nanoTime() in ms: the clock MediaCodec render timestamps and the display use. */
    fun nowMs(): Double = System.nanoTime() / 1_000_000.0
}

/**
 * Decides when each decoded frame goes on screen (direct renderer only), from measurements.
 *
 * Every frame's transit is measured when it arrives complete (handed to the decoder): arrival
 * time here minus the console's send time (its RTP timestamp). The clocks aren't related, so
 * only the spread matters: a frame's lateness is its transit minus the fastest transit of the
 * last [WINDOW] frames (~4 s). On a LAN this is mostly the console's packet pacing (big frames
 * take longer to arrive), plus any real network jitter. It's measured at arrival, not after
 * decoding, so holding frames can't feed back into the measurement.
 *
 * - [BufferMode.OFF]: every frame goes to the next display refresh after it's decoded.
 * - [BufferMode.AUTO]: frames are held to a common deadline: the 95th percentile of recent
 *   lateness plus the typical decode time. It rises at once when frames arrive unevenly and
 *   halves its excess every half second when they calm down. The first [WARMUP] frames
 *   (stream start, first keyframe) aren't measured.
 *
 * Why hold at all: a frame that arrives a little late can miss its display refresh and land in
 * the next one with its successor, so one is never shown and the other is shown twice
 * (judder). Holds under [DEAD_ZONE_MS] can't change that meaningfully, so they're dropped.
 * Holds are capped at [MAX_HOLD_MS]: frames waiting for their display time keep decoder output
 * buffers busy, and on Tegra ~30 ms of hold starved the decoder (decode times of 50–80 ms).
 *
 * [schedule] runs on the decoder's output thread only; [snapshot] is safe from any thread.
 */
class PlayoutBuffer(val mode: BufferMode) {
    data class Snapshot(
        val mode: BufferMode,
        /** Hold currently applied (always 0 for OFF). */
        val holdMs: Double,
        /** Arrival lateness over the window: what an ideal buffer would need. */
        val p95Ms: Double,
        val maxMs: Double,
        /** Frames in the window that arrived after the applied hold's deadline. */
        val latePct: Double,
        val decodeMs: Double,
        val samples: Int,
    )

    @Volatile var snapshot = Snapshot(mode, 0.0, 0.0, 0.0, 0.0, 0.0, 0)
        private set

    private val transits = DoubleArray(WINDOW)
    private var count = 0
    private var next = 0
    private var seen = 0
    private var lastTransit = Double.NaN
    private var sinceUpdate = 0
    private var holdMs = 0.0
    private var decodeMs = 2.0

    /**
     * Records a decoded frame and returns when to show it, in [StreamClock] ms.
     * A result at or before [decodedMs] means "now".
     */
    fun schedule(sendMs: Double, arrivalMs: Double, decodedMs: Double): Double {
        val transit = arrivalMs - sendMs
        // RTP timestamps wrap (~13 h at 90 kHz) and restart with a new session: start over.
        if (!lastTransit.isNaN() && abs(transit - lastTransit) > RESET_MS) {
            count = 0
            next = 0
            seen = 0
        }
        lastTransit = transit
        if (++seen <= WARMUP) return decodedMs
        decodeMs += (min(decodedMs - arrivalMs, MAX_DECODE_MS) - decodeMs) * 0.05

        transits[next] = transit
        next = (next + 1) % WINDOW
        if (count < WINDOW) count++
        var base = Double.MAX_VALUE
        for (i in 0 until count) base = min(base, transits[i])
        if (++sinceUpdate >= UPDATE_EVERY) {
            sinceUpdate = 0
            update(base)
        }
        val hold = appliedHold()
        return if (hold > 0) sendMs + base + hold + decodeMs else decodedMs
    }

    private fun appliedHold(): Double = if (mode == BufferMode.AUTO && holdMs >= DEAD_ZONE_MS) holdMs else 0.0

    private fun update(base: Double) {
        val sorted = transits.copyOf(count).also { it.sort() }
        val p95 = sorted[((count - 1) * 0.95).toInt()] - base
        val maxLate = sorted[count - 1] - base
        val target = min(p95, MAX_HOLD_MS)
        holdMs = if (target >= holdMs) target else holdMs - (holdMs - target) * 0.5
        val hold = appliedHold()
        val late = sorted.count { it - base > hold + LATE_SLACK_MS }
        snapshot = Snapshot(mode, hold, p95, maxLate, 100.0 * late / count, decodeMs, count)
    }

    fun describe(): String {
        val s = snapshot
        if (s.samples == 0) return "buffer ${mode.label}: measuring…"
        val jitter = "arrival jitter p95 %.1f max %.0f ms".format(s.p95Ms, s.maxMs)
        if (mode != BufferMode.AUTO) return "buffer ${mode.label}: $jitter"
        return "buffer ${mode.label}: hold %.0f ms · $jitter · late %.1f%%".format(s.holdMs, s.latePct)
    }

    companion object {
        const val WINDOW = 240           // ~4 s at 60 fps
        const val WARMUP = 90            // ~1.5 s of stream start isn't representative
        const val UPDATE_EVERY = 30      // re-size the hold every ~0.5 s
        const val DEAD_ZONE_MS = 2.0
        const val MAX_HOLD_MS = 20.0
        const val MAX_DECODE_MS = 8.0
        const val LATE_SLACK_MS = 1.0    // RTP→ms rounding is up to 1 ms
        const val RESET_MS = 1_000.0
    }
}
