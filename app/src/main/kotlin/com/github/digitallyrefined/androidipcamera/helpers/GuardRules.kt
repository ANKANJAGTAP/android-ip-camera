package com.github.digitallyrefined.androidipcamera.helpers

import kotlin.math.abs

/**
 * Decides when the theft alarm fires, from what one camera sees each second.
 *
 * The home has no backup power, so a power cut takes the router and both chargers down together.
 * Theft and outages are told apart like this:
 * - Moved or picked up: theft, always. A power cut never moves a phone.
 * - Charger out while the Wi-Fi stays up: the mains is on (the router shares it), so the plug was
 *   pulled. Charger out with the Wi-Fi gone too, or with the other camera also on battery: a power
 *   cut, reported quietly once the power is back.
 * - Wi-Fi switched off on the phone: someone has the phone in hand.
 * - The other camera silent while this one has power and Wi-Fi: it was switched off, unplugged or
 *   taken. Silent while this one is also without power or Wi-Fi: the same outage, no alarm.
 * - A router restart (Wi-Fi gone, power on): not theft; noted quietly if it lasts.
 *
 * Disarmed, nothing sounds and no theft alerts go out; power cuts and long outages are still noted.
 */
internal class GuardRules {
    enum class Kind(val urgent: Boolean) {
        MOVED(true), UNPLUGGED(true), WIFI_OFF(true), SIGNAL_DROP(true), PEER_OFFLINE(true),
        PEER_OFFLINE_LONG(false), PEER_BACK(false), POWER_RESTORED(false), WIFI_BACK(false),
    }

    data class Event(val kind: Kind, val at: Long, val siren: Boolean, val detail: Map<String, Any> = emptyMap())

    data class Peer(val lastSeenAt: Long, val plugged: Boolean, val byeAt: Long = 0L)

    data class Reading(
        val now: Long,
        val armed: Boolean,
        val plugged: Boolean,
        val wifiConnected: Boolean,
        val wifiEnabled: Boolean,
        val rssi: Int?,
        val moved: Boolean,
        val paired: Boolean,
        val peer: Peer?,
    )

    private var unplugSince = 0L
    private var unplugHandled = false
    private var powerCutSince = 0L
    private var lastCutFrom = 0L
    private var lastCutTo = 0L
    private var wifiLostSince = 0L
    private var wifiUpSince = 0L
    private var wifiOffAlarmed = false
    private var peerMissingAlerted = false
    private var peerLongAlerted = false
    private val rssiHistory = ArrayDeque<Pair<Long, Int>>()
    private var signalLowSince = 0L
    private var signalAlarmAt = 0L
    private var movedAlarmAt = 0L

    val inPowerCut: Boolean get() = powerCutSince > 0L

