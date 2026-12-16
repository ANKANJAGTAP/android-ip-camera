package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Google Drive v3 operations used by the camera. The only granted scope is drive.file. */
internal class DriveBackupClient(
    private val token: String,
    private val openConnection: (URL) -> HttpURLConnection,
) {
    data class Account(val id: String, val email: String)
    data class Upload(val id: String, val session: String? = null)
    data class Source(val length: Long, val stream: InputStream)
    class ApiError(val status: Int, val reason: String?) : IOException("Drive HTTP $status")

    private data class Response(val status: Int, val body: String, val location: String?, val range: String?) {
        fun requireStatus(vararg accepted: Int): Response {
            if (status !in accepted) {
                val reason = runCatching {
                    JSONObject(body).optJSONObject("error")?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason")
                }.getOrNull()
                throw ApiError(status, reason)
            }
            return this
        }

        fun json() = JSONObject(body)
    }

    fun account(): Account {
        val user = request("GET", "$API/about?fields=user(permissionId,emailAddress)")
            .requireStatus(200).json().getJSONObject("user")
        return Account(user.getString("permissionId"), user.optString("emailAddress"))
    }

    fun ensureFolder(camera: String, name: String, parent: String): String {
        val filter = "'$parent' in parents and mimeType = '$FOLDER' and name = '${literal(name)}' and ${cameraFilter(camera)}"
        find(filter, "id").firstOrNull()?.let { return it.getString("id") }
        val body = JSONObject().put("name", name).put("mimeType", FOLDER)
            .put("parents", org.json.JSONArray().put(parent))
            .put("appProperties", JSONObject().put(CAMERA_PROPERTY, camera))
        return request("POST", "$API/files?fields=id", body.toString().toByteArray(), "application/json")
            .requireStatus(200, 201).json().getString("id")
    }

    /** Saves the same Drive ID across retries, including a lost reply on the final chunk. */
    fun upload(
        folder: String,
        camera: String,
        name: String,
        mime: String,
        capturedAt: Long,
        source: Source,
        previous: Upload?,
        save: (Upload) -> Unit,
        stillWanted: () -> Unit,
    ): JSONObject {
        require(source.length > 0)
        var upload = previous ?: Upload(newFileId()).also(save)
        val metadata = JSONObject()
            .put("id", upload.id)
            .put("name", name)
            .put("mimeType", mime)
            .put("parents", org.json.JSONArray().put(folder))
            .put("appProperties", JSONObject().put(CAMERA_PROPERTY, camera).put(CAPTURE_PROPERTY, capturedAt.toString()))
        val fields = "id,size,md5Checksum,appProperties,parents"
        var offset = 0L
        upload.session?.let { session ->
            stillWanted()
            val status = request("PUT", session, EMPTY, range = "bytes */${source.length}")
            when (status.status) {
                200, 201 -> return verified(status.json(), upload.id, folder, camera, source.length)
                308 -> offset = acceptedBytes(status.range, source.length)
                404, 410 -> {
                    upload = upload.copy(session = null)
                    save(upload)
                }
                else -> status.requireStatus(200, 201, 308)
            }
        }
        if (upload.session == null) {
            stillWanted()
            val response = request(
                "POST", "$UPLOAD/files?uploadType=resumable&fields=$fields",
                metadata.toString().toByteArray(), "application/json",
                extra = mapOf("X-Upload-Content-Type" to mime, "X-Upload-Content-Length" to source.length.toString()),
            )
            if (response.status == 409) {
                // A prior session can have finished even if the camera lost the reply.
                val file = request("GET", "$API/files/${upload.id}?fields=$fields")
                    .requireStatus(200).json()
                return verified(file, upload.id, folder, camera, source.length)
            }
            val session = response.requireStatus(200, 201).location ?: throw IOException("Drive returned no upload session")
            googleUrl(session)
            upload = upload.copy(session = session)
            save(upload)
        }

        val session = requireNotNull(upload.session)
        source.stream.skipExactly(offset)
        val buffer = ByteArray(CHUNK_BYTES)
        while (offset < source.length) {
            stillWanted()
            val count = minOf(buffer.size.toLong(), source.length - offset).toInt()
            source.stream.readExactly(buffer, count)
            val end = offset + count
            val response = request("PUT", session, buffer, mime, "bytes $offset-${end - 1}/${source.length}", length = count)
            when (response.status) {
                200, 201 -> return verified(response.json(), upload.id, folder, camera, source.length)
                308 -> {
                    // On a partial acknowledgment, reopen the recording and seek to the server's
                    // confirmed offset on the next pass.
                    if (acceptedBytes(response.range, source.length) != end) throw IOException("Drive acknowledged a partial chunk")
                    offset = end
                }
                404, 410 -> {
                    save(upload.copy(session = null))
                    throw IOException("Drive upload session expired")
                }
                else -> response.requireStatus(200, 201, 308)
            }
        }
        throw IOException("Drive did not confirm the upload")
    }

    /** Restriction by camera marker and verified folder ancestry keeps cleanup inside our archive. */
    fun prune(root: String, camera: String, cutoff: Long, stillWanted: () -> Unit) {
        val folders = find(
            "'$root' in parents and mimeType = '$FOLDER' and ${cameraFilter(camera)}",
            "id",
        ).mapTo(HashSet()) { it.getString("id") }
        if (folders.isEmpty()) return
        find("mimeType = 'video/mp4' and ${cameraFilter(camera)}", "id,parents,appProperties")
            .forEach { file ->
                val time = file.optJSONObject("appProperties")?.optString(CAPTURE_PROPERTY)?.toLongOrNull()
                val parents = file.optJSONArray("parents")
                if (time != null && time in 1..cutoff && parents?.length() == 1 && parents.getString(0) in folders) {
                    stillWanted()
                    delete(file.getString("id"))
                }
            }
    }

    fun archive(root: String, camera: String, cutoff: Long): List<DriveArchive.Clip> {
        val days = find(
            "'$root' in parents and mimeType = '$FOLDER' and ${cameraFilter(camera)}",
            "id,name",
        ).associate { it.getString("id") to it.getString("name") }
        if (days.isEmpty()) return emptyList()
        return find(
            "mimeType = 'video/mp4' and ${cameraFilter(camera)}",
            "id,name,size,parents,appProperties",
        ).mapNotNull { file ->
            val parent = file.optJSONArray("parents")?.optString(0) ?: return@mapNotNull null
            val day = days[parent]?.takeIf { it.matches(dayName) } ?: return@mapNotNull null
            val capturedAt = file.optJSONObject("appProperties")?.optString(CAPTURE_PROPERTY)?.toLongOrNull()
                ?.takeIf { it > cutoff } ?: return@mapNotNull null
            DriveArchive.Clip.create(
                day.replace('-', '/') + "/" + file.optString("name"),
                file.optString("id"), capturedAt, file.optLong("size", -1L)
            )
        }
    }

    fun delete(id: String) {
        request("DELETE", "$API/files/$id").requireStatus(204, 404)
    }

    private fun newFileId(): String =
        request("GET", "$API/files/generateIds?count=1").requireStatus(200).json().getJSONArray("ids").getString(0)

    private fun verified(file: JSONObject, id: String, folder: String, camera: String, length: Long): JSONObject {
        val parent = file.optJSONArray("parents")
        if (file.optString("id") != id || file.optLong("size", -1) != length ||
            file.optJSONObject("appProperties")?.optString(CAMERA_PROPERTY) != camera ||
            parent?.length() != 1 || parent.getString(0) != folder
        ) {
            throw IOException("Drive file does not match the upload")
        }
        return file
    }

    private fun find(filter: String, fields: String): List<JSONObject> = buildList {
        var page: String? = null
        do {
            val cursor = page?.let { "&pageToken=${encode(it)}" }.orEmpty()
            val response = request("GET", "$API/files?spaces=drive&pageSize=1000&q=${encode(filter)}&fields=nextPageToken,files($fields)$cursor")
                .requireStatus(200).json()
            val files = response.getJSONArray("files")
            repeat(files.length()) { add(files.getJSONObject(it)) }
            page = response.optString("nextPageToken").takeIf { it.isNotEmpty() }
        } while (page != null)
    }

    private fun request(
        method: String,
        url: String,
        body: ByteArray? = null,
        mime: String? = null,
        range: String? = null,
        extra: Map<String, String> = emptyMap(),
        length: Int = body?.size ?: 0,
    ): Response {
        val conn = openConnection(googleUrl(url))
        try {
            conn.instanceFollowRedirects = false
            conn.requestMethod = method
            conn.connectTimeout = 12_000
            conn.readTimeout = 25_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            mime?.let { conn.setRequestProperty("Content-Type", it) }
            range?.let { conn.setRequestProperty("Content-Range", it) }
            extra.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(length)
                conn.outputStream.use { it.write(body, 0, length) }
            }
            val code = conn.responseCode
            val bodyStream = if (code < 400) conn.inputStream else conn.errorStream
            val response = bodyStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return Response(code, response, conn.getHeaderField("Location"), conn.getHeaderField("Range"))
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val API = "https://www.googleapis.com/drive/v3"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        const val FOLDER = "application/vnd.google-apps.folder"
        const val CAMERA_PROPERTY = "cameraRecordingId"
        const val CAPTURE_PROPERTY = "captureTimeMs"
        const val CHUNK_BYTES = 4 * 1024 * 1024
        val EMPTY = ByteArray(0)
        val rangePattern = Regex("bytes=0-(\\d+)")
        val dayName = Regex("\\d{4}-\\d{2}-\\d{2}")

        fun googleUrl(value: String): URL = URL(value).also {
            require(it.protocol == "https" && it.host in setOf("www.googleapis.com", "content.googleapis.com") &&
                it.userInfo == null && (it.port == -1 || it.port == 443))
        }

        fun acceptedBytes(range: String?, length: Long): Long {
            if (range == null) return 0
            val last = rangePattern.matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
                ?.takeIf { it in 0 until length } ?: throw IOException("Invalid Drive upload range")
            return last + 1
        }

        fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
        fun literal(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")
        fun cameraFilter(camera: String) =
            "trashed = false and appProperties has { key='$CAMERA_PROPERTY' and value='${literal(camera)}' }"

        fun InputStream.skipExactly(bytes: Long) {
            var remaining = bytes
            while (remaining > 0) {
                val skipped = skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                } else {
                    if (read() == -1) throw EOFException("Recording ended before the upload offset")
                    remaining--
                }
            }
        }

        fun InputStream.readExactly(buffer: ByteArray, length: Int) {
            var offset = 0
            while (offset < length) {
                val read = read(buffer, offset, length - offset)
                if (read == -1) throw EOFException("Recording ended during upload")
                offset += read
            }
        }
    }
}
