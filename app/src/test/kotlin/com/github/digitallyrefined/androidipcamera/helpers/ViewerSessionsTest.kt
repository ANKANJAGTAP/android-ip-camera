package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewerSessionsTest {
    @Test
    fun `tokens route to the original camera endpoint without changing its query`() {
        val token = "a".repeat(64)
        assertEquals(ViewerRoute(token, "/files?dir=2026"), viewerRoute("/viewer-session/$token/files?dir=2026"))
        assertNull(viewerRoute("/viewer-session/small/files"))
        assertNull(viewerRoute("/files?dir=2026"))
    }

    @Test
    fun `a camera only accepts a plain secure origin as viewer ancestor`() {
        assertEquals("https://camera.example:4445", viewerOrigin("https://camera.example:4445"))
        for (invalid in listOf("https://user@camera.example", "https://camera.example/", "https://camera.example?x=1",
            "http://camera.example", "https://camera.example;https://other.example", "https://camera.example:65536")) {
            assertNull(viewerOrigin(invalid))
        }
    }

    @Test
    fun `session retains viewer role and expires or is revoked when its credentials change`() {
        var time = 0L
        val sessions = ViewerSessions { time }
        val token = sessions.create("https://camera.example", true, "reader:original")
        assertEquals(ViewerSessions.Grant("https://camera.example", true), sessions.grant(token, "admin:secret", "reader:original"))
        assertNull(sessions.grant(token, "admin:secret", "reader:changed"))
        assertNull(sessions.grant(token, "admin:secret", "reader:original"))
        val next = sessions.create("https://camera.example", false, "admin:secret")
        assertNotEquals(token, next)
        time = 30 * 60_000L
        assertNull(sessions.grant(next, "admin:secret", "reader:original"))
    }
}
