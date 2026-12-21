package com.subtitlesuite.util

import com.lagradost.cloudstream3.SubtitleFile

/**
 * Fixed-capacity queue for subtitle tracks held back during player boot.
 *
 * Oldest entries are dropped on overflow so the newest (most relevant) track
 * always survives, and [drain] atomically hands the whole batch to the caller.
 */
class BoundedTrackQueue(private val max: Int) {
    private val items = java.util.ArrayDeque<SubtitleFile>()
    private val lock = Any()

    /** Adds [track]; returns true when an older track had to be dropped. */
    fun offer(track: SubtitleFile): Boolean {
        synchronized(lock) {
            var dropped = false
            if (max <= 0) return false
            while (items.size >= max) {
                items.removeFirst()
                dropped = true
            }
            items.addLast(track)
            return dropped
        }
    }

    fun drain(): List<SubtitleFile> = synchronized(lock) {
        val copy = items.toList()
        items.clear()
        copy
    }

    val size: Int
        get() = synchronized(lock) { items.size }
}
