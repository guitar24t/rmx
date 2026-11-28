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

    var lastDecoder: String? = null
        private set

    fun format(report: RTCStatsReport): String {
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
        val dt = (ts - lastTimestampUs) / 1_000_000.0
        val mbps = if (lastTimestampUs > 0 && dt > 0) (bytes - lastBytes) * 8 / dt / 1_000_000 else 0.0
        val decodeMs = delta(decodeTime, lastDecodeTime, framesDecoded, lastFramesDecoded) * 1000
        val jbMs = delta(jbDelay, lastJbDelay, jbCount, lastJbCount) * 1000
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
            appendLine("${video.num("frameWidth").toInt()}×${video.num("frameHeight").toInt()} @ ${"%.0f".format(video.num("framesPerSecond"))} fps")
            appendLine("${(codec?.members?.get("mimeType") as? String)?.removePrefix("video/") ?: "?"} $profile · ${decoder ?: "?"}")
            appendLine("%.1f Mb/s · decode %.1f ms · jitter buf %.0f ms".format(mbps, decodeMs, jbMs))
            appendLine("dropped ${video.num("framesDropped").toLong()} · lost ${video.num("packetsLost").toLong()} · freezes ${video.num("freezeCount").toLong()}")
            if (rttMs != null) append("RTT %.0f ms".format(rttMs))
            if (local != null && remote != null) {
                append(" · ${local.members["candidateType"]}→${remote.members["candidateType"]} ${remote.members["address"]}:${remote.members["port"]}")
            }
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
