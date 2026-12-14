package com.github.digitallyrefined.androidipcamera.helpers

internal data class PwaAsset(val name: String, val contentType: String, val cacheControl: String)

/** Exact public installation assets. The camera dashboard and its API still use the normal login. */
internal fun pwaAsset(method: String, path: String): PwaAsset? {
    if (method != "GET") return null
    return when (path) {
        "/viewer/" -> PwaAsset("pwa/viewer.html", "text/html; charset=utf-8", "no-cache")
        "/pwa/viewer.js", "/pwa/connect.js" -> PwaAsset(path.removePrefix("/"), "text/javascript; charset=utf-8", "no-cache")
        "/pwa/viewer.css", "/pwa/camera.css" -> PwaAsset(path.removePrefix("/"), "text/css; charset=utf-8", "no-cache")
        "/manifest.webmanifest" -> PwaAsset("pwa/manifest.webmanifest", "application/manifest+json", "no-cache")
        "/sw.js" -> PwaAsset("pwa/sw.js", "text/javascript; charset=utf-8", "no-cache")
        "/pwa/icon-180.png", "/pwa/icon-192.png", "/pwa/icon-512.png" ->
            PwaAsset(path.removePrefix("/"), "image/png", "public, max-age=86400")
        else -> null
    }
}
