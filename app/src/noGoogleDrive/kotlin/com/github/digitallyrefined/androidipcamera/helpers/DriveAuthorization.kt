package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.Intent
import android.content.IntentSender

@Suppress("UNUSED_PARAMETER")
internal object DriveAuthorization {
    val supported = false

    data class Grant(val token: String?, val resolution: IntentSender?)

    suspend fun authorize(context: Context): Grant = Grant(null, null)
    fun fromConsent(context: Context, result: Intent?): String? = null
    fun clearToken(context: Context, token: String) = Unit
}
