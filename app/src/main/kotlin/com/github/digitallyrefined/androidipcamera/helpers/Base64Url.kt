package com.github.digitallyrefined.androidipcamera.helpers

/** URL-safe Base64 without padding (java.util.Base64 needs API 26; this app supports API 24). */
internal object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encode(bytes: ByteArray): String = buildString((bytes.size + 2) / 3 * 4) {
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            append(ALPHABET[b0 shr 2])
            append(ALPHABET[((b0 and 3) shl 4) or (b1 shr 4)])
            if (i + 1 < bytes.size) append(ALPHABET[((b1 and 15) shl 2) or (b2 shr 6)])
            if (i + 2 < bytes.size) append(ALPHABET[b2 and 63])
            i += 3
        }
    }

    /** Accepts both URL-safe and standard alphabets, with or without padding. */
    fun decode(text: String): ByteArray {
        val clean = text.trim().trimEnd('=').replace('+', '-').replace('/', '_')
        val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (c in clean) {
            val value = ALPHABET.indexOf(c)
            require(value >= 0) { "Invalid Base64 character" }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
