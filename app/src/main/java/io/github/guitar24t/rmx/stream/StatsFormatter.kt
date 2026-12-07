package io.github.guitar24t.rmx.stream

import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

/** Renders libwebrtc stats as a compact overlay: decoder, profile, fps, bitrate, latency. */
class StatsFormatter {
    private var lastTimestampUs = 0.0
    private var lastBytes = 0.0
    private var lastDecodeTime = 0.0
    private var lastFramesDecoded = 0.0
    private var lastJbDelay = 0.0
    private var lastJbCount = 0.0
    private var lastJbTarget = 0.0
    private var lastAssembly = 0.0
    private var lastAssembled = 0.0

    var lastDecoder: String? = null
        private set

    /**
     * [videoSize] overrides libwebrtc's frame size (the direct decoder hands it placeholders);
     * [extras] are appended as-is (renderer, buffer and input lines).
     */
    fun format(report: RTCStatsReport, videoSize: Pair<Int, Int>? = null, extras: List<String> = emptyList()): String {
        val all = report.statsMap
        val video = all.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "video" }
        if (video == null) {
            val audio = all.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
            val transport = all.values.firstOrNull { it.type == "transport" }
            return "waiting for video… (audio packets ${audio?.num("packetsReceived")?.toLong() ?: 0}, " +
                "transport bytes in ${transport?.num("bytesReceived")?.toLong() ?: 0})"
        }
        val pair = all.values.firstOrNull {
            it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true
        }
        val codec = (video.members["codecId"] as? String)?.let { all[it] }

        val ts = video.timestampUs
        val bytes = video.num("bytesReceived")
        val decodeTime = video.num("totalDecodeTime")
        val framesDecoded = video.num("framesDecoded")
        val jbDelay = video.num("jitterBufferDelay")
        val jbCount = video.num("jitterBufferEmittedCount")
        val jbTarget = video.num("jitterBufferTargetDelay")
        val hasTarget = video.members.containsKey("jitterBufferTargetDelay")
        val assembly = video.num("totalAssemblyTime")
        val assembled = video.num("framesAssembledFromMultiplePackets")
        val hasAssembly = video.members.containsKey("totalAssemblyTime")
        val dt = (ts - lastTimestampUs) / 1_000_000.0
        val mbps = if (lastTimestampUs > 0 && dt > 0) (bytes - lastBytes) * 8 / dt / 1_000_000 else 0.0
        val decodeMs = delta(decodeTime, lastDecodeTime, framesDecoded, lastFramesDecoded) * 1000
        val jbMs = delta(jbDelay, lastJbDelay, jbCount, lastJbCount) * 1000
        val jbTargetMs = delta(jbTarget, lastJbTarget, jbCount, lastJbCount) * 1000
        // jitterBufferDelay runs from a frame's first packet to its hand-off to the decoder;
        // assembly is first → last packet. The rest is time the complete frame waited on the
        // SHIELD (frame buffer, decoder thread). RTP jitter (RFC 3550) is computed per packet on
        // the network thread as it arrives, before any of that.
        val assemblyMs = delta(assembly, lastAssembly, assembled, lastAssembled) * 1000
        val rtpJitterMs = video.num("jitter") * 1000
        lastJbTarget = jbTarget; lastAssembly = assembly; lastAssembled = assembled
        lastTimestampUs = ts; lastBytes = bytes; lastDecodeTime = decodeTime
        lastFramesDecoded = framesDecoded; lastJbDelay = jbDelay; lastJbCount = jbCount

        val decoder = (video.members["decoderImplementation"] as? String)?.let { impl ->
            org.webrtc.RmxLowLatencyDecoder.lastConfig.takeIf { it.startsWith(impl) } ?: impl
        }
        lastDecoder = decoder
        val fmtp = codec?.members?.get("sdpFmtpLine") as? String ?: ""
        val profile = Regex("profile-level-id=([0-9a-fA-F]{6})").find(fmtp)?.groupValues?.get(1)?.let(::profileName) ?: ""
        val rttMs = pair?.num("currentRoundTripTime")?.times(1000)
        val local = (pair?.members?.get("localCandidateId") as? String)?.let { all[it] }
        val remote = (pair?.members?.get("remoteCandidateId") as? String)?.let { all[it] }

        return buildString {
            val (w, h) = videoSize ?: (video.num("frameWidth").toInt() to video.num("frameHeight").toInt())
            appendLine("${w}×$h @ ${"%.0f".format(video.num("framesPerSecond"))} fps")
            appendLine("${(codec?.members?.get("mimeType") as? String)?.removePrefix("video/") ?: "?"} $profile · ${decoder ?: "?"}")
            appendLine("%.1f Mb/s · decode %.1f ms".format(mbps, decodeMs))
            if (hasAssembly) {
                append("webrtc: assembly %.1f + wait %.1f ms · rtp jitter %.1f ms".format(assemblyMs, (jbMs - assemblyMs).coerceAtLeast(0.0), rtpJitterMs))
            } else {
                append("webrtc buffer %.1f ms · rtp jitter %.1f ms".format(jbMs, rtpJitterMs))
            }
            if (hasTarget) append(" (its unused estimate: %.0f)".format(jbTargetMs))
            appendLine()
            appendLine("dropped ${video.num("framesDropped").toLong()} · lost ${video.num("packetsLost").toLong()} · freezes ${video.num("freezeCount").toLong()}")
            if (rttMs != null) append("RTT %.0f ms".format(rttMs))
            if (local != null && remote != null) {
                append(" · ${local.members["candidateType"]}→${remote.members["candidateType"]} ${remote.members["address"]}:${remote.members["port"]}")
            }
            for (line in extras) append("\n").append(line)
        }.trimEnd()
    }

    private fun delta(a: Double, a0: Double, n: Double, n0: Double) = if (n - n0 > 0) (a - a0) / (n - n0) else 0.0

    private fun RTCStats.num(key: String): Double = (members[key] as? Number)?.toDouble() ?: 0.0

    private fun profileName(pli: String): String = when {
        pli.startsWith("640c", true) -> "Constrained High"
        pli.startsWith("64", true) -> "High"
        pli.startsWith("4d", true) -> "Main"
        pli.startsWith("42e", true) -> "Constrained Baseline"
        pli.startsWith("42", true) -> "Baseline"
        else -> pli
    }
}
