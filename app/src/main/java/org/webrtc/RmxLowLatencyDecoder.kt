package org.webrtc

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface

/**
 * Builds libwebrtc's own AndroidVideoDecoder, but with a MediaCodec factory that configures the
 * codec for real-time use: KEY_LOW_LATENCY when the decoder advertises FEATURE_LowLatency
 * (Tegra's OMX.Nvidia.h264.decode does) and KEY_PRIORITY = 0 (real-time).
 *
 * This file is in package org.webrtc only to reach libwebrtc's package-private MediaCodec
 * plumbing (AndroidVideoDecoder, MediaCodecWrapper*, MediaCodecUtils). It sits in the same
 * class loader as the libwebrtc AAR, so package-private access works at runtime.
 */
object RmxLowLatencyDecoder {
    private const val TAG = "RmxDecoder"

    /** What the most recent decoder was configured with, for the stats overlay. */
    @Volatile var lastConfig: String = ""
        private set

    /** Returns null when there's no suitable hardware decoder; callers fall back to stock. */
    fun create(info: VideoCodecInfo, sharedContext: EglBase.Context?, lowLatency: Boolean): VideoDecoder? {
        val type = runCatching { VideoCodecMimeType.valueOf(info.name) }.getOrNull() ?: return null
        val mime = type.mimeType()
        val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { c ->
            !c.isEncoder && !c.name.endsWith(".secure") && c.supportedTypes.any { it.equals(mime, true) } &&
                (Build.VERSION.SDK_INT < 29 || (c.isHardwareAccelerated && !c.isSoftwareOnly))
        } ?: return null
        val caps = codec.getCapabilitiesForType(mime)
        val color = MediaCodecUtils.selectColorFormat(MediaCodecUtils.DECODER_COLOR_FORMATS, caps) ?: return null
        val supportsLowLatency = Build.VERSION.SDK_INT >= 30 &&
            caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        val factory = RealtimeCodecFactory(lowLatency && supportsLowLatency)
        return AndroidVideoDecoder(factory, codec.name, type, color, sharedContext)
    }

    private class RealtimeCodecFactory(private val lowLatency: Boolean) : MediaCodecWrapperFactory {
        private val inner = MediaCodecWrapperFactoryImpl()
        override fun createByCodecName(name: String): MediaCodecWrapper =
            RealtimeCodec(inner.createByCodecName(name), name, lowLatency)
    }

    private class RealtimeCodec(
        private val inner: MediaCodecWrapper,
        private val name: String,
        private val lowLatency: Boolean,
    ) : MediaCodecWrapper by inner {
        override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
            if (lowLatency && Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
            lastConfig = "$name${if (lowLatency) " · low-latency" else ""}"
            Log.i(TAG, "configuring $name: $format")
            inner.configure(format, surface, crypto, flags)
        }
    }
}
