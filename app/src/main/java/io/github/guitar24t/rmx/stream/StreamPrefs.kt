package io.github.guitar24t.rmx.stream

import android.content.Context
import androidx.core.content.edit
import io.github.guitar24t.rmx.xhome.StreamResolution

enum class H264Profile(val label: String, val prefixes: List<String>) {
    HIGH("High", listOf("64", "640c", "4d", "42e", "420")),
    MAIN("Main", listOf("4d", "42e", "420")),
    BASELINE("Baseline", listOf("42e", "420")),
}

/** How decoded video reaches the screen. */
enum class VideoPath(val label: String) {
    /** MediaCodec renders straight onto the SurfaceView (Moonlight-style). */
    DIRECT("direct"),
    /** libwebrtc's own decoder → OpenGL renderer (the original path, kept for comparison). */
    WEBRTC("WebRTC renderer"),
}

/** TV output while streaming (see DisplayModes). */
enum class TvMode(val label: String) {
    UNCHANGED("unchanged"),
    /** Current resolution at the refresh rate closest to 60 Hz. */
    NATIVE_60("60 Hz while streaming"),
    /**
     * 1080p at ~60 Hz. The SHIELD's UI already runs at 1080p, so the stream is scaled down, never
     * up, and NVIDIA's AI upscaler (which on this SHIELD handles video up to 63 fps and cost a
     * full display refresh) has nothing to do. The TV scales 1080p to its panel.
     */
    P1080_60("1080p 60 Hz while streaming (skips SHIELD upscaling)"),
}

/** Frame hold before display, direct path only (see PlayoutBuffer). */
enum class BufferMode(val label: String) {
    AUTO("auto"),
    OFF("none"),
}

class StreamPrefs(context: Context) {
    private val p = context.getSharedPreferences("stream", Context.MODE_PRIVATE)

    var resolution: StreamResolution
        get() = runCatching { StreamResolution.valueOf(p.getString("res", null)!!) }.getOrDefault(StreamResolution.P1080)
        set(v) = p.edit { putString("res", v.name) }

    var profile: H264Profile
        get() = runCatching { H264Profile.valueOf(p.getString("profile", null)!!) }.getOrDefault(H264Profile.HIGH)
        set(v) = p.edit { putString("profile", v.name) }

    /**
     * Default 1080p (measured: median release→screen 26.8 ms vs 35.8 ms at 4K with AI upscaling
     * on). Older builds stored only "60 Hz while streaming" on/off; "off" still means UNCHANGED.
     */
    var tvMode: TvMode
        get() = p.getString("tv_mode", null)?.let { runCatching { TvMode.valueOf(it) }.getOrNull() }
            ?: if (p.contains("match_display") && !p.getBoolean("match_display", true)) TvMode.UNCHANGED else TvMode.P1080_60
        set(v) = p.edit { putString("tv_mode", v.name) }

    /** MediaCodec KEY_LOW_LATENCY on decoders that support it. */
    var lowLatencyDecode: Boolean
        get() = p.getBoolean("ll_decode", true)
        set(v) = p.edit { putBoolean("ll_decode", v) }

    /** Ask the TV for game mode (HDMI ALLM) while streaming. */
    var gameMode: Boolean
        get() = p.getBoolean("game_mode", true)
        set(v) = p.edit { putBoolean("game_mode", v) }

    var videoPath: VideoPath
        get() = runCatching { VideoPath.valueOf(p.getString("video_path", null)!!) }.getOrDefault(VideoPath.DIRECT)
        set(v) = p.edit { putString("video_path", v.name) }

    var bufferMode: BufferMode
        get() = runCatching { BufferMode.valueOf(p.getString("buffer", null)!!) }.getOrDefault(BufferMode.OFF)
        set(v) = p.edit { putString("buffer", v.name) }

    var showStats: Boolean
        get() = p.getBoolean("stats", false)
        set(v) = p.edit { putBoolean("stats", v) }

    var preferIpv6: Boolean
        get() = p.getBoolean("ipv6", false)
        set(v) = p.edit { putBoolean("ipv6", v) }
}
