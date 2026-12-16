package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CallAudioLevelTest {
    @Test
    fun `rms of silence and of a full-scale square wave`() {
        assertEquals(0, pcmRms(ByteArray(64), 64))
        assertEquals(32767, pcmRms(pcm(32767, -32767, 32767, -32767), 8))
    }

    @Test
    fun `rms ignores bytes past the given length`() {
        assertEquals(1000, pcmRms(pcm(1000, -1000, 30000), 4))
    }

    @Test
    fun `attenuation keeps the sign and only touches the given length`() {
        val bytes = pcm(8000, -8000, 8000)
        attenuatePcm(bytes, 4, 3)

        assertArrayEquals(pcm(1000, -1000, 8000), bytes)
    }

    private fun pcm(vararg samples: Int) = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { i, s ->
            bytes[2 * i] = s.toByte()
            bytes[2 * i + 1] = (s shr 8).toByte()
        }
    }
}
