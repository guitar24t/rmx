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
}

/**
 * Hardware decoding straight onto the screen's Surface, the way Moonlight renders.
 *
 * libwebrtc's own path decodes into a SurfaceTexture, then a GL thread draws that texture into
 * the SurfaceView: extra thread hops, a GPU pass and often another display refresh of delay.
 * Here MediaCodec renders into the SurfaceView itself, and each frame is released with a
 * display timestamp of "now" (or [PlayoutBuffer]'s deadline). Per MediaCodec's contract that
 * shows it at the next refresh, and if two frames land on the same refresh the newer one wins.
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
        while (activeCodec === c) {
            val index = try {
                c.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
            } catch (e: Exception) {
                if (activeCodec === c) Log.e(TAG, "output failed", e)
                return
            }
            when {
                index >= 0 -> show(c, index, info)
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(c.outputFormat)
            }
        }
    }

    private fun show(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        val decoded = StreamClock.nowMs()
        val captureTimeNs = info.presentationTimeUs * 1000
        val sendMs = captureTimeNs / 1_000_000.0
        val p = pending.remove(info.presentationTimeUs)
        val showAt = target.buffer.schedule(sendMs, p?.arrivalMs ?: decoded, decoded)
        val nowNs = System.nanoTime()
        val showAtNs = max(nowNs, (showAt * 1_000_000).toLong())
        try {
            c.releaseOutputBuffer(index, showAtNs)
        } catch (e: Exception) {
            if (activeCodec === c) Log.w(TAG, "couldn't render frame: ${e.message}")
            return
        }
        target.frameShown()

        val submitted = p?.submittedMs ?: decoded
        val rtp = (captureTimeNs / 1_000_000L * 90L) and 0xFFFFFFFFL
        onFrame?.invoke(FrameMetadata(rtp, p?.arrivalMs ?: decoded, submitted, decoded, showAtNs / 1_000_000.0))

        val cb = callback ?: return
        val buf = placeholder ?: return
        buf.retain()
        val frame = VideoFrame(buf, 0, captureTimeNs)
        cb.onDecodedFrame(frame, (decoded - submitted).roundToInt(), null)
        frame.release()
    }

    private fun onFormat(f: MediaFormat) {
        var w = f.getInteger(MediaFormat.KEY_WIDTH)
        var h = f.getInteger(MediaFormat.KEY_HEIGHT)
        if (f.containsKey(CROP_RIGHT) && f.containsKey(CROP_LEFT)) w = f.getInteger(CROP_RIGHT) - f.getInteger(CROP_LEFT) + 1
        if (f.containsKey(CROP_BOTTOM) && f.containsKey(CROP_TOP)) h = f.getInteger(CROP_BOTTOM) - f.getInteger(CROP_TOP) + 1
        Log.i(TAG, "output format: ${w}x$h ($f)")
        target.size(w, h)
    }

    private fun stopCodec() {
        val c = codec ?: return
        activeCodec = null
        codec = null
        outputThread?.join(1_000)
        outputThread = null
        runCatching { c.stop() }
        runCatching { c.release() }
        pending.clear()
    }

    override fun release(): VideoCodecStatus {
        stopCodec()
        placeholder?.release()
        placeholder = null
        callback = null
        return VideoCodecStatus.OK
    }

    // ASCII only: libwebrtc mangles other characters in this name, and the JNI string check
    // then aborts the app when stats are read.
    override fun getImplementationName(): String = "$codecName (direct${if (lowLatency) ", low-latency" else ""})"

    companion object {
        private const val TAG = "RmxDirect"
        private const val INPUT_TIMEOUT_US = 200_000L
        private const val OUTPUT_TIMEOUT_US = 50_000L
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
