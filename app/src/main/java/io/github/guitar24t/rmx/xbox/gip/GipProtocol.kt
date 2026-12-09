// SPDX-License-Identifier: GPL-3.0-or-later
// Based on xone's bus/protocol.c and bus/protocol.h, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

/*
 * GIP (Gaming Input Protocol) wire format: the packet header with its variable-length integers,
 * command/option values, and the payload layouts the gamepad path uses. Pure Kotlin (no Android
 * APIs) so it can be unit tested on the JVM. Multi-byte fields are little-endian and laid out
 * exactly like the packed C structs they come from (offsets noted per field).
 */

/** Negative errno values, so return codes follow the C control flow (any nonzero stops a buffer). */
internal object GipErrno {
    const val EIO = -5
    const val EBUSY = -16
    const val EINVAL = -22
    const val ENOSPC = -28
    const val EPROTO = -71
    const val EALREADY = -114
    const val ENOTSUPP = -524
}

/** Thrown by the payload parsers; [code] is the errno the C code returns at that point. */
internal class GipParseException(val code: Int, val what: String) : Exception("$what: $code")

/** struct gip_header (decoded form; the wire form is variable-length). */
internal class GipHeader(
    var command: Int = 0,
    var options: Int = 0,
    /** u8; 0 means "assign the next adapter sequence number" when sending. */
    var sequence: Int = 0,
    /** u32 on the wire (at most 28 bits after decoding). */
    var packetLength: Int = 0,
    var chunkOffset: Int = 0,
)

internal object GipProtocol {
    const val HDR_CLIENT_ID = 0x0f // GENMASK(3, 0)
    const val HDR_MIN_LENGTH = 3

    /** Max length, even for wireless packets (except audio). */
    const val PKT_MAX_LENGTH = 58
    const val CHUNK_BUF_MAX_LENGTH = 0xffff

    // enum gip_command_core
    const val CMD_ACKNOWLEDGE = 0x01
    const val CMD_ANNOUNCE = 0x02
    const val CMD_STATUS = 0x03
    const val CMD_IDENTIFY = 0x04
    const val CMD_POWER = 0x05
    const val CMD_AUTHENTICATE = 0x06
    const val CMD_VIRTUAL_KEY = 0x07
    const val CMD_AUDIO_CONTROL = 0x08
    const val CMD_LED = 0x0a
    const val CMD_HID_REPORT = 0x0b
    const val CMD_FIRMWARE = 0x0c
    const val CMD_EXTENDED = 0x1e
    const val CMD_AUDIO_SAMPLES = 0x60

    // enum gip_command_client
    const val CMD_RUMBLE = 0x09
    const val CMD_INPUT = 0x20

    // enum gip_option
    const val OPT_ACKNOWLEDGE = 0x10
    const val OPT_INTERNAL = 0x20
    const val OPT_CHUNK_START = 0x40
    const val OPT_CHUNK = 0x80

    // enum gip_power_mode (the two this port sends)
    const val PWR_ON = 0x00
    const val PWR_OFF = 0x04

    // enum gip_led_mode (only "on" is used)
    const val LED_ON = 0x01

    // enum gip_battery_type / gip_battery_level
    const val BATT_TYPE_NONE = 0x00
    const val BATT_TYPE_STANDARD = 0x01
    const val BATT_TYPE_KIT = 0x02
    const val BATT_LEVEL_LOW = 0x00
    const val BATT_LEVEL_NORMAL = 0x01
    const val BATT_LEVEL_HIGH = 0x02
    const val BATT_LEVEL_FULL = 0x03

    // struct gip_pkt_status: status bits
    const val BATT_LEVEL_MASK = 0x03 // GENMASK(1, 0)
    const val BATT_TYPE_MASK = 0x0c // GENMASK(3, 2)
    const val BATT_TYPE_SHIFT = 2
    const val STATUS_CONNECTED = 0x80
    const val STATUS_LENGTH = 4 // u8 status; u8 unknown[3]

    const val VKEY_LEFT_WIN = 0x5b
    const val VIRTUAL_KEY_LENGTH = 2 // u8 down; u8 key

    /** struct gip_pkt_acknowledge: u8 unknown; u8 command; u8 options; le16 length; u8 padding[2]; le16 remaining. */
    const val ACK_LENGTH = 9

    /** struct gip_pkt_announce: u8 address[6]; le16 unknown; le16 vendor; le16 product; 2 x {le16 major, minor, build, revision}. */
    const val ANNOUNCE_LENGTH = 28

