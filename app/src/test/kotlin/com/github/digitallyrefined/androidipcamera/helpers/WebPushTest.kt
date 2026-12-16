package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.Signature
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class WebPushTest {
    private fun b(s: String) = Base64Url.decode(s)

    // RFC 8291, Appendix A.
    private val plaintext = "When I grow up, I want to be a watermelon"
    private val asPrivate = "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"
    private val asPublic = "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"
    private val uaPrivate = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"
    private val uaPublic = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    private val authSecret = "BTBZMqHH6r4Tts7J_aSIgg"
    private val salt = "DGv6ra1nlYgDCS1FRnbzlw"
    private val expected = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"

    @Test
    fun `base64url round trips`() {
        for (size in 0..70) {
            val bytes = ByteArray(size) { (it * 37 + 11).toByte() }
            assertArrayEquals(bytes, Base64Url.decode(Base64Url.encode(bytes)))
        }
        assertEquals("_-8", Base64Url.encode(byteArrayOf(0xFF.toByte(), 0xEF.toByte())))
    }

    @Test
    fun `encrypts the RFC 8291 example byte for byte`() {
        val sender = WebPush.Keys(WebPush.privateFromScalar(b(asPrivate)), WebPush.publicFromRaw(b(asPublic)))
        val body = WebPush.encrypt(plaintext.toByteArray(), b(uaPublic), b(authSecret), sender, b(salt))
        assertEquals(expected, Base64Url.encode(body))
    }

    @Test
    fun `the browser side can decrypt what we send`() {
        val browser = WebPush.generateKeys()
        val auth = ByteArray(16) { it.toByte() }
        val body = WebPush.encrypt("hello camera".toByteArray(), browser.publicRaw, auth)
        // Decrypt as RFC 8291 section 3.4 describes, from the browser's keys.
        val salt = body.copyOfRange(0, 16)
        val idLength = body[20].toInt()
        val senderPublic = body.copyOfRange(21, 21 + idLength)
        val shared = WebPush.ecdh(browser.privateKey, WebPush.publicFromRaw(senderPublic))
        val keyInfo = "WebPush: info".toByteArray() + byteArrayOf(0) + browser.publicRaw + senderPublic
        val ikm = WebPush.hmac(WebPush.hmac(auth, shared), keyInfo + byteArrayOf(1)).copyOf(32)
        val prk = WebPush.hmac(salt, ikm)
        val cek = WebPush.hmac(prk, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0, 1)).copyOf(16)
        val nonce = WebPush.hmac(prk, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0, 1)).copyOf(12)
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
            doFinal(body.copyOfRange(21 + idLength, body.size))
        }
        assertEquals("hello camera", String(plain, 0, plain.size - 1))
        assertEquals(2, plain.last().toInt())
        assertEquals(4096, BigInteger(1, body.copyOfRange(16, 20)).toInt())
    }

    @Test
    fun `VAPID token is a valid ES256 JWT for the push service origin`() {
        val keys = WebPush.generateKeys()
        val header = WebPush.vapidAuthorization("https://fcm.googleapis.com/fcm/send/abc", keys, "https://example.org", 1_900_000_000)
        assertTrue(header.startsWith("vapid t="))
        val token = header.removePrefix("vapid t=").substringBefore(", k=")
        assertEquals(Base64Url.encode(keys.publicRaw), header.substringAfter(", k="))
        val (h, c, s) = token.split('.')
        assertEquals("""{"aud":"https://fcm.googleapis.com","exp":1900000000,"sub":"https://example.org"}""", String(Base64Url.decode(c)))
        val raw = Base64Url.decode(s)
        assertEquals(64, raw.size)
        val der = rawToDer(raw)
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(keys.publicKey)
            update("$h.$c".toByteArray())
            verify(der)
        }
        assertTrue(ok)
    }

    private fun rawToDer(raw: ByteArray): ByteArray {
        fun int(part: ByteArray): ByteArray {
            val v = BigInteger(1, part).toByteArray()
            return byteArrayOf(2, v.size.toByte()) + v
        }
        val body = int(raw.copyOfRange(0, 32)) + int(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}
