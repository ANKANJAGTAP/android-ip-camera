package com.github.digitallyrefined.androidipcamera.helpers

import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

internal const val VIEWER_SESSION_PREFIX = "/viewer-session/"
private val viewerToken = Regex("[0-9a-f]{64}")
private val viewerRandom = SecureRandom()

internal fun isViewerToken(token: String): Boolean = token.matches(viewerToken)

internal fun newViewerToken(): String = ByteArray(32).also(viewerRandom::nextBytes)
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal data class ViewerRoute(val token: String, val uri: String)

internal fun viewerRoute(uri: String): ViewerRoute? {
    if (!uri.startsWith(VIEWER_SESSION_PREFIX)) return null
    val remainder = uri.removePrefix(VIEWER_SESSION_PREFIX)
    val separator = remainder.indexOf('/')
    if (separator != 64) return null
    val token = remainder.substring(0, separator)
    if (!isViewerToken(token)) return null
    return ViewerRoute(token, remainder.substring(separator))
}

/** The origin is inserted only into a CSP frame-ancestors directive. */
internal fun viewerOrigin(value: String?): String? {
    if (value == null || value.length > 255) return null
    val url = runCatching { URI(value) }.getOrNull() ?: return null
    val host = url.host ?: return null
    val secure = url.scheme == "https"
    val local = url.scheme == "http" && host in setOf("localhost", "127.0.0.1", "[::1]")
    if ((!secure && !local) || url.rawUserInfo != null || !url.rawPath.isNullOrEmpty() ||
        url.rawQuery != null || url.rawFragment != null || (url.port != -1 && url.port !in 1..65535)) return null
    return url.toASCIIString()
}

internal fun viewerFrameHeaders(ancestors: String): String =
    "Content-Security-Policy: frame-ancestors $ancestors\r\n" +
        "Referrer-Policy: no-referrer\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"

internal class ViewerSessions(private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
    data class Grant(val viewer: String, val viewOnly: Boolean)
    private data class Entry(val grant: Grant, val fingerprint: ByteArray, val created: Long, var used: Long)

    private val sessions = LinkedHashMap<String, Entry>(16, 0.75f, true)

    @Synchronized
    fun create(viewer: String, viewOnly: Boolean, credentials: String): String {
        val now = clock()
        sessions.values.removeAll { expired(it, now) }
        if (sessions.size >= 32) sessions.remove(sessions.keys.first())
        val token = newViewerToken()
        sessions[token] = Entry(Grant(viewer, viewOnly), fingerprint(credentials), now, now)
        return token
    }

    @Synchronized
    fun grant(token: String, admin: String?, reader: String?): Grant? {
        val entry = sessions[token] ?: return null
        val credentials = if (entry.grant.viewOnly) reader else admin
        val now = clock()
        if (credentials == null || expired(entry, now) ||
            !MessageDigest.isEqual(entry.fingerprint, fingerprint(credentials))) {
            sessions.remove(token)
            return null
        }
        entry.used = now
        return entry.grant
    }

    @Synchronized
    fun revoke(token: String) { sessions.remove(token) }

    @Synchronized
    fun clear() = sessions.clear()

    private fun expired(entry: Entry, now: Long) =
        now - entry.used >= 30 * 60_000L || now - entry.created >= 8 * 60 * 60_000L

    private fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
}
