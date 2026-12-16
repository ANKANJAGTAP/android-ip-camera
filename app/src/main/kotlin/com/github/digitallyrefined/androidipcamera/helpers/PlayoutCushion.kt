package com.github.digitallyrefined.androidipcamera.helpers

/**
 * Keeps a little audio queued in a streaming speaker so packets that arrive unevenly over the
 * network still play as continuous speech.
 *
 * When the speaker has run dry, the next packet is preceded by a short silence: the speech after
 * it then has time to arrive before it is needed. Each time that happens during a talk the cushion
 * grows a little, up to [maxCushionMs], so a slower link (such as a tunnel) settles on a larger
 * cushion. When more than [maxQueuedMs] would be queued, the packet is skipped so the camera never
 * falls far behind the viewer.
 */
internal class PlayoutCushion(
    private val rate: Int,
    startCushionMs: Int = 100,
    private val stepMs: Int = 40,
    private val maxCushionMs: Int = 320,
    maxQueuedMs: Int = 700,
) {
    private var cushionMs = startCushionMs
    private val maxQueuedFrames = rate.toLong() * maxQueuedMs / 1000

    /** Frames handed to the speaker so far, silence included. */
    var framesWritten = 0L
        private set
    var underruns = 0
        private set
    var skippedPackets = 0
        private set
    var receivedFrames = 0L
        private set

    val currentCushionMs: Int get() = cushionMs

    /** Frames the speaker still has to play, given its playback position. */
    fun queued(playedFrames: Long): Long = (framesWritten - playedFrames).coerceAtLeast(0L)

    /**
     * Frames of silence to write before a packet of [packetFrames], or -1 to skip the packet.
     * [playedFrames] is the speaker's playback position in frames.
     */
    fun plan(playedFrames: Long, packetFrames: Int): Int {
        receivedFrames += packetFrames
        val queued = queued(playedFrames)
        if (queued == 0L) {
            if (framesWritten > 0) {
                underruns++
                cushionMs = minOf(maxCushionMs, cushionMs + stepMs)
            }
            return (rate.toLong() * cushionMs / 1000).toInt()
        }
        if (queued + packetFrames > maxQueuedFrames) {
            skippedPackets++
            return -1
        }
        return 0
    }

    fun wrote(frames: Int) {
        framesWritten += frames
    }

    fun summary(): String =
        "${receivedFrames * 1000 / rate} ms received, $underruns gaps, $skippedPackets packets skipped, " +
            "cushion $cushionMs ms"
}
