package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The camera's theft alarm: watches its own motion sensor, charger and Wi-Fi, keeps a heartbeat
 * with the paired camera over the home Wi-Fi, decides with [GuardRules], and answers with a siren
 * and flashing torch, an immediate clip upload, and notifications in Camera Viewer.
 *
 * Arming is shared: arming or disarming either camera (from its page in Camera Viewer or from the
 * app's settings on the phone) arms or disarms both.
 */
internal class TheftGuard(context: Context, private val outputs: Outputs) {
    interface Outputs {
        fun soundAlarm(seconds: Int)
        fun stopAlarm()
        fun cutClip()
        fun log(message: String)
        /** One photo from the live video, without a shutter; null when none is available. */
        fun photo(): ByteArray?
        /** While true the camera keeps its latest frame ready for [photo]. */
        fun photosWanted(wanted: Boolean)
    }

    private val app = context.applicationContext
    private val store: SharedPreferences = app.getSharedPreferences(STORE, Context.MODE_PRIVATE)
    private val settings: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rules = GuardRules()
    private val detector = MovementDetector()
    private val sensors = app.getSystemService(SensorManager::class.java)
    private val wifiManager = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val startedAt = System.currentTimeMillis()

    @Volatile private var moved = false
    @Volatile private var sensorOn = false
    @Volatile private var appliedArmed = false
    @Volatile private var socket: DatagramSocket? = null
    private var multicast: WifiManager.MulticastLock? = null

    @Volatile private var peerSeenAt = 0L
    @Volatile private var peerPlugged = true
    @Volatile private var peerByeAt = 0L
    @Volatile private var peerIp: InetAddress? = null
    private var lastPeerTs = 0L

    @Volatile private var alarmKind: GuardRules.Kind? = null
    @Volatile private var alarmAt = 0L
    @Volatile private var alarmUntil = 0L
    @Volatile private var lastPlugged = true

    private class HostPairing(val code: String, val keys: WebPush.Keys, val expiresAt: Long) {
        var joinerId: String? = null
        var joinerName: String? = null
        var joinerIp: InetAddress? = null
    }
    private class JoinPairing(val code: String, val keys: WebPush.Keys) {
        val done = CountDownLatch(1)
        var hostName: String? = null
    }
    @Volatile private var hosting: HostPairing? = null
    @Volatile private var joining: JoinPairing? = null

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (detector.update(SystemClock.elapsedRealtime(), event.values[0], event.values[1], event.values[2])) moved = true
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val armListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != PREF_ARMED) return@OnSharedPreferenceChangeListener
        val armed = isArmed()
        if (armed == appliedArmed) return@OnSharedPreferenceChangeListener
        // Changed on the phone's settings screen.
        settings.edit().putLong(PREF_ARMED_AT, System.currentTimeMillis()).apply()
        applyArmed(armed)
        sendArm()
    }

    val myId: String = store.getString(ID, null) ?: UUID.randomUUID().toString().also { store.edit().putString(ID, it).apply() }
    val myName: String = runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()
        ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private val peerId: String? get() = store.getString(PEER_ID, null)
    private val peerName: String get() = store.getString(PEER_NAME, null) ?: "The other camera"
    private val hmacKey: ByteArray? get() = store.getString(KEY, null)?.let { runCatching { Base64Url.decode(it) }.getOrNull() }

    fun isArmed() = settings.getBoolean(PREF_ARMED, false)
    private fun armedAt() = settings.getLong(PREF_ARMED_AT, 0L)

    fun start() {
        current = this
        vapid()
        store.getString(PEER_IP, null)?.let { ip -> peerIp = runCatching { InetAddress.getByName(ip) }.getOrNull() }
        settings.registerOnSharedPreferenceChangeListener(armListener)
        applyArmed(isArmed())
        openSocket()
        scope.launch { receiveLoop() }
        scope.launch { while (isActive) { runCatching { tick() }.onFailure { outputs.log("Theft alarm check failed: ${it.message}") }; delay(1_000) } }
        scope.launch { while (isActive) { runCatching { heartbeat() }; delay(HEARTBEAT_MS) } }
        scope.launch {
            while (isActive) {
                runCatching { flushAlerts() }
                withTimeoutOrNull(15_000) { wake.receive() }
            }
        }
    }

    fun stop() {
        if (current === this) current = null
        settings.unregisterOnSharedPreferenceChangeListener(armListener)
        unregisterSensor()
        releaseMulticast()
        scope.cancel()
        runCatching { socket?.close() }
    }

    // ---------------------------------------------------------------- arming

    fun setArmed(armed: Boolean, at: Long = System.currentTimeMillis(), fromPeer: Boolean = false) {
        if (fromPeer && at <= armedAt()) return
        val changed = armed != appliedArmed
        appliedArmed = armed
        settings.edit().putBoolean(PREF_ARMED, armed).putLong(PREF_ARMED_AT, at).apply()
        if (changed) applyArmed(armed)
        if (!fromPeer) sendArm()
        if (changed) outputs.log(if (armed) "Theft alarm armed" + (if (fromPeer) " (from $peerName)" else "") else "Theft alarm disarmed" + (if (fromPeer) " (from $peerName)" else ""))
    }

    private fun applyArmed(armed: Boolean) {
        appliedArmed = armed
        if (armed) {
            registerSensor()
            detector.settle()
        } else {
            unregisterSensor()
            stopAlarm()
        }
    }

    fun stopAlarm() {
        alarmUntil = 0L
        outputs.stopAlarm()
    }

    private fun registerSensor() {
        if (sensorOn) return
        val accelerometer = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sensorOn = sensors.registerListener(sensorListener, accelerometer, SensorManager.SENSOR_DELAY_NORMAL)
    }

    private fun unregisterSensor() {
        if (!sensorOn) return
        sensors?.unregisterListener(sensorListener)
        sensorOn = false
    }

    // ---------------------------------------------------------------- the rules, every second

    private fun tick() {
        val now = System.currentTimeMillis()
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.let { it > 0 } ?: true
        lastPlugged = plugged
        val wifiEnabled = wifiManager?.isWifiEnabled ?: true
        val wifiConnected = wifiConnected()
        @Suppress("DEPRECATION")
        val rssi = if (wifiConnected) wifiManager?.connectionInfo?.rssi?.takeIf { it in -126..-1 } else null
        val movedNow = moved.also { moved = false }
        val paired = peerId != null
        val peer = if (paired) GuardRules.Peer(maxOf(peerSeenAt, startedAt), peerPlugged, peerByeAt) else null
        val events = rules.tick(GuardRules.Reading(now, isArmed(), plugged, wifiConnected, wifiEnabled, rssi, movedNow, paired, peer))
        events.forEach(::handle)
    }

    private fun handle(event: GuardRules.Event) {
        val (title, body, tag) = describe(event)
        if (event.siren) {
            alarmKind = event.kind
            alarmAt = event.at
            alarmUntil = System.currentTimeMillis() + ALARM_SECONDS * 1000L
            outputs.soundAlarm(ALARM_SECONDS)
            // Evidence first: close the clip now so it uploads at once, then photos and short clips.
            outputs.cutClip()
            collectEvidence(event.at, test = false)
        }
        if (event.kind.urgent) {
            store.edit().putString(LAST_ALARM_KIND, event.kind.name).putLong(LAST_ALARM_AT, event.at).apply()
        }
        outputs.log("$title. $body")
        enqueue(title, body, tag, event.kind.urgent, event.at)
    }

    private fun describe(event: GuardRules.Event): Triple<String, String, String?> {
        val at = time(event.at)
        return when (event.kind) {
            GuardRules.Kind.MOVED -> Triple("🚨 $myName was moved", "Picked up or tilted at $at while armed. Siren on; photos and video are uploading to Google Drive.", null)
            GuardRules.Kind.UNPLUGGED -> Triple("🚨 $myName charger unplugged", "Unplugged at $at while the mains power is on. Photos and video are uploading to Google Drive.", null)
            GuardRules.Kind.WIFI_OFF -> Triple("🚨 $myName Wi-Fi switched off", "Someone turned off Wi-Fi on the camera at $at. Photos are kept on the camera and upload once Wi-Fi is back.", null)
            GuardRules.Kind.SIGNAL_DROP -> Triple(
                "⚠️ $myName Wi-Fi signal dropped",
                "From ${event.detail["from"]} to ${event.detail["to"]} dBm at $at. The camera may have been moved or covered.", null,
            )
            GuardRules.Kind.PEER_OFFLINE -> Triple(
                "🚨 $peerName stopped responding",
                "Silent since $at while $myName still has power and Wi-Fi. It may have been switched off, unplugged or taken.", null,
            )
            GuardRules.Kind.PEER_OFFLINE_LONG -> Triple("$peerName has been offline for 10 minutes", "Last heard at $at.", "peer")
            GuardRules.Kind.PEER_BACK -> Triple("$peerName is back online", "Heard again at $at.", "peer")
            GuardRules.Kind.POWER_RESTORED -> Triple(
                "Power cut ${time(event.detail["from"] as Long)}–${time(event.detail["to"] as Long)}",
                "The cameras ran on battery and kept recording. This was a power cut, so no theft alarm was raised.", "power",
            )
            GuardRules.Kind.WIFI_BACK -> Triple(
                "$myName Wi-Fi was down ${time(event.detail["from"] as Long)}–${time(event.detail["to"] as Long)}",
                "The power stayed on; the router probably restarted.", "wifi-$myId",
            )
        }
    }

    private fun time(ms: Long) = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

    fun sendTest() {
        val now = System.currentTimeMillis()
        enqueue("Test alert from $myName", "Theft alarm notifications reach this device. A test photo is uploading to Google Drive.", "test", false, now)
        collectEvidence(now, test = true)
    }

    private var evidenceJob: Job? = null

    /**
     * Evidence leaves the phone fast: a photo now and every [PHOTO_EVERY_S] s for the whole alarm,
     * each uploaded ahead of everything else, and the video cut every [CLIP_EVERY_S] s so each
     * piece uploads within moments instead of waiting for the end of a longer clip. A test takes
     * one photo only.
     */
    private fun collectEvidence(at: Long, test: Boolean) {
        if (evidenceJob?.isActive == true) return
        DriveRecordings.prioritize(app, at - 3 * 60_000L, at + (ALARM_SECONDS + 3 * 60) * 1000L)
        evidenceJob = scope.launch {
            outputs.photosWanted(true)
            try {
                delay(400) // the first frame after asking for them
                val shots = if (test) 1 else ALARM_SECONDS / PHOTO_EVERY_S + 1
                val started = SystemClock.elapsedRealtime()
                var saved = 0
                for (i in 1..shots) {
                    val wait = started + (i - 1) * PHOTO_EVERY_S * 1000L - SystemClock.elapsedRealtime()
                    if (wait > 0) delay(wait)
                    val jpeg = runCatching { outputs.photo() }.getOrNull()
                    if (jpeg != null && savePhoto(jpeg, System.currentTimeMillis(), i, test)) saved++
                    if (!test && i > 1 && (i - 1) * PHOTO_EVERY_S % CLIP_EVERY_S == 0) outputs.cutClip()
                }
                outputs.log(if (saved > 0) "Theft alarm: $saved photo(s) queued for Google Drive" else "Theft alarm: no photo could be taken")
                if (!test) detector.settle()
            } finally {
                outputs.photosWanted(false)
            }
        }
    }

    private fun savePhoto(jpeg: ByteArray, at: Long, index: Int, test: Boolean): Boolean = runCatching {
        val root = RecordingsHelper.privateRoot(app) ?: return false
        val date = Date(at)
        val day = SimpleDateFormat("yyyy/MM/dd", Locale.US).format(date)
        val name = SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(date) +
            (if (test) "-test-" else "-alarm-") + "%02d".format(Locale.US, index) + ".jpg"
        val folder = File(root, day).apply { mkdirs() }
        File(folder, name).writeBytes(jpeg)
        DriveRecordings.enqueue(app, "$day/$name", at, priority = true)
        true
    }.getOrDefault(false)

    // ---------------------------------------------------------------- notifications

    val pushKey: String get() = Base64Url.encode(vapid().publicRaw)

    private fun vapid(): WebPush.Keys {
        val private = store.getString(VAPID_PRIVATE, null)
        val public = store.getString(VAPID_PUBLIC, null)
        if (private != null && public != null) {
            runCatching { return WebPush.keysFromPkcs8(Base64Url.decode(private), Base64Url.decode(public)) }
        }
        val keys = WebPush.generateKeys()
        store.edit().putString(VAPID_PRIVATE, Base64Url.encode(keys.privateKey.encoded))
            .putString(VAPID_PUBLIC, Base64Url.encode(keys.publicRaw)).commit()
        return keys
    }

    private fun subscriptions(): JSONArray = runCatching { JSONArray(store.getString(SUBSCRIPTIONS, "[]")) }.getOrDefault(JSONArray())

    enum class SubscribeResult { ADDED, WRONG_KEY, INVALID }

    /** A viewer device asking for alerts; its subscription must be for this camera's key. */
    @Synchronized
    fun addSubscription(subscription: JSONObject, key: String): SubscribeResult {
        if (key != pushKey) return SubscribeResult.WRONG_KEY
        val entry = normalize(subscription) ?: return SubscribeResult.INVALID
        mergeSubscriptions(JSONArray().put(entry))
        sendSubscriptions()
        return SubscribeResult.ADDED
    }

    private fun normalize(subscription: JSONObject): JSONObject? {
        val endpoint = subscription.optString("endpoint")
        val keys = subscription.optJSONObject("keys") ?: subscription
        val p256dh = keys.optString("p256dh")
        val auth = keys.optString("auth")
        if (!endpoint.startsWith("https://") || endpoint.length > 1024) return null
        val ua = runCatching { Base64Url.decode(p256dh) }.getOrNull() ?: return null
        val secret = runCatching { Base64Url.decode(auth) }.getOrNull() ?: return null
        if (ua.size != 65 || secret.size != 16) return null
        return JSONObject().put("endpoint", endpoint).put("p256dh", p256dh).put("auth", auth)
    }

    @Synchronized
    private fun mergeSubscriptions(incoming: JSONArray, replace: Boolean = false) {
        val list = if (replace) JSONArray() else subscriptions()
        val known = (0 until list.length()).map { list.getJSONObject(it).optString("endpoint") }.toMutableSet()
        for (i in 0 until incoming.length()) {
            val entry = incoming.optJSONObject(i)?.let(::normalize) ?: continue
            if (known.add(entry.getString("endpoint")) && list.length() < MAX_SUBSCRIPTIONS) list.put(entry)
        }
        store.edit().putString(SUBSCRIPTIONS, list.toString()).apply()
    }

    @Synchronized
    private fun removeSubscription(endpoint: String) {
        val list = subscriptions()
        val kept = JSONArray()
        for (i in 0 until list.length()) list.getJSONObject(i).takeIf { it.optString("endpoint") != endpoint }?.let(kept::put)
        store.edit().putString(SUBSCRIPTIONS, kept.toString()).apply()
    }

    @Synchronized
    private fun enqueue(title: String, body: String, tag: String?, urgent: Boolean, at: Long) {
        val queue = runCatching { JSONArray(store.getString(QUEUE, "[]")) }.getOrDefault(JSONArray())
        queue.put(JSONObject().put("title", title).put("body", body).put("tag", tag ?: JSONObject.NULL)
            .put("urgent", urgent).put("at", at).put("sent", JSONArray()))
        while (queue.length() > MAX_QUEUED) queue.remove(0)
        store.edit().putString(QUEUE, queue.toString()).apply()
        wake.trySend(Unit)
    }

    private fun flushAlerts() {
        val queue = synchronized(this) { runCatching { JSONArray(store.getString(QUEUE, "[]")) }.getOrDefault(JSONArray()) }
        if (queue.length() == 0 || !internetAvailable()) return
        val subs = subscriptions()
        val keys = vapid()
        val now = System.currentTimeMillis()
        val remaining = JSONArray()
        var networkTrouble = false
        for (i in 0 until queue.length()) {
            val alert = queue.getJSONObject(i)
            if (now - alert.optLong("at") > ALERT_MAX_AGE_MS) continue
            val sent = alert.optJSONArray("sent") ?: JSONArray()
            val done = (0 until sent.length()).map { sent.getString(it) }.toMutableSet()
            if (!networkTrouble) {
                for (s in 0 until subs.length()) {
                    val sub = subs.getJSONObject(s)
                    val endpoint = sub.getString("endpoint")
                    if (endpoint in done) continue
                    val payload = JSONObject().put("title", alert.getString("title")).put("body", alert.getString("body"))
                        .put("tag", alert.opt("tag")).put("urgent", alert.optBoolean("urgent")).put("at", alert.optLong("at"))
                        .put("camera", myName)
                    try {
                        val result = WebPush.send(
                            endpoint, Base64Url.decode(sub.getString("p256dh")), Base64Url.decode(sub.getString("auth")),
                            payload.toString().toByteArray(), keys, PUSH_SUBJECT, ALERT_TTL_SECONDS, alert.optBoolean("urgent"),
                        )
                        if (result.gone) removeSubscription(endpoint)
                        if (result.delivered || result.gone) done += endpoint else networkTrouble = true
                    } catch (_: IOException) {
                        networkTrouble = true
                    }
                    if (networkTrouble) break
                }
            }
            val current = subscriptions()
            val outstanding = (0 until current.length()).any { current.getJSONObject(it).getString("endpoint") !in done }
            if (outstanding && current.length() > 0) {
                remaining.put(alert.put("sent", JSONArray(done.toList())))
            }
        }
        synchronized(this) {
            // Keep anything queued while this pass ran.
            val latest = runCatching { JSONArray(store.getString(QUEUE, "[]")) }.getOrDefault(JSONArray())
            for (i in queue.length() until latest.length()) remaining.put(latest.getJSONObject(i))
            store.edit().putString(QUEUE, remaining.toString()).apply()
        }
    }

    // ---------------------------------------------------------------- link with the other camera

    private fun openSocket() {
        socket = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(GuardLink.PORT))
            }
        }.onFailure { outputs.log("Theft alarm could not open its network port: ${it.message}") }.getOrNull()
    }

    private suspend fun receiveLoop() {
        val buffer = ByteArray(16 * 1024)
        while (scope.isActive) {
            val s = socket ?: return
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                s.receive(packet)
            } catch (_: IOException) {
                if (s.isClosed) return
                delay(500)
                continue
            }
            val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
            runCatching {
                if (text.startsWith("{")) handlePairing(JSONObject(text), packet.address)
                else hmacKey?.let { GuardLink.verify(it, text) }?.let { handleMessage(it, packet.address) }
            }
        }
    }

    private fun handleMessage(message: JSONObject, from: InetAddress) {
        val sender = message.optString("from")
        if (sender == myId) return
        val host = hosting
        if (sender != peerId) {
            // The joining camera's first signed message completes pairing if its last step was lost.
            if (host != null && sender == host.joinerId) finishHosting(host) else return
        }
        val ts = message.optLong("ts")
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (ts <= lastPeerTs || kotlin.math.abs(now - ts) > 10 * 60_000L) return
            lastPeerTs = ts
        }
        peerSeenAt = now
        if (peerIp != from) {
            peerIp = from
            store.edit().putString(PEER_IP, from.hostAddress).apply()
        }
        when (message.optString("t")) {
            "hb" -> {
                peerPlugged = message.optBoolean("plugged", true)
                peerByeAt = if (message.has("bye")) now else if (now - peerByeAt > GuardRules.BYE_GRACE_MS) 0L else peerByeAt
                adoptArming(message)
            }
            "arm" -> adoptArming(message)
            "subs" -> message.optJSONArray("list")?.let { mergeSubscriptions(it) }
        }
    }

    private fun adoptArming(message: JSONObject) {
        if (!message.has("armedAt")) return
        val at = message.optLong("armedAt")
        if (at > armedAt()) setArmed(message.optBoolean("armed"), at, fromPeer = true)
    }

    private fun envelope(type: String) = JSONObject().put("t", type).put("from", myId).put("ts", nextTs())

    private var lastTs = 0L
    @Synchronized private fun nextTs(): Long {
        lastTs = maxOf(lastTs + 1, System.currentTimeMillis())
        return lastTs
    }

    private fun sendToPeer(message: JSONObject, broadcast: Boolean = false) {
        val key = hmacKey ?: return
        val bytes = GuardLink.sign(key, message).toByteArray(Charsets.UTF_8)
        val targets = buildList {
            peerIp?.let(::add)
            if (broadcast || peerIp == null) addAll(broadcastAddresses())
        }
        for (target in targets) runCatching { socket?.send(DatagramPacket(bytes, bytes.size, target, GuardLink.PORT)) }
    }

    private fun heartbeat() {
        if (peerId == null) {
            if (hosting == null && joining == null) releaseMulticast()
            return
        }
        val now = System.currentTimeMillis()
        val missing = now - peerSeenAt > PEER_SEARCH_AFTER_MS
        // When the other camera is silent its address may have changed: look for it by broadcast.
        if (missing) acquireMulticast() else if (hosting == null && joining == null) releaseMulticast()
        sendToPeer(heartbeatMessage(), broadcast = missing)
        if (now / HEARTBEAT_MS % SUBS_SYNC_EVERY == 0L) sendSubscriptions()
    }

    private fun heartbeatMessage(bye: Boolean = false) = envelope("hb")
        .put("name", myName).put("plugged", lastPlugged)
        .put("armed", isArmed()).put("armedAt", armedAt())
        .apply { if (bye) put("bye", "restart") }

    private fun sendArm() = scope.launch { repeat(3) { sendToPeer(envelope("arm").put("armed", isArmed()).put("armedAt", armedAt())); delay(400) } }

    private fun sendSubscriptions() {
        if (peerId == null) return
        scope.launch { sendToPeer(envelope("subs").put("list", subscriptions())) }
    }

    /** The phone is shutting down or restarting: the other camera should not raise the alarm. */
    fun sendBye() {
        runCatching { sendToPeer(heartbeatMessage(bye = true)) }
    }

    private fun broadcastAddresses(): List<InetAddress> = buildList {
        runCatching { add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast }
                .forEach(::add)
        }
    }

    private fun acquireMulticast() {
        if (multicast?.isHeld == true) return
        multicast = wifiManager?.createMulticastLock("IPCameraBoot:guard")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseMulticast() {
        multicast?.let { if (it.isHeld) runCatching { it.release() } }
        multicast = null
    }

    // ---------------------------------------------------------------- pairing

    /** Shows a code on this camera; the other camera's page enters it within 3 minutes. */
    fun startPairing(): JSONObject {
        val pairing = HostPairing(GuardLink.pairingCode(), WebPush.generateKeys(), System.currentTimeMillis() + PAIRING_MS)
        hosting = pairing
        acquireMulticast()
        if (hmacKey == null) store.edit().putString(KEY, Base64Url.encode(GuardLink.randomBytes(32))).commit()
        return JSONObject().put("code", pairing.code).put("expiresAt", pairing.expiresAt)
    }

    /** Pairs with the camera showing [code]; blocks up to 20 s. Returns its name, or null. */
    fun join(code: String): String? {
        if (!code.matches(Regex("\\d{6}"))) return null
        val pairing = JoinPairing(code, WebPush.generateKeys())
        joining = pairing
        acquireMulticast()
        val pub = Base64Url.encode(pairing.keys.publicRaw)
        val request = JSONObject().put("t", "pair1").put("id", myId).put("name", myName).put("pub", pub)
            .put("proof", GuardLink.pairProof(code, "pair1", myId, pub)).toString().toByteArray()
        val sender = scope.launch {
            repeat(20) {
                for (target in broadcastAddresses()) runCatching { socket?.send(DatagramPacket(request, request.size, target, GuardLink.PORT)) }
                delay(1_000)
            }
        }
        val ok = pairing.done.await(22, TimeUnit.SECONDS)
        sender.cancel()
        joining = null
        if (peerId != null && hosting == null) scope.launch { delay(3_000); if (System.currentTimeMillis() - peerSeenAt < PEER_SEARCH_AFTER_MS) releaseMulticast() }
        return if (ok) pairing.hostName else null
    }

    private fun handlePairing(message: JSONObject, from: InetAddress) {
        val id = message.optString("id")
        if (id.isEmpty() || id == myId) return
        when (message.optString("t")) {
            "pair1" -> {
                val host = hosting ?: return
                if (System.currentTimeMillis() > host.expiresAt) return
                val pub = message.optString("pub")
                if (!GuardLink.proofMatches(message.optString("proof"), host.code, "pair1", id, pub)) return
                val joinerKey = WebPush.publicFromRaw(Base64Url.decode(pub))
                val key = GuardLink.pairingKey(WebPush.ecdh(host.keys.privateKey, joinerKey), host.code)
                host.joinerId = id
                host.joinerName = message.optString("name").take(48)
                host.joinerIp = from
                val keys = vapid()
                val bundle = JSONObject()
                    .put("key", store.getString(KEY, null))
                    .put("vapidPrivate", Base64Url.encode(keys.privateKey.encoded))
                    .put("vapidPublic", Base64Url.encode(keys.publicRaw))
                    .put("subs", subscriptions())
                    .put("armed", isArmed()).put("armedAt", armedAt())
                val myPub = Base64Url.encode(host.keys.publicRaw)
                val reply = JSONObject().put("t", "pair2").put("id", myId).put("name", myName).put("pub", myPub)
                    .put("sealed", GuardLink.seal(key, bundle.toString().toByteArray()))
                    .put("proof", GuardLink.pairProof(host.code, "pair2", myId, myPub, pub))
                    .toString().toByteArray()
                runCatching { socket?.send(DatagramPacket(reply, reply.size, from, GuardLink.PORT)) }
            }
            "pair2" -> {
                val join = joining ?: return
                if (join.done.count == 0L) return // the host repeats its answer; one is enough
                val hostPub = message.optString("pub")
                val myPub = Base64Url.encode(join.keys.publicRaw)
                if (!GuardLink.proofMatches(message.optString("proof"), join.code, "pair2", id, hostPub, myPub)) return
                val key = GuardLink.pairingKey(WebPush.ecdh(join.keys.privateKey, WebPush.publicFromRaw(Base64Url.decode(hostPub))), join.code)
                val bundle = GuardLink.open(key, message.optString("sealed"))?.let { JSONObject(String(it)) } ?: return
                store.edit()
                    .putString(KEY, bundle.getString("key"))
                    .putString(VAPID_PRIVATE, bundle.getString("vapidPrivate"))
                    .putString(VAPID_PUBLIC, bundle.getString("vapidPublic"))
                    .putString(PEER_ID, id)
                    .putString(PEER_NAME, message.optString("name").take(48))
                    .putString(PEER_IP, from.hostAddress)
                    .commit()
                // Subscriptions made for this camera's old key cannot work any more.
                mergeSubscriptions(bundle.optJSONArray("subs") ?: JSONArray(), replace = true)
                peerIp = from
                peerSeenAt = System.currentTimeMillis()
                lastPeerTs = 0L
                if (bundle.optLong("armedAt") > armedAt()) setArmed(bundle.optBoolean("armed"), bundle.optLong("armedAt"), fromPeer = true)
                val confirm = JSONObject().put("t", "pair3").put("id", myId)
                    .put("proof", GuardLink.pairProof(join.code, "pair3", myId, hostPub)).toString().toByteArray()
                scope.launch { repeat(3) { runCatching { socket?.send(DatagramPacket(confirm, confirm.size, from, GuardLink.PORT)) }; delay(300) } }
                join.hostName = message.optString("name").take(48)
                outputs.log("Paired with ${join.hostName} for the theft alarm")
                join.done.countDown()
                sendToPeer(heartbeatMessage())
            }
            "pair3" -> {
                val host = hosting ?: return
                if (id != host.joinerId) return
                if (!GuardLink.proofMatches(message.optString("proof"), host.code, "pair3", id, Base64Url.encode(host.keys.publicRaw))) return
                finishHosting(host)
            }
        }
    }

    @Synchronized
    private fun finishHosting(host: HostPairing) {
        if (hosting !== host) return
        hosting = null
        store.edit().putString(PEER_ID, host.joinerId).putString(PEER_NAME, host.joinerName)
            .putString(PEER_IP, host.joinerIp?.hostAddress).commit()
        peerIp = host.joinerIp
        peerSeenAt = System.currentTimeMillis()
        lastPeerTs = 0L
        outputs.log("Paired with ${host.joinerName} for the theft alarm")
        sendToPeer(heartbeatMessage())
        sendSubscriptions()
    }

    // ---------------------------------------------------------------- status

    fun status(): JSONObject {
        val now = System.currentTimeMillis()
        return JSONObject().apply {
            put("name", myName)
            put("armed", isArmed())
            put("armedAt", armedAt())
            put("paired", peerId != null)
            if (peerId != null) put("peer", JSONObject().put("name", peerName).put("online", now - peerSeenAt <= GuardRules.PEER_FRESH_MS)
                .put("lastSeenAt", peerSeenAt))
            put("alarmActive", now < alarmUntil)
            store.getString(LAST_ALARM_KIND, null)?.let {
                put("lastAlarm", JSONObject().put("kind", it).put("at", store.getLong(LAST_ALARM_AT, 0L)))
            }
            put("subscribers", subscriptions().length())
            put("pairing", hosting?.takeIf { now < it.expiresAt } != null)
            put("powerCut", rules.inPowerCut)
            put("pushKey", pushKey)
        }
    }

    private fun wifiConnected(): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        return manager.allNetworks.any { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun internetAvailable(): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.activeNetwork?.let(manager::getNetworkCapabilities) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    companion object {
        @Volatile var current: TheftGuard? = null

        const val PREF_ARMED = "guard_armed"
        const val PREF_ARMED_AT = "guard_armed_at"
        const val ALARM_SECONDS = 60
        private const val PHOTO_EVERY_S = 2
        private const val CLIP_EVERY_S = 20

        private const val STORE = "theft_guard"
        private const val ID = "id"
        private const val KEY = "key"
        private const val PEER_ID = "peer_id"
        private const val PEER_NAME = "peer_name"
        private const val PEER_IP = "peer_ip"
        private const val VAPID_PRIVATE = "vapid_private"
        private const val VAPID_PUBLIC = "vapid_public"
        private const val SUBSCRIPTIONS = "subscriptions"
        private const val QUEUE = "queue"
        private const val LAST_ALARM_KIND = "last_alarm_kind"
        private const val LAST_ALARM_AT = "last_alarm_at"

        private const val HEARTBEAT_MS = 5_000L
        private const val PEER_SEARCH_AFTER_MS = 20_000L
        private const val SUBS_SYNC_EVERY = 120L // heartbeats: every 10 minutes
        private const val PAIRING_MS = 3 * 60_000L
        private const val MAX_SUBSCRIPTIONS = 20
        private const val MAX_QUEUED = 50
        private const val ALERT_MAX_AGE_MS = 24 * 3600_000L
        private const val ALERT_TTL_SECONDS = 24 * 3600
        private const val PUSH_SUBJECT = "https://github.com/DigitallyRefined/android-ip-camera"
    }
}
