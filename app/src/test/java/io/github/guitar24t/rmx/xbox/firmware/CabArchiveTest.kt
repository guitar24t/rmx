// SPDX-License-Identifier: GPL-3.0-or-later
// Tests for CabArchive and LzxDecoder: extracts the Xbox Wireless Adapter firmware (and every other
// file) from Microsoft's LZX driver CABs when they are available locally, and round-trips
// synthetic stored and MSZIP cabinets.
package io.github.guitar24t.rmx.xbox.firmware

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.zip.Deflater

class CabArchiveTest {

    /**
     * Microsoft's CABs are never committed. Point the system property `rmx.test.cab.dir` or the
     * environment variable `RMX_TEST_CAB_DIR` at a directory holding them; tests that need them
     * are skipped when they are absent.
     */
    private val cabDir = File(
        System.getProperty("rmx.test.cab.dir")
            ?: System.getenv("RMX_TEST_CAB_DIR")
            ?: "/private/tmp/claude-501/s/235004410270/scratchpad/fw",
    )

    private class Expected(
        val productId: Int,
        val cabNames: List<String>,
        val firmwareName: String,
        val firmwareSha256: String,
        /** SHA-256 of every file in the CAB, as extracted by libarchive's bsdtar (cross-check). */
        val allFiles: Map<String, String>,
    )

    /** Firmware names and hashes as published in the firmware download script the table comes from. */
    private val expected = listOf(
        Expected(
            0x02e6, listOf("driver_02e6.cab"), "FW_ACC_00U.bin",
            "080ce4091e53a4ef3e5fe29939f51fd91f46d6a88be6d67eb6e99a5723b3a223",
            mapOf(
                "FW_ACC_00U.bin" to "080ce4091e53a4ef3e5fe29939f51fd91f46d6a88be6d67eb6e99a5723b3a223",
                "mt7612us.cat" to "4a04ecb767b9594f86a983d9abe8a8aceaecc9563836adece3bb64cc6e8623be",
                "mt7612us.inf" to "b4c0b9f63ec05182d3912bd3e8e1f8cfeee620a8aeb612e46e37f65ae9239057",
                "mt7612us.sys" to "4eda9ca09ad68959a48d1853be7248f58778df8d4a3f1d462ac62392f4b9beec",
            ),
        ),
        Expected(
            0x02fe, listOf("driver_02fe.cab", "c1.cab"), "FW_ACC_00U.bin",
            "48084d9fa53b9bb04358f3bb127b7495dc8f7bb0b3ca1437bd24ef2b6eabdf66",
            mapOf(
                "FW_ACC_00U.bin" to "48084d9fa53b9bb04358f3bb127b7495dc8f7bb0b3ca1437bd24ef2b6eabdf66",
                "mt7612us.cat" to "96c4f38511096c202b9bf4221df5083d26db5d16b6e60a26b266d06d171b3ba8",
                "mt7612us.sys" to "b8305489f0a1c5e0fc4fbf25c3e947d8d93c6b7a30d5be7bfcefa9a63220a154",
                "mt7612us_RL.inf" to "b510c615f182038fe5a1d90f6014ae4efac3f9afd25e0bcf30c805c808937523",
            ),
        ),
        Expected(
            0x02f9, listOf("driver_02f9.cab", "c2.cab"), "FW_ACC_CL.bin",
            "0023a7bae02974834500c665a281e25b1ba52c9226c84989f9084fa5ce591d9b",
            mapOf(
                "FW_ACC_CL.bin" to "0023a7bae02974834500c665a281e25b1ba52c9226c84989f9084fa5ce591d9b",
                "mt7612us_bc.cat" to "44959529a608322f53d965c6316dd1ee9acb502bccadc7d7ce6913f2a8bc5b56",
                "mt7612us_bc.sys" to "1ea7832382e3a3eea36141a005c43184853ac966102ec814e05fc1654a71114b",
                "mt7612us_CL.inf" to "d333eeedfceb32af84d4e557891fec72f6e4c49a053c185485fa617ee2a37be4",
            ),
        ),
        Expected(
            0x091e, listOf("driver_091e.cab", "c3.cab"), "FW_ACC_BR.bin",
            "e2710daf81e7b36d35985348f68a81d18bc537a2b0c508ffdfde6ac3eae1bad7",
            mapOf(
                "FW_ACC_BR.bin" to "e2710daf81e7b36d35985348f68a81d18bc537a2b0c508ffdfde6ac3eae1bad7",
                "mt7612us_bc.cat" to "61981f71f1b8e2a8c885f80f0d9be7eb7c19ca70c827be8d37b2cecd6d098fb1",
                "mt7612us_bc.sys" to "cab4700330ec887918ad84e40e6f9f7fa254054d7aa1b4fb208690ff395a3e51",
                "mt7612us_br.inf" to "29d3956ca8b9beda994c289db2719ecf6d1fc358be353482fb02fb054604c461",
            ),
        ),
    )

