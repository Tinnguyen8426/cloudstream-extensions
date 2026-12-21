package com.subtitlesuite.util

/**
 * One-slot time-to-live cache used by the player poller so expensive reflective
 * scans run at most once per [ttlMs] instead of on every tick.
 */
class TtlValue<T>(
    private val ttlMs: Long,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile private var value: T? = null
    @Volatile private var loadedAt: Long = Long.MIN_VALUE

    @Synchronized
    fun get(load: () -> T): T {
        val t = now()
        val cached = value
        if (cached != null && t - loadedAt < ttlMs) return cached
        val fresh = load()
        value = fresh
        loadedAt = t
        return fresh
    }

    @Synchronized
    fun invalidate() {
        value = null
        loadedAt = Long.MIN_VALUE
    }
}
