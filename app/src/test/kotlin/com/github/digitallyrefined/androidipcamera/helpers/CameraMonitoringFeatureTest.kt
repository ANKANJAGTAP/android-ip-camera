package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraMonitoringFeatureTest {
    @Test
    fun `charger disconnect needs stable readings`() {
        val transition = ChargingTransition(true)
        assertNull(transition.observe(false, 0))
        assertNull(transition.observe(true, 5_000))
        assertNull(transition.observe(false, 10_000))
        assertEquals(false, transition.observe(false, 20_000))
        assertNull(transition.observe(false, 30_000))
        assertNull(transition.observe(true, 35_000))
        assertEquals(true, transition.observe(true, 45_000))
    }

    @Test
    fun `short shadows and near threshold readings leave the torch decision alone`() {
        val transition = AmbientLightTransition()
        assertEquals(false, transition.observe(1f, 5, false, 0))
        assertEquals(false, transition.observe(12f, 5, false, 3_000))
        assertEquals(false, transition.observe(1f, 5, false, 5_000))
        assertEquals(true, transition.observe(1f, 5, false, 10_000))
        assertEquals(true, transition.observe(6f, 5, true, 15_000))
        assertEquals(true, transition.observe(12f, 5, true, 20_000))
        assertEquals(false, transition.observe(12f, 5, true, 30_000))
    }

    @Test
    fun `backup fingerprint contains the byte count and SHA-1`() {
        assertEquals(
            BackupFingerprint(5, "aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d"),
            "hello".byteInputStream().use(::backupFingerprint),
        )
    }

    @Test
    fun `cloud recordings require a private bucket and matching expiry`() {
        val bucket = JSONObject().put("bucketType", "allPrivate").put(
            "lifecycleRules", JSONArray().put(JSONObject()
                .put("fileNamePrefix", "cameras/")
                .put("daysFromUploadingToHiding", 15)
                .put("daysFromHidingToDeleting", 1)),
        )
        validateBackupBucket(bucket, "cameras/door/")
        assertEquals("retention_required", assertThrows(BackupSetupError::class.java) {
            validateBackupBucket(bucket, "another-folder/")
        }.state)
        bucket.put("bucketType", "allPublic")
        assertEquals("bucket_private", assertThrows(BackupSetupError::class.java) {
            validateBackupBucket(bucket, "cameras/door/")
        }.state)
    }

    @Test
    fun `public install files do not include private camera routes`() {
        assertEquals("application/manifest+json", pwaAsset("GET", "/manifest.webmanifest")?.contentType)
        assertEquals("image/png", pwaAsset("GET", "/pwa/icon-192.png")?.contentType)
        for (privateRoute in listOf("/", "/files.json", "/info.json", "/audio", "/pwa/../index.html")) {
            assertNull(pwaAsset("GET", privateRoute))
        }
        assertNull(pwaAsset("POST", "/sw.js"))
    }
}
