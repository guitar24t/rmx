// SPDX-License-Identifier: GPL-3.0-or-later
// LZX decompressor for Microsoft Cabinet folders (written from [MS-CAB] and [MS-PATCH]).
package io.github.guitar24t.rmx.xbox.firmware

import java.io.IOException

/*
 * LZX decompressor for Microsoft Cabinet folders (typeCompress low nibble 3).
 *
 * Written from Microsoft's format documentation: [MS-CAB] (Cabinet File Format) and the LZX
 * description in [MS-PATCH] (LZX DELTA Compression and Decompression); CAB's LZX is the plain,
 * non-delta form of the latter. libmspack's lzxd.c (LGPL-2.1) was the reference for the
 * CAB-specific details the documents leave implicit: realignment at 32 KB frame ends, the 1-16
 * bits of padding before an uncompressed block, the padding byte after an odd-sized one, and the
 * limits of the E8 call translation. No code was copied from it.
 *
 * Stream layout. Bits are read most-significant first out of little-endian 16-bit words.
 *
 *   header   1 bit: E8 translation on? If so, 32 bits of translation size (high 16, then low 16).
 *            Read once, at the start of the stream (CAB folders never reset the stream).
 *   blocks   3-bit type (1 verbatim, 2 aligned offset, 3 uncompressed), 24-bit size in output
 *            bytes, a type-specific header, then the data. Blocks run across frame boundaries.
 *   frames   The output is cut into 32 KB frames, one per CFDATA block in a CAB. At the end of each
 *            frame the bit stream is realigned to a 16-bit word, and the frame's bytes go through
 *            the E8 filter on their way out. Matches never cross a frame boundary.
 *
 * The sliding window (2^windowBits bytes) and the repeated-offset registers R0-R2 carry across
 * frames and blocks; so do the main and length tree code lengths, which each block sends as
 * deltas against the previous block's.
 */

/**
 * Decodes one LZX stream: the concatenated CFDATA payloads of one CAB folder, given as
 * [input] bytes [offset] until [offset] + [length]. Call [decodeFrame] once per CFDATA block, in
 * order, with that block's uncompressed size.
 */
class LzxDecoder(windowBits: Int, private val input: ByteArray, offset: Int = 0, length: Int = input.size - offset) {

    init {
        require(windowBits in MIN_WINDOW_BITS..MAX_WINDOW_BITS) { "LZX window bits must be 15..21, not $windowBits" }
        require(offset >= 0 && length >= 0 && offset + length <= input.size) { "input range out of bounds" }
    }

    private val windowSize = 1 shl windowBits
    private val windowMask = windowSize - 1
    private val window = ByteArray(windowSize)
    private var windowPos = 0

    /** Bytes produced so far: the stream offset of [windowPos]. */
    private var outPos = 0
    private var frameIndex = 0

    // Bit reader. bitBuf holds bitCount unread bits, left-aligned (next bit is bit 31).
    private var inPos = offset
    private val inEnd = offset + length
    private var bitBuf = 0
    private var bitCount = 0

    private var headerRead = false
    private var e8FileSize = 0

    // Repeated-offset registers (most recent first); all start at 1.
    private var r0 = 1
    private var r1 = 1
    private var r2 = 1

    private var blockType = 0
    private var blockSize = 0
    private var blockRemaining = 0

    // Main tree: 256 literals, then one symbol per (position slot, 3-bit length header) pair.
    private val mainTree = HuffmanTree(NUM_CHARS + POSITION_SLOTS[windowBits - MIN_WINDOW_BITS] * 8)
    private val lengthTree = HuffmanTree(NUM_SECONDARY_LENGTHS)
    private val alignedTree = HuffmanTree(NUM_ALIGNED_SYMBOLS)
    private val preTree = HuffmanTree(NUM_PRETREE_SYMBOLS)

