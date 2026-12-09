// SPDX-License-Identifier: GPL-3.0-or-later
// Microsoft Cabinet (.cab) reader: parses the archive and extracts files (stored, MSZIP, LZX).
package io.github.guitar24t.rmx.xbox.firmware

import java.io.IOException
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/*
 * Reader for Microsoft Cabinet (.cab) files, written from Microsoft's [MS-CAB] specification.
 * Plain Kotlin/Java so it runs in JVM unit tests.
 *
 * Layout (all integers little-endian):
 *   CFHEADER   "MSCF", sizes, offset of the first CFFILE, version, folder/file counts, flags;
 *              then, if flag 0x0004 (RESERVE_PRESENT), the per-header/folder/data reserve sizes
 *              and the header's reserved bytes; then, for flags 0x0001/0x0002, the names of the
 *              previous/next cabinet and disk in a multi-cabinet set.
 *   CFFOLDER   one per folder: offset of its first CFDATA, CFDATA count, compression type,
 *              then the folder reserve.
 *   CFFILE     one per file: size, offset within the folder's uncompressed stream, folder index,
 *              DOS date/time, attributes, NUL-terminated name.
 *   CFDATA     per folder, consecutive: checksum, compressed and uncompressed sizes, the data
 *              reserve, then the compressed bytes. Each holds up to 32 KB of uncompressed data.
 *
 * A folder is one compressed stream holding its files back to back, so extracting a file means
 * decompressing its folder from the start up to the end of the file.
 *
 * Supported compression: none, MSZIP and LZX. Not supported: Quantum, and cabinet sets
 * (files or data blocks continued from or into another cabinet). CFDATA checksums are not
 * verified; callers that need integrity check a hash of what they extract.
 */

/** A cabinet file held in memory. Parsing happens in the constructor; it throws [IOException] if malformed. */
class CabArchive(private val data: ByteArray) {

    /** A file in the cabinet. [offsetInFolder] is its position in the folder's uncompressed stream. */
    class Entry internal constructor(
        val name: String,
        val size: Int,
        val folderIndex: Int,
        val offsetInFolder: Int,
        val attributes: Int,
    ) {
        override fun toString() = "$name ($size bytes, folder $folderIndex @ $offsetInFolder)"
    }

    private class Folder(val firstDataOffset: Int, val dataBlockCount: Int, val typeCompress: Int)

    val entries: List<Entry>
    private val folders: List<Folder>
    private val dataReserveSize: Int

    init {
        if (data.size < HEADER_SIZE || u32(0) != SIGNATURE) throw IOException("not a cabinet file")
        val cabinetSize = u32(8)
        val filesOffset = u32(16)
        val versionMajor = u8(25)
        val folderCount = u16(26)
        val fileCount = u16(28)
        val flags = u16(30)
        if (versionMajor != 1) throw IOException("unsupported cabinet version $versionMajor.${u8(24)}")
        // A signed cabinet carries its Authenticode signature after cbCabinet bytes, so the
        // buffer may be longer; it must not be shorter.
        if (cabinetSize < HEADER_SIZE || cabinetSize > data.size) throw IOException("cabinet truncated: header says $cabinetSize bytes, have ${data.size}")

        var pos = HEADER_SIZE
        var folderReserveSize = 0
        var dataReserve = 0
        if (flags and FLAG_RESERVE_PRESENT != 0) {
            val headerReserveSize = u16(pos)
            folderReserveSize = u8(pos + 2)
            dataReserve = u8(pos + 3)
            pos += 4 + headerReserveSize
        }
        if (flags and FLAG_PREV_CABINET != 0) pos = skipString(skipString(pos)) // szCabinetPrev, szDiskPrev
        if (flags and FLAG_NEXT_CABINET != 0) pos = skipString(skipString(pos)) // szCabinetNext, szDiskNext
        dataReserveSize = dataReserve

        folders = List(folderCount) {
            val folder = Folder(firstDataOffset = u32(pos), dataBlockCount = u16(pos + 4), typeCompress = u16(pos + 6))
            pos += 8 + folderReserveSize
            folder
        }

        pos = filesOffset
        entries = List(fileCount) {
            val size = u32(pos)
            val offsetInFolder = u32(pos + 4)
            val folderIndex = u16(pos + 8)
            val attributes = u16(pos + 14)
            val nameEnd = skipString(pos + 16) - 1
            // Names are UTF-8 if _A_NAME_IS_UTF is set, otherwise in an unspecified code page;
            // Latin-1 at least keeps ASCII names (the common case) intact.
            val charset = if (attributes and ATTR_NAME_IS_UTF != 0) Charsets.UTF_8 else Charsets.ISO_8859_1
            val name = String(data, pos + 16, nameEnd - (pos + 16), charset)
            pos = nameEnd + 1
            Entry(name, size, folderIndex, offsetInFolder, attributes)
        }
    }

