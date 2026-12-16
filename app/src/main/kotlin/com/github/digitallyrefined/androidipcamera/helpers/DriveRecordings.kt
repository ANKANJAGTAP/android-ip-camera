package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.UserManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.UUID

/** The queue uses the camera's storage context so recording can continue during Direct Boot. */
internal class DriveRecordings(private val context: Context) {
    private val settings = settings(context)
    private val pending = pending(context)
    private val archive = DriveArchive(context)
    /** Drive folder ids by parent and name, so a burst of alarm photos does not look them up each time. */
    private val folders = HashMap<String, Pair<String, Long>>()

    private fun folder(client: DriveBackupClient, camera: String, name: String, parent: String): String {
        val key = "$parent/$name"
        val now = System.currentTimeMillis()
        folders[key]?.takeIf { now - it.second < FOLDER_CACHE_MS }?.let { return it.first }
        return client.ensureFolder(camera, name, parent).also { folders[key] = it to now }
    }

    suspend fun uploadLoop() {
        if (!DriveAuthorization.supported) return
        var failures = 0
        var accessToken: String? = null
        var checkedToken: String? = null
        var checkedAccount: String? = null
        var catalogAt = 0L
        var cleanupRetryAt = 0L
        var busy = false
        while (true) {
            // Straight on to the next file while the queue drains; otherwise check every 3 s.
            delay(if (failures > 0) minOf(5_000L shl failures, 120_000L) else if (busy) 200L else 3_000L)
            busy = false
            val camera = settings.getString(CAMERA_ID, null) ?: continue
            val account = settings.getString(ACCOUNT, null) ?: continue
            val now = System.currentTimeMillis()
            val enabled = settings.getLong(ENABLED_SINCE, 0L) > 0
            val cleanupDue = now >= cleanupRetryAt && now - settings.getLong(LAST_CLEANUP, 0L) >= DAY_MS
            val catalogDue = now >= catalogAt
            val next = oldest(now, enabled)
            if (next == null && !cleanupDue && !catalogDue) {
                state(if (enabled) "idle" else "paused")
                failures = 0
                continue
            }
            if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) {
                state("waiting_unlock")
                failures = 0
                continue
            }
            val network = wifi(context)
            if (network == null) {
                state("waiting_wifi")
                failures = 0
                continue
            }

            try {
                val running = currentCoroutineContext()
                fun checkConnection() {
                    running.ensureActive()
                    if (wifi(context) != network) throw IOException("Camera Wi-Fi changed")
                }
                accessToken = DriveAuthorization.authorize(context).token
                val token = accessToken
                if (token == null) {
                    state("needs_consent")
                    failures = 4
                    continue
                }
                val client = DriveBackupClient(token) { url ->
                    checkConnection()
                    network.openConnection(url) as HttpURLConnection
                }
                if (checkedToken != token) {
                    checkedAccount = client.account().id
                    checkedToken = token
                }
                if (checkedAccount != account) {
                    state("needs_consent")
                    failures = 4
                    continue
                }
                val root = folder(client, camera, "Camera Recordings - ${Build.MODEL}", "root")
                if (cleanupDue) {
                    try {
                        client.prune(root, camera, now - RETENTION_MS, ::checkConnection)
                        check(settings.edit().putLong(LAST_CLEANUP, now).commit())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Scheduled retention must not hold up an otherwise valid upload.
                        cleanupRetryAt = now + CATALOG_INTERVAL_MS
                    }
                }
                if (catalogDue) {
                    catalogAt = now + CATALOG_INTERVAL_MS
                    try {
                        check(archive.replace(client.archive(root, camera, now - RETENTION_MS)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the last good listing during temporary Drive failures.
                        catalogAt = now + 30_000L
                    }
                }
                if (next != null) {
                    state(if (next.path == TEST_PATH) "testing" else "uploading")
                    upload(client, root, camera, next) {
                        checkConnection()
                        if (next.path != TEST_PATH && settings.getLong(ENABLED_SINCE, 0L) == 0L) {
                            throw IOException("Camera uploads paused")
                        }
                    }
                    busy = true
                }
                failures = 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                folders.clear()
                val api = error as? DriveBackupClient.ApiError
                if (api?.status == 401) {
                    accessToken?.let { DriveAuthorization.clearToken(context, it) }
                    checkedToken = null
                }
                state(when {
                    wifi(context) == null -> "waiting_wifi"
                    api?.reason == "storageQuotaExceeded" -> "storage_full"
                    api?.status == 401 -> "needs_consent"
                    else -> "retrying"
                })
                failures = (failures + 1).coerceAtMost(5)
            }
        }
    }

    private fun oldest(now: Long, enabled: Boolean): Entry? {
        val entries = pending.all.mapNotNull { (path, value) -> Entry.read(path, value as? String) }
        val expired = if (localCleanupEnabled(context)) emptyList() else
            entries.filter { it.path != TEST_PATH && it.capturedAt <= now - RETENTION_MS }
        if (expired.isNotEmpty()) {
            val erase = pending.edit()
            expired.forEach { erase.remove(it.path) }
            check(erase.commit())
        }
        val from = settings.getLong(PRIORITY_FROM, 0L)
        val to = settings.getLong(PRIORITY_TO, 0L)
        fun rank(entry: Entry): Int = when {
            entry.isPhoto -> 0
            entry.priority || entry.capturedAt in from..to -> 1
            else -> 2
        }
        return entries.firstOrNull { it.path == TEST_PATH }
            ?: entries.filter { enabled && it.capturedAt > now - RETENTION_MS && it.retryAt <= now }
                .minWithOrNull(compareBy<Entry>({ rank(it) }, { it.capturedAt }))
    }

    private fun upload(client: DriveBackupClient, root: String, camera: String, entry: Entry, stillWanted: () -> Unit) {
        val isTest = entry.path == TEST_PATH
        val fixture = if (isTest) ByteArray(TEST_BYTES) else null
        val source = if (fixture != null) {
            DriveBackupClient.Source(fixture.size.toLong(), ByteArrayInputStream(fixture))
        } else {
            val recording = RecordingsHelper.open(context, entry.path)
            if (recording == null || recording.sizeBytes <= 0) {
                recording?.stream?.close()
                if (archive.get(entry.path)?.id != entry.progress?.id || entry.progress == null) {
                    val missing = settings.getInt(MISSING, 0) + 1
                    settings.edit().putInt(MISSING, missing).apply()
                }
                check(pending.edit().remove(entry.path).commit())
                return
            }
            DriveBackupClient.Source(recording.sizeBytes, recording.stream)
        }
        val uploaded = source.stream.use {
            if (entry.uploaded && isTest) null else {
                val parent = if (isTest) root else folder(client, camera, entry.day(), root)
                client.upload(
                    parent, camera, entry.path.substringAfterLast('/'),
                    if (isTest) "application/octet-stream" else if (entry.isPhoto) "image/jpeg" else "video/mp4",
                    entry.capturedAt, source, entry.progress,
                    save = { save(pending, entry.copy(progress = it)) },
                    stillWanted = stillWanted,
                )
            }
        }

        if (fixture != null) {
            val id = uploaded?.getString("id") ?: requireNotNull(entry.progress).id
            if (uploaded != null) {
                val checksum = MessageDigest.getInstance("MD5").digest(fixture)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                check(uploaded.optString("md5Checksum") == checksum) { "Drive test checksum did not match" }
                save(pending, entry.copy(progress = DriveBackupClient.Upload(id), uploaded = true))
            }
            client.delete(id)
            check(settings.edit().putBoolean(TEST_PASSED, true).commit())
        } else if (entry.isPhoto) {
            requireNotNull(uploaded)
            RecordingsHelper.removePrivateFile(context, entry.path)
            settings.edit().putLong(LAST_UPLOADED, System.currentTimeMillis()).apply()
        } else {
            val file = requireNotNull(uploaded)
            val clip = requireNotNull(DriveArchive.Clip.create(
                entry.path, file.getString("id"), entry.capturedAt, source.length,
            ))
            check(archive.save(clip)) { "Could not save the Drive clip in Recordings" }
            if (canRemove(clip)) {
                val result = RecordingsHelper.removeVerifiedPrivateClip(
                    context, clip, file.optString("md5Checksum"),
                ) {
                    stillWanted()
                    canRemove(clip)
                }
                if (result == RecordingsHelper.DeleteResult.FAILED) {
                    val queued = Entry.read(entry.path, pending.getString(entry.path, null)) ?: entry
                    save(pending, queued.copy(retryAt = System.currentTimeMillis() + CATALOG_INTERVAL_MS))
                    return
                }
            }
            settings.edit().putLong(LAST_UPLOADED, System.currentTimeMillis()).apply()
        }
        check(pending.edit().remove(entry.path).commit())
    }

    private fun canRemove(clip: DriveArchive.Clip): Boolean {
        val since = settings.getLong(REMOVE_LOCAL_SINCE, 0L)
        return since in 1..clip.capturedAt && clip.capturedAt > System.currentTimeMillis() - RETENTION_MS
    }

    private fun state(value: String) {
        if (settings.getString(STATE, null) != value) settings.edit().putString(STATE, value).apply()
    }

    private data class Entry(
        val path: String,
        val capturedAt: Long,
        val progress: DriveBackupClient.Upload? = null,
        val uploaded: Boolean = false,
        val retryAt: Long = 0L,
        val priority: Boolean = false,
    ) {
        val isPhoto: Boolean get() = path.endsWith(".jpg", ignoreCase = true)

        fun day() = path.substringBeforeLast('/').replace('/', '-')

        fun json() = JSONObject().put("capturedAt", capturedAt).apply {
            progress?.let { put("fileId", it.id); put("session", it.session) }
            if (uploaded) put("uploaded", true)
            if (retryAt > 0L) put("retryAt", retryAt)
            if (priority) put("priority", true)
        }.toString()

        companion object {
            fun read(path: String, value: String?): Entry? = runCatching {
                if (value == null) return null
                val json = JSONObject(value)
                val progress = json.optString("fileId").takeIf { it.isNotEmpty() }?.let {
                    DriveBackupClient.Upload(it, json.optString("session").takeIf(String::isNotEmpty))
                }
                Entry(path, json.getLong("capturedAt"), progress, json.optBoolean("uploaded"), json.optLong("retryAt"), json.optBoolean("priority"))
            }.getOrNull()
        }
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val CATALOG_INTERVAL_MS = 5 * 60_000L
        internal const val RETENTION_MS = 15 * DAY_MS
        private const val ACCOUNT = "account"
        private const val EMAIL = "email"
        private const val CAMERA_ID = "camera"
        private const val TEST_PATH = "camera-backup-test.bin"
        private const val TEST_PASSED = "test_passed"
        private const val TEST_BYTES = 5 * 1024 * 1024
        private const val ENABLED_SINCE = "enabled_since"
        private const val REMOVE_LOCAL_SINCE = "remove_local_since"
        private const val LAST_CLEANUP = "last_cleanup"
        private const val LAST_UPLOADED = "last_uploaded"
        private const val MISSING = "missing"
        private const val STATE = "state"
        private const val PRIORITY_FROM = "priority_from"
        private const val PRIORITY_TO = "priority_to"
        private const val FOLDER_CACHE_MS = 5 * 60_000L
        private val localPath = Regex("\\d{4}/\\d{2}/\\d{2}/[^/]+\\.(mp4|jpg)", RegexOption.IGNORE_CASE)

        fun connected(context: Context) = settings(context).contains(ACCOUNT)
        fun enabled(context: Context) = settings(context).getLong(ENABLED_SINCE, 0L) > 0
        fun testPassed(context: Context) = settings(context).getBoolean(TEST_PASSED, false)
        fun testPending(context: Context) = pending(context).contains(TEST_PATH)
        fun email(context: Context) = settings(context).getString(EMAIL, "").orEmpty()
        fun status(context: Context) = settings(context).getString(STATE, "paused").orEmpty()
        fun missing(context: Context) = settings(context).getInt(MISSING, 0)
        fun queued(context: Context) = pending(context).all.keys.count { it != TEST_PATH }
        fun lastUpload(context: Context) = settings(context).getLong(LAST_UPLOADED, 0L)
        fun localCleanupEnabled(context: Context) = settings(context).getLong(REMOVE_LOCAL_SINCE, 0L) > 0L

        fun setLocalCleanup(context: Context, remove: Boolean) {
            require(!remove || connected(context) && testPassed(context) && enabled(context))
            if (remove == localCleanupEnabled(context)) return
            val since = if (remove) System.currentTimeMillis() else 0L
            check(settings(context).edit().putLong(REMOVE_LOCAL_SINCE, since).commit())
        }

        fun dashboardStatus(context: Context) = JSONObject().apply {
            put("provider", "drive")
            put("enabled", connected(context))
            put("queued", queued(context))
            put("state", status(context))
            put("lastUploadedAt", lastUpload(context))
            put("missing", missing(context))
        }

        fun connect(context: Context, token: String) {
            val network = wifi(context) ?: throw IOException("Camera needs Wi-Fi")
            val account = DriveBackupClient(token) { network.openConnection(it) as HttpURLConnection }.account()
            val preferences = settings(context)
            require(preferences.getString(ACCOUNT, account.id) == account.id) { "Choose the originally connected Google account." }
            val camera = preferences.getString(CAMERA_ID, null) ?: UUID.randomUUID().toString()
            check(preferences.edit().putString(ACCOUNT, account.id).putString(EMAIL, account.email)
                .putString(CAMERA_ID, camera).putString(STATE, "paused").commit())
        }

        fun queueTest(context: Context) {
            check(connected(context) && !enabled(context))
            if (!testPending(context)) {
                check(settings(context).edit().putBoolean(TEST_PASSED, false).commit())
                save(pending(context), Entry(TEST_PATH, System.currentTimeMillis()))
            }
        }

        fun enable(context: Context) {
            check(testPassed(context) && !testPending(context) && connected(context))
            check(settings(context).edit().putLong(ENABLED_SINCE, System.currentTimeMillis()).commit())
        }

        fun pause(context: Context) {
            check(settings(context).edit().putLong(ENABLED_SINCE, 0L).commit())
        }

        fun enqueue(context: Context, path: String, capturedAt: Long, priority: Boolean = false) {
            if (!DriveAuthorization.supported) return
            val since = settings(context).getLong(ENABLED_SINCE, 0L)
            if (since == 0L || capturedAt < since) return
            if (!localPath.matches(path) || RecordingsHelper.normalizeRelativePath(path) != path) return
            save(pending(context), Entry(path, capturedAt, priority = priority))
        }

        /** Clips captured in [from]..[to] (a theft alarm) go ahead of older recordings. */
        fun prioritize(context: Context, from: Long, to: Long) {
            settings(context).edit().putLong(PRIORITY_FROM, from).putLong(PRIORITY_TO, to).apply()
        }

        fun pendingPaths(context: Context): Set<String> {
            if (!DriveAuthorization.supported || !connected(context)) return emptySet()
            val cutoff = System.currentTimeMillis() - RETENTION_MS
            return pending(context).all.mapNotNullTo(HashSet()) { (path, value) ->
                path.takeIf { path != TEST_PATH && (Entry.read(path, value as? String)?.capturedAt ?: 0) > cutoff }
            }
        }

        private fun settings(context: Context) = context.getSharedPreferences("drive_recording_backup", Context.MODE_PRIVATE)
        private fun pending(context: Context) = context.getSharedPreferences("drive_recording_queue", Context.MODE_PRIVATE)

        private fun save(prefs: android.content.SharedPreferences, entry: Entry) {
            check(prefs.edit().putString(entry.path, entry.json()).commit()) { "Could not save Drive upload state" }
        }

        private fun wifi(context: Context): Network? {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = manager.activeNetwork ?: return null
            val caps = manager.getNetworkCapabilities(network) ?: return null
            return network.takeIf {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }
    }
}
