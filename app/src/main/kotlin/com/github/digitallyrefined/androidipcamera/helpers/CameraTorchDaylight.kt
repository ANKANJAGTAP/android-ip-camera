package com.github.digitallyrefined.androidipcamera.helpers

/** A lit scene can only be checked briefly. Require two separate unlit checks before turning off. */
internal class CameraTorchDaylight {
    private var nextCheckAt: Long? = null
    private var firstBright = false

    fun isDue(now: Long): Boolean {
        val next = nextCheckAt
        if (next == null) {
            nextCheckAt = now + DARK_RECHECK_MS
            return false
        }
        return now >= next
    }

    fun finish(now: Long, bright: Boolean): Boolean {
        if (firstBright && bright) {
            reset()
            return true
        }
        firstBright = bright
        nextCheckAt = now + if (bright) BRIGHT_CONFIRM_MS else DARK_RECHECK_MS
        return false
    }

    fun reset() {
        nextCheckAt = null
        firstBright = false
    }

    private companion object {
        const val DARK_RECHECK_MS = 2 * 60_000L
        const val BRIGHT_CONFIRM_MS = 15_000L
    }
}
