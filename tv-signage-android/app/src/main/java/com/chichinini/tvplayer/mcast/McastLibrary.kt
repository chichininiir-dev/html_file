package com.chichinini.tvplayer.mcast

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Local copy of everything the CMS wants this display to have: layouts, media, fonts, widget pages. */
class McastLibrary(context: Context) {
    val dir: File = File(context.applicationContext.filesDir, "xibo_library").apply { mkdirs() }
    private val prefs = context.applicationContext.getSharedPreferences("xibo_library", Context.MODE_PRIVATE)

    fun file(name: String): File = File(dir, name)

    /** True when the file is already here with the size and MD5 the CMS expects. */
    fun isUpToDate(entry: RequiredFile): Boolean {
        val local = file(entry.saveAs)
        if (!local.isFile || local.length() != entry.size) return false
        if (entry.md5.isBlank()) return true
        val key = "md5:${entry.saveAs}:${local.length()}:${local.lastModified()}"
        val actual = prefs.getString(key, null) ?: md5Of(local).also { prefs.edit().putString(key, it).apply() }
        return actual.equals(entry.md5, ignoreCase = true)
    }

    /** Downloads one file (HTTP Range resume, MD5 check, up to 6 attempts). Throws if it still fails. */
    fun download(entry: RequiredFile) {
        val target = file(entry.saveAs)
        val part = File(dir, entry.saveAs + ".part")
        var lastError: IOException? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                downloadInto(entry, part)
                if (entry.size > 0 && part.length() != entry.size) {
                    throw IOException("size ${part.length()} instead of ${entry.size}")
                }
                val actual = md5Of(part)
                if (entry.md5.isNotBlank() && !actual.equals(entry.md5, ignoreCase = true)) {
                    part.delete()
                    throw IOException("md5 mismatch")
                }
                if (target.exists() && !target.delete()) throw IOException("cannot replace ${target.name}")
                if (!part.renameTo(target)) throw IOException("cannot rename ${part.name}")
                return
            } catch (e: IOException) {
                lastError = e
                Log.w(TAG, "attempt $attempt/$MAX_ATTEMPTS for ${entry.saveAs} failed: ${e.message}")
                if (attempt < MAX_ATTEMPTS) Thread.sleep(1000L * attempt)
            }
        }
        throw lastError ?: IOException("download failed: ${entry.saveAs}")
    }

    private fun downloadInto(entry: RequiredFile, part: File) {
        var existing = if (part.exists()) part.length() else 0L
        if (entry.size > 0 && existing > entry.size) {
            part.delete()
            existing = 0L
        }
        if (entry.size > 0 && existing == entry.size) return   // already complete, only needs the check

        val connection = (URL(entry.path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = connection.responseCode
            val append = when (code) {
                206 -> true
                200 -> false          // server ignored Range: start over
                else -> {
                    if (code == 416) part.delete()
                    throw IOException("HTTP $code")
                }
            }
            FileOutputStream(part, append).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                }
                out.fd.sync()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun md5Of(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "MCAST_SYNC"
        private const val MAX_ATTEMPTS = 6
    }
}
