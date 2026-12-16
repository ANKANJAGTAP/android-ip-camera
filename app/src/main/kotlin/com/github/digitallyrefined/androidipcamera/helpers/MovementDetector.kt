package com.github.digitallyrefined.androidipcamera.helpers

import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Notices the camera phone being picked up, tilted or carried, from its accelerometer. A camera on
 * a wall or shelf does not move; a thief always tilts or shakes it. Short knocks (a door slamming,
 * a footstep, a passing truck) are ignored: a tilt has to last [holdMs], and shaking has to repeat
 * [shakeCount] times within [shakeWindowMs].
 *
 * A power cut never moves the phone, so this is the one theft signal that stays reliable when the
 * mains and the Wi-Fi are both gone.
 */
internal class MovementDetector(
    private val tiltDegrees: Double = 10.0,
    private val holdMs: Long = 1_000,
    private val shakeMs2: Double = 3.0,
    private val shakeCount: Int = 3,
    private val shakeWindowMs: Long = 1_500,
) {
    private var fast: DoubleArray? = null
    private var rest: DoubleArray? = null
    private var tiltSince = 0L
    private val shakes = ArrayDeque<Long>()
    private var triggered = false

    /** Degrees between the current orientation and the resting one; for status and tests. */
    var lastTilt = 0.0
        private set

    /** Feeds one accelerometer sample (m/s²). True once per movement, until [settle] is called. */
    fun update(timeMs: Long, x: Float, y: Float, z: Float): Boolean {
        val sample = doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble())
        val smooth = fast?.let { previous -> DoubleArray(3) { previous[it] + 0.35 * (sample[it] - previous[it]) } } ?: sample
        fast = smooth
        val resting = rest ?: smooth.copyOf().also { rest = it }

        val jolt = magnitude(DoubleArray(3) { sample[it] - smooth[it] })
        lastTilt = angle(smooth, resting)

        var moved = false
        if (jolt > shakeMs2) {
            shakes.addLast(timeMs)
            while (shakes.isNotEmpty() && timeMs - shakes.first() > shakeWindowMs) shakes.removeFirst()
            if (shakes.size >= shakeCount) moved = true
        }
        if (lastTilt > tiltDegrees) {
            if (tiltSince == 0L) tiltSince = timeMs
            if (timeMs - tiltSince >= holdMs) moved = true
        } else {
            tiltSince = 0L
            // Follow slow drift (temperature, a settling mount) only while the phone is still.
            if (lastTilt < 2.0 && jolt < 0.5) {
                for (i in 0..2) resting[i] += 0.02 * (smooth[i] - resting[i])
            }
        }
        if (!moved || triggered) return false
        triggered = true
        return true
    }

    /** Accepts the current orientation as the resting position (on arming, or after an alarm). */
    fun settle() {
        rest = fast?.copyOf()
        tiltSince = 0L
        shakes.clear()
        triggered = false
        lastTilt = 0.0
    }

    private fun magnitude(v: DoubleArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun angle(a: DoubleArray, b: DoubleArray): Double {
        val lengths = magnitude(a) * magnitude(b)
        if (lengths < 1e-6) return 0.0
        val cos = ((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / lengths).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cos))
    }
}
