package io.github.guitar24t.rmx.util

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

object Codecs {
    data class Decoder(
        val name: String,
        val mime: String,
        val hardware: Boolean,
        val lowLatency: Boolean,
        val maxWidth: Int,
        val maxHeight: Int,
        val fps1080: Double?,
    )

    private val SOFTWARE_PREFIXES = listOf("OMX.google.", "c2.android.", "OMX.SEC.", "c2.google.")

    fun isHardware(info: MediaCodecInfo): Boolean =
        if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated && !info.isSoftwareOnly
        else SOFTWARE_PREFIXES.none { info.name.startsWith(it) }

    fun videoDecoders(): List<Decoder> {
        val out = mutableListOf<Decoder>()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (info.isEncoder) continue
            for (mime in info.supportedTypes) {
                if (!mime.startsWith("video/")) continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val v = caps.videoCapabilities ?: continue
                val lowLatency = Build.VERSION.SDK_INT >= 30 &&
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                val fps = runCatching {
                    if (v.isSizeSupported(1920, 1080)) v.getSupportedFrameRatesFor(1920, 1080).upper else null
                }.getOrNull()
                out += Decoder(
                    name = info.name,
                    mime = mime,
                    hardware = isHardware(info),
                    lowLatency = lowLatency,
                    maxWidth = v.supportedWidths.upper,
                    maxHeight = v.supportedHeights.upper,
                    fps1080 = fps,
                )
            }
        }
        return out
    }

    /** First hardware decoder for [mime] that isn't a DRM-only (.secure) instance. */
    fun hardwareDecoderFor(mime: String): String? =
        videoDecoders().firstOrNull { it.mime == mime && it.hardware && !it.name.endsWith(".secure") }?.name
}
