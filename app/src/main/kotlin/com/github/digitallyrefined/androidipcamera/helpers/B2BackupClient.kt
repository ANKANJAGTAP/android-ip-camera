package com.github.digitallyrefined.androidipcamera.helpers

import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** A bucket-scoped Native API client. All file data is streamed and B2 verifies its SHA-1. */
internal class B2BackupClient(private val config: CloudBackupConfig) {
    private data class Session(val apiUrl: String, val token: String, val bucketId: String)
    private data class Upload(val url: String, val token: String)

    private var session: Session? = null
    private var upload: Upload? = null

    fun store(relativePath: String, open: () -> RecordingsHelper.OpenRecording?): Boolean {
        val opened = open() ?: return false
        val fingerprint = opened.stream.use(::backupFingerprint)
        if (fingerprint.bytes == 0L) return false
        val name = "${config.prefix}/$relativePath"
        try {
            val account = session ?: authorize().also { session = it }
            // A timed-out upload may already be present. Compare the exact name and checksum
            // before retrying so the same clip doesn't accumulate extra versions in B2.
            val existing = existingFile(account, name)
            if (existing != null) {
                if (!matches(existing, name, fingerprint)) throw BackupSetupError("name_conflict")
                return true
            }
            val target = upload ?: uploadAddress(account).also { upload = it }
            val source = open() ?: return false
            val result = source.stream.use { input ->
                request(
                    target.url, "POST", target.token,
                    mapOf(
                        "X-Bz-File-Name" to encode(name),
                        "X-Bz-Content-Sha1" to fingerprint.sha1,
                        "Content-Type" to "video/mp4",
                    ),
                    length = fingerprint.bytes,
                ) { output -> input.copyTo(output) }
            }
            if (!matches(result, name, fingerprint)) throw IOException("B2 did not confirm the complete recording")
            return true
        } catch (error: Exception) {
            session = null
            upload = null
            throw error
        }
    }

    private fun authorize(): Session {
        val encoded = Base64.encodeToString("${config.keyId}:${config.applicationKey}".toByteArray(UTF_8), Base64.NO_WRAP)
        val result = request("https://api.backblazeb2.com/b2api/v4/b2_authorize_account", "GET", "Basic $encoded")
        val storage = result.getJSONObject("apiInfo").getJSONObject("storageApi")
        val allowed = storage.getJSONObject("allowed")
        val buckets = allowed.optJSONArray("buckets")
        if (buckets == null || buckets.length() != 1 || buckets.getJSONObject(0).optString("name") != config.bucket) {
            throw BackupSetupError("key_scope")
        }
        val cap = allowed.getJSONArray("capabilities")
        val capabilities = (0 until cap.length()).map { cap.getString(it) }
        if (!capabilities.containsAll(listOf("listBuckets", "listFiles", "writeFiles"))) {
            throw BackupSetupError("key_scope")
        }
        val allowedPrefix = if (allowed.isNull("namePrefix")) "" else allowed.getString("namePrefix")
        if (!"${config.prefix}/".startsWith(allowedPrefix)) throw BackupSetupError("key_scope")
        val account = Session(storage.getString("apiUrl"), result.getString("authorizationToken"), buckets.getJSONObject(0).getString("id"))
        val bucket = request(
            "${account.apiUrl}/b2api/v4/b2_list_buckets?accountId=${encode(result.getString("accountId"))}" +
                "&bucketId=${encode(account.bucketId)}",
            "GET", account.token,
        ).getJSONArray("buckets").optJSONObject(0) ?: throw BackupSetupError("key_scope")
        validateBackupBucket(bucket, "${config.prefix}/")
        return account
    }

    private fun existingFile(account: Session, name: String): JSONObject? =
        request(
            "${account.apiUrl}/b2api/v4/b2_list_file_names?bucketId=${encode(account.bucketId)}" +
                "&startFileName=${encode(name)}&prefix=${encode(name)}&maxFileCount=1",
            "GET", account.token,
        ).getJSONArray("files").optJSONObject(0)?.takeIf { it.optString("fileName") == name }

    private fun uploadAddress(account: Session): Upload {
        val result = request("${account.apiUrl}/b2api/v4/b2_get_upload_url?bucketId=${encode(account.bucketId)}", "GET", account.token)
        return Upload(result.getString("uploadUrl"), result.getString("authorizationToken"))
    }

    private fun matches(file: JSONObject, name: String, fingerprint: BackupFingerprint): Boolean =
        file.optString("fileName") == name && file.optLong("contentLength", -1) == fingerprint.bytes &&
            file.optString("contentSha1").equals(fingerprint.sha1, ignoreCase = true)

    private fun request(
        url: String,
        method: String,
        authorization: String,
        headers: Map<String, String> = emptyMap(),
        length: Long = 0L,
        write: ((java.io.OutputStream) -> Unit)? = null,
    ): JSONObject {
        // Credentials never follow redirects or a URL outside B2's hosts.
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase(java.util.Locale.ROOT)
        if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443) ||
            !(host.endsWith(".backblazeb2.com") || host.endsWith(".backblaze.com"))) {
            throw IOException("Invalid Backblaze API address")
        }
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 45_000
            connection.setRequestProperty("Authorization", authorization)
            headers.forEach(connection::setRequestProperty)
            if (write != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(length)
                connection.outputStream.use(write)
            }
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Backblaze returned HTTP $status")
            return connection.inputStream.bufferedReader(UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, UTF_8.name()).replace("+", "%20")
}

internal data class BackupFingerprint(val bytes: Long, val sha1: String)

internal fun backupFingerprint(stream: InputStream): BackupFingerprint {
    val sha1 = MessageDigest.getInstance("SHA-1") // Required by the B2 upload protocol.
    val buffer = ByteArray(128 * 1024)
    var total = 0L
    while (true) {
        val count = stream.read(buffer)
        if (count < 0) break
        sha1.update(buffer, 0, count)
        total += count
    }
    return BackupFingerprint(total, sha1.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
}

internal class BackupSetupError(val state: String) : IOException(state)

internal fun validateBackupBucket(bucket: JSONObject, prefix: String) {
    if (bucket.optString("bucketType") != "allPrivate") throw BackupSetupError("bucket_private")
    val rules = bucket.optJSONArray("lifecycleRules") ?: throw BackupSetupError("retention_required")
    val matching = (0 until rules.length()).mapNotNull(rules::optJSONObject)
        .filter { prefix.startsWith(it.optString("fileNamePrefix")) }
    // B2 uses the smallest applicable value for each phase, even when the phases
    // come from different rules. Retention is enforced by B2 while cameras are offline.
    val hideAfter = matching.mapNotNull { it.optInt("daysFromUploadingToHiding", -1).takeIf { days -> days > 0 } }.minOrNull()
    val deleteAfter = matching.mapNotNull { it.optInt("daysFromHidingToDeleting", -1).takeIf { days -> days > 0 } }.minOrNull()
    if (hideAfter != 15 || deleteAfter != 1) throw BackupSetupError("retention_required")
}
