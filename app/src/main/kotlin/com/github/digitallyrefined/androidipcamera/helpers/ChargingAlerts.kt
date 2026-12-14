package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import org.json.JSONObject

/** Records charger transitions on the camera so an open dashboard is not required to notice them. */
internal class ChargingAlerts(context: Context) {
    private val context = context
    private val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val transition = ChargingTransition(prefs.getInt(POWER_STATE, UNKNOWN).let(::decode))

    fun poll() {
        val reading = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return
        val plugged = reading.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1).takeIf { it >= 0 } ?: return
        val changed = transition.observe(plugged != 0, SystemClock.elapsedRealtime()) ?: return
        val eventAt = if (prefs.contains(POWER_STATE)) System.currentTimeMillis() else 0L
        prefs.edit().putInt(POWER_STATE, if (changed) CONNECTED else DISCONNECTED)
            .putLong(CHANGED_AT, eventAt).apply()
    }

    companion object {
        private const val PREFERENCES = "camera_charging_alerts"
        private const val POWER_STATE = "power_state"
        private const val CHANGED_AT = "changed_at"
        private const val UNKNOWN = -1
        private const val DISCONNECTED = 0
        private const val CONNECTED = 1
        const val LOW_BATTERY_PERCENT = 20

        private fun decode(value: Int): Boolean? = when (value) {
            CONNECTED -> true
            DISCONNECTED -> false
            else -> null
        }

        fun status(context: Context): JSONObject {
            val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            return JSONObject().apply {
                put("connected", decode(prefs.getInt(POWER_STATE, UNKNOWN)) ?: JSONObject.NULL)
                put("changedAt", prefs.getLong(CHANGED_AT, 0))
                put("lowBatteryPercent", LOW_BATTERY_PERCENT)
            }
        }
    }
}

/** A loose plug may bounce before it is seated. The initial state is published immediately. */
internal class ChargingTransition(private var stable: Boolean?) {
    private var candidate: Boolean? = null
    private var candidateSince = 0L

    fun observe(connected: Boolean, now: Long): Boolean? {
        if (stable == null) {
            stable = connected
            return connected
        }
        if (stable == connected) {
            candidate = null
            return null
        }
        if (candidate != connected) {
            candidate = connected
            candidateSince = now
            return null
        }
        if (now - candidateSince < 8_000L) return null
        stable = connected
        candidate = null
        return connected
    }
}
