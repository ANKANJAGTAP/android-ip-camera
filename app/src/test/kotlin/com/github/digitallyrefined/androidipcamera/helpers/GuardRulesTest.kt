package com.github.digitallyrefined.androidipcamera.helpers

import com.github.digitallyrefined.androidipcamera.helpers.GuardRules.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardRulesTest {
    /** A second-by-second simulation of one camera; [peer] is what the other camera last reported. */
    private class Sim(var armed: Boolean = true, var paired: Boolean = true) {
        val rules = GuardRules()
        var now = 1_000_000_000L
        var plugged = true
        var wifi = true
        var wifiEnabled = true
        var rssi: Int? = -45
        var moved = false
        var peerSeen = now
        var peerPlugged = true
        var peerBye = 0L
        var peerTalking = true
        val events = mutableListOf<GuardRules.Event>()

        fun run(seconds: Int, each: Sim.() -> Unit = {}) {
            repeat(seconds) {
                now += 1_000
                each()
                if (peerTalking && wifi) peerSeen = now
                val peer = if (paired) GuardRules.Peer(peerSeen, peerPlugged, peerBye) else null
                events += rules.tick(GuardRules.Reading(now, armed, plugged, wifi, wifiEnabled, if (wifi) rssi else null, moved, paired, peer))
                moved = false
            }
        }

        fun kinds() = events.map { it.kind }
    }

    @Test
    fun `power cut takes the router down too and raises no alarm`() {
        val sim = Sim()
        sim.run(60)
        sim.plugged = false
        sim.peerPlugged = false
        sim.run(8)
        sim.wifi = false            // router gone a few seconds later
        sim.peerTalking = false
        sim.run(40 * 60)
        sim.plugged = true          // power back; router still booting
        sim.run(120)
        sim.wifi = true
        sim.peerTalking = true
        sim.peerPlugged = true
        sim.run(120)
        assertEquals(listOf(Kind.POWER_RESTORED), sim.kinds())
        val cut = sim.events.single().detail
        assertEquals(40 * 60_000L + 8_000L, (cut["to"] as Long) - (cut["from"] as Long))
    }

    @Test
    fun `power cut is recognised even when the phone notices the lost router late`() {
        val sim = Sim()
        sim.run(30)
        sim.plugged = false
        sim.peerPlugged = false
        sim.peerTalking = false     // router already gone: no reports get through
        sim.run(28)
        sim.wifi = false            // this phone notices 28 s late
        sim.run(600)
        assertTrue(sim.kinds().isEmpty())
    }

    @Test
    fun `unplugged while the other camera still has mains power sounds the alarm`() {
        val sim = Sim()
        sim.run(30)
        sim.plugged = false
        sim.run(20)
        assertEquals(listOf(Kind.UNPLUGGED), sim.kinds())
        assertTrue(sim.events.single().siren)
    }

    @Test
    fun `brief cable wobble or a disarmed unplug raises nothing`() {
        val sim = Sim()
        sim.plugged = false
        sim.run(5)
        sim.plugged = true
        sim.run(60)
        val disarmed = Sim(armed = false)
        disarmed.plugged = false
        disarmed.run(300)
        assertTrue(sim.kinds().isEmpty())
        assertTrue(disarmed.kinds().isEmpty())
    }

    @Test
    fun `without a paired camera an unplug alarms once the Wi-Fi has stayed up`() {
        val sim = Sim(paired = false)
        sim.plugged = false
        sim.run(44)
        assertTrue(sim.kinds().isEmpty())
        sim.run(2)
        assertEquals(listOf(Kind.UNPLUGGED), sim.kinds())
    }

    @Test
    fun `picked up sounds the alarm once, even during a power cut`() {
        val sim = Sim()
        sim.plugged = false
        sim.wifi = false
        sim.run(10)
        sim.run(1) { moved = true }
        sim.run(30) { moved = true }
        assertEquals(listOf(Kind.MOVED), sim.kinds())
        val disarmed = Sim(armed = false)
        disarmed.run(1) { moved = true }
        assertTrue(disarmed.kinds().isEmpty())
    }

    @Test
    fun `router restart is a quiet note, not an alarm`() {
        val sim = Sim()
        sim.run(120)
        sim.wifi = false
        sim.peerTalking = false
        sim.run(180)
        sim.wifi = true
        sim.peerTalking = true
        sim.run(120)
        assertEquals(listOf(Kind.WIFI_BACK), sim.kinds())
        assertTrue(!sim.events.single().siren)
    }

    @Test
    fun `the other camera going silent is reported by the one still online`() {
        val sim = Sim()
        sim.run(120)
        sim.peerTalking = false
        sim.run(59)
        assertTrue(sim.kinds().isEmpty())
        sim.run(2)
        assertEquals(listOf(Kind.PEER_OFFLINE), sim.kinds())
        sim.peerTalking = true
        sim.run(5)
        assertEquals(listOf(Kind.PEER_OFFLINE, Kind.PEER_BACK), sim.kinds())
    }

    @Test
    fun `an announced restart of the other camera is not an alarm`() {
        val sim = Sim()
        sim.run(120)
        sim.peerBye = sim.now
        sim.peerTalking = false
        sim.run(180)
        sim.peerTalking = true
        sim.run(10)
        assertTrue(sim.kinds().isEmpty())
    }

    @Test
    fun `while disarmed a long silence is only noted after ten minutes`() {
        val sim = Sim(armed = false)
        sim.run(120)
        sim.peerTalking = false
        sim.run(9 * 60)
        assertTrue(sim.kinds().isEmpty())
        sim.run(70)
        assertEquals(listOf(Kind.PEER_OFFLINE_LONG), sim.kinds())
    }

    @Test
    fun `Wi-Fi switched off on the phone sounds the alarm once`() {
        val sim = Sim()
        sim.run(10)
        sim.wifiEnabled = false
        sim.wifi = false
        sim.peerTalking = false
        sim.run(30)
        assertEquals(listOf(Kind.WIFI_OFF), sim.kinds())
    }

    @Test
    fun `a sharp lasting signal drop alerts, a short dip does not`() {
        val sim = Sim()
        sim.run(30)
        sim.rssi = -72
        sim.run(5)
        sim.rssi = -45
        sim.run(30)
        assertTrue(sim.kinds().isEmpty())
        sim.rssi = -72
        sim.run(21)
        assertEquals(listOf(Kind.SIGNAL_DROP), sim.kinds())
        assertTrue(!sim.events.single().siren)
    }
}