    /** Extracts the file named [name] (compared case-insensitively, as Windows does). */
    fun extract(name: String): ByteArray {
        val entry = entries.firstOrNull { it.name == name }
            ?: entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw IOException("$name not found in cabinet (contains: ${entries.joinToString { it.name }})")
        return extract(entry)
    }

    /** Extracts [entry], which must come from this archive's [entries]. */
    fun extract(entry: Entry): ByteArray {
        if (entry.folderIndex >= FOLDER_CONTINUED_FROM_PREV) throw IOException("${entry.name} spans cabinets, which is not supported")
        if (entry.folderIndex >= folders.size) throw IOException("${entry.name} is in folder ${entry.folderIndex}, but there are ${folders.size}")
        val result = ByteArray(entry.size)
        if (entry.size == 0) return result

        val start = entry.offsetInFolder.toLong()
        val end = start + entry.size
        var folderPos = 0L
        decompressFolder(folders[entry.folderIndex]) { buf, len ->
            // Copy the part of this chunk ([folderPos, folderPos + len)) that overlaps the file.
            val from = maxOf(start, folderPos)
            val to = minOf(end, folderPos + len)
            if (from < to) System.arraycopy(buf, (from - folderPos).toInt(), result, (from - start).toInt(), (to - from).toInt())
            folderPos += len
            folderPos < end
        }
        if (folderPos < end) throw IOException("${entry.name} extends past the end of its folder's data")
        return result
    }

    /**
     * Decompresses [folder] one CFDATA block at a time, passing each block's uncompressed bytes to
     * [sink] (the buffer is reused). Stops early when [sink] returns false.
     */
    private fun decompressFolder(folder: Folder, sink: (buf: ByteArray, len: Int) -> Boolean) {
        val blocks = readDataBlocks(folder)
        val out = ByteArray(MAX_BLOCK_SIZE)
        when (val type = folder.typeCompress and COMPRESS_MASK) {
            COMPRESS_NONE -> for (block in blocks) {
                if (block.compressedSize != block.uncompressedSize) throw IOException("stored CFDATA block sizes differ")
                System.arraycopy(data, block.offset, out, 0, block.uncompressedSize)
                if (!sink(out, block.uncompressedSize)) return
            }
            COMPRESS_MSZIP -> decompressMszip(blocks, out, sink)
            COMPRESS_LZX -> {
                // The high byte of typeCompress holds the LZX window size as a power of two.
                val windowBits = (folder.typeCompress ushr 8) and 0x1F
                if (windowBits !in LzxDecoder.MIN_WINDOW_BITS..LzxDecoder.MAX_WINDOW_BITS) {
                    throw IOException("unsupported LZX window size 2^$windowBits")
                }
                // The CFDATA payloads form one continuous LZX bit stream; each block's
                // uncompressed size is one LZX frame.
                val stream = ByteArray(blocks.sumOf { it.compressedSize })
                var p = 0
                for (block in blocks) {
                    System.arraycopy(data, block.offset, stream, p, block.compressedSize)
                    p += block.compressedSize
                }
                val lzx = LzxDecoder(windowBits, stream)
                for (block in blocks) {
                    lzx.decodeFrame(out, 0, block.uncompressedSize)
                    if (!sink(out, block.uncompressedSize)) return
                }
            }
            COMPRESS_QUANTUM -> throw IOException("Quantum-compressed cabinets are not supported")
            else -> throw IOException("unknown cabinet compression type $type")
        }
    }