    fun tick(r: Reading): List<Event> {
        val events = mutableListOf<Event>()
        val now = r.now

        // Wi-Fi bookkeeping first: the power rules look at when the Wi-Fi went.
        if (r.wifiConnected) {
            if (wifiUpSince == 0L) wifiUpSince = now
        } else {
            wifiUpSince = 0L
            if (wifiLostSince == 0L) wifiLostSince = now
        }

        if (r.moved && r.armed && now - movedAlarmAt > MOVED_REPEAT_MS) {
            movedAlarmAt = now
            events += Event(Kind.MOVED, now, siren = true)
        }

        // Charger and mains. Phones notice a vanished router 5–30 s late, so timing alone is not
        // proof; the other camera is: if it still reports mains power after this charger went out,
        // the mains is on and the plug was pulled.
        val peerFresh = r.peer != null && now - r.peer.lastSeenAt <= PEER_FRESH_MS
        if (!r.plugged) {
            if (unplugSince == 0L) unplugSince = now
            if (!unplugHandled) {
                val unpluggedFor = now - unplugSince
                val wifiWentWithIt = wifiLostSince > 0L && abs(wifiLostSince - unplugSince) <= POWER_CUT_WINDOW_MS
                val peerOnBattery = peerFresh && !r.peer!!.plugged
                val peerConfirmsMains = peerFresh && r.peer!!.plugged &&
                    r.peer.lastSeenAt >= unplugSince + PEER_CONFIRM_DELAY_MS
                if (wifiWentWithIt || peerOnBattery || !r.wifiConnected) {
                    // Wi-Fi gone with the charger, or the other camera on battery too: a power cut.
                    powerCutSince = unplugSince
                    lastCutFrom = unplugSince
                    unplugHandled = true
                } else if (unpluggedFor >= UNPLUG_CONFIRMED_MS && peerConfirmsMains ||
                    unpluggedFor >= UNPLUG_ALONE_MS && !r.paired ||
                    unpluggedFor >= UNPLUG_PEER_SILENT_MS
                ) {
                    unplugHandled = true
                    if (r.armed) events += Event(Kind.UNPLUGGED, unplugSince, siren = true)
                }
            }
        } else {
            if (powerCutSince > 0L) {
                events += Event(Kind.POWER_RESTORED, now, siren = false, detail = mapOf("from" to powerCutSince, "to" to now))
                lastCutTo = now
            }
            powerCutSince = 0L
            unplugSince = 0L
            unplugHandled = false
        }

        // Wi-Fi switched off on the phone itself.
        if (!r.wifiEnabled) {
            if (r.armed && !wifiOffAlarmed) events += Event(Kind.WIFI_OFF, now, siren = true)
            wifiOffAlarmed = true
        } else {
            wifiOffAlarmed = false
        }

        // Wi-Fi back after a long gap that was not part of a power cut.
        if (r.wifiConnected && wifiLostSince > 0L) {
            val lostFor = now - wifiLostSince
            // The router takes a few minutes to come back after the power does.
            val partOfLastCut = lastCutFrom > 0L && wifiLostSince >= lastCutFrom - POWER_CUT_WINDOW_MS &&
                (lastCutTo == 0L || wifiLostSince <= lastCutTo + ROUTER_BOOT_MS)
            val duringCut = powerCutSince > 0L || partOfLastCut ||
                (unplugSince > 0L && abs(unplugSince - wifiLostSince) <= POWER_CUT_WINDOW_MS)
            if (lostFor >= WIFI_NOTE_AFTER_MS && !duringCut && r.wifiEnabled) {
                events += Event(Kind.WIFI_BACK, now, siren = false, detail = mapOf("from" to wifiLostSince, "to" to now))
            }
            wifiLostSince = 0L
        }

        // A sharp, lasting drop in Wi-Fi signal: the phone was carried away from its spot or covered.
        if (r.wifiConnected && r.rssi != null) {
            rssiHistory.addLast(now to r.rssi)
            while (rssiHistory.isNotEmpty() && now - rssiHistory.first().first > RSSI_WINDOW_MS) rssiHistory.removeFirst()
            val best = rssiHistory.maxOf { it.second }
            if (best - r.rssi >= RSSI_DROP_DB) {
                if (signalLowSince == 0L) signalLowSince = now
                if (now - signalLowSince >= RSSI_HOLD_MS && r.armed && now - signalAlarmAt > SIGNAL_REPEAT_MS) {
                    signalAlarmAt = now
                    events += Event(Kind.SIGNAL_DROP, now, siren = false, detail = mapOf("from" to best, "to" to r.rssi))
                }
            } else {
                signalLowSince = 0L
            }
        } else {
            rssiHistory.clear()
            signalLowSince = 0L
        }

        // The other camera.
        if (r.paired && r.peer != null) {
            val silentFor = now - r.peer.lastSeenAt
            val healthy = r.plugged && r.wifiConnected && powerCutSince == 0L && unplugSince == 0L &&
                wifiUpSince > 0L && now - wifiUpSince >= PEER_TIMEOUT_MS
            val announcedRestart = r.peer.byeAt > 0L && now - r.peer.byeAt < BYE_GRACE_MS
            if (silentFor <= PEER_FRESH_MS) {
                if (peerMissingAlerted || peerLongAlerted) events += Event(Kind.PEER_BACK, now, siren = false)
                peerMissingAlerted = false
                peerLongAlerted = false
            } else if (healthy && !announcedRestart) {
                if (silentFor >= PEER_TIMEOUT_MS && r.armed && !peerMissingAlerted && !peerLongAlerted) {
                    peerMissingAlerted = true
                    events += Event(Kind.PEER_OFFLINE, r.peer.lastSeenAt, siren = false)
                } else if (silentFor >= PEER_LONG_MS && !peerMissingAlerted && !peerLongAlerted) {
                    peerLongAlerted = true
                    events += Event(Kind.PEER_OFFLINE_LONG, r.peer.lastSeenAt, siren = false)
                }
            }
        }
        return events
    }

    companion object {
        const val POWER_CUT_WINDOW_MS = 45_000L
        /** The other camera's report must come this long after the unplug to count as proof. */
        const val PEER_CONFIRM_DELAY_MS = 10_000L
        const val UNPLUG_CONFIRMED_MS = 15_000L
        const val UNPLUG_ALONE_MS = 45_000L
        const val UNPLUG_PEER_SILENT_MS = 2 * 60_000L
        const val ROUTER_BOOT_MS = 5 * 60_000L
        const val PEER_FRESH_MS = 15_000L
        const val PEER_TIMEOUT_MS = 60_000L
        const val PEER_LONG_MS = 10 * 60_000L
        const val BYE_GRACE_MS = 5 * 60_000L
        const val WIFI_NOTE_AFTER_MS = 2 * 60_000L
        const val RSSI_WINDOW_MS = 60_000L
        const val RSSI_DROP_DB = 20
        const val RSSI_HOLD_MS = 20_000L
        const val SIGNAL_REPEAT_MS = 10 * 60_000L
        const val MOVED_REPEAT_MS = 2 * 60_000L
    }
}