    /** struct gip_pkt_identify: u8 unknown[16]; 8 x le16 offsets. */
    const val IDENTIFY_LENGTH = 32
    private const val IDENTIFY_UNKNOWN_LENGTH = 16

    /** sizeof(struct gip_command_descriptor) */
    private const val COMMAND_DESCRIPTOR_LENGTH = 23

    /** sizeof(struct gip_firmware_version): le16 major; le16 minor. */
    private const val FIRMWARE_VERSION_LENGTH = 4
    private const val AUDIO_FORMAT_LENGTH = 2
    const val GUID_LENGTH = 16

    // ---- integers ----

    fun le16(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xff) or ((data[off + 1].toInt() and 0xff) shl 8)

    fun s16(data: ByteArray, off: Int): Int = le16(data, off).toShort().toInt()

    private fun putLe16(buf: ByteArray, off: Int, value: Int) {
        buf[off] = value.toByte()
        buf[off + 1] = (value ushr 8).toByte()
    }

    /** gip_encode_varint: writes [value] at [off], returns the number of bytes written. */
    fun encodeVarint(buf: ByteArray, off: Int, value: Int): Int {
        var v = value
        var i = 0
        while (i < 4) { // sizeof(u32)
            var b = v and 0xff
            if ((v.toLong() and 0xffffffffL) > 0x7f) b = b or 0x80
            buf[off + i] = b.toByte()
            v = v ushr 7
            if (v == 0) break
            i++
        }
        return i + 1
    }

    /**
     * gip_decode_varint over data[off until off + len]. Returns the decoded value in the low 32
     * bits and the consumed length (the C return value, including its "i + 1" when the input
     * runs out) in the high 32 bits; see [varintValue] / [varintLength].
     */
    fun decodeVarint(data: ByteArray, off: Int, len: Int): Long {
        var value = 0
        var i = 0
        while (i < 4 && i < len) {
            val b = data[off + i].toInt() and 0xff
            value = value or ((b and 0x7f) shl (i * 7))
            if (b and 0x80 == 0) break
            i++
        }
        return ((i + 1).toLong() shl 32) or (value.toLong() and 0xffffffffL)
    }

    fun varintValue(result: Long): Int = result.toInt()
    fun varintLength(result: Long): Int = (result ushr 32).toInt()

    // ---- header ----

    /** gip_get_actual_header_length */
    fun actualHeaderLength(hdr: GipHeader): Int {
        var pktLen = hdr.packetLength
        var chunkOffset = hdr.chunkOffset
        var len = HDR_MIN_LENGTH
        do {
            len++
            pktLen = pktLen ushr 7
        } while (pktLen != 0)
        if (hdr.options and OPT_CHUNK != 0) {
            while (chunkOffset != 0) {
                len++
                chunkOffset = chunkOffset ushr 7
            }
        }
        return len
    }

    /** gip_get_header_length: rounded up to an even length. */
    fun headerLength(hdr: GipHeader): Int {
        val len = actualHeaderLength(hdr)
        return len + (len % 2)
    }

    /** gip_encode_header: writes [headerLength] bytes at [off]. */
    fun encodeHeader(hdr: GipHeader, buf: ByteArray, off: Int) {
        var hdrLen = 0
        buf[off + hdrLen++] = hdr.command.toByte()
        buf[off + hdrLen++] = hdr.options.toByte()
        buf[off + hdrLen++] = hdr.sequence.toByte()
        hdrLen += encodeVarint(buf, off + hdrLen, hdr.packetLength)

        // header length must be even: extend the length varint by a zero byte
        if (actualHeaderLength(hdr) % 2 != 0) {
            buf[off + hdrLen - 1] = (buf[off + hdrLen - 1].toInt() or 0x80).toByte()
            buf[off + hdrLen++] = 0
        }

        if (hdr.options and OPT_CHUNK != 0) {
            // PORT: the C code also writes one 0x00 byte here for a zero chunk offset, which the
            // payload then overwrites; with a zero offset nothing is written (it isn't part of the header).
            if (hdr.chunkOffset != 0) encodeVarint(buf, off + hdrLen, hdr.chunkOffset)
        }
    }

