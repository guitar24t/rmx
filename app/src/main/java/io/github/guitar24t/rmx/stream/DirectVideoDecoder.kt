package io.github.guitar24t.rmx.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import io.github.guitar24t.rmx.util.Codecs
import org.webrtc.EncodedImage
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoDecoder
import org.webrtc.VideoFrame
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/** The screen surface the direct decoder draws on, and what it reports back to the stream UI. */
class DirectVideoTarget(
    val surface: Surface,
    val buffer: PlayoutBuffer,
    private val onSize: (width: Int, height: Int) -> Unit,
    private val onFirstFrame: () -> Unit,
) {
    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set
    @Volatile var decoder = ""
        internal set
    @Volatile private var firstFrameSent = false

    internal fun size(w: Int, h: Int) {
        if (w == width && h == height) return
        width = w
        height = h
        onSize(w, h)
    }

    internal fun frameShown() {
        if (firstFrameSent) return
        firstFrameSent = true
        onFirstFrame()
    }

    /** Frames decoded but not shown: a newer one was already waiting, or the display was backed up. */
    @Volatile var skippedStale = 0L
        internal set
    @Volatile var skippedBacklog = 0L
        internal set

    // Release → rendered, from MediaCodec's OnFrameRenderedListener (may arrive batched; for
    // display only, never for control).
    private val displayMs = DoubleArray(240)
    private var displayCount = 0
    private var displayNext = 0

    @Synchronized internal fun recordDisplay(ms: Double) {
        displayMs[displayNext] = ms
        displayNext = (displayNext + 1) % displayMs.size
        if (displayCount < displayMs.size) displayCount++
    }

    @Synchronized fun describeDisplay(): String {
        val skipped = "skipped stale $skippedStale · backlog $skippedBacklog"
        if (displayCount == 0) return "display: no render reports yet · $skipped"
        val sorted = displayMs.copyOf(displayCount).also { it.sort() }
        fun pct(p: Double) = sorted[((displayCount - 1) * p).toInt()]
        return "display: release→shown p50 %.0f p95 %.0f max %.0f ms · %s".format(pct(0.5), pct(0.95), sorted[displayCount - 1], skipped)
    }
}

/**
 * Hardware decoding straight onto the screen's Surface, the way Moonlight renders.
 *
 * libwebrtc's own path decodes into a SurfaceTexture, then a GL thread draws that texture into
 * the SurfaceView: extra thread hops, a GPU pass and often another display refresh of delay.
 * Here MediaCodec renders into the SurfaceView itself, and each frame is released with a
 * display timestamp of "now" (or [PlayoutBuffer]'s deadline); if two frames land on the same
 * refresh the newer one wins.
 *
 * Nothing downstream drops frames on the SHIELD (SurfaceFlinger back-pressure is disabled), and
 * the 59.94 fps stream on a 60 Hz display drains a backlog by only ~1 ms/s. After a stall,
 * frames queued for the display held the decoder's output buffers, and latency stayed ~70 ms
 * higher for over a minute. So, as Moonlight does: when newer outputs are already waiting only
 * the newest is shown, and when a frame leaves the decoder more than [BACKLOG_MS] after it went
 * in (the display is holding buffers), it isn't shown (at most [MAX_BACKLOG_SKIPS] in a row).
 *
 * libwebrtc still does packet reassembly, loss recovery and stats. It gets a 2×2 placeholder
 * per decoded frame so frame counts and decode times stay accurate; nothing renders it.
 */
