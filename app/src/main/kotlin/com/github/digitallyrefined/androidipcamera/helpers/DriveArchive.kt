package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import org.json.JSONObject

/** The last known private Drive listing. No credentials or media are stored here. */
internal class DriveArchive(context: Context) {
    private val catalog = context.getSharedPreferences("drive_recording_archive", Context.MODE_PRIVATE)

    fun clips(cutoff: Long): List<Clip> = catalog.all.mapNotNull { (path, value) ->
        Clip.read(path, value as? String)?.takeIf { it.capturedAt > cutoff }
    }

    fun get(path: String): Clip? = Clip.read(path, catalog.getString(path, null))

    fun save(clip: Clip) = catalog.edit().putString(clip.path, clip.json()).commit()

    fun replace(clips: List<Clip>): Boolean {
        val update = catalog.edit().clear()
        clips.forEach { update.putString(it.path, it.json()) }
        return update.commit()
    }

    data class Clip(val path: String, val id: String, val capturedAt: Long, val size: Long) {
        // The viewer signs in to Google; a URL does not change the file's permissions.
        val url: String get() = "https://drive.google.com/file/d/$id/view"

        fun json() = JSONObject().put("id", id).put("capturedAt", capturedAt).put("size", size).toString()

        companion object {
            private val validId = Regex("[A-Za-z0-9_-]{1,200}")
            private val clipPath = Regex("\\d{4}/\\d{2}/\\d{2}/[^/]+\\.mp4", RegexOption.IGNORE_CASE)

            fun create(path: String, id: String, capturedAt: Long, size: Long): Clip? {
                if (!clipPath.matches(path) || RecordingsHelper.normalizeRelativePath(path) != path ||
                    !validId.matches(id) || capturedAt <= 0 || size <= 0
                ) return null
                return Clip(path, id, capturedAt, size)
            }

            fun read(path: String, value: String?): Clip? = runCatching {
                if (value == null) return null
                val json = JSONObject(value)
                create(path, json.getString("id"), json.getLong("capturedAt"), json.getLong("size"))
            }.getOrNull()
        }
    }
}
