package com.github.digitallyrefined.androidipcamera.activities

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.UserManager
import android.util.Log
import android.view.View
import android.view.WindowManager
import com.github.digitallyrefined.androidipcamera.PreUnlockCamera
import com.github.digitallyrefined.androidipcamera.StreamingService

/** A visible lock-screen activity that exposes no preview or configuration controls locally. */
class LockedBootActivity : Activity() {
    private var requestedStart = false

    /** Leaves the black window once someone unlocks, so the phone opens normally. */
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))
    }

    override fun onDestroy() {
        try { unregisterReceiver(unlockReceiver) } catch (_: IllegalArgumentException) {}
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || requestedStart) return
        requestedStart = true
        // Start the service while this window is visible even if the phone is already unlocked
        // (no PIN, or a fast unlock): MIUI and Android 14+ only give a foreground service camera
        // access when it starts from the foreground, and the plain boot path starts it from the
        // background.
        val unlocked = getSystemService(UserManager::class.java).isUserUnlocked
        try {
            startForegroundService(Intent(this, StreamingService::class.java).apply {
                action = StreamingService.ACTION_START_SERVER
            })
            PreUnlockCamera.markStarted()
            Log.i("PreUnlockCamera", "Requested server startup; device locked=" +
                getSystemService(KeyguardManager::class.java).isDeviceLocked + ", unlocked=" + unlocked)
        } catch (error: RuntimeException) {
            Log.w("PreUnlockCamera", "Camera service could not start over the lock screen", error)
            finish()
            return
        }
        // Nothing to cover once the phone is unlocked.
        if (unlocked) finish()
    }
}
