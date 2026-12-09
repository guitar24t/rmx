// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.guitar24t.rmx.xbox

import io.github.guitar24t.rmx.stream.GamepadState
import java.util.concurrent.ConcurrentHashMap

/**
 * Hub between the Xbox Wireless Adapter driver and RMX's screens: the driver reports controller
 * events here. The open stream screen (if any) subscribes as [listener] and gets them; otherwise
 * they drive RMX's own screens through [XboxNavigator]. Controllers that are already connected
 * when a stream starts are replayed to the new listener.
 */
object XboxPads : XboxPadListener {
    /** Set by the driver while an adapter is running. */
    @Volatile var control: XboxPadControl? = null

    /** Adapter status for the UI ("starting", "ready", "pairing", errors). */
    @Volatile var status: String = "no adapter"

    private val names = ConcurrentHashMap<Int, String>()
    private val states = ConcurrentHashMap<Int, GamepadState>()

    @Volatile var listener: XboxPadListener? = null
        set(value) {
            field = value
            if (value != null) for ((id, name) in names) {
                XboxNavigator.release(id)
                value.onPadConnected(id, name)
                states[id]?.let { value.onPadState(id, it) }
            }
        }

    val connectedCount: Int get() = names.size

    override fun onPadConnected(padId: Int, name: String) {
        names[padId] = name
        listener?.onPadConnected(padId, name)
    }

    override fun onPadState(padId: Int, state: GamepadState) {
        val copy = state.copyState()
        states[padId] = copy
        val l = listener
        if (l != null) l.onPadState(padId, copy) else XboxNavigator.onPadState(padId, copy)
    }

    override fun onPadDisconnected(padId: Int) {
        names.remove(padId)
        states.remove(padId)
        XboxNavigator.release(padId)
        listener?.onPadDisconnected(padId)
    }

    /** All controllers gone (adapter unplugged or stopped). */
    fun clear() {
        for (id in names.keys.toList()) onPadDisconnected(id)
    }
}
