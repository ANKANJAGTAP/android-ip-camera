package com.github.digitallyrefined.androidipcamera.helpers

import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sends notifications to the Camera Viewer app on phones and computers: Web Push (RFC 8030) with
 * end-to-end message encryption (RFC 8291) and a signed sender identity (VAPID, RFC 8292). The
 * browser's push service (Google, Apple, Mozilla) only relays the encrypted message.
 */
internal object WebPush {
    class Keys(val privateKey: ECPrivateKey, val publicKey: ECPublicKey) {
        val publicRaw: ByteArray get() = encodePoint(publicKey)
    }

    private val random = SecureRandom()
    private val params: ECParameterSpec by lazy {
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public.let { (it as ECPublicKey).params }
    }

    fun generateKeys(): Keys {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        return Keys(pair.private as ECPrivateKey, pair.public as ECPublicKey)
    }

    fun keysFromPkcs8(pkcs8: ByteArray, publicRaw: ByteArray): Keys =
        Keys(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as ECPrivateKey, publicFromRaw(publicRaw))

    fun privateFromScalar(d: ByteArray): ECPrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, d), params)) as ECPrivateKey

    fun publicFromRaw(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0] == 4.toByte()) { "Expected an uncompressed P-256 point" }
        val point = ECPoint(BigInteger(1, raw.copyOfRange(1, 33)), BigInteger(1, raw.copyOfRange(33, 65)))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
    }

    fun encodePoint(key: ECPublicKey): ByteArray = byteArrayOf(4) + unsigned32(key.w.affineX) + unsigned32(key.w.affineY)

    fun ecdh(privateKey: ECPrivateKey, publicKey: ECPublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(publicKey, true)
            generateSecret()
        }

    /** The aes128gcm request body carrying [payload] to the browser key [uaPublic] with [authSecret]. */
    fun encrypt(
        payload: ByteArray,
        uaPublic: ByteArray,
        authSecret: ByteArray,
        sender: Keys = generateKeys(),
        salt: ByteArray = ByteArray(16).also(random::nextBytes),
    ): ByteArray {
        val asPublic = sender.publicRaw
        val shared = ecdh(sender.privateKey, publicFromRaw(uaPublic))
        val keyInfo = "WebPush: info".toByteArray() + 0 + uaPublic + asPublic
        val ikm = hmac(hmac(authSecret, shared), keyInfo + 1).copyOf(32)
        val prk = hmac(salt, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm".toByteArray() + 0 + 1).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce".toByteArray() + 0 + 1).copyOf(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
        }
        val body = cipher.doFinal(payload + 2) // a single, last record
        val header = salt + byteArrayOf(0, 0, 0x10, 0) + byteArrayOf(asPublic.size.toByte()) + asPublic
        return header + body
    }

    /** `Authorization` header value proving which server sent the push (RFC 8292). */
    fun vapidAuthorization(endpoint: String, keys: Keys, subject: String, expiresAtSeconds: Long): String {
        val url = URL(endpoint)
        val audience = url.protocol + "://" + url.host + (if (url.port > 0) ":" + url.port else "")
        val header = b64url("""{"typ":"JWT","alg":"ES256"}""".toByteArray())
        val claims = b64url("""{"aud":"$audience","exp":$expiresAtSeconds,"sub":"$subject"}""".toByteArray())
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keys.privateKey)
            update("$header.$claims".toByteArray())
        }
        val token = "$header.$claims.${b64url(derToRaw(signer.sign()))}"
        return "vapid t=$token, k=${b64url(keys.publicRaw)}"
    }

    data class Result(val status: Int) {
        /** The subscription no longer exists or belongs to another key: forget it. */
        val gone: Boolean get() = status == 404 || status == 410 || status == 403
        val delivered: Boolean get() = status in 200..299
    }

    /** POSTs one encrypted message; [ttlSeconds] keeps it queued while the phone is offline. */
    fun send(
        endpoint: String,
        uaPublic: ByteArray,
        authSecret: ByteArray,
        payload: ByteArray,
        keys: Keys,
        subject: String,
        ttlSeconds: Int,
        urgent: Boolean,
        topic: String? = null,
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): Result {
        val body = encrypt(payload, uaPublic, authSecret)
        val connection = open(URL(endpoint))
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("TTL", ttlSeconds.toString())
            connection.setRequestProperty("Urgency", if (urgent) "high" else "normal")
            if (topic != null) connection.setRequestProperty("Topic", topic)
            connection.setRequestProperty("Content-Encoding", "aes128gcm")
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty(
                "Authorization",
                vapidAuthorization(endpoint, keys, subject, System.currentTimeMillis() / 1000 + 12 * 3600),
            )
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            return Result(connection.responseCode)
        } finally {
            connection.disconnect()
        }
    }

    fun b64url(bytes: ByteArray): String = Base64Url.encode(bytes)

    fun unb64url(text: String): ByteArray = Base64Url.decode(text)

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    private operator fun ByteArray.plus(value: Int): ByteArray = this + byteArrayOf(value.toByte())

    private fun unsigned32(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return when {
            bytes.size == 32 -> bytes
            bytes.size > 32 -> bytes.copyOfRange(bytes.size - 32, bytes.size)
            else -> ByteArray(32 - bytes.size) + bytes
        }
    }

    /** JWS wants the raw 64-byte r||s signature; Java produces DER. */
    internal fun derToRaw(der: ByteArray): ByteArray {
        var offset = 2
        if (der[1].toInt() and 0x80 != 0) offset += der[1].toInt() and 0x7F
        val rLength = der[offset + 1].toInt()
        val r = BigInteger(1, der.copyOfRange(offset + 2, offset + 2 + rLength))
        offset += 2 + rLength
        val sLength = der[offset + 1].toInt()
        val s = BigInteger(1, der.copyOfRange(offset + 2, offset + 2 + sLength))
        return unsigned32(r) + unsigned32(s)
    }
}
