package com.protonp.ot.session

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * What the camera is looking at, inferred from the tiles decoded so far.
 *
 * The scanner never asks the user whether a code is still or live. A still
 * code keeps the same packet in view; a live stream shows a new tile every
 * fraction of a second. The session reads which one it is from that behaviour.
 */
sealed class ScanSignal {
    /** No tile has been read yet. */
    data object Searching : ScanSignal()

    /** A tile is read but has not held long enough to call it still. */
    data object Settling : ScanSignal()

    /** The same tile has stayed in view for [heldMillis]. */
    data class Still(val heldMillis: Long) : ScanSignal()

    /** Tiles keep changing; [tilesPerSecond] is the recent rate. */
    data class Live(val tilesPerSecond: Float) : ScanSignal()
}

/**
 * Classifies a stream of decoded packets as still or live.
 *
 * Each observation is the identity of the decoded packet and when it was
 * read. A packet that stays the same for [stillAfterMillis] is a still code.
 * Two or more changes inside [windowMillis] is a live stream. If no tile has
 * been read for a whole window, the history is discarded because the code
 * has left the frame.
 */
class ScanSignalTracker(
    private val stillAfterMillis: Long = STILL_AFTER_MILLIS,
    private val windowMillis: Long = WINDOW_MILLIS,
    private val liveChanges: Int = LIVE_CHANGES,
) {
    private var currentKey: Long? = null
    private var heldSince = 0L
    private var lastSeen = 0L
    private val changeTimes = ArrayDeque<Long>()

    @Synchronized
    fun observe(key: Long, atMillis: Long): ScanSignal {
        if (currentKey != null && atMillis - lastSeen > windowMillis) {
            currentKey = null
            changeTimes.clear()
        }
        if (key != currentKey) {
            if (currentKey != null) changeTimes.addLast(atMillis)
            currentKey = key
            heldSince = atMillis
        }
        lastSeen = atMillis
        while (changeTimes.isNotEmpty() && atMillis - changeTimes.first() > windowMillis) {
            changeTimes.removeFirst()
        }

        val held = atMillis - heldSince
        return when {
            changeTimes.size >= liveChanges -> ScanSignal.Live(liveRate())
            held >= stillAfterMillis -> ScanSignal.Still(held)
            else -> ScanSignal.Settling
        }
    }

    /** Changes per second between the first and last change in the window. */
    private fun liveRate(): Float {
        val span = changeTimes.last() - changeTimes.first()
        if (span <= 0L) return 0f
        return (changeTimes.size - 1) * 1000f / span
    }

    companion object {
        const val STILL_AFTER_MILLIS = 1_500L
        const val WINDOW_MILLIS = 5_000L
        const val LIVE_CHANGES = 2
    }
}

/**
 * Identity of a fountain packet: the first 64 bits of its SHA-256 digest.
 * Two reads of the same tile give the same key, so repeats can be recognised
 * without comparing the full 2 KB payload.
 */
fun packetKey(packetBytes: ByteArray): Long {
    val digest = MessageDigest.getInstance("SHA-256").digest(packetBytes)
    return ByteBuffer.wrap(digest, 0, 8).long
}
