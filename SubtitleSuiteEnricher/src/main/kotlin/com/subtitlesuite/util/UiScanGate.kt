package com.subtitlesuite.util

import java.util.concurrent.atomic.AtomicBoolean

/**
 * One in-flight guard for the main-thread player UI scan.
 *
 * The poller and the watchdog both ask for the player snapshot; without a
 * guard, a stalled main thread accumulates one queued scan per tick, each of
 * them walking the FragmentManager and view hierarchy. At most one scan may be
 * pending at a time; the flag is cleared when the posted runnable finishes.
 */
object UiScanGate {
    val inFlight = AtomicBoolean(false)

    /** Returns true only for the caller that starts a scan; others must skip. */
    fun tryBegin(state: AtomicBoolean): Boolean = state.compareAndSet(false, true)
}