    /**
     * MSZIP: each CFDATA block is "CK" followed by raw DEFLATE data that ends on a final block.
     * The blocks are not independent: each may refer back into the previous 32 KB of output, so
     * that history is handed to the inflater as a preset dictionary.
     */
    private fun decompressMszip(blocks: List<DataBlock>, out: ByteArray, sink: (ByteArray, Int) -> Boolean) {
        val history = ByteArray(MAX_BLOCK_SIZE)
        var historySize = 0
        val inflater = Inflater(true)
        try {
            for ((index, block) in blocks.withIndex()) {
                if (block.compressedSize < 2 || data[block.offset] != 'C'.code.toByte() || data[block.offset + 1] != 'K'.code.toByte()) {
                    throw IOException("MSZIP block $index lacks its CK signature")
                }
                inflater.reset()
                if (historySize > 0) inflater.setDictionary(history, 0, historySize)
                inflater.setInput(data, block.offset + 2, block.compressedSize - 2)
                var n = 0
                while (n < block.uncompressedSize) {
                    val k = try {
                        inflater.inflate(out, n, block.uncompressedSize - n)
                    } catch (e: DataFormatException) {
                        throw IOException("MSZIP block $index is corrupt: ${e.message}", e)
                    }
                    if (k == 0 && (inflater.finished() || inflater.needsInput() || inflater.needsDictionary())) {
                        throw IOException("MSZIP block $index produced $n of ${block.uncompressedSize} bytes")
                    }
                    n += k
                }

                // Keep the last 32 KB of output for the next block.
                val keep = minOf(historySize, MAX_BLOCK_SIZE - n)
                System.arraycopy(history, historySize - keep, history, 0, keep)
                System.arraycopy(out, 0, history, keep, n)
                historySize = keep + n

                if (!sink(out, n)) return
            }
        } finally {
            inflater.end()
        }
    }

    private class DataBlock(val offset: Int, val compressedSize: Int, val uncompressedSize: Int)

    private fun readDataBlocks(folder: Folder): List<DataBlock> {
        var pos = folder.firstDataOffset
        return List(folder.dataBlockCount) { index ->
            val compressedSize = u16(pos + 4)
            val uncompressedSize = u16(pos + 6)
            val payload = pos + 8 + dataReserveSize
            if (payload + compressedSize > data.size) throw IOException("CFDATA block $index truncated")
            // A zero uncompressed size marks a block continued in the next cabinet.
            if (uncompressedSize == 0) throw IOException("CFDATA block $index continues in another cabinet, which is not supported")
            if (uncompressedSize > MAX_BLOCK_SIZE) throw IOException("CFDATA block $index is larger than 32 KB")
            pos = payload + compressedSize
            DataBlock(payload, compressedSize, uncompressedSize)
        }
    }

    // ---- little-endian field access with bounds checks ----

    private fun requireBytes(pos: Int, size: Int) {
        if (pos < 0 || pos > data.size - size) throw IOException("cabinet truncated or corrupt (offset $pos)")
    }

    private fun u8(pos: Int): Int {
        requireBytes(pos, 1)
        return data[pos].toInt() and 0xFF
    }

    private fun u16(pos: Int): Int {
        requireBytes(pos, 2)
        return (data[pos].toInt() and 0xFF) or ((data[pos + 1].toInt() and 0xFF) shl 8)
    }

    /** Unsigned 32-bit field; values that do not fit an Int cannot be valid offsets or sizes here. */
    private fun u32(pos: Int): Int {
        requireBytes(pos, 4)
        val v = (data[pos].toLong() and 0xFF) or ((data[pos + 1].toLong() and 0xFF) shl 8) or
            ((data[pos + 2].toLong() and 0xFF) shl 16) or ((data[pos + 3].toLong() and 0xFF) shl 24)
        if (v > Int.MAX_VALUE) throw IOException("cabinet field at offset $pos out of range ($v)")
        return v.toInt()
    }

    /** Returns the offset just past the NUL that ends the string at [pos]. */
    private fun skipString(pos: Int): Int {
        var p = pos
        while (true) {
            requireBytes(p, 1)
            if (data[p] == 0.toByte()) return p + 1
            p++
        }
    }

    private companion object {
        const val SIGNATURE = 0x4643534D // "MSCF"
        const val HEADER_SIZE = 36
        const val FLAG_PREV_CABINET = 0x0001
        const val FLAG_NEXT_CABINET = 0x0002
        const val FLAG_RESERVE_PRESENT = 0x0004
        const val ATTR_NAME_IS_UTF = 0x80
        /** iFolder values 0xFFFD-0xFFFF mark files continued from/into other cabinets. */
        const val FOLDER_CONTINUED_FROM_PREV = 0xFFFD
        const val COMPRESS_MASK = 0x000F
        const val COMPRESS_NONE = 0
        const val COMPRESS_MSZIP = 1
        const val COMPRESS_QUANTUM = 2
        const val COMPRESS_LZX = 3
        const val MAX_BLOCK_SIZE = 32768
    }
}
