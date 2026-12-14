package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest

/** Stores only token digests and a credential proof. A remembered login can only mint a short viewer session. */
internal class ViewerRememberedLogins(context: Context) {
    private val entries = context.getSharedPreferences("viewer_remembered_logins", Context.MODE_PRIVATE)

    @Synchronized
    fun create(viewer: String, viewOnly: Boolean, credentials: String): String? {
        val now = System.currentTimeMillis()
        val valid = entries.all.map { (key, raw) -> key to decode(raw as? String) }
        val editor = entries.edit()
        valid.filter { (_, data) -> !current(data, now) }.forEach { (key, _) -> editor.remove(key) }
        valid.filter { (_, data) -> current(data, now) }
            .sortedByDescending { (_, data) -> data!!.optLong("at") }
            .drop(31)
            .forEach { (key, _) -> editor.remove(key) }
        val token = newViewerToken()
        val value = JSONObject().put("viewer", viewer).put("viewOnly", viewOnly).put("at", now)
            .put("proof", digest("$token:$credentials"))
        return if (editor.putString(digest(token), value.toString()).commit()) token else null
    }

    @Synchronized
    fun grant(token: String, viewer: String, admin: String?, reader: String?): ViewerSessions.Grant? {
        if (!isViewerToken(token)) return null
        val key = digest(token)
        val data = decode(entries.getString(key, null)) ?: return null
        if (!current(data, System.currentTimeMillis())) {
            entries.edit().remove(key).apply()
            return null
        }
        if (data.optString("viewer") != viewer) return null
        val viewOnly = data.optBoolean("viewOnly")
        val credentials = if (viewOnly) reader else admin
        if (credentials == null || !MessageDigest.isEqual(
                data.optString("proof").toByteArray(), digest("$token:$credentials").toByteArray(),
            )
        ) {
            entries.edit().remove(key).apply()
            return null
        }
        val now = System.currentTimeMillis()
        if (now - data.optLong("at") >= 60 * 60_000L) {
            entries.edit().putString(key, data.put("at", now).toString()).apply()
        }
        return ViewerSessions.Grant(viewer, viewOnly)
    }

    @Synchronized
    fun revoke(token: String) {
        if (isViewerToken(token)) entries.edit().remove(digest(token)).apply()
    }

    private fun decode(raw: String?): JSONObject? = raw?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun current(data: JSONObject?, now: Long): Boolean =
        data != null && now - data.optLong("at") in 0 until REMEMBER_DURATION_MS

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val REMEMBER_DURATION_MS = 30L * 24 * 60 * 60 * 1000
    }
}
