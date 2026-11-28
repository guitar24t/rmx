package io.github.guitar24t.rmx.stream

import io.github.guitar24t.rmx.util.Codecs
import org.webrtc.EglBase
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.RmxLowLatencyDecoder
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoDecoder
import org.webrtc.VideoDecoderFactory

/**
 * Hardware-first decoder factory.
 *
 * Stock libwebrtc only advertises H.264 High profile for Qualcomm and Exynos decoders, so on a
 * SHIELD it would negotiate Constrained Baseline even though Tegra's OMX.Nvidia.h264.decode
 * handles High profile in hardware. This factory adds the High-profile variants whenever a
 * hardware AVC decoder exists. libwebrtc's MediaCodec decoder picks the component by MIME type,
 * not profile, so every H.264 variant still lands on the same hardware decoder.
 *
 * Hardware decoders are built by [RmxLowLatencyDecoder] (real-time MediaCodec configuration).
 * Software decoders are kept only as a fallback for non-H.264 codecs.
 */
class ShieldVideoDecoderFactory(
    private val sharedContext: EglBase.Context?,
    private val onFrame: ((FrameMetadata) -> Unit)? = null,
    private val lowLatency: Boolean = true,
) : VideoDecoderFactory {
    private val hardware = HardwareVideoDecoderFactory(sharedContext)
    private val software = SoftwareVideoDecoderFactory()

    val hardwareAvcDecoder: String? = Codecs.hardwareDecoderFor("video/avc")

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        val out = LinkedHashMap<String, VideoCodecInfo>()
        fun add(info: VideoCodecInfo) {
            out.putIfAbsent(info.name + info.params.toSortedMap().toString(), info)
        }
        if (hardwareAvcDecoder != null) {
            for (profile in H264_PROFILES) add(h264(profile))
        }
        hardware.supportedCodecs.forEach(::add)
        software.supportedCodecs.filter { it.name != "H264" }.forEach(::add)
        return out.values.toTypedArray()
    }

    override fun createDecoder(info: VideoCodecInfo): VideoDecoder? {
        val hw = RmxLowLatencyDecoder.create(info, sharedContext, lowLatency) ?: hardware.createDecoder(info)
        if (hw != null) return onFrame?.let { FrameTelemetryDecoder(hw, it) } ?: hw
        return if (info.name != "H264") software.createDecoder(info) else null
    }

    companion object {
        /** High, Constrained High, Main, Constrained Baseline: best first. */
        val H264_PROFILES = listOf("64001f", "640c1f", "4d001f", "42e01f")

        fun h264(profileLevelId: String) = VideoCodecInfo(
            "H264",
            mapOf(
                "level-asymmetry-allowed" to "1",
                "packetization-mode" to "1",
                "profile-level-id" to profileLevelId,
            ),
            emptyList(),
        )
    }
}
