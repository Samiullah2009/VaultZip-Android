package com.vaultzip.app.zip

import android.content.ContentResolver
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ZipEditor {

    data class PendingFile(
        val archivePath: String,
        val uri: Uri?,
        val localTempFile: File?,
        val isDirectory: Boolean,
        val storeUncompressed: Boolean
    )

    fun saveArchive(
        resolver: ContentResolver,
        sourceUri: Uri?,
        outputUri: Uri,
        entries: List<ZipMetaEntry>,
        renameMap: Map<String, String>,
        pendingAdditions: List<PendingFile>
    ) {
        val out = resolver.openOutputStream(outputUri)
            ?: error("Cannot open output archive stream")

        val sourcePfd = sourceUri?.let { resolver.openFileDescriptor(it, "r") }
        val sourceChannel = sourcePfd?.let { FileInputStream(it.fileDescriptor).channel }
        val buffer = ByteArray(32768)

        try {
            ZipOutputStream(BufferedOutputStream(out, 65536)).use { zos ->
                for (entry in entries) {
                    val finalName = renameMap[entry.name] ?: entry.name
                    if (entry.isDirectory) {
                        val dirName = if (finalName.endsWith("/")) finalName else "$finalName/"
                        val dirEntry = ZipEntry(dirName).apply {
                            method = ZipEntry.STORED
                            size = 0L
                            compressedSize = 0L
                            crc = 0L
                        }
                        zos.putNextEntry(dirEntry)
                        zos.closeEntry()
                        continue
                    }

                    if (entry.tempFilePath != null) {
                        val f = File(entry.tempFilePath)
                        if (f.exists()) {
                            writeFileToZip(zos, finalName, f, entry.compressionMethod == 0, buffer)
                        }
                        continue
                    }

                    val ch = sourceChannel ?: continue
                    val sliceStream = ChannelRangeInputStream(ch, entry.dataOffset, entry.compressedSize)
                    val inputStream: InputStream = if (entry.sourceCompressionMethod == 0) {
                        sliceStream
                    } else {
                        InflaterInputStream(sliceStream, Inflater(true), 16384)
                    }

                    val ze = ZipEntry(finalName)
                    if (entry.compressionMethod == 0) {
                        ze.method = ZipEntry.STORED
                        ze.size = entry.uncompressedSize
                        ze.compressedSize = entry.uncompressedSize
                        ze.crc = entry.crc32
                    } else {
                        ze.method = ZipEntry.DEFLATED
                    }

                    zos.putNextEntry(ze)
                    var read: Int
                    while (inputStream.read(buffer).also { read = it } != -1) {
                        zos.write(buffer, 0, read)
                    }
                    zos.closeEntry()
                }

                for (item in pendingAdditions) {
                    if (item.isDirectory) {
                        val dirName = if (item.archivePath.endsWith("/")) item.archivePath else "${item.archivePath}/"
                        val dirEntry = ZipEntry(dirName).apply {
                            method = ZipEntry.STORED
                            size = 0L
                            compressedSize = 0L
                            crc = 0L
                        }
                        zos.putNextEntry(dirEntry)
                        zos.closeEntry()
                    } else if (item.localTempFile != null) {
                        writeFileToZip(zos, item.archivePath, item.localTempFile, item.storeUncompressed, buffer)
                    } else if (item.uri != null) {
                        writeUriToZip(resolver, zos, item.archivePath, item.uri, item.storeUncompressed, buffer)
                    }
                }
            }
        } finally {
            sourceChannel?.close()
            sourcePfd?.close()
        }
    }

    private fun writeFileToZip(
        zos: ZipOutputStream,
        archivePath: String,
        file: File,
        store: Boolean,
        buffer: ByteArray
    ) {
        val ze = ZipEntry(archivePath)
        if (store) {
            val crc = CRC32()
            FileInputStream(file).use { fis ->
                var read: Int
                while (fis.read(buffer).also { read = it } != -1) crc.update(buffer, 0, read)
            }
            ze.method = ZipEntry.STORED
            ze.size = file.length()
            ze.compressedSize = file.length()
            ze.crc = crc.value
        } else {
            ze.method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(ze)
        FileInputStream(file).use { fis ->
            var read: Int
            while (fis.read(buffer).also { read = it } != -1) zos.write(buffer, 0, read)
        }
        zos.closeEntry()
    }

    private fun writeUriToZip(
        resolver: ContentResolver,
        zos: ZipOutputStream,
        archivePath: String,
        uri: Uri,
        store: Boolean,
        buffer: ByteArray
    ) {
        val ze = ZipEntry(archivePath)
        if (store) {
            val crc = CRC32()
            var total = 0L
            resolver.openInputStream(uri)?.use { stream ->
                var read: Int
                while (stream.read(buffer).also { read = it } != -1) {
                    crc.update(buffer, 0, read)
                    total += read
                }
            }
            ze.method = ZipEntry.STORED
            ze.size = total
            ze.compressedSize = total
            ze.crc = crc.value
        } else {
            ze.method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(ze)
        resolver.openInputStream(uri)?.use { stream ->
            var read: Int
            while (stream.read(buffer).also { read = it } != -1) zos.write(buffer, 0, read)
        }
        zos.closeEntry()
    }

    fun extractEntryToStream(
        resolver: ContentResolver,
        sourceUri: Uri?,
        entry: ZipMetaEntry,
        out: java.io.OutputStream
    ) {
        val buffer = ByteArray(32768)
        if (entry.tempFilePath != null) {
            FileInputStream(entry.tempFilePath).use { fis ->
                var read: Int
                while (fis.read(buffer).also { read = it } != -1) out.write(buffer, 0, read)
            }
            return
        }
        val uri = sourceUri ?: return
        val pfd = resolver.openFileDescriptor(uri, "r") ?: return
        pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use { ch ->
                val slice = ChannelRangeInputStream(ch, entry.dataOffset, entry.compressedSize)
                val stream: InputStream = if (entry.compressionMethod == 0) {
                    slice
                } else {
                    InflaterInputStream(slice, Inflater(true), 16384)
                }
                var read: Int
                while (stream.read(buffer).also { read = it } != -1) out.write(buffer, 0, read)
            }
        }
    }

    fun buildSampleArchive(destFile: File) {
        val track1 = synthesizeWav(floatArrayOf(220f, 261.63f, 329.63f, 293.66f), 16, 92)
        val track2 = synthesizeWav(floatArrayOf(196f, 246.94f, 293.66f, 392f), 18, 108)
        val readme = "VaultZip Sample Archive\nContains STORE audio tracks for zero-extraction playback.\n".toByteArray()

        ZipOutputStream(BufferedOutputStream(destFile.outputStream())).use { zos ->
            writeBytesStored(zos, "docs/readme.txt", readme)
            writeBytesStored(zos, "media/01_Obsidian_Pulse.wav", track1)
            writeBytesStored(zos, "media/02_Night_Transit.wav", track2)
        }
    }

    private fun writeBytesStored(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }
        val ze = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        }
        zos.putNextEntry(ze)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun synthesizeWav(freqs: FloatArray, durationSec: Int, bpm: Int): ByteArray {
        val sampleRate = 22050
        val totalSamples = sampleRate * durationSec
        val dataSize = totalSamples * 2
        val baos = ByteArrayOutputStream(44 + dataSize)
        fun writeStr(s: String) = baos.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) {
            baos.write(v and 0xFF); baos.write((v shr 8) and 0xFF)
            baos.write((v shr 16) and 0xFF); baos.write((v shr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            baos.write(v and 0xFF); baos.write((v shr 8) and 0xFF)
        }
        writeStr("RIFF"); writeIntLE(36 + dataSize); writeStr("WAVE")
        writeStr("fmt "); writeIntLE(16); writeShortLE(1); writeShortLE(1)
        writeIntLE(sampleRate); writeIntLE(sampleRate * 2); writeShortLE(2); writeShortLE(16)
        writeStr("data"); writeIntLE(dataSize)

        val stepSec = 60.0 / bpm
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            val idx = (t / stepSec).toInt() % freqs.size
            val localT = t % stepSec
            val env = minOf(1.0, localT * 18.0) * kotlin.math.exp(-localT * 2.5)
            val f = freqs[idx].toDouble()
            val sample = (kotlin.math.sin(2.0 * Math.PI * f * t) + 0.35 * kotlin.math.sin(2.0 * Math.PI * f * 1.5 * t)) * 0.3 * env
            val s16 = (sample.coerceIn(-1.0, 1.0) * 32767.0).toInt()
            writeShortLE(s16)
        }
        return baos.toByteArray()
    }
}

class ChannelRangeInputStream(
    private val channel: java.nio.channels.FileChannel,
    private val startOffset: Long,
    private val length: Long
) : InputStream() {
    private var pos = 0L
    private val oneByte = java.nio.ByteBuffer.allocate(1)

    override fun read(): Int {
        if (pos >= length) return -1
        oneByte.clear()
        val r = channel.read(oneByte, startOffset + pos)
        if (r <= 0) return -1
        pos++
        return oneByte.get(0).toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos >= length) return -1
        val toRead = minOf(len.toLong(), length - pos).toInt()
        val buf = java.nio.ByteBuffer.wrap(b, off, toRead)
        val r = channel.read(buf, startOffset + pos)
        if (r <= 0) return -1
        pos += r
        return r
    }
}
