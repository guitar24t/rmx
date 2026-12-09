// SPDX-License-Identifier: GPL-3.0-or-later
// Tests for code based on xone's bus/bus.c, bus/protocol.c and driver/gamepad.c, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

import io.github.guitar24t.rmx.stream.GamepadState
import io.github.guitar24t.rmx.xbox.GipTransport
import io.github.guitar24t.rmx.xbox.XboxPadListener
import io.github.guitar24t.rmx.xbox.gip.GipTestPackets.bytes
import io.github.guitar24t.rmx.xbox.gip.GipTestPackets.hex
import io.github.guitar24t.rmx.xbox.gip.GipTestPackets.packet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class GipBusTest {
    private class FakeTransport : GipTransport {
        val sent = LinkedBlockingQueue<Pair<Int, ByteArray>>()
        override fun sendToClient(clientId: Int, packet: ByteArray): Boolean {
            sent.add(clientId to packet)
            return true
        }
        override fun setEncryptionKey(clientId: Int, key: ByteArray) = true
    }

    private class Listener : XboxPadListener {
        val events = LinkedBlockingQueue<String>()
        val states = LinkedBlockingQueue<GamepadState>()
        override fun onPadConnected(padId: Int, name: String) { events.add("connected $padId $name") }
        override fun onPadState(padId: Int, state: GamepadState) { states.add(state) }
        override fun onPadDisconnected(padId: Int) { events.add("disconnected $padId") }
    }

    private val transport = FakeTransport()
    private val listener = Listener()
    private lateinit var bus: GipBus
    private val padId = 3

    @Before
    fun setUp() {
        GipLog.sink = { _, tag, msg -> println("$tag: $msg") }
        bus = GipBus(transport, listener, 0)
    }

    @After
    fun tearDown() {
        bus.shutdown()
        GipLog.sink = null
    }

    private fun feed(vararg packets: ByteArray) {
        val buf = packets.fold(ByteArray(0)) { a, b -> a + b }
        bus.onClientData(padId, buf, 0, buf.size)
    }

    private fun nextSent(): String {
        val (id, pkt) = transport.sent.poll(2, TimeUnit.SECONDS) ?: error("nothing sent")
        assertEquals(padId, id)
        return hex(pkt)
    }

    private fun assertNothingSent() = assertNull(transport.sent.poll(50, TimeUnit.MILLISECONDS)?.let { hex(it.second) })

    /** Announce, chunked identify, probe; returns once onPadConnected arrived. */
    private fun connect(interfaces: List<ByteArray> = listOf(GipGamepad.GUID_SHARE, GipTestPackets.OTHER_GUID)) {
        bus.onClientAdded(padId)

        feed(packet(0x02, 0x20, 1, GipTestPackets.announce(0x045e, 0x0b12, intArrayOf(5, 17, 3202, 0), intArrayOf(1, 0, 0, 0))))
        assertEquals("04 20 01 00", nextSent()) // identification request, first sequence number is 1

        val id = GipTestPackets.identify(listOf("Windows.Xbox.Input.Gamepad"), interfaces)
        val total = id.size
        assertTrue(total > 58)
        // first chunk: CHUNK_START | CHUNK | ACK | INTERNAL, offset = total length
        feed(packet(0x04, 0xf0, 2, id.copyOfRange(0, 58), chunkOffset = total))
        assertEquals("01 20 02 09 00 04 20 3a 00 00 00 " + hex(GipTestPackets.le16(total - 58)), nextSent())
        var offset = 58
        while (total - offset > 58) {
            // middle chunk without ACK: no acknowledgement
            feed(packet(0x04, 0xa0, 2, id.copyOfRange(offset, offset + 58), chunkOffset = offset))
            assertNothingSent()
            offset += 58
        }
        // last chunk: acknowledged even without ACK
        feed(packet(0x04, 0xa0, 2, id.copyOfRange(offset, total), chunkOffset = offset))
        assertEquals("01 20 02 09 00 04 20 " + hex(GipTestPackets.le16(total)) + " 00 00 00 00", nextSent())
        // empty chunk completes the transfer
        feed(packet(0x04, 0xa0, 2, ByteArray(0), chunkOffset = total))

        assertEquals("connected $padId ${GipGamepad.NAME}", listener.events.poll(2, TimeUnit.SECONDS))
        assertEquals("05 20 02 01 00", nextSent()) // power on
        assertEquals("0a 20 03 03 00 01 14", nextSent()) // LED on, brightness 20
        assertEquals("06 20 04 02 01 00", nextSent()) // authentication complete
        assertEquals("09 00 05 09 00 0f 00 00 00 00 ff 00 eb", nextSent()) // stop rumble
    }

    @Test
    fun connectInputGuideDisconnect() {
        connect()

        // input with the share button (share-capable pad: 44-byte report)
        val input = GipTestPackets.input(0x0014, 1023, 0, 32767, 32767, 0, 0, length = 44, share = true)
        feed(packet(0x20, 0x00, 7, input))
        val s1 = listener.states.poll(1, TimeUnit.SECONDS)!!
        assertEquals(GamepadState.A or GamepadState.MENU, s1.buttons)
        assertEquals(1f, s1.leftTrigger, 0f)
        assertEquals(-1f, s1.leftY, 0f)

        // guide down, with ACK requested
        feed(packet(0x07, 0x30, 8, bytes(0x01, 0x5b)))
        assertEquals("01 20 08 09 00 07 20 02 00 00 00 00 00", nextSent())
        val s2 = listener.states.poll(1, TimeUnit.SECONDS)!!
        assertEquals(GamepadState.A or GamepadState.MENU or GamepadState.NEXUS, s2.buttons)

        // two packets in one buffer: status (battery) then input with guide still held
        feed(
            packet(0x03, 0x20, 9, bytes(0x80 or 0x04 or 0x02, 0, 0, 0)),
            packet(0x20, 0x00, 10, GipTestPackets.input(0, 0, 0, 0, 0, 0, 0, length = 44)),
        )
        assertEquals(GamepadState.NEXUS, listener.states.poll(1, TimeUnit.SECONDS)!!.buttons)

        // guide up
        feed(packet(0x07, 0x20, 11, bytes(0x00, 0x5b)))
        assertEquals(0, listener.states.poll(1, TimeUnit.SECONDS)!!.buttons)

        // a short report for a share-capable pad is dropped
        feed(packet(0x20, 0x00, 12, GipTestPackets.input(0x0010, 0, 0, 0, 0, 0, 0)))
        assertNull(listener.states.poll(50, TimeUnit.MILLISECONDS))

        // disconnect status
        feed(packet(0x03, 0x20, 13, bytes(0x00, 0, 0, 0)))
        assertEquals("disconnected $padId", listener.events.poll(2, TimeUnit.SECONDS))

        // the pad is gone: rumble does nothing
        bus.rumble(padId, 50, 50, 0, 0, 100)
        assertNothingSent()
    }

    @Test
    fun rumbleAndStop() {
        connect()
        bus.rumble(padId, 50, 25, 10, 5, 100)
        val start = System.nanoTime()
        assertEquals("09 00 06 09 00 0f 0a 05 32 19 ff 00 eb", nextSent())
        assertEquals("09 00 07 09 00 0f 00 00 00 00 ff 00 eb", nextSent()) // after the duration
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(90))

        // a newer request replaces the pending stop; durationMs = 0 stops
        bus.rumble(padId, 100, 100, 0, 0, 1000)
        assertEquals("09 00 08 09 00 0f 00 00 64 64 ff 00 eb", nextSent())
        bus.rumble(padId, 100, 100, 0, 0, 0)
        assertEquals("09 00 09 09 00 0f 00 00 00 00 ff 00 eb", nextSent())
        assertNothingSent()
    }

    @Test
    fun pinsNonGamepadClientsAndShutdownPowersOff() {
        connect(interfaces = listOf(GipTestPackets.OTHER_GUID))
        // without the share interface a 14-byte report is enough
        feed(packet(0x20, 0x00, 20, GipTestPackets.input(0x0020, 0, 0, 0, 0, 0, 0)))
        assertEquals(GamepadState.B, listener.states.poll(1, TimeUnit.SECONDS)!!.buttons)

        // a second client on the same controller with another class stays unbound
        feed(packet(0x02, 0x21, 21, GipTestPackets.announce(0x045e, 0x0001, intArrayOf(1, 0, 0, 0), intArrayOf(1, 0, 0, 0))))
        assertEquals("04 21 06 00", nextSent())
        val id = GipTestPackets.identify(listOf("Windows.Xbox.Input.Headset"), listOf(GipTestPackets.OTHER_GUID))
        assertTrue(id.size <= 0xffff)
        feed(packet(0x04, 0xf1, 22, id.copyOfRange(0, 58), chunkOffset = id.size))
        nextSent() // ack
        feed(packet(0x04, 0xa1, 22, id.copyOfRange(58, id.size), chunkOffset = 58))
        nextSent() // ack of the last chunk
        feed(packet(0x04, 0xa1, 22, ByteArray(0), chunkOffset = id.size))
        assertNull(listener.events.poll(200, TimeUnit.MILLISECONDS))
        assertNothingSent()

        bus.shutdown()
        assertEquals("05 20 07 01 04", nextSent()) // power off the main client
        assertEquals("disconnected $padId", listener.events.poll(1, TimeUnit.SECONDS))
        bus.shutdown() // idempotent
        assertNothingSent()
    }

    @Test
    fun clientRemovalUnbinds() {
        connect()
        bus.onClientRemoved(padId)
        assertEquals("disconnected $padId", listener.events.poll(1, TimeUnit.SECONDS))
        feed(packet(0x20, 0x00, 30, GipTestPackets.input(0x0010, 0, 0, 0, 0, 0, 0, length = 44)))
        assertNull(listener.states.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test
    fun malformedBuffersAreRejected() {
        bus.onClientAdded(padId)
        // length beyond the buffer
        val bad = bytes(0x20, 0x00, 0x01, 0x0e, 0x00)
        bus.onClientData(padId, bad, 0, bad.size)
        // continuation chunk with no transfer in progress
        feed(packet(0x04, 0xa0, 2, ByteArray(10), chunkOffset = 58))
        // spurious completion is fine
        feed(packet(0x04, 0xa0, 2, ByteArray(0), chunkOffset = 58))
        assertNothingSent()
        assertNotNull(bus)
    }
}
