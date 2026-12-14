package com.github.digitallyrefined.androidipcamera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.activities.LockedBootActivity
import com.github.digitallyrefined.androidipcamera.helpers.AutoNightMode
import com.github.digitallyrefined.androidipcamera.helpers.MotionMonitor
import com.github.digitallyrefined.androidipcamera.helpers.NightMode
import com.github.digitallyrefined.androidipcamera.helpers.TlsHelper
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelConfig

/** The side-by-side pilot uses a single, private storage area across the first unlock. */
internal object PreUnlockCamera {
    private const val TAG = "PreUnlockCamera"

    @Volatile
    var startedThisBoot = false
        private set

    fun storage(context: Context): Context =
        if (BuildConfig.PRE_UNLOCK_PILOT && !context.isDeviceProtectedStorage) {
            context.createDeviceProtectedStorageContext()
        } else {
            context
        }

    /**
     * One-time defaults for the boot camera, which runs next to the official app: its own port
     * (the official app keeps 4444), start on boot, and continuous recording so clips resume
     * after a reboot without anyone unlocking. Version 1 was the localhost-only test copy; its
     * listen address and disabled tunnel are reset to the app's normal defaults.
     */
    fun initializeDefaults(context: Context) {
        if (!BuildConfig.PRE_UNLOCK_PILOT) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(storage(context))
        if (prefs.getBoolean(DEFAULTS_KEY, false)) return
        val editor = prefs.edit()
        if (!prefs.contains("server_port")) editor.putString("server_port", "4445")
        if (!prefs.contains("start_on_boot")) editor.putBoolean("start_on_boot", true)
        if (prefs.getString("listen_interface", null) == "127.0.0.1") editor.remove("listen_interface")
        if (!prefs.contains(AutoNightMode.PREF_MODE) && AutoNightMode.hasLightSensor(context)) {
            editor.putString(AutoNightMode.PREF_MODE, AutoNightMode.MODE_LUX)
                .putString(NightMode.PREF_TORCH_MODE, NightMode.TORCH_MODE_ALWAYS)
        }
        editor.remove(OpenTunnelConfig.PREF_ENABLED)
            .putString(MotionMonitor.PREF_MODE, MotionMonitor.MODE_CONTINUOUS)
            .remove("pre_unlock_pilot_defaults")
            .putBoolean(DEFAULTS_KEY, true)
            .apply()
    }

    private const val DEFAULTS_KEY = "boot_camera_defaults_v2"

    fun startAtLockedBoot(context: Context) {
        // showWhenLocked needs API 27. Newer releases that refuse the launch simply fall back
        // to the normal start after the first unlock.
        if (!BuildConfig.PRE_UNLOCK_PILOT || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        AppRunState.markStopped(context)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean("start_on_boot", false)) return
        val permissions = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (permissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
            Log.w(TAG, "Locked boot requires camera and microphone permission")
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "Locked boot requires display-over-other-apps permission")
            return
        }
        try {
            if (!TlsHelper.isEnabled(context) || !OpenTunnelConfig.hasRequiredCredentials(context)) {
                Log.w(TAG, "Locked boot requires TLS and a configured camera login")
                return
            }
            context.startActivity(
                Intent(context, LockedBootActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (error: Exception) {
            Log.w(TAG, "Unable to launch camera over the lock screen", error)
        }
    }

    fun markStarted() {
        startedThisBoot = true
    }
}
