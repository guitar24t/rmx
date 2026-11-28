package io.github.guitar24t.rmx.ui

import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import io.github.guitar24t.rmx.RmxApp
import io.github.guitar24t.rmx.stream.ShieldVideoDecoderFactory
import io.github.guitar24t.rmx.util.Codecs
import io.github.guitar24t.rmx.util.DisplayModes
import org.webrtc.EglBase
import org.webrtc.HardwareVideoDecoderFactory

/** What the device can hardware-decode, and what our WebRTC stack will advertise. */
class DiagnosticsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setTextColor(0xFFE8EDE9.toInt())
            setPadding(dp(48), dp(32), dp(48), dp(32))
            isFocusable = true
        }
        setContentView(ScrollView(this).apply { addView(text) })
        text.text = report()
        Log.i("RmxDiag", text.text.toString())
    }

    private fun report(): String = buildString {
        appendLine("Device   ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
        appendLine("SoC      ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL else Build.HARDWARE}")
        appendLine()
        appendLine("Display")
        val modes = DisplayModes.describe(this@DiagnosticsActivity)
        modes.forEach { appendLine("  $it") }
        appendLine()
        appendLine("Video decoders (MediaCodec)")
        for (d in Codecs.videoDecoders().sortedWith(compareBy({ !it.hardware }, { it.mime }))) {
            val hw = if (d.hardware) "HW" else "sw"
            val ll = if (d.lowLatency) " low-latency" else ""
            val fps = d.fps1080?.let { " 1080p≤%.0ffps".format(it) } ?: ""
            appendLine("  [$hw] %-34s %-24s max %dx%d%s%s".format(d.name, d.mime, d.maxWidth, d.maxHeight, fps, ll))
        }
        appendLine()
        RmxApp.instance.ensureWebRtc()
        val egl = EglBase.create()
        try {
            appendLine("libwebrtc stock HardwareVideoDecoderFactory advertises:")
            HardwareVideoDecoderFactory(egl.eglBaseContext).supportedCodecs.forEach { appendLine("  ${it.name} ${it.params}") }
            val ours = ShieldVideoDecoderFactory(egl.eglBaseContext)
            appendLine()
            appendLine("RMX ShieldVideoDecoderFactory advertises (H.264 → ${ours.hardwareAvcDecoder ?: "NO HW DECODER"}):")
            ours.supportedCodecs.forEach { appendLine("  ${it.name} ${it.params}") }
        } finally {
            egl.release()
        }
    }
}
