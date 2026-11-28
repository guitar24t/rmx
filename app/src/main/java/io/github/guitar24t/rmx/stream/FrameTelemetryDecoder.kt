package io.github.guitar24t.rmx.stream

import android.os.SystemClock
import org.webrtc.EncodedImage
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoDecoder
import java.util.concurrent.ConcurrentHashMap

/** One video frame report for the input channel's Metadata section (all times in ms). */
data class FrameMetadata(
    val serverDataKey: Long,
    val arrivalMs: Double,
    val submittedMs: Double,
    val decodedMs: Double,
    val renderedMs: Double,
)

/**
 * Wraps a Java (MediaCodec) decoder to time every frame. The console wants these reports
 * back with the controller data, like the web client's requestVideoFrameCallback telemetry.
 *
 * libwebrtc hands Java decoders captureTimeNs = (RTP timestamp / 90) ms, and AndroidVideoDecoder
 * returns it as the decoded frame's timestampNs, so it both matches decode↔output and recovers
 * the frame's RTP timestamp to within a millisecond.
 *
 * Only wrap Java decoders: native-backed ones (software factory) must not be wrapped.
 */
class FrameTelemetryDecoder(
    private val inner: VideoDecoder,
    private val onFrame: (FrameMetadata) -> Unit,
) : VideoDecoder {
    private val submitted = ConcurrentHashMap<Long, Double>()

    override fun initDecode(settings: VideoDecoder.Settings, callback: VideoDecoder.Callback): VideoCodecStatus =
        inner.initDecode(settings) { frame, decodeTimeMs, qp ->
            val now = nowMs()
            val submit = submitted.remove(frame.timestampNs) ?: now
            val rtp = (frame.timestampNs / 1_000_000L * 90L) and 0xFFFFFFFFL
            onFrame(FrameMetadata(rtp, submit, submit, now, now))
            callback.onDecodedFrame(frame, decodeTimeMs, qp)
        }

    // libwebrtc's JNI passes info = null; a non-null Kotlin parameter would throw inside native code and abort.
    override fun decode(frame: EncodedImage, info: VideoDecoder.DecodeInfo?): VideoCodecStatus {
        submitted[frame.captureTimeNs] = nowMs()
        if (submitted.size > 240) submitted.clear() // frames the decoder dropped; don't grow forever
        return inner.decode(frame, info)
    }

    override fun release(): VideoCodecStatus {
        submitted.clear()
        return inner.release()
    }

    override fun getImplementationName(): String = inner.implementationName

    companion object {
        fun nowMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0
    }
}
