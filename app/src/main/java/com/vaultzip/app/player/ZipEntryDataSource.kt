package com.vaultzip.app.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.vaultzip.app.zip.ChannelRangeInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Streams audio directly from inside a .zip archive:
 * - STORE (method 0): zero-extraction random-access FileChannel byte-range reads (0 temp files, ~0 CPU)
 * - DEFLATE (method 8): streams only the selected track into a single rotating cache slot (never extracts other entries)
 */
@UnstableApi
class ZipEntryDataSource(
    private val context: Context,
    private val resolver: ContentResolver
) : BaseDataSource(/* isNetwork = */ false) {

    private var pfd: ParcelFileDescriptor? = null
    private var fis: FileInputStream? = null
    private var channel: FileChannel? = null
    private var entryStartOffset: Long = 0L
    private var entryLength: Long = 0L
    private var currentPos: Long = 0L
    private var bytesRemaining: Long = 0L
    private var currentUri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val uri = dataSpec.uri
        currentUri = uri

        if (uri.scheme == "file") {
            val file = File(uri.path ?: error("Invalid file path"))
            val stream = FileInputStream(file)
            fis = stream
            channel = stream.channel
            entryStartOffset = 0L
            entryLength = file.length()
        } else {
            val archiveUri = Uri.parse(uri.getQueryParameter("archive") ?: error("Missing archive uri"))
            val method = uri.getQueryParameter("method")?.toIntOrNull() ?: 0
            val offset = uri.getQueryParameter("offset")?.toLong() ?: 0L
            val compLen = uri.getQueryParameter("length")?.toLong() ?: 0L

            if (method == 0) {
                val descriptor = resolver.openFileDescriptor(archiveUri, "r")
                    ?: error("Cannot open archive descriptor")
                pfd = descriptor
                val stream = FileInputStream(descriptor.fileDescriptor)
                fis = stream
                channel = stream.channel
                entryStartOffset = offset
                entryLength = compLen
            } else {
                // Single-entry inflate into rotating single cache file
                val cacheSlot = File(context.cacheDir, "active_zip_audio_slot.bin")
                val descriptor = resolver.openFileDescriptor(archiveUri, "r")
                    ?: error("Cannot open archive descriptor")
                descriptor.use { d ->
                    FileInputStream(d.fileDescriptor).channel.use { srcCh ->
                        val rawSlice = ChannelRangeInputStream(srcCh, offset, compLen)
                        InflaterInputStream(rawSlice, Inflater(true), 16384).use { inf ->
                            FileOutputStream(cacheSlot).use { fos ->
                                val buf = ByteArray(32768)
                                var r: Int
                                while (inf.read(buf).also { r = it } != -1) fos.write(buf, 0, r)
                            }
                        }
                    }
                }
                val stream = FileInputStream(cacheSlot)
                fis = stream
                channel = stream.channel
                entryStartOffset = 0L
                entryLength = cacheSlot.length()
            }
        }

        val seekOffset = minOf(dataSpec.position, entryLength)
        currentPos = entryStartOffset + seekOffset
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, entryLength - seekOffset)
        } else {
            entryLength - seekOffset
        }

        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT
        val ch = channel ?: return C.RESULT_END_OF_INPUT

        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val byteBuffer = ByteBuffer.wrap(buffer, offset, toRead)
        val readCount = ch.read(byteBuffer, currentPos)
        if (readCount <= 0) return C.RESULT_END_OF_INPUT

        currentPos += readCount
        bytesRemaining -= readCount
        bytesTransferred(readCount)
        return readCount
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        try {
            channel?.close()
            fis?.close()
            pfd?.close()
        } finally {
            channel = null
            fis = null
            pfd = null
            transferEnded()
        }
    }
}
