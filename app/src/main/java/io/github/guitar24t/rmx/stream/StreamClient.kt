package io.github.guitar24t.rmx.stream

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import io.github.guitar24t.rmx.RmxApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpCapabilities
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

/**
 * The native side of an xHome stream: one PeerConnection with the four channels the console
 * expects (chat, control, input, message), audio sendrecv + video recvonly, hardware-first
 * video decoding, and the message/control/input protocols.
 *
 * libwebrtc calls the observers on its signaling thread; [Listener] methods are invoked there
 * too, so implementations must hop to the main thread for UI work.
 */
class StreamClient(
    context: Context,
    egl: EglBase,
    /** libwebrtc renderer path; null when [direct] decodes straight to the screen. */
    private val videoSink: VideoSink?,
    direct: DirectVideoTarget?,
    private val prefs: StreamPrefs,
    private val listener: Listener,
) {
    interface Listener {
        fun onPeerState(state: PeerConnection.PeerConnectionState)
        /** Handshake done and the client config sent: announce controllers and start input. */
        fun onChannelsReady()
        fun onServerDisconnect(reason: String)
        fun onIdleWarning()
        fun onRumble(rumble: Rumble)
        fun onDialog(title: String, text: String, respond: (ok: Boolean) -> Unit)
        /** The console closed the data channels (stream over) without a disconnect message. */
        fun onChannelsClosed()
    }

    private val decoderFactory: ShieldVideoDecoderFactory
    private val audioModule: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private val pc: PeerConnection
    private val chat: DataChannel
    private val control: DataChannel
    private val input: DataChannel
    private val message: DataChannel
    private val videoTrack: VideoTrack?
    private val encoder = InputEncoder()
    private val localCandidates = CopyOnWriteArrayList<IceCandidate>()
    private val gatheringDone = CompletableDeferred<Unit>()

    @Volatile private var handshakeAcked = false
    @Volatile private var setupSent = false
    @Volatile private var closed = false
    @Volatile var inputReady = false
        private set

    val hardwareDecoder: String? get() = decoderFactory.hardwareAvcDecoder

    private val inputObserver: DataChannel.Observer by lazy { object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            Log.i(TAG, "channel input → ${input.state()}")
            maybeSendSetup()
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            val data = buffer.data
            if (data.remaining() < 2) return
            val type = data.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(data.position()).toInt() and 0xFFFF
            when {
                type and InputEncoder.VIBRATION != 0 -> Rumble.parse(data.slice())?.let(listener::onRumble)
                type and InputEncoder.SERVER_METADATA != 0 -> Log.d(TAG, "server metadata (${data.remaining()} bytes)")
            }
        }
    } }

    private val messageObserver: DataChannel.Observer by lazy { object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            Log.i(TAG, "channel message → ${message.state()}")
            if (message.state() == DataChannel.State.CLOSED && setupSent && !closed) listener.onChannelsClosed()
            if (message.state() == DataChannel.State.OPEN) {
                sendText(
                    message,
                    JSONObject().put("type", "Handshake").put("version", "messageV1")
                        .put("id", UUID.randomUUID().toString()).put("cv", "0"),
                )
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) = onMessageChannel(buffer.text())
    } }

    private val observer: PeerConnection.Observer by lazy { object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            Log.i(TAG, "ICE → $state")
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            Log.i(TAG, "gathering → $state")
            if (state == PeerConnection.IceGatheringState.COMPLETE) gatheringDone.complete(Unit)
        }
        override fun onIceCandidate(candidate: IceCandidate) {
            localCandidates += candidate
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "peer → $newState")
            if (!closed) listener.onPeerState(newState)
        }
        override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent) {
            Log.i(TAG, "selected pair: ${event.local?.sdp} ⇄ ${event.remote?.sdp} (${event.reason})")
        }
    } }

    init {
        // Native library must be loaded before any org.webrtc factory is constructed.
        RmxApp.instance.ensureWebRtc()
        decoderFactory = ShieldVideoDecoderFactory(egl.eglBaseContext, ::onFrameMetadata, prefs.lowLatencyDecode, direct)
        audioModule = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setUseStereoOutput(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioModule)
            .setVideoDecoderFactory(decoderFactory)
            .setVideoEncoderFactory(SoftwareVideoEncoderFactory()) // we never send video
            .createPeerConnectionFactory()

        // No STUN/TURN: the console's own candidates (plus LAN/Teredo extras) are what connect.
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            audioJitterBufferFastAccelerate = true
        }
        pc = factory.createPeerConnection(config, observer) ?: error("PeerConnection creation failed")

        // Same creation order as the web client.
        chat = channel("chat", "chatV1")
        control = channel("control", "controlV1")
        input = channel("input", "1.0")
        message = channel("message", "messageV1")
        input.registerObserver(inputObserver)
        message.registerObserver(messageObserver)
        control.registerObserver(openObserver(control))
        chat.registerObserver(openObserver(chat))

        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
        )
        val video = pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        val order = videoCodecOrder()
        Log.i(TAG, "video codec order: " + order.joinToString { "${it.name} ${it.parameters["profile-level-id"] ?: ""}".trim() })
        video.setCodecPreferences(order)
        videoTrack = video.receiver.track() as? VideoTrack
        videoSink?.let { videoTrack?.addSink(it) }
    }

    // ---------------------------------------------------------------- SDP / ICE

    suspend fun createOffer(): String {
        val offer = suspendCancellableCoroutine { c ->
            pc.createOffer(object : SdpAdapter() {
                override fun onCreateSuccess(desc: SessionDescription) = c.resume(desc)
                override fun onCreateFailure(error: String?) = c.resumeWithException(IllegalStateException("createOffer: $error"))
            }, MediaConstraints())
        }
        // Ask for stereo Opus, as the web client does (first fmtp occurrence = Opus).
        val sdp = offer.description.replaceFirst("useinbandfec=1", "useinbandfec=1; stereo=1")
        setDescription(local = true, SessionDescription(SessionDescription.Type.OFFER, sdp))
        return sdp
    }

    suspend fun setAnswer(sdp: String) =
        setDescription(local = false, SessionDescription(SessionDescription.Type.ANSWER, separateVideoSync(sdp)))

    /**
     * libwebrtc lip-syncs audio and video that share an a=msid stream by delaying whichever is
     * ahead, and audio sits behind a deeper jitter buffer, so that means holding video back.
     * For a game stream video latency matters more than exact lip sync: video gets its own
     * stream id, so nothing delays it to match audio.
     */
    private fun separateVideoSync(sdp: String): String {
        var media = ""
        var moved = false
        val before = mutableListOf<String>()
        val lines = sdp.lines().map { line ->
            if (line.startsWith("m=")) media = line.substringAfter("m=").substringBefore(' ')
            val isMsid = line.startsWith("a=msid:") || SSRC_MSID.containsMatchIn(line)
            if (isMsid) before += "$media: $line"
            if (media != "video" || !isMsid) return@map line
            moved = true
            if (line.startsWith("a=msid:")) line.replaceFirst(Regex("^a=msid:\\S+"), "a=msid:$VIDEO_SYNC_GROUP")
            else line.replaceFirst(Regex("^(a=ssrc:\\d+ msid:)\\S+"), "$1$VIDEO_SYNC_GROUP")
        }
        Log.i(TAG, "answer msid lines: ${before.ifEmpty { listOf("none") }.joinToString(" | ")}" +
            if (moved) " → video moved to its own sync group" else "")
        return if (moved) lines.joinToString("\r\n") else sdp
    }

    private suspend fun setDescription(local: Boolean, desc: SessionDescription) =
        suspendCancellableCoroutine { c ->
            val obs = object : SdpAdapter() {
                override fun onSetSuccess() = c.resume(Unit)
                override fun onSetFailure(error: String?) =
                    c.resumeWithException(IllegalStateException("set${if (local) "Local" else "Remote"}Description: $error"))
            }
            if (local) pc.setLocalDescription(obs, desc) else pc.setRemoteDescription(obs, desc)
        }

    suspend fun awaitLocalCandidates(timeoutMs: Long): List<IceCandidate> {
        withTimeoutOrNull(timeoutMs) { gatheringDone.await() }
        return localCandidates.toList()
    }

    fun addRemoteCandidates(candidates: List<IceCandidate>) {
        for (c in candidates) {
            if (!pc.addIceCandidate(c)) Log.w(TAG, "rejected remote candidate: ${c.sdp}")
        }
    }

    fun stats(callback: (RTCStatsReport) -> Unit) {
        if (!closed) pc.getStats { callback(it) }
    }

    // ---------------------------------------------------------------- input

    fun announceGamepad(index: Int, added: Boolean) {
        sendText(control, JSONObject().put("message", "gamepadChanged").put("gamepadIndex", index).put("wasAdded", added))
    }

    /**
     * Input path. Everything here runs on one dedicated thread ([inputHandler]): the main thread
     * only posts controller snapshots and the decoder thread only posts frame reports, so neither
     * blocks in DataChannel.send (~0.8 ms; libwebrtc hops to its own threads inside it) and
     * there's no lock to wait on.
     *
     * Rules (Greenlight's current input queue, plus a rate limit):
     * - a button change goes out at once, carrying whatever frame reports are queued;
     * - stick/trigger-only changes go out at most every [AXIS_MIN_INTERVAL_MS] (1 kHz
     *   controllers would otherwise queue sends faster than they complete);
     * - reports alone go out once more than 5 are queued, keeping the newest back so the next
     *   change usually still carries one (the console ignores input until reports flow);
     * - the controller state repeats at least every [HEARTBEAT_MS].
     */
    private val inputThread = HandlerThread("RmxInput", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val inputHandler = Handler(inputThread.looper)
    private val metadataQueue = ArrayDeque<FrameMetadata>()
    private var pendingPads: Map<Int, GamepadState>? = null
    private var pendingSinceMs = 0.0
    private var lastSentPads: Map<Int, GamepadState> = emptyMap()
    private var lastPadSendMs = 0.0
    private var axisFlushScheduled = false
    @Volatile var packetsSent = 0L
        private set

    /**
     * Controller changes sent the instant they happened vs. ones that waited (axis rate limit,
     * or input not ready yet), and how long the send call itself takes.
     */
    class InputStats {
        @Volatile var immediate = 0L
        @Volatile var waited = 0L
        @Volatile var waitMsTotal = 0.0
        @Volatile var sends = 0L
        @Volatile var sendMsTotal = 0.0
        fun describe(): String {
            val n = immediate + waited
            if (n == 0L) return "no controller changes yet"
            val avgWait = if (waited > 0) waitMsTotal / waited else 0.0
            val avgSend = if (sends > 0) sendMsTotal / sends else 0.0
            return "sent at once %.0f%% · waits avg %.1f ms · send call %.1f ms".format(100.0 * immediate / n, avgWait, avgSend)
        }
    }
    val inputStats = InputStats()

    /** Any thread: latest controller snapshot. */
    fun queueGamepads(pads: Map<Int, GamepadState>) {
        if (pads.isEmpty()) return
        val snapshot = pads.mapValues { it.value.copyState() }
        val at = StreamClock.nowMs()
        inputHandler.post { onPadsChanged(snapshot, at) }
    }

    /** Decoder thread: one frame was decoded and released for display. */
    /** [StreamClock] time of the last decoded video frame; 0 until the first one. */
    @Volatile var lastFrameAtMs = 0.0
        private set

    private fun onFrameMetadata(m: FrameMetadata) {
        lastFrameAtMs = StreamClock.nowMs()
        inputHandler.post {
            metadataQueue.addLast(m)
            while (metadataQueue.size > 30) metadataQueue.removeFirst()
            when {
                pendingPads != null && !axisFlushScheduled -> sendPending()
                pendingPads == null && metadataQueue.size > 5 -> sendState(keepNewestReport = true)
            }
        }
    }

    private fun onPadsChanged(snapshot: Map<Int, GamepadState>, at: Double) {
        if (snapshot == (pendingPads ?: lastSentPads)) return
        if (pendingPads == null) pendingSinceMs = at
        pendingPads = snapshot
        val buttonsChanged = snapshot.keys != lastSentPads.keys ||
            snapshot.any { (i, s) -> lastSentPads[i]?.buttons != s.buttons }
        val sinceLast = StreamClock.nowMs() - lastPadSendMs
        if (buttonsChanged || sinceLast >= AXIS_MIN_INTERVAL_MS) {
            sendPending()
        } else if (!axisFlushScheduled) {
            axisFlushScheduled = true
            inputHandler.postDelayed({
                axisFlushScheduled = false
                sendPending()
            }, ceil(AXIS_MIN_INTERVAL_MS - sinceLast).toLong().coerceAtLeast(1))
        }
    }

    /** Input thread. */
    private fun sendPending() {
        val pads = pendingPads ?: return
        if (!inputReady) return // sent once the channels are set up
        val frames = metadataQueue.toList()
        metadataQueue.clear()
        val start = StreamClock.nowMs()
        send(frames, pads)
        val waited = start - pendingSinceMs
        if (waited < 1.0) inputStats.immediate++ else {
            inputStats.waited++
            inputStats.waitMsTotal += waited
        }
        lastSentPads = pads
        pendingPads = null
    }

    /** Input thread: report-only flush or heartbeat, repeating the last controller state. */
    private fun sendState(keepNewestReport: Boolean) {
        if (!inputReady) return
        val newest = if (keepNewestReport) metadataQueue.removeLastOrNull() else null
        val frames = metadataQueue.toList()
        metadataQueue.clear()
        newest?.let { metadataQueue.addLast(it) }
        if (frames.isEmpty() && lastSentPads.isEmpty()) return
        send(frames, lastSentPads)
    }

    private fun send(frames: List<FrameMetadata>, pads: Map<Int, GamepadState>) {
        val start = StreamClock.nowMs()
        sendBinary(input, encoder.packet(frames, pads))
        val end = StreamClock.nowMs()
        packetsSent++
        if (pads.isNotEmpty()) lastPadSendMs = end
        inputStats.sends++
        inputStats.sendMsTotal += end - start
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (closed) return
            if (pendingPads == null && lastSentPads.isNotEmpty() && StreamClock.nowMs() - lastPadSendMs >= HEARTBEAT_MS) {
                sendState(keepNewestReport = true)
            }
            inputHandler.postDelayed(this, 10)
        }
    }

    fun requestKeyframe(ifr: Boolean = false) {
        sendText(control, JSONObject().put("message", "videoKeyframeRequested").put("ifrRequested", ifr))
    }

    // ---------------------------------------------------------------- channels

    private fun channel(label: String, protocol: String): DataChannel =
        pc.createDataChannel(label, DataChannel.Init().apply {
            ordered = true
            this.protocol = protocol
        }) ?: error("couldn't create data channel $label")

    private fun openObserver(dc: DataChannel) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            Log.i(TAG, "channel ${dc.label()} → ${dc.state()}")
            maybeSendSetup()
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            Log.d(TAG, "${dc.label()} ← ${buffer.text().take(300)}")
        }
    }



    private fun onMessageChannel(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = o.optString("type")
        if (type == "HandshakeAck") {
            Log.i(TAG, "message handshake acknowledged")
            handshakeAcked = true
            maybeSendSetup()
            return
        }
        if (type != "TransactionStart" && type != "Message") {
            Log.d(TAG, "message ← $type")
            return
        }
        val target = o.optString("target")
        val id = o.optString("id")
        val content = o.optString("content")
        val transaction = type == "TransactionStart"
        Log.i(TAG, "message ← $type $target")
        when {
            target.endsWith("/serverInitiatedDisconnect") -> {
                val reason = runCatching { JSONObject(content).optString("reason") }.getOrDefault("")
                Log.i(TAG, "server disconnect: reason=$reason content=${content.take(300)}")
                if (reason == "WarningForBeingIdle") {
                    // Better xCloud keeps Remote Play alive instead of letting the idle timer end it.
                    listener.onIdleWarning()
                } else {
                    if (transaction) complete(id, "\"\"")
                    listener.onServerDisconnect(reason.ifEmpty { "unknown" })
                }
            }
            target.endsWith("/ShowMessageDialog") -> {
                val c = runCatching { JSONObject(content) }.getOrDefault(JSONObject())
                listener.onDialog(c.optString("TitleText"), c.optString("ContentText")) { ok ->
                    if (transaction) complete(id, JSONObject().put("Result", if (ok) 0 else 1).toString())
                }
            }
            else -> {
                Log.i(TAG, "message $target: ${content.take(300)}")
                if (transaction) complete(id, "\"\"") // never leave the console waiting
            }
        }
    }

    /** Runs once: needs the handshake ack and every channel open. */
    @Synchronized
    private fun maybeSendSetup() {
        if (setupSent || !handshakeAcked) return
        if (listOf(control, input, message).any { it.state() != DataChannel.State.OPEN }) return
        setupSent = true

        sendText(control, JSONObject().put("message", "authorizationRequest").put("accessKey", ACCESS_KEY))
        announceGamepad(0, true)
        announceGamepad(0, false)
        sendBinary(input, encoder.clientMetadata())

        sendMessage("/streaming/systemUi/configuration", JSONObject().put("version", org.json.JSONArray(listOf(0, 2, 0))).put("systemUis", org.json.JSONArray()))
        sendMessage("/streaming/properties/clientappinstallidchanged", JSONObject().put("clientAppInstallId", installId()))
        sendMessage("/streaming/characteristics/orientationchanged", JSONObject().put("orientation", 0))
        sendMessage("/streaming/characteristics/touchinputenabledchanged", JSONObject().put("touchInputEnabled", false))
        sendMessage("/streaming/characteristics/clientdevicecapabilities", JSONObject())
        sendMessage(
            "/streaming/characteristics/dimensionschanged",
            JSONObject()
                .put("horizontal", 1920).put("vertical", 1080)
                .put("preferredWidth", 1920).put("preferredHeight", 1080)
                .put("safeAreaLeft", 0).put("safeAreaTop", 0)
                .put("safeAreaRight", 1920).put("safeAreaBottom", 1080)
                .put("supportsCustomResolution", true),
        )
        inputReady = true
        inputHandler.post { sendPending() } // anything that arrived before setup finished
        inputHandler.post(heartbeat)
        listener.onChannelsReady()
    }

    private fun sendMessage(target: String, content: JSONObject) {
        sendText(
            message,
            JSONObject().put("type", "Message").put("content", content.toString())
                .put("id", UUID.randomUUID().toString()).put("target", target).put("cv", ""),
        )
    }

    private fun complete(id: String, content: String) {
        sendText(message, JSONObject().put("type", "TransactionComplete").put("content", content).put("id", id).put("cv", ""))
    }

    /** JSON goes out as UTF-8 binary frames, exactly like the web client. */
    private fun sendText(dc: DataChannel, json: JSONObject) = sendBinary(dc, json.toString().toByteArray(Charsets.UTF_8))

    private fun sendBinary(dc: DataChannel, bytes: ByteArray) {
        if (closed || dc.state() != DataChannel.State.OPEN) {
            Log.w(TAG, "dropped ${bytes.size}B on ${dc.label()} (${if (closed) "closed" else dc.state()})")
            return
        }
        val ok = dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
        if (!ok || sentCount++ < 12) {
            Log.d(TAG, "→ ${dc.label()} ${bytes.size}B ok=$ok ${if (dc === input) bytes.joinToString("") { "%02x".format(it) }.take(96) else String(bytes, Charsets.UTF_8).take(160)}")
        }
    }
    private var sentCount = 0

    private fun DataChannel.Buffer.text(): String {
        val b = data.duplicate()
        val bytes = ByteArray(b.remaining())
        b.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    // ---------------------------------------------------------------- codecs

    /** H.264 in the preferred profile order (all hardware-decoded), then FEC and VP9/VP8 as fallbacks. No RTX/RED, like the web client. */
    private fun videoCodecOrder(): List<RtpCapabilities.CodecCapability> {
        val codecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        val prefixes = prefs.profile.prefixes
        fun rank(c: RtpCapabilities.CodecCapability): Int {
            val pli = c.parameters["profile-level-id"]?.lowercase() ?: return Int.MAX_VALUE
            val i = prefixes.indexOfFirst { pli.startsWith(it) }
            return if (i < 0) Int.MAX_VALUE else i
        }
        val h264 = codecs.filter { it.name.equals("H264", ignoreCase = true) && rank(it) != Int.MAX_VALUE }.sortedBy(::rank)
        val fec = codecs.filter { it.name.equals("ulpfec", true) || it.name.startsWith("flexfec", true) }
        val fallback = codecs.filter { it.name.equals("VP9", true) || it.name.equals("VP8", true) }
        return h264 + fec + fallback
    }

    // ---------------------------------------------------------------- lifecycle

    /** Main thread. */
    fun close() {
        if (closed) return
        closed = true
        inputReady = false
        // Stop the input thread before the channels it sends on are disposed.
        inputHandler.removeCallbacksAndMessages(null)
        inputThread.quitSafely()
        runCatching { inputThread.join(500) }
        runCatching { videoSink?.let { videoTrack?.removeSink(it) } }
        runCatching { pc.close() }
        for (dc in listOf(chat, control, input, message)) runCatching {
            dc.unregisterObserver()
            dc.dispose()
        }
        runCatching { pc.dispose() }
        runCatching { factory.dispose() }
        runCatching { audioModule.release() }
    }


    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    private fun installId(): String {
        val p = RmxApp.instance.getSharedPreferences("stream", Context.MODE_PRIVATE)
        return p.getString("install_id", null) ?: UUID.randomUUID().toString().also {
            p.edit().putString("install_id", it).apply()
        }
    }

    companion object {
        private const val TAG = "RmxStream"
        private const val VIDEO_SYNC_GROUP = "rmx-video"
        /** Greenlight repeats controller state at least this often. */
        private const val HEARTBEAT_MS = 33.0
        /** Minimum spacing of stick/trigger-only updates; button changes are never delayed. */
        private const val AXIS_MIN_INTERVAL_MS = 2.0
        private val SSRC_MSID = Regex("^a=ssrc:\\d+ msid:")
        /** Fixed key the web client sends in authorizationRequest. */
        private const val ACCESS_KEY = "4BDB3609-C1F1-4195-9B37-FEFF45DA8B8E"
    }
}