    /** Decodes the next [size] (1..32768) output bytes into [out] at [outOffset]. */
    fun decodeFrame(out: ByteArray, outOffset: Int, size: Int) {
        require(size in 1..FRAME_SIZE) { "LZX frame size must be 1..$FRAME_SIZE, not $size" }
        require(outOffset >= 0 && outOffset + size <= out.size) { "output range out of bounds" }

        if (!headerRead) {
            e8FileSize = if (readBits(1) == 1) (readBits(16) shl 16) or readBits(16) else 0
            headerRead = true
        }

        val frameStart = windowPos
        val frameStreamOffset = outPos
        var todo = size
        while (todo > 0) {
            if (blockRemaining == 0) readBlockHeader()
            val run = minOf(blockRemaining, todo)
            if (blockType == BLOCK_UNCOMPRESSED) copyStored(run) else decodeCompressed(run, blockType == BLOCK_ALIGNED)
            blockRemaining -= run
            todo -= run
        }

        // Frames end on a 16-bit boundary: drop what is left of the current word. Whole words the
        // reader has already buffered belong to the next frame and stay.
        removeBits(bitCount and 15)
        if (inPos - bitCount / 8 > inEnd) throw IOException("LZX data truncated in frame $frameIndex")

        // Copy the frame out of the window (it may wrap if a short frame preceded it).
        val first = minOf(size, windowSize - frameStart)
        System.arraycopy(window, frameStart, out, outOffset, first)
        if (first < size) System.arraycopy(window, 0, out, outOffset + first, size - first)

        // The window keeps the translated bytes (later matches refer to them); only the output is
        // translated back. [MS-PATCH] limits translation to the first 1 GB (32768 frames).
        if (e8FileSize != 0 && frameIndex < 32768 && size > 10) {
            undoE8Translation(out, outOffset, size, frameStreamOffset)
        }
        frameIndex++
    }

    private fun readBlockHeader() {
        // An uncompressed block of odd size is followed by one padding byte. The bit reader is
        // empty after such a block, so inPos is exactly at that byte.
        if (blockType == BLOCK_UNCOMPRESSED && (blockSize and 1) != 0) inPos++

        blockType = readBits(3)
        blockSize = (readBits(16) shl 8) or readBits(8)
        blockRemaining = blockSize

        when (blockType) {
            BLOCK_ALIGNED -> {
                // Eight 3-bit lengths for the aligned-offset tree, then the same as verbatim.
                for (i in 0 until NUM_ALIGNED_SYMBOLS) alignedTree.lengths[i] = readBits(3)
                alignedTree.build()
                readMainAndLengthTrees()
            }
            BLOCK_VERBATIM -> readMainAndLengthTrees()
            BLOCK_UNCOMPRESSED -> {
                // Stored data starts at the next 16-bit boundary, after 1-16 bits of padding: if
                // the header ended exactly on a word boundary, a whole padding word follows. (The
                // header's readBits calls leave fewer than 16 bits buffered, so the buffered bits
                // are all the tail of the word inPos has just passed.)
                if (bitCount == 0) inPos += 2
                bitBuf = 0
                bitCount = 0
                // Then R0, R1, R2 as little-endian 32-bit values.
                if (inEnd - inPos < 12) throw IOException("LZX data truncated in uncompressed block header")
                r0 = readInt32(input, inPos)
                r1 = readInt32(input, inPos + 4)
                r2 = readInt32(input, inPos + 8)
                inPos += 12
            }
            else -> throw IOException("invalid LZX block type $blockType")
        }
    }

    /** Main tree in two pretree-coded runs (literals, then match symbols), then the length tree. */
    private fun readMainAndLengthTrees() {
        readLengths(mainTree, 0, NUM_CHARS)
        readLengths(mainTree, NUM_CHARS, mainTree.symbolCount)
        mainTree.build()
        readLengths(lengthTree, 0, NUM_SECONDARY_LENGTHS)
        lengthTree.build() // may legitimately be empty if the block has no long matches
    }

    /**
     * Reads code lengths [first] until [last] of [tree], coded with a fresh pretree as deltas against
     * the tree's previous lengths: new = (old - code) mod 17.
     */
    private fun readLengths(tree: HuffmanTree, first: Int, last: Int) {
        for (i in 0 until NUM_PRETREE_SYMBOLS) preTree.lengths[i] = readBits(4)
        preTree.build()

        val lens = tree.lengths
        var x = first
        while (x < last) {
            when (val code = decode(preTree)) {
                17 -> x = fill(lens, x, readBits(4) + 4, 0) // run of 4-19 zeros
                18 -> x = fill(lens, x, readBits(5) + 20, 0) // run of 20-51 zeros
                19 -> { // run of 4-5 copies of one delta-coded length
                    val count = readBits(1) + 4
                    val delta = decode(preTree)
                    if (delta > 16) throw IOException("invalid LZX pretree run")
                    x = fill(lens, x, count, (lens[x] - delta + 17) % 17)
                }
                else -> { // 0-16: a single delta-coded length
                    lens[x] = (lens[x] - code + 17) % 17
                    x++
                }
            }
        }
    }

    /** Runs may overrun [last] by a little (encoders do this); the arrays have a margin for it. */
    private fun fill(lens: IntArray, from: Int, count: Int, value: Int): Int {
        if (from + count > lens.size) throw IOException("LZX code length run overflows the tree")
        lens.fill(value, from, from + count)
        return from + count
    }

