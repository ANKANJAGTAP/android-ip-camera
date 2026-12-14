package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.security.MessageDigest

internal data class CloudBackupConfig(val bucket: String, val prefix: String, val keyId: String, val applicationKey: String)

/** Persistent upload queue in the same storage as the camera service, including during Direct Boot. */
internal class CloudRecordings(private val context: Context) {
    private var currentConfig: CloudBackupConfig? = null
    private var client: B2BackupClient? = null

    suspend fun uploadLoop() {
        var failedAttempts = 0
        while (true) {
            val config = try {
                config(context)
            } catch (_: Exception) {
                null
            }
            if (config == null) {
                if (enabled(context)) setStatus(context, "credentials_unavailable")
                currentConfig = null
                client = null
                delay(15_000L)
                continue
            }
            if (config != currentConfig) {
                currentConfig = config
                client = B2BackupClient(config)
                failedAttempts = 0
            }
            val queue = queue(context, config.bucket, config.prefix)
            val entry = queue.all.entries.minByOrNull { it.value as? Long ?: 0L }
            if (entry == null) {
                setStatus(context, "idle")
                delay(10_000L)
                continue
            }
            val at = entry.value as? Long ?: 0L
            if (at < System.currentTimeMillis() - RETENTION_MS) {
                queue.edit().remove(entry.key).apply()
                continue
            }
            if (!wifiOnline(context)) {
                setStatus(context, "waiting_wifi")
                delay(10_000L)
                continue
            }
            try {
                setStatus(context, "uploading")
                val uploaded = requireNotNull(client).store(entry.key) { RecordingsHelper.open(context, entry.key) }
                queue.edit().remove(entry.key).commit()
                val status = preferences(context).edit()
                if (uploaded) {
                    status.putLong(LAST_UPLOADED, System.currentTimeMillis())
                } else {
                    status.putInt(MISSING_COUNT, preferences(context).getInt(MISSING_COUNT, 0) + 1)
                }
                status.apply()
                failedAttempts = 0
                delay(1_000L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setStatus(context, (error as? BackupSetupError)?.state ?: "retrying")
                // The MP4 remains local and the same queue entry is retried after network recovery.
                val backoff = 30_000L * (1L shl failedAttempts.coerceAtMost(4))
                failedAttempts++
                delay(backoff.coerceAtMost(5 * 60_000L))
            }
        }
    }

    companion object {
        private const val ENABLED = "b2_backup_enabled"
        private const val BUCKET = "b2_backup_bucket"
        private const val PREFIX = "b2_backup_prefix"
        private const val KEY_ID = "b2_backup_key_id"
        private const val STATE = "b2_backup_state"
        private const val LAST_UPLOADED = "b2_backup_latest_upload_ms"
        private const val MISSING_COUNT = "b2_backup_missing"
        private const val RETENTION_MS = 15L * 24 * 60 * 60 * 1000
        private val bucketPattern = Regex("[A-Za-z0-9-]{6,50}")
        private val prefixPattern = Regex("[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")
        private val keyPattern = Regex("[A-Za-z0-9_-]{6,128}")

        fun enabled(context: Context): Boolean = preferences(context).getBoolean(ENABLED, false)
        fun bucket(context: Context): String = preferences(context).getString(BUCKET, "").orEmpty()
        fun prefix(context: Context): String = preferences(context).getString(PREFIX, "").orEmpty()
        fun savedKeyId(context: Context): String = preferences(context).getString(KEY_ID, "").orEmpty()
        private fun preferences(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)

        private fun config(context: Context): CloudBackupConfig? {
            if (!enabled(context)) return null
            val key = SecureStorage(context).getSecureString(SecureStorage.KEY_B2_APPLICATION_KEY)
            return key?.let { CloudBackupConfig(bucket(context), prefix(context), savedKeyId(context), it) }
        }

        /** Configuration is entered only on the camera, and the secret never goes to the web UI. */
        fun configure(context: Context, bucket: String, prefix: String, keyId: String, secret: String) {
            val path = prefix.trim().trim('/')
            require(bucketPattern.matches(bucket)) { "Enter a valid Backblaze bucket name." }
            require(path.length <= 96 && prefixPattern.matches(path)) { "Use a folder path such as cameras/front-door." }
            require(keyPattern.matches(keyId)) { "Enter the Backblaze application key ID." }
            val storage = SecureStorage(context)
            if (secret.isBlank()) {
                require(keyId == savedKeyId(context) && !storage.getSecureString(SecureStorage.KEY_B2_APPLICATION_KEY).isNullOrBlank()) {
                    "Enter the Backblaze application key."
                }
            } else {
                require(keyPattern.matches(secret)) { "Enter a valid Backblaze application key." }
                check(storage.putSecureString(SecureStorage.KEY_B2_APPLICATION_KEY, secret)) { "Could not save the application key." }
            }
            check(preferences(context).edit().putString(BUCKET, bucket).putString(PREFIX, path)
                .putString(KEY_ID, keyId).putBoolean(ENABLED, true).putString(STATE, "idle").commit()) {
                "Could not save backup settings."
            }
        }

        fun pause(context: Context) {
            preferences(context).edit().putBoolean(ENABLED, false).apply()
        }

        fun enqueue(context: Context, path: String) {
            if (!enabled(context)) return
            val relative = RecordingsHelper.normalizeRelativePath(path)?.takeIf { it.isNotEmpty() } ?: return
            val queue = queue(context, bucket(context), prefix(context))
            check(queue.edit().putLong(relative, System.currentTimeMillis()).commit()) { "Could not queue the cloud backup" }
        }

        fun pendingPaths(context: Context): Set<String> {
            if (!enabled(context)) return emptySet()
            val cutoff = System.currentTimeMillis() - RETENTION_MS
            return queue(context, bucket(context), prefix(context)).all.filterValues { value ->
                value is Long && value >= cutoff
            }.keys
        }

        fun status(context: Context): JSONObject {
            val enabled = enabled(context)
            val prefs = preferences(context)
            return JSONObject().apply {
                put("enabled", enabled)
                if (enabled) {
                    put("queued", queue(context, bucket(context), prefix(context)).all.size)
                    put("state", prefs.getString(STATE, "idle"))
                    put("lastUploadedAt", prefs.getLong(LAST_UPLOADED, 0))
                    put("missing", prefs.getInt(MISSING_COUNT, 0))
                }
            }
        }

        private fun setStatus(context: Context, state: String) {
            val prefs = preferences(context)
            if (prefs.getString(STATE, null) != state) prefs.edit().putString(STATE, state).apply()
        }

        // Each destination has its own queue, so changing the account or bucket path does
        // not send clips already queued for one destination to another.
        private fun queue(context: Context, bucket: String, prefix: String): SharedPreferences {
            val key = MessageDigest.getInstance("SHA-256").digest("$bucket/$prefix".toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return context.getSharedPreferences("b2_uploads_$key", Context.MODE_PRIVATE)
        }

        private fun wifiOnline(context: Context): Boolean = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }
}
