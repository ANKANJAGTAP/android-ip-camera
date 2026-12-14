package com.github.digitallyrefined.androidipcamera.helpers

/** Dead band and settle time keep brief shadows or headlights from toggling the torch. */
internal class AmbientLightTransition {
    private var pending: Boolean? = null
    private var since = 0L

    fun observe(lux: Float, threshold: Int, dark: Boolean?, now: Long): Boolean? {
        val next = when {
            threshold == 0 -> false
            lux < threshold -> true
            lux >= daylightThreshold(threshold) -> false
            else -> dark ?: false
        }
        if (next == dark) {
            pending = null
            return dark
        }
        if (threshold == 0) return false
        if (pending != next) {
            pending = next
            since = now
        }
        val settleMs = if (next) 5_000L else 10_000L
        return if (now - since >= settleMs) next else dark
    }

    companion object {
        fun daylightThreshold(threshold: Int): Int = maxOf(threshold * 2, threshold + 2)
    }
}
