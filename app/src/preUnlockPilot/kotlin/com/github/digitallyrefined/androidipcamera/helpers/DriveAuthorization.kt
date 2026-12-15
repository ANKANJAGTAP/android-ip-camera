package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object DriveAuthorization {
    val supported = true

    data class Grant(val token: String?, val resolution: IntentSender?)

    private val request by lazy {
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.file")))
            .build()
    }

    suspend fun authorize(context: Context): Grant = suspendCancellableCoroutine { waiting ->
        Identity.getAuthorizationClient(context.applicationContext).authorize(request)
            .addOnSuccessListener { waiting.resume(Grant(it.accessToken, it.pendingIntent?.intentSender)) }
            .addOnFailureListener { waiting.resumeWithException(it) }
            .addOnCanceledListener { waiting.cancel() }
    }

    fun fromConsent(context: Context, result: Intent?): String? =
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result).accessToken

    fun clearToken(context: Context, token: String) {
        Identity.getAuthorizationClient(context.applicationContext)
            .clearToken(ClearTokenRequest.builder().setToken(token).build())
    }
}
