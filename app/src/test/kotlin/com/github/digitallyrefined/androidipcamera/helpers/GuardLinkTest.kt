package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardLinkTest {
    @Test
    fun `signed messages verify only with the same key and unchanged`() {
        val key = GuardLink.randomBytes(32)
        val packet = GuardLink.sign(key, JSONObject().put("t", "hb").put("armed", true))
        assertEquals(true, GuardLink.verify(key, packet)?.getBoolean("armed"))
        assertNull(GuardLink.verify(GuardLink.randomBytes(32), packet))
        assertNull(GuardLink.verify(key, packet.replace("true", "false")))
        assertNull(GuardLink.verify(key, "garbage"))
    }

    @Test
    fun `pairing proofs depend on the code and every part`() {
        val proof = GuardLink.pairProof("123456", "pair1", "camera-a", "pub")
        assertTrue(GuardLink.proofMatches(proof, "123456", "pair1", "camera-a", "pub"))
        assertFalse(GuardLink.proofMatches(proof, "123457", "pair1", "camera-a", "pub"))
        assertFalse(GuardLink.proofMatches(proof, "123456", "pair1", "camera-b", "pub"))
    }

    @Test
    fun `both cameras derive the same pairing key and can pass secrets`() {
        val a = WebPush.generateKeys()
        val b = WebPush.generateKeys()
        val keyA = GuardLink.pairingKey(WebPush.ecdh(a.privateKey, b.publicKey), "654321")
        val keyB = GuardLink.pairingKey(WebPush.ecdh(b.privateKey, a.publicKey), "654321")
        assertArrayEquals(keyA, keyB)
        val sealed = GuardLink.seal(keyA, "secret bundle".toByteArray())
        assertEquals("secret bundle", String(GuardLink.open(keyB, sealed)!!))
        assertNull(GuardLink.open(GuardLink.pairingKey(WebPush.ecdh(b.privateKey, a.publicKey), "000000"), sealed))
    }

    @Test
    fun `codes are six digits`() {
        repeat(200) { assertTrue(GuardLink.pairingCode().matches(Regex("[1-9][0-9]{5}"))) }
    }
}
