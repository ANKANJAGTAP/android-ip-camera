package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class MovementDetectorTest {
    private val g = 9.81f

    /** Samples at 5 Hz for [seconds]; returns how many times movement was reported. */
    private fun MovementDetector.feed(start: Long, seconds: Double, sample: (Long) -> FloatArray): Pair<Long, Int> {
        var t = start
        var hits = 0
        repeat((seconds * 5).toInt()) {
            t += 200
            val (x, y, z) = sample(t).let { Triple(it[0], it[1], it[2]) }
            if (update(t, x, y, z)) hits++
        }
        return t to hits
    }

    private fun tilted(degrees: Double) = floatArrayOf(0f, (g * sin(Math.toRadians(degrees))).toFloat(), (g * cos(Math.toRadians(degrees))).toFloat())

    @Test
    fun `a still phone with sensor noise never alarms`() {
        val detector = MovementDetector()
        var n = 0
        val (_, hits) = detector.feed(0, 600.0) { n++; floatArrayOf(0.05f * (n % 3 - 1), 0.04f * (n % 2), g + 0.05f * (n % 5 - 2)) }
        assertEquals(0, hits)
    }

    @Test
    fun `a single knock does not alarm`() {
        val detector = MovementDetector()
        val (t, _) = detector.feed(0, 5.0) { tilted(0.0) }
        val (t2, knock) = detector.feed(t, 0.2) { floatArrayOf(4f, 3f, g + 5f) }
        val (_, after) = detector.feed(t2, 10.0) { tilted(0.0) }
        assertEquals(0, knock + after)
    }

    @Test
    fun `lifting and tilting alarms once until settled`() {
        val detector = MovementDetector()
        val (t, _) = detector.feed(0, 5.0) { tilted(0.0) }
        val (t2, hits) = detector.feed(t, 5.0) { tilted(35.0) }
        assertEquals(1, hits)
        assertTrue(detector.lastTilt > 30)
        detector.settle()
        val (_, later) = detector.feed(t2, 10.0) { tilted(35.0) }
        assertEquals(0, later)
    }

    @Test
    fun `a brief tilt shorter than a second does not alarm`() {
        val detector = MovementDetector()
        val (t, _) = detector.feed(0, 5.0) { tilted(0.0) }
        val (t2, brief) = detector.feed(t, 0.6) { tilted(20.0) }
        val (_, after) = detector.feed(t2, 5.0) { tilted(0.0) }
        assertEquals(0, brief + after)
    }

    @Test
    fun `repeated shaking alarms`() {
        val detector = MovementDetector()
        val (t, _) = detector.feed(0, 5.0) { tilted(0.0) }
        var flip = false
        val (_, hits) = detector.feed(t, 1.4) { flip = !flip; if (flip) floatArrayOf(6f, 0f, g) else floatArrayOf(-6f, 0f, g) }
        assertEquals(1, hits)
        assertFalse(hits > 1)
    }
}
