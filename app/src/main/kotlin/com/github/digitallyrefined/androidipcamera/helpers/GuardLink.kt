package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * How two paired cameras talk over the home Wi-Fi: small UDP messages, each signed with a key only
 * the two cameras hold, so nobody else on the network can disarm them or fake a heartbeat.
 *
 * Pairing uses a 6-digit code shown on one camera and typed into the other: the code proves both
 * ends of a key exchange, and the resulting key carries the shared secrets across.
 */
internal object GuardLink {
    const val PORT = 4446
    private val random = SecureRandom()

    fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

    fun pairingCode(): String = (random.nextInt(900_000) + 100_000).toString()

    /** `mac\njson`, signed with the shared [key]. */
    fun sign(key: ByteArray, json: JSONObject): String {
        val text = json.toString()
        return Base64Url.encode(WebPush.hmac(key, text.toByteArray(Charsets.UTF_8))) + "\n" + text
    }

    /** The message if [packet] was signed with [key], else null. */
    fun verify(key: ByteArray, packet: String): JSONObject? {
        val split = packet.indexOf('\n')
        if (split <= 0) return null
        val mac = runCatching { Base64Url.decode(packet.substring(0, split)) }.getOrNull() ?: return null
        val text = packet.substring(split + 1)
        if (!MessageDigest.isEqual(mac, WebPush.hmac(key, text.toByteArray(Charsets.UTF_8)))) return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /** Proof that the sender knows the pairing [code], bound to the message [parts]. */
    fun pairProof(code: String, vararg parts: String): String =
        Base64Url.encode(WebPush.hmac(code.toByteArray(), parts.joinToString("|").toByteArray()))

    fun proofMatches(expected: String, code: String, vararg parts: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(), pairProof(code, *parts).toByteArray())

    /** Key for the pairing transfer, from the key exchange and the code both sides typed. */
    fun pairingKey(sharedSecret: ByteArray, code: String): ByteArray =
        WebPush.hmac(WebPush.hmac(code.toByteArray(), sharedSecret), "IP Camera Boot pairing".toByteArray() + byteArrayOf(1))

    fun seal(key: ByteArray, plain: ByteArray): String {
        val iv = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        }
        return Base64Url.encode(iv + cipher.doFinal(plain))
    }

    fun open(key: ByteArray, sealed: String): ByteArray? = runCatching {
        val bytes = Base64Url.decode(sealed)
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            doFinal(bytes, 12, bytes.size - 12)
        }
    }.getOrNull()
}