class DirectVideoDecoder private constructor(
    private val codecName: String,
    private val mime: String,
    private val lowLatency: Boolean,
    private val target: DirectVideoTarget,
    private val onFrame: ((FrameMetadata) -> Unit)?,
) : VideoDecoder {
    private class Pending(val arrivalMs: Double, val submittedMs: Double)

    private var callback: VideoDecoder.Callback? = null
    private var placeholder: JavaI420Buffer? = null
    private var codec: MediaCodec? = null
    @Volatile private var activeCodec: MediaCodec? = null
    private var outputThread: Thread? = null
    private var renderThread: android.os.HandlerThread? = null
    private val releasedAt = ConcurrentHashMap<Long, Long>() // PTS µs → release call, ns
    private var width = 0
    private var height = 0
    private var keyFrameRequired = true
    private val pending = ConcurrentHashMap<Long, Pending>()

    override fun initDecode(settings: VideoDecoder.Settings, callback: VideoDecoder.Callback): VideoCodecStatus {
        this.callback = callback
        width = settings.width
        height = settings.height
        keyFrameRequired = true
        placeholder?.release()
        placeholder = JavaI420Buffer.allocate(2, 2)
        target.decoder = implementationName
        return VideoCodecStatus.OK
    }

    // libwebrtc's JNI passes info = null; a non-null Kotlin parameter would abort inside native code.
    override fun decode(frame: EncodedImage, info: VideoDecoder.DecodeInfo?): VideoCodecStatus {
        val arrival = StreamClock.nowMs()
        val key = frame.frameType == EncodedImage.FrameType.VideoFrameKey
        if (keyFrameRequired && !key) return VideoCodecStatus.NO_OUTPUT // libwebrtc asks for a keyframe
        if (key) {
            val w = frame.encodedWidth.takeIf { it > 0 } ?: width.takeIf { it > 0 } ?: 1920
            val h = frame.encodedHeight.takeIf { it > 0 } ?: height.takeIf { it > 0 } ?: 1080
            if (codec == null || w != width || h != height) {
                val status = configure(w, h)
                if (status != VideoCodecStatus.OK) return status
            }
        }
        val c = codec ?: return VideoCodecStatus.UNINITIALIZED
        val size = frame.buffer.remaining()
        if (size == 0) return VideoCodecStatus.ERR_SIZE
        try {
            val index = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index < 0) {
                Log.e(TAG, "no decoder input buffer within ${INPUT_TIMEOUT_US / 1000} ms")
                return VideoCodecStatus.ERROR
            }
            val input = c.getInputBuffer(index) ?: return VideoCodecStatus.ERROR
            if (input.capacity() < size) {
                Log.e(TAG, "frame of $size B exceeds input buffer ${input.capacity()} B")
                return VideoCodecStatus.ERROR
            }
            input.clear()
            input.put(frame.buffer.duplicate())
            // captureTimeNs is (RTP timestamp / 90) whole ms; its µs value round-trips exactly.
            val ptsUs = frame.captureTimeNs / 1000
            pending[ptsUs] = Pending(arrival, StreamClock.nowMs())
            if (pending.size > 120) pending.clear() // frames the codec dropped; don't grow forever
            c.queueInputBuffer(index, 0, size, ptsUs, 0)
        } catch (e: Exception) {
            Log.e(TAG, "decode failed; resetting the codec", e)
            stopCodec()
            keyFrameRequired = true
            return VideoCodecStatus.ERROR
        }
        keyFrameRequired = false
        return VideoCodecStatus.OK
    }

    private fun configure(w: Int, h: Int): VideoCodecStatus {
        stopCodec()
        if (!target.surface.isValid) {
            Log.e(TAG, "screen surface is gone")
            return VideoCodecStatus.ERROR
        }
        return try {
            val c = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat(mime, w, h)
            if (lowLatency && Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
            Log.i(TAG, "configuring $codecName → screen surface: $format")
            c.configure(format, target.surface, null, 0)
            val rt = renderThread ?: android.os.HandlerThread("RmxRenderReports").apply { start() }.also { renderThread = it }
            c.setOnFrameRenderedListener({ _, ptsUs, renderedNs ->
                releasedAt.remove(ptsUs)?.let { target.recordDisplay((renderedNs - it) / 1_000_000.0) }
            }, android.os.Handler(rt.looper))
            c.start()
            codec = c
            activeCodec = c
            width = w
            height = h
            pending.clear()
            outputThread = Thread({ outputLoop(c) }, "RmxDirectVideo").apply { start() }
            VideoCodecStatus.OK
        } catch (e: Exception) {
            Log.e(TAG, "couldn't start $codecName", e)
            stopCodec()
            VideoCodecStatus.ERROR
        }
    }

    private fun outputLoop(c: MediaCodec) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val info = MediaCodec.BufferInfo()
        val newer = MediaCodec.BufferInfo()
        var backlogSkips = 0
        try {
            while (activeCodec === c) {
                var index = c.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) onFormat(c.outputFormat)
                if (index < 0) continue
                // Newer outputs already decoded? Only the newest is worth showing.
                while (true) {
                    val n = c.dequeueOutputBuffer(newer, 0)
                    if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { onFormat(c.outputFormat); continue }
                    if (n < 0) break
                    finish(c, index, info, Skip.STALE)
                    index = n
                    info.set(newer.offset, newer.size, newer.presentationTimeUs, newer.flags)
                }
                val mode = if (backlogSkips < MAX_BACKLOG_SKIPS) Skip.IF_BACKLOGGED else Skip.NEVER
                backlogSkips = if (finish(c, index, info, mode)) 0 else backlogSkips + 1
            }
        } catch (e: Exception) {
            if (activeCodec === c) Log.e(TAG, "output failed", e)
        }
    }

    private enum class Skip { NEVER, IF_BACKLOGGED, STALE }

    /** Shows (or skips) one decoded output; returns true if it was sent to the display. */
    private fun finish(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo, skip: Skip): Boolean {
        val decoded = StreamClock.nowMs()
        val captureTimeNs = info.presentationTimeUs * 1000
        val sendMs = captureTimeNs / 1_000_000.0
        val p = pending.remove(info.presentationTimeUs)
        val submitted = p?.submittedMs ?: decoded
        val showAt = target.buffer.schedule(sendMs, p?.arrivalMs ?: decoded, decoded)
        val show = when (skip) {
            Skip.STALE -> false
            Skip.IF_BACKLOGGED -> decoded - submitted <= BACKLOG_MS
            Skip.NEVER -> true
        }
        if (show) {
            val nowNs = System.nanoTime()
            val showAtNs = max(nowNs, (showAt * 1_000_000).toLong())
            releasedAt[info.presentationTimeUs] = nowNs
            if (releasedAt.size > 120) releasedAt.clear() // render reports that never came
            c.releaseOutputBuffer(index, showAtNs)
            target.frameShown()
            val rtp = (captureTimeNs / 1_000_000L * 90L) and 0xFFFFFFFFL
            onFrame?.invoke(FrameMetadata(rtp, p?.arrivalMs ?: decoded, submitted, decoded, showAtNs / 1_000_000.0))
        } else {
            c.releaseOutputBuffer(index, false)
            if (skip == Skip.STALE) target.skippedStale++ else target.skippedBacklog++
        }

        // libwebrtc's bookkeeping and stats count every decoded frame, shown or not. Not after
        // release() has begun: the native side may be going away.
        if (activeCodec !== c) return show
        val cb = callback ?: return show
        val buf = placeholder ?: return show
        buf.retain()
        val frame = VideoFrame(buf, 0, captureTimeNs)
        cb.onDecodedFrame(frame, (decoded - submitted).roundToInt(), null)
        frame.release()
        return show
    }

    private fun onFormat(f: MediaFormat) {
        var w = f.getInteger(MediaFormat.KEY_WIDTH)
        var h = f.getInteger(MediaFormat.KEY_HEIGHT)
        if (f.containsKey(CROP_RIGHT) && f.containsKey(CROP_LEFT)) w = f.getInteger(CROP_RIGHT) - f.getInteger(CROP_LEFT) + 1
        if (f.containsKey(CROP_BOTTOM) && f.containsKey(CROP_TOP)) h = f.getInteger(CROP_BOTTOM) - f.getInteger(CROP_TOP) + 1
        Log.i(TAG, "output format: ${w}x$h ($f)")
        target.size(w, h)
    }

    /** Returns false if the output thread didn't stop in time (it may still touch [placeholder]). */
    private fun stopCodec(): Boolean {
        val c = codec ?: return true
        activeCodec = null
        codec = null
        val thread = outputThread
        thread?.join(2_000)
        val stopped = thread?.isAlive != true
        outputThread = null
        runCatching { c.stop() }
        runCatching { c.release() }
        pending.clear()
        releasedAt.clear()
        return stopped
    }

    override fun release(): VideoCodecStatus {
        if (stopCodec()) {
            placeholder?.release()
            callback = null
        } else {
            Log.w(TAG, "output thread still running at release; leaving its placeholder alive")
        }
        placeholder = null
        renderThread?.quitSafely()
        renderThread = null
        return VideoCodecStatus.OK
    }

    // ASCII only: libwebrtc mangles other characters in this name, and the JNI string check
    // then aborts the app when stats are read.
    override fun getImplementationName(): String = "$codecName (direct${if (lowLatency) ", low-latency" else ""})"

    companion object {
        private const val TAG = "RmxDirect"
        private const val INPUT_TIMEOUT_US = 200_000L
        private const val OUTPUT_TIMEOUT_US = 50_000L
        /** Normal is ~2 ms; this much means the display is holding the decoder's output buffers. */
        private const val BACKLOG_MS = 25.0
        private const val MAX_BACKLOG_SKIPS = 2
        private const val CROP_LEFT = "crop-left"
        private const val CROP_RIGHT = "crop-right"
        private const val CROP_TOP = "crop-top"
        private const val CROP_BOTTOM = "crop-bottom"

        private val MIME = mapOf(
            "H264" to MediaFormat.MIMETYPE_VIDEO_AVC,
            "H265" to MediaFormat.MIMETYPE_VIDEO_HEVC,
            "VP8" to MediaFormat.MIMETYPE_VIDEO_VP8,
            "VP9" to MediaFormat.MIMETYPE_VIDEO_VP9,
            "AV1" to "video/av01",
        )

        /** Null when there's no hardware decoder for the codec; the caller falls back. */
        fun create(
            info: VideoCodecInfo,
            target: DirectVideoTarget,
            lowLatency: Boolean,
            onFrame: ((FrameMetadata) -> Unit)?,
        ): DirectVideoDecoder? {
            val mime = MIME[info.name.uppercase()] ?: return null
            val name = Codecs.hardwareDecoderFor(mime) ?: return null
            val caps = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { it.name == name }?.getCapabilitiesForType(mime)
            val ll = lowLatency && Build.VERSION.SDK_INT >= 30 &&
                caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
            return DirectVideoDecoder(name, mime, ll, target, onFrame)
        }
    }
}
