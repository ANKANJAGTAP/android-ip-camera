package com.github.digitallyrefined.androidipcamera.helpers

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Tells a finished MP4 from one the recorder never closed. MediaMuxer writes the index (`moov`)
 * only when a clip ends normally; when the app is stopped mid-clip (an update, a crash, a power
 * cut) the file keeps its video data but no player can open it.
 */
internal object Mp4Index {
    /** True when [file] has a complete top-level `moov` box, false when it has none, null if unreadable. */
    fun isFinished(file: File): Boolean? = try {
        RandomAccessFile(file, "r").use { raf ->
            hasIndex(raf.length()) { position, buffer ->
                raf.seek(position)
                raf.readFully(buffer)
            }
        }
    } catch (_: IOException) {
        null
    }

    /** Walks the top-level boxes of a file of [length] bytes; [read] fills a buffer from a position. */
    fun hasIndex(length: Long, read: (Long, ByteArray) -> Unit): Boolean {
        val header = ByteArray(8)
        var position = 0L
        while (position + 8 <= length) {
            read(position, header)
            var size = uint(header, 0, 4)
            val type = String(header, 4, 4, Charsets.US_ASCII)
            var headerSize = 8L
            if (size == 1L) {
                if (position + 16 > length) return false
                read(position + 8, header)
                size = uint(header, 0, 8)
                headerSize = 16L
            }
            // A size of 0 means "runs to the end of the file": the box was never closed.
            if (size < headerSize || position + size > length) return false
            if (type == "moov") return true
            position += size
        }
        return false
    }

    private fun uint(bytes: ByteArray, offset: Int, count: Int): Long {
        var value = 0L
        for (i in offset until offset + count) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        return value
    }
}
