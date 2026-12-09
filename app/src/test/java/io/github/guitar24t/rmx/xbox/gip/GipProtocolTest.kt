// SPDX-License-Identifier: GPL-3.0-or-later
// Tests for code based on xone's bus/protocol.c, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

import io.github.guitar24t.rmx.xbox.gip.GipTestPackets.bytes
import io.github.guitar24t.rmx.xbox.gip.GipTestPackets.hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class GipProtocolTest {

    @Test
    fun varintRoundTrip() {
        for (v in intArrayOf(0, 1, 0x7f, 0x80, 200, 0x3fff, 0x4000, 0xffff, 0x1fffff, 0x200000, 0x0fffffff)) {
            val buf = ByteArray(5)
            val n = GipProtocol.encodeVarint(buf, 0, v)
            val r = GipProtocol.decodeVarint(buf, 0, n)
            assertEquals("value $v", v, GipProtocol.varintValue(r))
            assertEquals("length $v", n, GipProtocol.varintLength(r))
        }
    }

    @Test
    fun varintEncoding() {
        val buf = ByteArray(4)
        assertEquals(2, GipProtocol.encodeVarint(buf, 0, 200))
        assertArrayEquals(bytes(0xc8, 0x01), buf.copyOf(2))
        assertEquals(1, GipProtocol.encodeVarint(buf, 0, 0x3a))
        assertEquals(0x3a, buf[0].toInt())
    }

    @Test
    fun varintDecodeRunsOutOfData() {
        // continuation bit set on the last available byte: C returns i + 1 = len + 1
        val r = GipProtocol.decodeVarint(bytes(0x80), 0, 1)
        assertEquals(0, GipProtocol.varintValue(r))
        assertEquals(2, GipProtocol.varintLength(r))
    }

    @Test
    fun headerEvenLengthNoPadding() {
        // power on, client 0: cmd 05, options INTERNAL, seq 1, length 1
        val pkt = GipProtocol.buildPacket(GipHeader(0x05, 0x20, 1, 1), bytes(0x00))
        assertEquals("05 20 01 01 00", hex(pkt))
    }

    @Test
    fun headerOddLengthIsPadded() {
        // 3 + 2 length bytes = 5: the length varint is extended by a zero byte
        val hdr = GipHeader(0x20, 0x00, 7, 200)
        assertEquals(5, GipProtocol.actualHeaderLength(hdr))
        assertEquals(6, GipProtocol.headerLength(hdr))
        val buf = ByteArray(6)
        GipProtocol.encodeHeader(hdr, buf, 0)
        assertEquals("20 00 07 c8 81 00", hex(buf))

        val back = GipHeader()
        assertEquals(6, GipProtocol.decodeHeader(back, buf, 0, buf.size))
        assertEquals(200, back.packetLength)
        assertEquals(7, back.sequence)
    }

    @Test
    fun chunkedHeaderRoundTrip() {
        for ((len, offset) in listOf(58 to 274, 24 to 58, 0 to 82, 58 to 0x3fff, 10 to 0xffff)) {
            val hdr = GipHeader(0x04, 0xf0, 9, len, offset)
            val buf = ByteArray(GipProtocol.headerLength(hdr))
            GipProtocol.encodeHeader(hdr, buf, 0)
            assertEquals(0, buf.size % 2)
            val back = GipHeader()
            assertEquals("header length for $len/$offset", buf.size, GipProtocol.decodeHeader(back, buf, 0, buf.size))
            assertEquals(0x04, back.command)
            assertEquals(0xf0, back.options)
            assertEquals(9, back.sequence)
            assertEquals(len, back.packetLength)
            assertEquals(offset, back.chunkOffset)
        }
    }

    @Test
    fun acknowledgePayloadLayout() {
        val p = GipProtocol.acknowledgePayload(0x04, 0x20, 0x1234, 0x0102)
        assertEquals("00 04 20 34 12 00 00 02 01", hex(p))
    }

    @Test
    fun announceParsing() {
        val p = GipTestPackets.announce(0x045e, 0x0b12, intArrayOf(5, 17, 3202, 0), intArrayOf(1, 2, 3, 4))
        val a = GipProtocol.parseAnnounce(p, 0, p.size)!!
        assertEquals(0x045e, a.vendor)
        assertEquals(0x0b12, a.product)
        assertArrayEquals(intArrayOf(5, 17, 3202, 0), a.fwVersion)
        assertArrayEquals(intArrayOf(1, 2, 3, 4), a.hwVersion)
        assertNull(GipProtocol.parseAnnounce(p, 0, p.size - 1))
    }

    @Test
    fun identifyParsing() {
        val p = GipTestPackets.identify(
            listOf("Windows.Xbox.Input.Gamepad", "Microsoft.Xbox.Input.Gamepad"),
            listOf(GipGamepad.GUID_SHARE, GipTestPackets.OTHER_GUID),
        )
        val id = GipProtocol.parseIdentify(p, 0, p.size)
        assertEquals(listOf("Windows.Xbox.Input.Gamepad", "Microsoft.Xbox.Input.Gamepad"), id.classes)
        assertEquals(2, id.interfaces.size)
        assertArrayEquals(GipGamepad.GUID_SHARE, id.interfaces[0])
        assertEquals(listOf(5 to 17), id.firmwareVersions)
        assertEquals(1, id.commandCount)
        assertEquals(0, id.audioFormatCount)
    }

    @Test
    fun identifyWithoutFirmwareVersionsFails() {
        val p = GipTestPackets.identify(listOf("Windows.Xbox.Input.Gamepad"), listOf(GipTestPackets.OTHER_GUID), withFirmwareVersions = false)
        try {
            GipProtocol.parseIdentify(p, 0, p.size)
            fail()
        } catch (e: GipParseException) {
            assertEquals(GipErrno.ENOTSUPP, e.code)
        }
    }

    @Test
    fun identifyTruncatedFails() {
        val p = GipTestPackets.identify(listOf("Windows.Xbox.Input.Gamepad"), listOf(GipTestPackets.OTHER_GUID))
        try {
            GipProtocol.parseIdentify(p, 0, p.size - 1)
            fail()
        } catch (e: GipParseException) {
            assertEquals(GipErrno.EINVAL, e.code)
        }
    }

    @Test
    fun guidLayoutMatchesGuidInit() {
        assertEquals("fed2ddec-87d3-9442-bd96-1a712e3dc77d", GipProtocol.formatGuid(GipGamepad.GUID_SHARE))
    }
}