    private fun cabFor(e: Expected): File {
        val file = e.cabNames.map { File(cabDir, it) }.firstOrNull { it.isFile }
        assumeTrue("driver CAB for 0x%04x not found in $cabDir".format(e.productId), file != null)
        return file!!
    }

    private fun checkFirmware(productId: Int) {
        val e = expected.single { it.productId == productId }
        val cab = CabArchive(cabFor(e).readBytes())
        assertEquals(e.firmwareSha256, sha256(cab.extract(e.firmwareName)))
    }

    @Test fun firmware02e6() = checkFirmware(0x02e6)
    @Test fun firmware02fe() = checkFirmware(0x02fe)
    @Test fun firmware02f9() = checkFirmware(0x02f9)
    @Test fun firmware091e() = checkFirmware(0x091e)

    /** The download table must agree with the published names and hashes. */
    @Test
    fun downloadTableMatchesPublishedHashes() {
        assertEquals(expected.map { it.productId }.toSet(), DongleFirmware.SOURCES.keys)
        for (e in expected) {
            val source = DongleFirmware.SOURCES.getValue(e.productId)
            assertEquals(e.firmwareName, source.fileName)
            assertEquals(e.firmwareSha256, source.sha256)
            assertTrue(source.cabUrl.startsWith("https://catalog.s.download.windowsupdate.com/"))
        }
    }

    /**
     * Every file in each single-folder CAB, which decodes the whole LZX folder (~450-500 KB,
     * 14-16 frames) including the x86 driver, where E8 translation matters.
     */
    @Test
    fun everyFileInFolderExtracts() {
        val available = expected.filter { e -> e.cabNames.any { File(cabDir, it).isFile } }
        assumeTrue("no driver CABs in $cabDir", available.isNotEmpty())
        for (e in available) {
            val cab = CabArchive(cabFor(e).readBytes())
            assertEquals(e.allFiles.keys, cab.entries.map { it.name }.toSet())
            for (entry in cab.entries) {
                val bytes = cab.extract(entry)
                assertEquals(entry.toString(), entry.size, bytes.size)
                assertEquals(entry.toString(), e.allFiles[entry.name], sha256(bytes))
                when (entry.name.substringAfterLast('.').lowercase()) {
                    "inf" -> assertLooksLikeInf(entry.name, bytes)
                    // Security catalog: a DER-encoded PKCS #7 SEQUENCE with a two-byte length.
                    "cat" -> assertTrue(entry.name, bytes[0] == 0x30.toByte() && bytes[1] == 0x82.toByte())
                    "sys" -> assertLooksLikePe(entry.name, bytes)
                }
            }
        }
    }

