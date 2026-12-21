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

    /** Returns the cached value only while it is still fresh; never loads. */
    @Synchronized
    fun getIfFresh(): T? {
        val cached = value ?: return null
        return if (now() - loadedAt < ttlMs) cached else null
    }

    /**
     * Stores an externally loaded value (e.g. a scan that had to run on the main
     * thread) so later [get] calls reuse it until it expires.
     */
    @Synchronized
    fun put(fresh: T) {
        value = fresh
        loadedAt = now()
    }

    @Synchronized
    fun invalidate() {
        value = null
        loadedAt = Long.MIN_VALUE
    }
}