    /** gip_decode_header over data[off until off + len] (the caller guarantees len > HDR_MIN_LENGTH). Returns the header length. */
    fun decodeHeader(hdr: GipHeader, data: ByteArray, off: Int, len: Int): Int {
        var hdrLen = 0
        hdr.command = data[off + hdrLen++].toInt() and 0xff
        hdr.options = data[off + hdrLen++].toInt() and 0xff
        hdr.sequence = data[off + hdrLen++].toInt() and 0xff
        hdr.packetLength = 0
        hdr.chunkOffset = 0

        var r = decodeVarint(data, off + hdrLen, len - hdrLen)
        hdr.packetLength = varintValue(r)
        hdrLen += varintLength(r)

        if (hdr.options and OPT_CHUNK != 0) {
            r = decodeVarint(data, off + hdrLen, len - hdrLen)
            hdr.chunkOffset = varintValue(r)
            hdrLen += varintLength(r)
        }
        return hdrLen
    }

    /** Header + payload, as gip_send_pkt_simple builds it into the adapter buffer. */
    fun buildPacket(hdr: GipHeader, payload: ByteArray?): ByteArray {
        val hdrLen = headerLength(hdr)
        val buf = ByteArray(hdrLen + hdr.packetLength)
        encodeHeader(hdr, buf, 0)
        payload?.copyInto(buf, hdrLen, 0, hdr.packetLength)
        return buf
    }

    // ---- payloads sent by the host ----

    /** struct gip_pkt_acknowledge */
    fun acknowledgePayload(command: Int, options: Int, length: Int, remaining: Int): ByteArray {
        val pkt = ByteArray(ACK_LENGTH)
        pkt[1] = command.toByte()
        pkt[2] = options.toByte()
        putLe16(pkt, 3, length) // cpu_to_le16 truncates
        putLe16(pkt, 7, remaining)
        return pkt
    }

    /** struct gip_pkt_power: u8 mode. */
    fun powerPayload(mode: Int): ByteArray = byteArrayOf(mode.toByte())

    /** struct gip_pkt_led: u8 unknown; u8 mode; u8 brightness. */
    fun ledPayload(mode: Int, brightness: Int): ByteArray = byteArrayOf(0, mode.toByte(), brightness.toByte())

    /**
     * struct gip_auth_header_control { u8 context = GIP_AUTH_CTX_CONTROL (1); u8 control = GIP_AUTH_CTRL_COMPLETE (0) },
     * as gip_auth_send_complete sends it.
     */
    fun authCompletePayload(): ByteArray = byteArrayOf(0x01, 0x00)

    // ---- payloads received from the device ----

    class Announce(
        val address: ByteArray,
        val vendor: Int,
        val product: Int,
        /** major, minor, build, revision */
        val fwVersion: IntArray,
        val hwVersion: IntArray,
    )

    /** struct gip_pkt_announce; null unless the length matches exactly (as the C handler requires). */
    fun parseAnnounce(data: ByteArray, off: Int, len: Int): Announce? {
        if (len != ANNOUNCE_LENGTH) return null
        return Announce(
            address = data.copyOfRange(off, off + 6),
            vendor = le16(data, off + 8),
            product = le16(data, off + 10),
            fwVersion = IntArray(4) { le16(data, off + 12 + it * 2) },
            hwVersion = IntArray(4) { le16(data, off + 20 + it * 2) },
        )
    }

    class Identify(
        /** Firmware versions as (major, minor) pairs. */
        val firmwareVersions: List<Pair<Int, Int>>,
        val commandCount: Int,
        val audioFormatCount: Int,
        val capabilitiesOut: ByteArray,
        val capabilitiesIn: ByteArray,
        val classes: List<String>,
        val interfaces: List<ByteArray>,
        val hidDescriptorLength: Int,
    )

    /** Count and start of a struct gip_info_element inside the identify data. */
    private class InfoElement(val start: Int, val count: Int)

    /** gip_parse_info_element; [base]/[len] delimit the data after the 16 unknown bytes. */
    private fun parseInfoElement(data: ByteArray, base: Int, len: Int, offset: Int, itemLength: Int, what: String): InfoElement {
        var off = offset
        if (off == 0) throw GipParseException(GipErrno.ENOTSUPP, what)
        if (len < off + 1) throw GipParseException(GipErrno.EINVAL, what)
        val count = data[base + off++].toInt() and 0xff
        if (count == 0) throw GipParseException(GipErrno.ENOTSUPP, what)
        val total = count * itemLength
        if (len < off + total) throw GipParseException(GipErrno.EINVAL, what)
        return InfoElement(base + off, count)
    }

