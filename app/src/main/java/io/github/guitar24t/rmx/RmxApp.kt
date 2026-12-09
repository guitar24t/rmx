package io.github.guitar24t.rmx

import android.app.Application
import io.github.guitar24t.rmx.auth.TokenStore
import io.github.guitar24t.rmx.xhome.XHomeApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.webrtc.PeerConnectionFactory
import java.util.concurrent.TimeUnit

class RmxApp : Application() {
    lateinit var tokens: TokenStore
        private set

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    val api: XHomeApi by lazy { XHomeApi(http) }

    /** For work that must finish even if the screen that started it is gone (e.g. ending a session). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var webrtcInitialized = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        tokens = TokenStore(this)
        // Xbox Wireless Adapter driver: starts if an adapter is plugged in (and permitted).
        io.github.guitar24t.rmx.xbox.XboxAdapter.init(this)
        // Its controllers drive RMX's screens only while RMX is in front.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var resumed = 0
            private var started = 0
            override fun onActivityResumed(activity: android.app.Activity) {
                resumed++
                io.github.guitar24t.rmx.xbox.XboxNavigator.enabled = true
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                resumed = maxOf(0, resumed - 1)
                io.github.guitar24t.rmx.xbox.XboxNavigator.enabled = resumed > 0
            }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) {}
            override fun onActivityStarted(activity: android.app.Activity) {
                if (started++ == 0) io.github.guitar24t.rmx.xbox.XboxAdapter.onAppForeground()
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                started = maxOf(0, started - 1)
                if (started == 0) io.github.guitar24t.rmx.xbox.XboxAdapter.onAppBackground()
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }

    /** libwebrtc's one-time global init; cheap after the first call. */
    @Synchronized
    fun ensureWebRtc() {
        if (webrtcInitialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this)
                .setFieldTrials(FIELD_TRIALS)
                .createInitializationOptions()
        )
        webrtcInitialized = true
    }

    companion object {
        lateinit var instance: RmxApp
            private set

        /**
         * Playout delay forced to 0/0, as the playout-delay RTP extension would (Stadia and
         * GeForce Now send it; the console doesn't). libwebrtc then hands each video frame to
         * the decoder as soon as it's complete and renders it right away, instead of scheduling
         * it behind its jitter estimate + decode-time margin + a fixed 10 ms render delay.
         * Any smoothing buffer is ours (PlayoutBuffer), sized from measurements.
         */
        const val FIELD_TRIALS = "WebRTC-ForcePlayoutDelay/min_ms:0,max_ms:0/"
    }
}
