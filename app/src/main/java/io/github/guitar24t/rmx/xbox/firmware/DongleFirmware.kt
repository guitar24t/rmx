// SPDX-License-Identifier: GPL-3.0-or-later
// Xbox Wireless Adapter firmware: where to download it, how to verify it, and the on-device cache.
// Product/URL/hash table based on xone's install/firmware.sh, GPL-2.0-or-later,
// Copyright (C) Severin von Wnuck-Lipinski and contributors.
package io.github.guitar24t.rmx.xbox.firmware

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Firmware for the Xbox Wireless Adapter's radio, which the adapter needs uploaded each time it
 * is plugged in.
 *
 * Note: the firmware is Microsoft's and is subject to Microsoft's Terms of Use
 * (https://www.microsoft.com/en-us/legal/terms-of-use). RMX never bundles or redistributes it:
 * [obtain] downloads Microsoft's own Windows driver package from Microsoft's Windows Update
 * servers and extracts the firmware on the device.
 */
object DongleFirmware {
    private const val TAG = "RmxXboxFirmware"

    /** Windows Update driver packages are about 200-230 KB; refuse anything absurdly larger. */
    private const val MAX_CAB_BYTES = 16 * 1024 * 1024

    /** One adapter model's firmware: the driver CAB it ships in, its name there, and its SHA-256. */
    class Source(val cabUrl: String, val fileName: String, val sha256: String)

    /** By USB product ID (vendor 0x045e). */
    val SOURCES: Map<Int, Source> = mapOf(
        0x02e6 to Source(
            "https://catalog.s.download.windowsupdate.com/d/msdownload/update/driver/drvs/2017/03/2ea9591b-f751-442c-80ce-8f4692cdc67b_6b555a3a288153cf04aec6e03cba360afe2fce34.cab",
            "FW_ACC_00U.bin",
            "080ce4091e53a4ef3e5fe29939f51fd91f46d6a88be6d67eb6e99a5723b3a223",
        ),
        0x02fe to Source(
            "https://catalog.s.download.windowsupdate.com/c/msdownload/update/driver/drvs/2017/07/1cd6a87c-623f-4407-a52d-c31be49e925c_e19f60808bdcbfbd3c3df6be3e71ffc52e43261e.cab",
            "FW_ACC_00U.bin",
            "48084d9fa53b9bb04358f3bb127b7495dc8f7bb0b3ca1437bd24ef2b6eabdf66",
        ),
        0x02f9 to Source(
            "https://catalog.s.download.windowsupdate.com/c/msdownload/update/driver/drvs/2017/06/1dbd7cb4-53bc-4857-a5b0-5955c8acaf71_9081931e7d664429a93ffda0db41b7545b7ac257.cab",
            "FW_ACC_CL.bin",
            "0023a7bae02974834500c665a281e25b1ba52c9226c84989f9084fa5ce591d9b",
        ),
        0x091e to Source(
            "https://catalog.s.download.windowsupdate.com/d/msdownload/update/driver/drvs/2017/08/aeff215c-3bc4-4d36-a3ea-e14bfa8fa9d2_e58550c4f74a27e51e5cb6868b10ff633fa77164.cab",
            "FW_ACC_BR.bin",
            "e2710daf81e7b36d35985348f68a81d18bc537a2b0c508ffdfde6ac3eae1bad7",
        ),
    )

    /**
     * Returns the firmware for adapter [productId]. Blocking (network and disk): call it off the
     * main thread.
     *
     * Uses the cached copy in `filesDir/xbox/dongle_<pid>.bin` if its SHA-256 is right; otherwise
     * downloads the driver CAB from Microsoft, extracts and verifies the firmware, and caches it.
     * A failure to write the cache is logged, not thrown: the verified firmware is still returned.
     *
     * @throws IllegalArgumentException for a product ID not in [SOURCES].
     * @throws IOException if the download, extraction or hash check fails.
     */
    fun obtain(context: Context, productId: Int, http: OkHttpClient): ByteArray {
        val pid = "%04x".format(Locale.ROOT, productId)
        val source = SOURCES[productId] ?: throw IllegalArgumentException("no known firmware for Xbox Wireless Adapter product 0x$pid")
        val cacheFile = File(context.filesDir, "xbox/dongle_$pid.bin")

        readCache(cacheFile, source)?.let {
            Log.i(TAG, "firmware for 0x$pid from cache (${it.size} bytes)")
            return it
        }

        Log.i(TAG, "downloading firmware for 0x$pid: ${source.cabUrl}")
        val cab = download(http, source.cabUrl)
        val firmware = try {
            CabArchive(cab).extract(source.fileName)
        } catch (e: IOException) {
            throw IOException("cannot extract ${source.fileName} from the driver package for 0x$pid: ${e.message}", e)
        }
        val hash = sha256Hex(firmware)
        if (hash != source.sha256) {
            throw IOException("${source.fileName} for 0x$pid has SHA-256 $hash, expected ${source.sha256}")
        }
        writeCache(cacheFile, firmware)
        Log.i(TAG, "firmware for 0x$pid downloaded and verified (${firmware.size} bytes)")
        return firmware
    }

    private fun readCache(file: File, source: Source): ByteArray? {
        if (!file.isFile) return null
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            Log.w(TAG, "cannot read cached firmware $file", e)
            return null
        }
        if (sha256Hex(bytes) == source.sha256) return bytes
        Log.w(TAG, "cached firmware $file fails its SHA-256 check; downloading it again")
        file.delete()
        return null
    }

    private fun download(http: OkHttpClient, url: String): ByteArray {
        // The caller's client may be configured not to follow redirects; Windows Update's CDN may redirect.
        val client = http.newBuilder().followRedirects(true).followSslRedirects(true).build()
        val request = Request.Builder().url(url).build()
        val response = try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            throw IOException("firmware download failed ($url): ${e.message}", e)
        }
        response.use {
            if (!it.isSuccessful) throw IOException("firmware download failed ($url): HTTP ${it.code}")
            try {
                return readLimited(it.body.byteStream(), MAX_CAB_BYTES)
            } catch (e: IOException) {
                throw IOException("firmware download failed ($url): ${e.message}", e)
            }
        }
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > limit) throw IOException("response larger than $limit bytes")
            out.write(buf, 0, n)
        }
    }

    /** Writes to a temporary file in the same directory, syncs it, then renames it over [file]. */
    private fun writeCache(file: File, bytes: ByteArray) {
        val dir = file.parentFile ?: return
        var temp: File? = null
        try {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")
            temp = File.createTempFile(file.name, ".tmp", dir)
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("cannot rename $temp to $file")
            temp = null
        } catch (e: IOException) {
            Log.w(TAG, "cannot cache firmware at $file", e)
        } finally {
            temp?.delete()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val sb = StringBuilder(64)
        for (b in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            sb.append(digits[(b.toInt() ushr 4) and 0xF]).append(digits[b.toInt() and 0xF])
        }
        return sb.toString()
    }
}
