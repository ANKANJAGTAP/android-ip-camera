package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayoutCushionTest {
    private val packet = 1920 // 120 ms at 16 kHz

    @Test
    fun `first packet starts behind a short silence`() {
        val cushion = PlayoutCushion(16000)

        assertEquals(1600, cushion.plan(playedFrames = 0, packetFrames = packet))
        assertEquals(0, cushion.underruns)
    }

    @Test
    fun `packets that arrive in time play straight on`() {
        val cushion = PlayoutCushion(16000)
        cushion.wrote(cushion.plan(0, packet) + packet)

        assertEquals(0, cushion.plan(playedFrames = 2000, packetFrames = packet))
    }

    @Test
    fun `a dry speaker counts a gap and grows the cushion up to its limit`() {
        val cushion = PlayoutCushion(16000)
        cushion.wrote(cushion.plan(0, packet) + packet)

        assertEquals(2240, cushion.plan(playedFrames = cushion.framesWritten, packetFrames = packet))
        assertEquals(1, cushion.underruns)
        repeat(10) {
            val silence = cushion.plan(cushion.framesWritten, packet)
            cushion.wrote(silence + packet)
        }
        assertEquals(320, cushion.currentCushionMs)
    }

    @Test
    fun `audio is skipped rather than queued far behind`() {
        val cushion = PlayoutCushion(16000)
        cushion.wrote(cushion.plan(0, packet) + packet)
        repeat(4) { cushion.wrote(cushion.plan(0, packet) + packet) }

        assertEquals(-1, cushion.plan(playedFrames = 0, packetFrames = packet))
        assertEquals(1, cushion.skippedPackets)
        assertEquals(0L, cushion.queued(playedFrames = cushion.framesWritten + 50))
    }

    @Test
    fun `summary reports what the viewer sent`() {
        val cushion = PlayoutCushion(16000)
        cushion.wrote(cushion.plan(0, packet) + packet)

        assertEquals("120 ms received, 0 gaps, 0 packets skipped, cushion 100 ms", cushion.summary())
    }
}
