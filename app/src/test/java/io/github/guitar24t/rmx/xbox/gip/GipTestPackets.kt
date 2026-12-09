// SPDX-License-Identifier: GPL-3.0-or-later
// Tests for code based on xone's bus/protocol.c and driver/gamepad.c, GPL-2.0-or-later, Copyright (C) 2021-2024 Severin von Wnuck-Lipinski and contributors
package io.github.guitar24t.rmx.xbox.gip

import java.io.ByteArrayOutputStream

/** Hand-built device packets for the tests. */
internal object GipTestPackets {
    fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    fun packet(command: Int, options: Int, sequence: Int, payload: ByteArray, chunkOffset: Int = 0): ByteArray =
        GipProtocol.buildPacket(GipHeader(command, options, sequence, payload.size, chunkOffset), payload)

    fun le16(v: Int) = bytes(v and 0xff, (v ushr 8) and 0xff)

    fun announce(vendor: Int, product: Int, fw: IntArray, hw: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(bytes(0x7e, 0xed, 0x8f, 0x01, 0x02, 0x03)) // address
        out.write(le16(0))
        out.write(le16(vendor))
        out.write(le16(product))
        for (v in fw) out.write(le16(v))
        for (v in hw) out.write(le16(v))
        return out.toByteArray()
    }

    /**
     * struct gip_pkt_identify plus its info elements. Offsets are relative to the data after the
     * 16 unknown bytes, which starts with the offset table itself.
     */
    fun identify(classes: List<String>, interfaces: List<ByteArray>, withFirmwareVersions: Boolean = true): ByteArray {
        val offsets = IntArray(8)
        val elems = ByteArrayOutputStream()
        var pos = 16
        fun add(index: Int, b: ByteArray) {
            offsets[index] = pos
            elems.write(b)
            pos += b.size
        }
        add(0, ByteArray(1 + 23).also { it[0] = 1 }) // one command descriptor
        if (withFirmwareVersions) add(1, bytes(1, 5, 0, 17, 0))
        add(3, bytes(1, 0x01))
        add(4, bytes(1, 0x02))
        val cls = ByteArrayOutputStream()
        cls.write(classes.size)
        for (c in classes) {
            cls.write(le16(c.length))
            cls.write(c.toByteArray(Charsets.ISO_8859_1))
        }
        add(5, cls.toByteArray())
        val intf = ByteArrayOutputStream()
        intf.write(interfaces.size)
        for (g in interfaces) intf.write(g)
        add(6, intf.toByteArray())

        val out = ByteArrayOutputStream()
        out.write(ByteArray(16))
        for (o in offsets) out.write(le16(o))
        out.write(elems.toByteArray())
        return out.toByteArray()
    }

    /** struct gip_gamepad_pkt_input, padded to [length] with [share] at length - shareOffset. */
    fun input(
        buttons: Int, lt: Int, rt: Int, lx: Int, ly: Int, rx: Int, ry: Int,
        length: Int = 14, share: Boolean = false, shareOffset: Int = 18,
    ): ByteArray {
        val p = ByteArray(length)
        for ((i, v) in intArrayOf(buttons, lt, rt, lx, ly, rx, ry).withIndex()) le16(v).copyInto(p, i * 2)
        if (share) p[length - shareOffset] = 1
        return p
    }

    /** An unrelated interface GUID. */
    val OTHER_GUID = GipProtocol.guid(0x9776ff56L, 0x9bfd, 0x4581, 0xad, 0x45, 0xb6, 0x45, 0xbb, 0xa5, 0x26, 0xd6)

    fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
}
