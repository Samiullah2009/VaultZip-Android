package com.vaultzip.app.zip

import android.content.ContentResolver
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

data class IntegrityReport(
    val totalChecked: Int,
    val passed: Int,
    val failedNames: List<String>,
    val elapsedMs: Long
)

data class DuplicateGroup(
    val crc32: Long,
    val size: Long,
    val names: List<String>
)

object ZipTools {
    private val INCOMPRESSIBLE_EXTS = setOf(
        "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav",
        "mp4", "mkv", "webm", "avi", "mov", "wmv",
        "jpg", "jpeg", "png", "webp", "gif", "heic", "avif",
        "zip", "rar", "7z", "gz", "bz2", "xz", "tar", "apk", "pdf"
    )

    private val ALLOWED_MEDIA_EXTS = setOf(
        "mp3", "m4a", "wav", "ogg", "oga", "flac", "aac", "opus", "webm"
    )

    private val BLOCKED_PAGE_HOSTS = listOf(
        "youtube.com", "youtu.be", "music.youtube.com",
        "soundcloud.com", "spotify.com", "vimeo.com", "tiktok.com"
    )

    const val MAX_DIRECT_IMPORT_BYTES = 80L * 1024L * 1024L

    fun isIncompressible(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in INCOMPRESSIBLE_EXTS
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun formatCrc32(crc: Long): String =
        String.format(Locale.US, "%08X", crc and 0xFFFFFFFFL)

    fun formatTimeMs(ms: Long): String {
        val totalSec = maxOf(0L, ms / 1000L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    fun findDuplicates(entries: List<ZipMetaEntry>): List<DuplicateGroup> {
        val groups = HashMap<String, MutableList<String>>()
        for (e in entries) {
            if (e.isDirectory || e.uncompressedSize <= 0L) continue
            val key = "${e.crc32}_${e.uncompressedSize}"
            groups.getOrPut(key) { mutableListOf() }.add(e.name)
        }
        return groups.entries
            .filter { it.value.size > 1 }
            .map { (key, names) ->
                val parts = key.split("_")
                DuplicateGroup(parts[0].toLong(), parts[1].toLong(), names)
            }
    }

    fun verifyIntegrity(
        resolver: ContentResolver,
        sourceUri: Uri?,
        entries: List<ZipMetaEntry>
    ): IntegrityReport {
        val start = System.currentTimeMillis()
        val files = entries.filter { !it.isDirectory }
        var passed = 0
        val failed = mutableListOf<String>()
        val buf = ByteArray(32768)
        val pfd = sourceUri?.let { resolver.openFileDescriptor(it, "r") }

        pfd.use { descriptor ->
            val srcChannel = descriptor?.let { FileInputStream(it.fileDescriptor).channel }
            for (e in files) {
                try {
                    val crc = CRC32()
                    val tempPath = e.tempFilePath
                    if (tempPath != null && File(tempPath).exists()) {
                        FileInputStream(tempPath).use { fis ->
                            var r: Int
                            while (fis.read(buf).also { r = it } != -1) crc.update(buf, 0, r)
                        }
                    } else if (srcChannel != null) {
                        val raw = ChannelRangeInputStream(srcChannel, e.dataOffset, e.compressedSize)
                        val stream = if (e.sourceCompressionMethod == 0) {
                            raw
                        } else {
                            InflaterInputStream(raw, Inflater(true), 16384)
                        }
                        stream.use { ins ->
                            var r: Int
                            while (ins.read(buf).also { r = it } != -1) crc.update(buf, 0, r)
                        }
                    } else {
                        failed.add(e.name)
                        continue
                    }
                    if ((crc.value and 0xFFFFFFFFL) == (e.crc32 and 0xFFFFFFFFL)) {
                        passed++
                    } else {
                        failed.add(e.name)
                    }
                } catch (_: Throwable) {
                    failed.add(e.name)
                }
            }
        }
        return IntegrityReport(
            totalChecked = files.size,
            passed = passed,
            failedNames = failed,
            elapsedMs = System.currentTimeMillis() - start
        )
    }

    fun computeFileCrc32(file: File): Long {
        val crc = CRC32()
        val buf = ByteArray(32768)
        FileInputStream(file).use { fis ->
            var r: Int
            while (fis.read(buf).also { r = it } != -1) crc.update(buf, 0, r)
        }
        return crc.value and 0xFFFFFFFFL
    }

    fun extractSingleEntry(
        resolver: ContentResolver,
        sourceUri: Uri?,
        entry: ZipMetaEntry,
        outputUri: Uri
    ) {
        val buf = ByteArray(32768)
        val out = resolver.openOutputStream(outputUri) ?: error("Cannot open output destination")
        out.use { dest ->
            val tempPath = entry.tempFilePath
            if (tempPath != null && File(tempPath).exists()) {
                FileInputStream(tempPath).use { fis ->
                    var r: Int
                    while (fis.read(buf).also { r = it } != -1) dest.write(buf, 0, r)
                }
                return
            }
            val src = sourceUri ?: error("No source archive open")
            val pfd = resolver.openFileDescriptor(src, "r") ?: error("Cannot read archive")
            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).channel.use { ch ->
                    val raw = ChannelRangeInputStream(ch, entry.dataOffset, entry.compressedSize)
                    val stream = if (entry.sourceCompressionMethod == 0) {
                        raw
                    } else {
                        InflaterInputStream(raw, Inflater(true), 16384)
                    }
                    stream.use { ins ->
                        var r: Int
                        while (ins.read(buf).also { r = it } != -1) dest.write(buf, 0, r)
                    }
                }
            }
        }
    }

    fun buildManifestJson(fileName: String, entries: List<ZipMetaEntry>): String {
        val root = JSONObject()
        root.put("archive", fileName)
        root.put("entryCount", entries.size)
        root.put("generatedAtMs", System.currentTimeMillis())
        var totalRaw = 0L
        var totalPacked = 0L
        val arr = JSONArray()
        for (e in entries) {
            totalRaw += e.uncompressedSize
            totalPacked += e.compressedSize
            val obj = JSONObject()
            obj.put("path", e.name)
            obj.put("isDirectory", e.isDirectory)
            obj.put("method", if (e.compressionMethod == 0) "STORE" else "DEFLATE")
            obj.put("uncompressedBytes", e.uncompressedSize)
            obj.put("compressedBytes", e.compressedSize)
            obj.put("crc32", formatCrc32(e.crc32))
            arr.put(obj)
        }
        root.put("totalUncompressedBytes", totalRaw)
        root.put("totalCompressedBytes", totalPacked)
        root.put("entries", arr)
        return root.toString(2)
    }

    fun downloadDirectMediaToTemp(
        rawUrl: String,
        optionalName: String,
        cacheDir: File
    ): Pair<String, File> {
        val url = URL(rawUrl.trim())
        val scheme = url.protocol.lowercase(Locale.US)
        if (scheme != "https" && scheme != "http") {
            error("Only http:// or https:// direct file URLs are supported.")
        }
        val host = url.host.lowercase(Locale.US)
        if (BLOCKED_PAGE_HOSTS.any { host == it || host.endsWith(".$it") }) {
            error("Streaming-site page links are not supported. Paste a direct audio file URL (.mp3, .wav, .ogg, .m4a, .flac).")
        }

        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("Server returned HTTP $code.")
            }
            val contentType = (conn.contentType ?: "").lowercase(Locale.US)
            if (contentType.contains("text/html") || contentType.contains("application/json")) {
                error("Link returned a web page instead of a direct audio file.")
            }
            val declaredLen = conn.contentLengthLong
            if (declaredLen > MAX_DIRECT_IMPORT_BYTES) {
                error("File exceeds the 80 MB safety limit.")
            }
            val pathName = url.path.substringAfterLast('/', "").trim()
            val pathExt = pathName.substringAfterLast('.', "").lowercase(Locale.US)
            val isMediaMime = contentType.startsWith("audio/") || contentType == "application/ogg"
            if (!isMediaMime && pathExt !in ALLOWED_MEDIA_EXTS) {
                error("Unrecognized format. Provide a direct .mp3, .m4a, .wav, .ogg, or .flac URL.")
            }
            val fallbackExt = when {
                contentType.contains("wav") -> ".wav"
                contentType.contains("ogg") -> ".ogg"
                contentType.contains("flac") -> ".flac"
                contentType.contains("mp4") || contentType.contains("m4a") -> ".m4a"
                else -> ".mp3"
            }
            val cleanCustom = optionalName.trim().replace(Regex("[\\/]+"), "_")
            val finalName = when {
                cleanCustom.isNotEmpty() -> {
                    val ce = cleanCustom.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ce in ALLOWED_MEDIA_EXTS) cleanCustom else "$cleanCustom$fallbackExt"
                }
                pathName.isNotEmpty() && pathExt in ALLOWED_MEDIA_EXTS -> pathName
                else -> "imported_${System.currentTimeMillis()}$fallbackExt"
            }
            val tempFile = File(cacheDir, "imp_${System.currentTimeMillis()}_${finalName.hashCode()}.bin")
            var total = 0L
            val buf = ByteArray(16384)
            conn.inputStream.use { ins ->
                FileOutputStream(tempFile).use { fos ->
                    var r: Int
                    while (ins.read(buf).also { r = it } != -1) {
                        total += r
                        if (total > MAX_DIRECT_IMPORT_BYTES) {
                            tempFile.delete()
                            error("File exceeded the 80 MB safety limit.")
                        }
                        fos.write(buf, 0, r)
                    }
                }
            }
            if (total == 0L) {
                tempFile.delete()
                error("Downloaded file is empty.")
            }
            return Pair(finalName, tempFile)
        } finally {
            conn.disconnect()
        }
    }
}
