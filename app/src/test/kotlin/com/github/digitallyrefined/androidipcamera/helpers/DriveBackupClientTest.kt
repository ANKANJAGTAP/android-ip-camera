package com.github.digitallyrefined.androidipcamera.helpers

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.net.URLDecoder

class DriveBackupClientTest {
    @Test
    fun resumesAtDriveConfirmedByteAfterInterruptedUpload() {
        val chunk = 4 * 1024 * 1024
        val clip = ByteArray(chunk + 23) { it.toByte() }
        val writes = mutableListOf<String>()
        var saved: DriveBackupClient.Upload? = null
        val counts = mutableMapOf<String, Int>()
        withDrive({ request ->
            val key = request.requestMethod + " " + request.requestURI.path
            counts[key] = (counts[key] ?: 0) + 1
            when (key) {
                "GET /drive/v3/files/generateIds" -> request.reply(200, """{"ids":["clip-id"]}""")
                "POST /upload/drive/v3/files" -> {
                    assertEquals("clip-id", JSONObject(String(request.requestBody.readBytes())).getString("id"))
                    request.responseHeaders.set("Location", "https://www.googleapis.com/upload/drive/v3/session")
                    request.reply(200)
                }
                "PUT /upload/drive/v3/session" -> {
                    val range = request.requestHeaders.getFirst("Content-Range")
                    val body = request.requestBody.readBytes()
                    writes += range
                    when (writes.size) {
                        1 -> {
                            assertArrayEquals(clip.copyOfRange(0, chunk), body)
                            request.responseHeaders.set("Range", "bytes=0-${chunk - 1}")
                            request.reply(308)
                        }
                        2 -> request.reply(503)
                        3 -> {
                            assertEquals(0, body.size)
                            request.responseHeaders.set("Range", "bytes=0-${chunk - 1}")
                            request.reply(308)
                        }
                        else -> {
                            assertArrayEquals(clip.copyOfRange(chunk, clip.size), body)
                            request.reply(201, """{"id":"clip-id","size":"${clip.size}","parents":["folder"],"appProperties":{"cameraRecordingId":"camera"}}""")
                        }
                    }
                }
                else -> throw AssertionError("Unexpected request $key")
            }
        }) { client ->
            fun startOrResume() = client.upload(
                "folder", "camera", "test.mp4", "video/mp4", 100,
                DriveBackupClient.Source(clip.size.toLong(), ByteArrayInputStream(clip)),
                saved, { saved = it }, {},
            )
            val interrupted = assertThrows(DriveBackupClient.ApiError::class.java, ::startOrResume)
            assertEquals(503, interrupted.status)
            assertNotNull(saved?.session)
            assertEquals("clip-id", startOrResume().getString("id"))
            assertEquals(1, counts["POST /upload/drive/v3/files"])
            assertEquals(listOf(
                "bytes 0-${chunk - 1}/${clip.size}",
                "bytes $chunk-${clip.size - 1}/${clip.size}",
                "bytes */${clip.size}",
                "bytes $chunk-${clip.size - 1}/${clip.size}",
            ), writes)
        }
    }

    @Test
    fun dailyRetentionKeepsRecentAndUnrelatedFiles() {
        val deleted = mutableListOf<String>()
        withDrive({ request ->
            when (request.requestMethod) {
                "GET" -> {
                    val query = URLDecoder.decode(request.requestURI.rawQuery, Charsets.UTF_8)
                    assertTrue(query.contains("cameraRecordingId") && query.contains("camera"))
                    if (query.contains("application/vnd.google-apps.folder")) {
                        assertTrue(query.contains("'root' in parents"))
                        request.reply(200, """{"files":[{"id":"day"}]}""")
                    } else {
                        request.reply(200, """
                            {"files":[
                              {"id":"old","parents":["day"],"appProperties":{"captureTimeMs":"100"}},
                              {"id":"new","parents":["day"],"appProperties":{"captureTimeMs":"201"}},
                              {"id":"outside","parents":["other"],"appProperties":{"captureTimeMs":"100"}},
                              {"id":"unmarked","parents":["day"],"appProperties":{}}
                            ]}
                        """.trimIndent())
                    }
                }
                "DELETE" -> {
                    deleted += request.requestURI.path.substringAfterLast('/')
                    request.reply(204)
                }
                else -> throw AssertionError("Unexpected request ${request.requestMethod}")
            }
        }) { client ->
            client.prune("root", "camera", cutoff = 200) {}
            assertEquals(listOf("old"), deleted)
        }
    }

    @Test
    fun listsOnlyCurrentClipsInTheCamerasArchive() {
        withDrive({ request ->
            val query = URLDecoder.decode(request.requestURI.rawQuery, Charsets.UTF_8)
            assertTrue(query.contains("trashed = false") && query.contains("cameraRecordingId"))
            if (query.contains("application/vnd.google-apps.folder")) {
                assertTrue(query.contains("'root' in parents"))
                request.reply(200, """{"files":[{"id":"day","name":"2026-12-15"}]}""")
            } else {
                request.reply(200, """
                    {"files":[
                      {"id":"inside","name":"clip.mp4","size":"50","parents":["day"],"appProperties":{"captureTimeMs":"200"}},
                      {"id":"old","name":"old.mp4","size":"50","parents":["day"],"appProperties":{"captureTimeMs":"100"}},
                      {"id":"outside","name":"other.mp4","size":"50","parents":["other"],"appProperties":{"captureTimeMs":"200"}},
                      {"id":"invalid","name":"../bad.mp4","size":"50","parents":["day"],"appProperties":{"captureTimeMs":"200"}}
                    ]}
                """.trimIndent())
            }
        }) { client ->
            val clip = client.archive("root", "camera", cutoff = 100).single()
            assertEquals("2026/12/15/clip.mp4", clip.path)
            assertEquals("https://drive.google.com/file/d/inside/view", clip.url)
            assertEquals(50L, clip.size)
        }
    }

    private fun withDrive(handler: (HttpExchange) -> Unit, test: (DriveBackupClient) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        server.createContext("/") { exchange ->
            exchange.use {
                try {
                    handler(exchange)
                } catch (failure: Throwable) {
                    errors.add(failure)
                    exchange.reply(500)
                }
            }
        }
        server.start()
        try {
            test(DriveBackupClient("test-token") { url ->
                URL("http://127.0.0.1:${server.address.port}${url.file}").openConnection() as HttpURLConnection
            })
        } catch (failure: IOException) {
            throw errors.poll() ?: failure
        } finally {
            server.stop(0)
        }
        errors.poll()?.let { throw it }
    }

    private fun HttpExchange.reply(code: Int, json: String = "") {
        val bytes = json.toByteArray()
        sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }
}
