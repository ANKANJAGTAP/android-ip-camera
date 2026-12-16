package com.github.digitallyrefined.androidipcamera.helpers

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.Reader
import java.security.MessageDigest

/**
 * The viewer's microphone reaches the camera over one WebSocket for the whole talk or call,
 * instead of a new HTTPS request for every packet. Each request needed its own TLS handshake
 * (and, behind OpenTunnel, its own relay hop), and the speaker ran dry while it waited.
 *
 * Only what talk needs is supported: binary audio messages, a text "end" message, ping and close.
 * Frames are read from the request's byte-preserving ISO-8859-1 reader, the same way request
 * bodies are, so no bytes buffered after the headers are lost.
 */
internal object TalkSocket {
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    const val MAX_MESSAGE_BYTES = 64 * 1024
    const val END = "end"

    sealed interface Message {
        class Binary(val data: ByteArray) : Message
        class Text(val text: String) : Message
        object Close : Message
    }

    fun acceptKey(key: String): String =
        base64(MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray(Charsets.US_ASCII)))

    fun handshake(key: String): String =
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n"

    /**
     * Reads the next complete message from the viewer, answering pings on the way.
     * Returns null when the connection ends; throws on a frame no browser would send.
     */
    fun read(input: Reader, output: OutputStream): Message? {
        var opcode = -1
        val payload = ByteArrayOutputStream()
        while (true) {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) return null
            val final = first and 0x80 != 0
            val op = first and 0x0F
            if (first and 0x70 != 0) throw IOException("WebSocket extension bits are not supported")
            if (second and 0x80 == 0) throw IOException("Browser frames must be masked")
            val length = when (val short = second and 0x7F) {
                126 -> readNumber(input, 2)
                127 -> readNumber(input, 8)
                else -> short.toLong()
            }
            val control = op >= 0x8
            if (control && (!final || length > 125)) throw IOException("Invalid control frame")
            if (length > MAX_MESSAGE_BYTES - payload.size()) throw IOException("WebSocket message too large")
            val mask = readBytes(input, 4)
            val data = readBytes(input, length.toInt())
            for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (op) {
                0x8 -> {
                    // Echo the viewer's status code so its close completes cleanly.
                    runCatching { writeFrame(output, 0x8, data.copyOf(minOf(data.size, 2))) }
                    return Message.Close
                }
                0x9 -> {
                    writeFrame(output, 0xA, data)
                    continue
                }
                0xA -> continue
                0x0 -> if (opcode < 0) throw IOException("Unexpected continuation frame")
                0x1, 0x2 -> if (opcode >= 0) throw IOException("Interleaved WebSocket message") else opcode = op
                else -> throw IOException("Unknown WebSocket opcode $op")
            }
            payload.write(data)
            if (final) {
                val bytes = payload.toByteArray()
                return if (opcode == 0x1) Message.Text(String(bytes, Charsets.UTF_8)) else Message.Binary(bytes)
            }
        }
    }

    fun sendText(output: OutputStream, text: String) = writeFrame(output, 0x1, text.toByteArray(Charsets.UTF_8))

    fun writeFrame(output: OutputStream, opcode: Int, data: ByteArray) {
        val frame = ByteArrayOutputStream(data.size + 10)
        frame.write(0x80 or opcode)
        when {
            data.size < 126 -> frame.write(data.size)
            data.size <= 0xFFFF -> {
                frame.write(126)
                frame.write(data.size shr 8)
                frame.write(data.size and 0xFF)
            }
            else -> {
                frame.write(127)
                for (shift in 56 downTo 0 step 8) frame.write(((data.size.toLong() shr shift) and 0xFF).toInt())
            }
        }
        frame.write(data)
        synchronized(output) {
            output.write(frame.toByteArray())
            output.flush()
        }
    }

    private fun readNumber(input: Reader, bytes: Int): Long {
        var value = 0L
        repeat(bytes) {
            val next = input.read()
            if (next < 0) throw IOException("WebSocket frame ended early")
            value = (value shl 8) or next.toLong()
        }
        if (value < 0) throw IOException("WebSocket message too large")
        return value
    }

    private fun readBytes(input: Reader, count: Int): ByteArray {
        val bytes = ByteArray(count)
        val chars = CharArray(minOf(count, 8192).coerceAtLeast(1))
        var offset = 0
        while (offset < count) {
            val read = input.read(chars, 0, minOf(chars.size, count - offset))
            if (read <= 0) throw IOException("WebSocket frame ended early")
            for (i in 0 until read) bytes[offset + i] = chars[i].code.toByte()
            offset += read
        }
        return bytes
    }

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** java.util.Base64 needs API 26; this app still supports API 24. */
    private fun base64(bytes: ByteArray): String = buildString {
        for (i in bytes.indices step 3) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            append(ALPHABET[b0 shr 2])
            append(ALPHABET[((b0 and 3) shl 4) or (b1 shr 4)])
            append(if (i + 1 < bytes.size) ALPHABET[((b1 and 15) shl 2) or (b2 shr 6)] else '=')
            append(if (i + 2 < bytes.size) ALPHABET[b2 and 63] else '=')
        }
    }
}