    /** An element that may be absent (-ENOTSUPP is not an error for it). */
    private fun parseOptionalInfoElement(data: ByteArray, base: Int, len: Int, offset: Int, itemLength: Int, what: String): InfoElement? =
        try {
            parseInfoElement(data, base, len, offset, itemLength, what)
        } catch (e: GipParseException) {
            if (e.code == GipErrno.ENOTSUPP) null else throw e
        }

    /** gip_parse_classes */
    private fun parseClasses(data: ByteArray, base: Int, len: Int, offset: Int): List<String> {
        var off = offset
        if (len < off + 1) throw GipParseException(GipErrno.EINVAL, "classes")
        val count = data[base + off++].toInt() and 0xff
        if (count == 0) throw GipParseException(GipErrno.EINVAL, "classes")
        val classes = ArrayList<String>(count)
        while (classes.size < count) {
            if (len < off + 2) throw GipParseException(GipErrno.EINVAL, "classes")
            val strLen = le16(data, base + off)
            off += 2
            if (strLen == 0 || len < off + strLen) throw GipParseException(GipErrno.EINVAL, "classes")
            // copied into a NUL-terminated C string and compared with strcmp: stop at an embedded NUL
            var end = off
            while (end < off + strLen && data[base + end].toInt() != 0) end++
            classes.add(String(data, base + off, end - off, Charsets.ISO_8859_1))
            off += strLen
        }
        return classes
    }

    /**
     * gip_handle_pkt_identify's parsing (struct gip_pkt_identify and the info elements it points
     * to). The offsets are relative to the data after the 16 unknown bytes. Throws
     * [GipParseException] with the C error code; elements the C code treats as optional may be absent.
     */
    fun parseIdentify(data: ByteArray, off: Int, len: Int): Identify {
        if (len < IDENTIFY_LENGTH) throw GipParseException(GipErrno.EINVAL, "identify")
        fun offset(index: Int) = le16(data, off + IDENTIFY_UNKNOWN_LENGTH + index * 2)

        // skip unknown header
        val base = off + IDENTIFY_UNKNOWN_LENGTH
        val n = len - IDENTIFY_UNKNOWN_LENGTH

        val commands = parseOptionalInfoElement(data, base, n, offset(0), COMMAND_DESCRIPTOR_LENGTH, "client commands")
        val versions = parseInfoElement(data, base, n, offset(1), FIRMWARE_VERSION_LENGTH, "firmware versions")
        val formats = parseOptionalInfoElement(data, base, n, offset(2), AUDIO_FORMAT_LENGTH, "audio formats")
        val capsOut = parseInfoElement(data, base, n, offset(3), 1, "capabilities out")
        val capsIn = parseInfoElement(data, base, n, offset(4), 1, "capabilities in")
        val classes = parseClasses(data, base, n, offset(5))
        val intfs = parseInfoElement(data, base, n, offset(6), GUID_LENGTH, "interfaces")
        val hid = parseOptionalInfoElement(data, base, n, offset(7), 1, "hid descriptor")

        return Identify(
            firmwareVersions = List(versions.count) {
                val p = versions.start + it * FIRMWARE_VERSION_LENGTH
                le16(data, p) to le16(data, p + 2)
            },
            commandCount = commands?.count ?: 0,
            audioFormatCount = formats?.count ?: 0,
            capabilitiesOut = data.copyOfRange(capsOut.start, capsOut.start + capsOut.count),
            capabilitiesIn = data.copyOfRange(capsIn.start, capsIn.start + capsIn.count),
            classes = classes,
            interfaces = List(intfs.count) {
                val p = intfs.start + it * GUID_LENGTH
                data.copyOfRange(p, p + GUID_LENGTH)
            },
            hidDescriptorLength = hid?.count ?: 0,
        )
    }

    /** GUID_INIT: the first three fields little-endian, as guid_t stores them (and as the device sends them). */
    fun guid(a: Long, b: Int, c: Int, vararg d: Int): ByteArray {
        require(d.size == 8)
        val g = ByteArray(GUID_LENGTH)
        for (i in 0 until 4) g[i] = (a ushr (8 * i)).toByte()
        g[4] = b.toByte(); g[5] = (b ushr 8).toByte()
        g[6] = c.toByte(); g[7] = (c ushr 8).toByte()
        for (i in 0 until 8) g[8 + i] = d[i].toByte()
        return g
    }

    /** %pUb formatting: the 16 bytes in memory order. */
    fun formatGuid(g: ByteArray): String {
        val hex = g.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }
}
