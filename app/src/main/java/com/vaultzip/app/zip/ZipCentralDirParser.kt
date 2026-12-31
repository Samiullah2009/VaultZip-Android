package com.vaultzip.app.zip

import android.content.ContentResolver
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ZipMetaEntry(
    val name: String,
    val isDirectory: Boolean,
    val compressionMethod: Int,
    val crc32: Long,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val localHeaderOffset: Long,
    val dataOffset: Long,
    val isAudio: Boolean = checkIsAudio(name),
    val tempFilePath: String? = null,
    val sourceCompressionMethod: Int = compressionMethod
)

private val AUDIO_EXTS = setOf("mp3", "wav", "ogg", "oga", "opus", "m4a", "aac", "flac", "webm")

fun checkIsAudio(name: String): Boolean {
    if (name.endsWith("/")) return false
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in AUDIO_EXTS
}

object ZipCentralDirParser {

    fun parse(resolver: ContentResolver, uri: Uri): List<ZipMetaEntry> {
        val pfd = resolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open archive descriptor")

        pfd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
                val size = channel.size()
                if (size < 22L) return emptyList()

                val tailSize = minOf(size, 65557L).toInt()
                val tailBuf = ByteBuffer.allocate(tailSize).order(ByteOrder.LITTLE_ENDIAN)
                channel.read(tailBuf, size - tailSize)
                tailBuf.flip()

                var eocdPos = -1
                for (i in tailSize - 22 downTo 0) {
                    if (tailBuf.getInt(i) == 0x06054b50) {
                        val commentLen = tailBuf.getShort(i + 20).toInt() and 0xFFFF
                        if (i + 22 + commentLen == tailSize) {
                            eocdPos = i
                            break
                        }
                    }
                }
                if (eocdPos < 0) error("Invalid ZIP End of Central Directory")

                val cdSize = tailBuf.getInt(eocdPos + 12).toLong() and 0xFFFFFFFFL
                val cdOffset = tailBuf.getInt(eocdPos + 16).toLong() and 0xFFFFFFFFL
                if (cdSize <= 0L) return emptyList()

                val cdBuf = ByteBuffer.allocate(cdSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                channel.read(cdBuf, cdOffset)
                cdBuf.flip()

                val entries = ArrayList<ZipMetaEntry>(128)
                val lfhHeader = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)

                while (cdBuf.remaining() >= 46) {
                    if (cdBuf.getInt() != 0x02014b50) break
                    cdBuf.position(cdBuf.position() + 6)
                    val method = cdBuf.getShort().toInt() and 0xFFFF
                    cdBuf.position(cdBuf.position() + 4)
                    val crc = cdBuf.getInt().toLong() and 0xFFFFFFFFL
                    val compSize = cdBuf.getInt().toLong() and 0xFFFFFFFFL
                    val uncompSize = cdBuf.getInt().toLong() and 0xFFFFFFFFL
                    val nameLen = cdBuf.getShort().toInt() and 0xFFFF
                    val extraLen = cdBuf.getShort().toInt() and 0xFFFF
                    val commentLen = cdBuf.getShort().toInt() and 0xFFFF
                    cdBuf.position(cdBuf.position() + 8)
                    val localOffset = cdBuf.getInt().toLong() and 0xFFFFFFFFL

                    val nameBytes = ByteArray(nameLen)
                    cdBuf.get(nameBytes)
                    val name = String(nameBytes, Charsets.UTF_8).trimStart('/')
                    cdBuf.position(cdBuf.position() + extraLen + commentLen)

                    if (name.isEmpty()) continue

                    lfhHeader.clear()
                    channel.read(lfhHeader, localOffset)
                    val lfhNameLen = lfhHeader.getShort(26).toInt() and 0xFFFF
                    val lfhExtraLen = lfhHeader.getShort(28).toInt() and 0xFFFF
                    val dataOffset = localOffset + 30L + lfhNameLen + lfhExtraLen

                    entries.add(
                        ZipMetaEntry(
                            name = name,
                            isDirectory = name.endsWith("/"),
                            compressionMethod = method,
                            crc32 = crc,
                            compressedSize = compSize,
                            uncompressedSize = uncompSize,
                            localHeaderOffset = localOffset,
                            dataOffset = dataOffset
                        )
                    )
                }
                return entries
            }
        }
    }
}