    /** Decodes [run] bytes of a verbatim or aligned-offset block into the window. */
    private fun decodeCompressed(run: Int, aligned: Boolean) {
        var remaining = run
        while (remaining > 0) {
            val symbol = decode(mainTree)
            if (symbol < NUM_CHARS) {
                window[windowPos] = symbol.toByte()
                windowPos = (windowPos + 1) and windowMask
                outPos++
                remaining--
                continue
            }

            // Match symbol: position slot in the high bits, length header in the low 3.
            val matchHeader = symbol - NUM_CHARS
            var length = matchHeader and 7
            if (length == NUM_PRIMARY_LENGTHS) length += decode(lengthTree)
            length += MIN_MATCH

            val slot = matchHeader ushr 3
            val distance: Int
            when (slot) {
                // Slots 0-2 reuse a recent offset; the one used moves to the front.
                0 -> distance = r0
                1 -> { distance = r1; r1 = r0; r0 = distance }
                2 -> { distance = r2; r2 = r0; r0 = distance }
                else -> {
                    // Formatted offset = position base + footer bits; the real distance is that
                    // minus 2 (the two values reserved for the repeats). In aligned blocks the low
                    // 3 footer bits come from the aligned tree whenever there are at least 3.
                    val extra = EXTRA_BITS[slot]
                    var d = POSITION_BASE[slot] - 2
                    if (aligned && extra >= 3) {
                        d += readBits(extra - 3) shl 3
                        d += decode(alignedTree)
                    } else {
                        d += readBits(extra)
                    }
                    distance = d
                    r2 = r1; r1 = r0; r0 = d
                }
            }

            if (length > remaining) throw IOException("LZX match crosses a block or frame boundary")
            if (distance <= 0 || distance > outPos || distance > windowSize) {
                throw IOException("LZX match distance $distance out of range at output offset $outPos")
            }
            var src = (windowPos - distance) and windowMask
            repeat(length) { // byte by byte: source and destination may overlap
                window[windowPos] = window[src]
                windowPos = (windowPos + 1) and windowMask
                src = (src + 1) and windowMask
            }
            outPos += length
            remaining -= length
        }
    }

    /** Copies [run] bytes of an uncompressed block from the input into the window. */
    private fun copyStored(run: Int) {
        if (inEnd - inPos < run) throw IOException("LZX data truncated in uncompressed block")
        // A frame never straddles the window end unless a short frame came first; split if so.
        val first = minOf(run, windowSize - windowPos)
        System.arraycopy(input, inPos, window, windowPos, first)
        if (first < run) System.arraycopy(input, inPos + first, window, 0, run - first)
        inPos += run
        windowPos = (windowPos + run) and windowMask
        outPos += run
    }

    /**
     * Undoes the encoder's x86 CALL translation: each E8 byte is followed by a 32-bit absolute
     * target that was a relative displacement. Only targets in [-pos, fileSize) were translated.
     * The last 10 bytes of each frame are never touched.
     */
    private fun undoE8Translation(buf: ByteArray, offset: Int, size: Int, streamOffset: Int) {
        val limit = offset + size - 10
        var i = offset
        var pos = streamOffset // stream offset of buf[i]
        while (i < limit) {
            if (buf[i] != E8) {
                i++
                pos++
                continue
            }
            val absolute = readInt32(buf, i + 1)
            if (absolute >= -pos && absolute < e8FileSize) {
                val relative = if (absolute >= 0) absolute - pos else absolute + e8FileSize
                writeInt32(buf, i + 1, relative)
            }
            i += 5
            pos += 5
        }
    }

    // ---- bit reader ----

    /** Makes sure at least [n] (<= 17) bits are buffered. Past the input end it reads zeros. */
    private fun ensureBits(n: Int) {
        while (bitCount < n) {
            val lo = if (inPos < inEnd) input[inPos].toInt() and 0xFF else 0
            val hi = if (inPos + 1 < inEnd) input[inPos + 1].toInt() and 0xFF else 0
            inPos += 2 // overruns are caught at the end of the frame
            bitBuf = bitBuf or (((hi shl 8) or lo) shl (16 - bitCount))
            bitCount += 16
        }
    }

    private fun removeBits(n: Int) {
        bitBuf = bitBuf shl n
        bitCount -= n
    }

    private fun readBits(n: Int): Int {
        if (n == 0) return 0
        ensureBits(n)
        val value = bitBuf ushr (32 - n)
        removeBits(n)
        return value
    }

