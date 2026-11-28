package io.github.guitar24t.rmx

import android.app.Application
import io.github.guitar24t.rmx.auth.TokenStore
import io.github.guitar24t.rmx.xhome.XHomeApi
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

    private var webrtcInitialized = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        tokens = TokenStore(this)
    }

    /** libwebrtc's one-time global init; cheap after the first call. */
    @Synchronized
    fun ensureWebRtc() {
        if (webrtcInitialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this)
                .createInitializationOptions()
        )
        webrtcInitialized = true
    }

    companion object {
        lateinit var instance: RmxApp
            private set
    }
}