    /** Driver INFs are UTF-16LE text with a byte-order mark and a [Version] section. */
    private fun assertLooksLikeInf(name: String, bytes: ByteArray) {
        val text = if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        } else {
            String(bytes, Charsets.UTF_8)
        }
        assertTrue("$name has no [Version] section", text.contains("[Version]", ignoreCase = true))
        val control = text.count { it < ' ' && it != '\r' && it != '\n' && it != '\t' }
        assertEquals("$name contains control characters", 0, control)
    }

    private fun assertLooksLikePe(name: String, bytes: ByteArray) {
        assertTrue("$name lacks MZ", bytes[0] == 'M'.code.toByte() && bytes[1] == 'Z'.code.toByte())
        val peOffset = (bytes[0x3C].toInt() and 0xFF) or ((bytes[0x3D].toInt() and 0xFF) shl 8)
        assertEquals("$name lacks PE signature", "PE\u0000\u0000", String(bytes, peOffset, 4, Charsets.ISO_8859_1))
    }

    /**
     * Synthetic cabinet with reserve areas in the header, folders and data blocks, one stored
     * folder and one MSZIP folder; files span CFDATA blocks, and the MSZIP data repeats at a
     * distance that reaches back into the previous block (so the dictionary must carry over).
     */
    @Test
    fun storedAndMszipFolders() {
        val random = Random(1234)
        val noise = ByteArray(40_000).also(random::nextBytes)
        val pattern = ByteArray(20_000).also(random::nextBytes)
        val repeated = ByteArray(100_000) { pattern[it % pattern.size] }
        val text = "The quick brown fox jumps over the lazy dog.\r\n".repeat(50).toByteArray()

        val folders = listOf(
            COMPRESS_NONE to listOf("a.txt" to text, "noise.bin" to noise),
            COMPRESS_MSZIP to listOf("repeated.bin" to repeated, "empty" to ByteArray(0), "b.txt" to text),
        )
        val cab = CabArchive(buildCab(folders))

        assertEquals(listOf("a.txt", "noise.bin", "repeated.bin", "empty", "b.txt"), cab.entries.map { it.name })
        for ((_, files) in folders) {
            for ((name, content) in files) assertArrayEquals(name, content, cab.extract(name))
        }
        assertArrayEquals(noise, cab.extract("NOISE.BIN")) // names match case-insensitively
    }

    /**
     * Hand-built LZX stream of uncompressed blocks (the driver CABs only use verbatim and aligned
     * blocks): an odd-sized block crossing the first frame boundary, its padding byte, a second
     * block, and E8 translation, including the untouched last 10 bytes of a frame.
     */
    @Test
    fun lzxUncompressedBlocksAndE8() {
        val e8FileSize = 0x100000
        val first = ByteArray(40_001) { (it * 7).toByte() }.apply {
            fill(0, 100, 105); this[100] = 0xE8.toByte() // CALL to absolute 0 at offset 100
            fill(0, 32_760, 32_765); this[32_760] = 0xE8.toByte() // inside the last 10 bytes of frame 0
        }
        val second = "0123456789".toByteArray()

        val w = BitWriter()
        w.bits(1, 1); w.bits(e8FileSize ushr 16, 16); w.bits(e8FileSize and 0xFFFF, 16)
        for (block in listOf(first, second)) {
            w.bits(3, 3); w.bits(block.size ushr 8, 16); w.bits(block.size and 0xFF, 8) // uncompressed, size
            w.alignForStoredBlock()
            w.bytes(ByteArray(12) { if (it % 4 == 0) 1 else 0 }) // R0, R1, R2 = 1
            w.bytes(block)
            if (block.size % 2 == 1) w.bytes(byteArrayOf(0))
        }

        val lzx = LzxDecoder(21, w.toByteArray())
        val out = ByteArray(first.size + second.size)
        lzx.decodeFrame(out, 0, 32_768)
        lzx.decodeFrame(out, 32_768, out.size - 32_768)

        val expected = first + second
        // Translated back: relative = absolute - position = -100.
        expected[101] = 0x9C.toByte(); expected[102] = 0xFF.toByte(); expected[103] = 0xFF.toByte(); expected[104] = 0xFF.toByte()
        assertArrayEquals(expected, out)
    }

    /** Writes LZX bits: most significant first, packed into little-endian 16-bit words. */
    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var word = 0
        private var count = 0

        fun bits(value: Int, n: Int) {
            for (i in n - 1 downTo 0) {
                word = (word shl 1) or ((value ushr i) and 1)
                if (++count == 16) flushWord()
            }
        }

        /** 1-16 bits of zero padding up to the next 16-bit boundary, as before an uncompressed block. */
        fun alignForStoredBlock() {
            if (count == 0) bits(0, 16) else bits(0, 16 - count)
        }

        fun bytes(b: ByteArray) {
            check(count == 0)
            out.write(b)
        }

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun flushWord() {
            out.write(word and 0xFF); out.write((word ushr 8) and 0xFF)
            word = 0; count = 0
        }
    }

    // ---- synthetic cabinet writer ([MS-CAB] layout, with reserve areas) ----

    private fun buildCab(folders: List<Pair<Int, List<Pair<String, ByteArray>>>>): ByteArray {
        val headerReserve = 6
        val folderReserve = 3
        val dataReserve = 5

        // Compress each folder's stream into CFDATA payloads of up to 32 KB uncompressed.
        val folderBlocks = folders.map { (type, files) ->
            val stream = ByteArrayOutputStream().apply { files.forEach { write(it.second) } }.toByteArray()
            val chunks = (0 until stream.size step 32768).map { stream.copyOfRange(it, minOf(it + 32768, stream.size)) }
            var history = ByteArray(0)
            chunks.map { chunk ->
                val payload = if (type == COMPRESS_MSZIP) byteArrayOf('C'.code.toByte(), 'K'.code.toByte()) + deflate(chunk, history) else chunk
                history = (history + chunk).let { it.copyOfRange(maxOf(0, it.size - 32768), it.size) }
                payload to chunk.size
            }
        }

        val headerSize = 36 + 4 + headerReserve
        val filesOffset = headerSize + folders.size * (8 + folderReserve)
        val fileTableSize = folders.sumOf { (_, files) -> files.sumOf { 16 + it.first.length + 1 } }
        var dataOffset = filesOffset + fileTableSize
        val folderDataOffsets = folderBlocks.map { blocks ->
            val start = dataOffset
            dataOffset += blocks.sumOf { 8 + dataReserve + it.first.size }
            start
        }
        val totalSize = dataOffset

        val out = ByteArrayOutputStream()
        out.write("MSCF".toByteArray())
        out.le32(0); out.le32(totalSize); out.le32(0); out.le32(filesOffset); out.le32(0)
        out.write(3); out.write(1) // version 1.3
        out.le16(folders.size); out.le16(folders.sumOf { it.second.size })
        out.le16(0x0004) // RESERVE_PRESENT
        out.le16(0); out.le16(0) // setID, iCabinet
        out.le16(headerReserve); out.write(folderReserve); out.write(dataReserve)
        out.write(ByteArray(headerReserve) { 0x5A })

        for ((i, folder) in folders.withIndex()) {
            out.le32(folderDataOffsets[i]); out.le16(folderBlocks[i].size); out.le16(folder.first)
            out.write(ByteArray(folderReserve) { 0x5A })
        }
        for ((i, folder) in folders.withIndex()) {
            var offset = 0
            for ((name, content) in folder.second) {
                out.le32(content.size); out.le32(offset); out.le16(i)
                out.le16(0x5A21); out.le16(0x6000); out.le16(0x20) // date, time, archive attribute
                out.write(name.toByteArray(Charsets.ISO_8859_1)); out.write(0)
                offset += content.size
            }
        }
        for (blocks in folderBlocks) {
            for ((payload, uncompressedSize) in blocks) {
                out.le32(0); out.le16(payload.size); out.le16(uncompressedSize) // checksum 0 = none
                out.write(ByteArray(dataReserve) { 0x5A })
                out.write(payload)
            }
        }
        return out.toByteArray().also { assertEquals(totalSize, it.size) }
    }

    /** One MSZIP block's DEFLATE data, primed with the previous output as dictionary. */
    private fun deflate(chunk: ByteArray, history: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            if (history.isNotEmpty()) deflater.setDictionary(history)
            deflater.setInput(chunk)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun ByteArrayOutputStream.le16(v: Int) {
        write(v and 0xFF); write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.le32(v: Int) {
        le16(v and 0xFFFF); le16(v ushr 16)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private companion object {
        const val COMPRESS_NONE = 0
        const val COMPRESS_MSZIP = 1
    }
}
