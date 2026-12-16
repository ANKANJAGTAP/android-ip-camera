package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.SystemClock
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** An authenticated browser call owns the speaker and one echo-cancelled live microphone. */
internal class CameraCallAudio(context: Context, private val log: (String) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    @Volatile private var active: Session? = null

    class Busy : IllegalStateException()
    class AudioModeInUse(val mode: Int) : IllegalStateException()

    @Suppress("DEPRECATION")
    @Synchronized
    fun start(socket: Socket): Session {
        val audio = checkNotNull(manager)
        closeExpired()
        if (active != null) throw Busy()
        val mode = audio.mode
        if (mode != AudioManager.MODE_NORMAL) throw AudioModeInUse(mode)
        check(AcousticEchoCanceler.isAvailable()) { "Device echo cancellation is unavailable" }

        var mic: AudioRecord? = null
        var speaker: AudioTrack? = null
        var effect: AcousticEchoCanceler? = null
        var routed = false
        var modeRequested = false
        val previousSpeaker = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) audio.isSpeakerphoneOn else false

        fun restore() {
            if (routed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { audio.clearCommunicationDevice() }
            } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                runCatching { audio.isSpeakerphoneOn = previousSpeaker }
            }
            if (modeRequested) {
                // Android can report MODE_NORMAL as soon as capture stops even while our
                // request is still registered. Explicitly remove it from the mode owner stack.
                runCatching { audio.mode = AudioManager.MODE_NORMAL }
            }
        }

        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            modeRequested = true
            check(audio.mode == AudioManager.MODE_IN_COMMUNICATION) { "Communication audio mode is unavailable" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val output = audio.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                routed = output != null && audio.setCommunicationDevice(output)
                check(routed) { "The call cannot use the phone speaker" }
            } else {
                audio.isSpeakerphoneOn = true
            }

            val inputBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(inputBuffer > 0)
            mic = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(inputBuffer * 2, FRAME_BYTES),
            )
            check(mic.state == AudioRecord.STATE_INITIALIZED) { "Call mic is unavailable" }
            effect = checkNotNull(AcousticEchoCanceler.create(mic.audioSessionId))
            if (!effect.enabled) check(effect.setEnabled(true) == AcousticEchoCanceler.SUCCESS)
            check(effect.enabled) { "Device echo cancellation did not start" }
            val outputBuffer = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(outputBuffer > 0)
            speaker = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                // Room for a full second: PlayoutCushion keeps at most 0.7 s queued, so a
                // packet that lands right after a network stall never blocks the writer.
                .setBufferSizeInBytes(maxOf(outputBuffer, RATE * 2))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            check(speaker.state == AudioTrack.STATE_INITIALIZED) { "Call speaker is unavailable" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) speaker.setStartThresholdInFrames(RATE / 50)
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            speaker.play()
            return Session(socket, mic, speaker, effect, ::restore).also {
                active = it
                log("Call audio started with Android echo cancellation")
            }
        } catch (failure: Exception) {
            runCatching { mic?.stop() }
            runCatching { effect?.release() }
            runCatching { mic?.release() }
            runCatching { speaker?.release() }
            restore()
            throw failure
        }
    }

    fun current(): Session? = active

    @Synchronized
    fun closeExpired() {
        val session = active ?: return
        if (SystemClock.elapsedRealtime() - session.lastPacketAt > IDLE_MS) {
            log("Call audio timed out waiting for viewer microphone packets")
            close(session)
        }
    }

    @Synchronized
    fun close(session: Session? = active) {
        if (session == null || active !== session) return
        session.close()
        active = null
        log("Call audio stopped (viewer microphone: ${session.summary()})")
    }

    class Session(
        private val socket: Socket,
        private val mic: AudioRecord,
        private val speaker: AudioTrack,
        private val effect: AcousticEchoCanceler,
        private val restore: () -> Unit,
    ) {
        val id: String = UUID.randomUUID().toString()
        private val closed = AtomicBoolean()
        private val speakerLock = Any()
        private val cushion = PlayoutCushion(RATE)
        @Volatile var lastPacketAt = SystemClock.elapsedRealtime()
            private set

        fun read(bytes: ByteArray): Int = if (closed.get()) -1 else mic.read(bytes, 0, bytes.size)

        fun summary(): String = synchronized(speakerLock) { cushion.summary() }

        fun write(bytes: ByteArray): Boolean = synchronized(speakerLock) {
            if (closed.get()) return false
            lastPacketAt = SystemClock.elapsedRealtime()
            val played = speaker.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val silence = cushion.plan(played, bytes.size / 2)
            if (silence < 0) return true
            if (silence > 0 && !writeAll(ByteArray(silence * 2))) return false
            writeAll(bytes)
        }

        private fun writeAll(bytes: ByteArray): Boolean {
            var offset = 0
            while (offset < bytes.size) {
                val count = speaker.write(bytes, offset, bytes.size - offset)
                if (count <= 0) return false
                offset += count
                cushion.wrote(count / 2)
            }
            return true
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { socket.close() }
            runCatching { mic.stop() }
            runCatching { effect.release() }
            runCatching { mic.release() }
            synchronized(speakerLock) {
                runCatching { speaker.pause() }
                runCatching { speaker.flush() }
                runCatching { speaker.release() }
            }
            restore()
        }
    }

    companion object {
        const val RATE = 16000
        const val FRAME_BYTES = RATE * 2 / 50 // 20 ms of mono 16-bit PCM
        const val MAX_UPLOAD_BYTES = RATE * 2 / 4
        private const val IDLE_MS = 8000L
    }
}
