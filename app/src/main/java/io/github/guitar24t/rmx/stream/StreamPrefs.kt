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

    /** Switch the TV to exactly 60 Hz (same resolution) while streaming. */
    var matchDisplay: Boolean
        get() = p.getBoolean("match_display", true)
        set(v) = p.edit { putBoolean("match_display", v) }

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
