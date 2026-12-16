package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class Mp4IndexTest {
    @Test
    fun `finished clip has its index after the media data`() {
        assertTrue(check(box("ftyp", 16) + box("mdat", 4000) + box("moov", 300)))
    }

    @Test
    fun `index at the front is found too`() {
        assertTrue(check(box("ftyp", 16) + box("moov", 300) + box("free", 64) + box("mdat", 4000)))
    }

    @Test
    fun `large media box with a 64-bit size`() {
        assertTrue(check(box("ftyp", 16) + largeBox("mdat", 5000) + box("moov", 200)))
    }

    @Test
    fun `clip stopped mid-recording has no index`() {
        // MediaMuxer leaves the media box open-ended until the clip is closed.
        assertFalse(check(box("ftyp", 16) + box("mdat", 4000, declaredSize = 0)))
        assertFalse(check(box("ftyp", 16) + box("mdat", 4000, declaredSize = 9_000_000)))
        assertFalse(check(box("ftyp", 16) + box("free", 64) + box("mdat", 100)))
    }

    @Test
    fun `empty or tiny files are unfinished`() {
        assertFalse(check(ByteArray(0)))
        assertFalse(check(ByteArray(5)))
    }

    @Test
    fun `reads a real file and reports unreadable ones as unknown`() {
        val file = File.createTempFile("clip", ".mp4")
        try {
            file.writeBytes(box("ftyp", 16) + box("mdat", 100) + box("moov", 50))
            assertEquals(true, Mp4Index.isFinished(file))
        } finally {
            file.delete()
        }
        assertNull(Mp4Index.isFinished(File(file.parentFile, "missing-${System.nanoTime()}.mp4")))
    }

    private fun check(bytes: ByteArray) = Mp4Index.hasIndex(bytes.size.toLong()) { position, buffer ->
        System.arraycopy(bytes, position.toInt(), buffer, 0, buffer.size)
    }

    private fun box(type: String, size: Int, declaredSize: Int = size) = ByteArrayOutputStream().apply {
        write(int(declaredSize.toLong(), 4))
        write(type.toByteArray())
        write(ByteArray(size - 8))
    }.toByteArray()

    private fun largeBox(type: String, size: Int) = ByteArrayOutputStream().apply {
        write(int(1, 4))
        write(type.toByteArray())
        write(int(size.toLong(), 8))
        write(ByteArray(size - 16))
    }.toByteArray()

    private fun int(value: Long, bytes: Int) = ByteArray(bytes) { ((value shr (8 * (bytes - 1 - it))) and 0xFF).toByte() }
}
