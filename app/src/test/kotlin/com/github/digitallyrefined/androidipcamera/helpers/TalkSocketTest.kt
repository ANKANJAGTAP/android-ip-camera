package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader

class TalkSocketTest {
    @Test
    fun `accept key matches RFC 6455 example`() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", TalkSocket.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
        assertTrue(TalkSocket.handshake("dGhlIHNhbXBsZSBub25jZQ==").startsWith("HTTP/1.1 101 Switching Protocols\r\n"))
    }

    @Test
    fun `reads a masked binary message with an extended length`() {
        val pcm = ByteArray(300) { (it * 7).toByte() }
        val message = read(clientFrame(0x2, pcm))

        assertArrayEquals(pcm, (message as TalkSocket.Message.Binary).data)
    }

    @Test
    fun `joins a fragmented message`() {
        val first = ByteArray(10) { 1 }
        val rest = ByteArray(6) { 2 }
        val message = read(clientFrame(0x2, first, final = false) + clientFrame(0x0, rest))

        assertArrayEquals(first + rest, (message as TalkSocket.Message.Binary).data)
    }

    @Test
    fun `answers a ping and returns the next message`() {
        val output = ByteArrayOutputStream()
        val message = read(clientFrame(0x9, byteArrayOf(4, 2)) + clientFrame(0x1, "end".toByteArray()), output)

        assertEquals(TalkSocket.END, (message as TalkSocket.Message.Text).text)
        assertArrayEquals(byteArrayOf(0x8A.toByte(), 2, 4, 2), output.toByteArray())
    }

    @Test
    fun `close is echoed`() {
        val output = ByteArrayOutputStream()

        assertEquals(TalkSocket.Message.Close, read(clientFrame(0x8, byteArrayOf(0x03, 0xE8.toByte(), 0x41)), output))
        assertArrayEquals(byteArrayOf(0x88.toByte(), 2, 0x03, 0xE8.toByte()), output.toByteArray())
    }

    @Test
    fun `end of stream returns null`() {
        assertNull(read(ByteArray(0)))
    }

    @Test(expected = IOException::class)
    fun `refuses unmasked frames`() {
        read(byteArrayOf(0x82.toByte(), 2, 0, 0))
    }

    @Test(expected = IOException::class)
    fun `refuses oversized messages`() {
        read(clientFrame(0x2, ByteArray(TalkSocket.MAX_MESSAGE_BYTES + 1)))
    }

    @Test(expected = IOException::class)
    fun `refuses a frame that ends early`() {
        read(clientFrame(0x2, ByteArray(40)).copyOf(20))
    }

    @Test
    fun `writes server frames unmasked with the right length form`() {
        val output = ByteArrayOutputStream()
        TalkSocket.sendText(output, "x".repeat(200))
        val bytes = output.toByteArray()

        assertEquals(0x81, bytes[0].toInt() and 0xFF)
        assertEquals(126, bytes[1].toInt() and 0xFF)
        assertEquals(200, ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF))
        assertEquals(204, bytes.size)
    }

    private fun read(bytes: ByteArray, output: ByteArrayOutputStream = ByteArrayOutputStream()) =
        TalkSocket.read(BufferedReader(InputStreamReader(ByteArrayInputStream(bytes), Charsets.ISO_8859_1)), output)

    private fun clientFrame(opcode: Int, payload: ByteArray, final: Boolean = true): ByteArray {
        val frame = ByteArrayOutputStream()
        frame.write((if (final) 0x80 else 0) or opcode)
        when {
            payload.size < 126 -> frame.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                frame.write(0x80 or 126)
                frame.write(payload.size shr 8)
                frame.write(payload.size and 0xFF)
            }
            else -> {
                frame.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) frame.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
            }
        }
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        frame.write(mask)
        frame.write(ByteArray(payload.size) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() })
        return frame.toByteArray()
    }
}
