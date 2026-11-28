package io.github.guitar24t.rmx.stream

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity

/** Placeholder until the native session/WebRTC pipeline lands. */
class StreamActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }

    companion object {
        const val EXTRA_SERVER_ID = "serverId"
        const val EXTRA_NAME = "name"

        fun intent(context: Context, serverId: String, name: String) =
            Intent(context, StreamActivity::class.java)
                .putExtra(EXTRA_SERVER_ID, serverId)
                .putExtra(EXTRA_NAME, name)
    }
}