    private fun decode(tree: HuffmanTree): Int {
        if (tree.isEmpty) throw IOException("LZX symbol needed from an empty Huffman tree")
        ensureBits(tree.tableBits)
        val entry = tree.table[bitBuf ushr (32 - tree.tableBits)]
        val length = entry and 0x1F
        if (length == 0) throw IOException("invalid LZX Huffman code")
        removeBits(length)
        return entry ushr 5
    }

    /**
     * A canonical Huffman code, as in DEFLATE: codes are assigned in order of length, then symbol,
     * and read most-significant bit first. Decoding uses one flat table indexed by the next
     * [tableBits] (= longest code length, at most 16) bits; each entry is (symbol shl 5) | length.
     */
    private class HuffmanTree(val symbolCount: Int) {
        /** Code lengths, kept between blocks for delta coding. Margin absorbs over-long runs. */
        val lengths = IntArray(symbolCount + LENGTH_MARGIN)
        var table = IntArray(0)
            private set
        var tableBits = 0
            private set
        var isEmpty = true
            private set

        fun build() {
            val counts = IntArray(MAX_CODE_LENGTH + 1)
            var maxLength = 0
            for (s in 0 until symbolCount) {
                val len = lengths[s]
                if (len > MAX_CODE_LENGTH) throw IOException("LZX code length $len too long")
                if (len > 0) {
                    counts[len]++
                    if (len > maxLength) maxLength = len
                }
            }
            isEmpty = maxLength == 0
            if (isEmpty) return

            // Reject over-subscribed codes. Incomplete ones are allowed: their gaps stay 0 in the
            // table and fail if the stream ever uses them.
            var available = 1
            for (len in 1..maxLength) {
                available = (available shl 1) - counts[len]
                if (available < 0) throw IOException("over-subscribed LZX Huffman code")
            }

            val nextCode = IntArray(maxLength + 1)
            var code = 0
            for (len in 1..maxLength) {
                code = (code + counts[len - 1]) shl 1
                nextCode[len] = code
            }

            tableBits = maxLength
            val size = 1 shl maxLength
            if (table.size < size) table = IntArray(size) else table.fill(0, 0, size)
            for (s in 0 until symbolCount) {
                val len = lengths[s]
                if (len == 0) continue
                val c = nextCode[len]++
                val shift = maxLength - len
                table.fill((s shl 5) or len, c shl shift, (c + 1) shl shift)
            }
        }
    }

    companion object {
        /** Uncompressed size of every frame but the last; also the CAB CFDATA block size. */
        const val FRAME_SIZE = 32768

        const val MIN_WINDOW_BITS = 15
        const val MAX_WINDOW_BITS = 21

        private const val BLOCK_VERBATIM = 1
        private const val BLOCK_ALIGNED = 2
        private const val BLOCK_UNCOMPRESSED = 3

        private const val NUM_CHARS = 256
        private const val MIN_MATCH = 2
        private const val NUM_PRIMARY_LENGTHS = 7
        private const val NUM_SECONDARY_LENGTHS = 249
        private const val NUM_ALIGNED_SYMBOLS = 8
        private const val NUM_PRETREE_SYMBOLS = 20
        private const val MAX_CODE_LENGTH = 16
        private const val LENGTH_MARGIN = 64

        private const val E8: Byte = 0xE8.toByte()

        /** Position slots for window bits 15..21. */
        private val POSITION_SLOTS = intArrayOf(30, 32, 34, 36, 38, 42, 50)

        /** Footer bits per position slot: 0,0,0,0,1,1,2,2,...,16,16, then 17 from slot 36 on. */
        private val EXTRA_BITS = IntArray(50) { slot -> if (slot < 4) 0 else minOf((slot - 2) / 2, 17) }

        /** First formatted offset of each slot: 0,1,2,3,4,6,8,12,16,24,32,... */
        private val POSITION_BASE = IntArray(50).also { base ->
            for (slot in 1 until base.size) base[slot] = base[slot - 1] + (1 shl EXTRA_BITS[slot - 1])
        }

        private fun readInt32(b: ByteArray, i: Int): Int =
            (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or
                ((b[i + 2].toInt() and 0xFF) shl 16) or (b[i + 3].toInt() shl 24)

        private fun writeInt32(b: ByteArray, i: Int, v: Int) {
            b[i] = v.toByte()
            b[i + 1] = (v ushr 8).toByte()
            b[i + 2] = (v ushr 16).toByte()
            b[i + 3] = (v ushr 24).toByte()
        }
    }
}
