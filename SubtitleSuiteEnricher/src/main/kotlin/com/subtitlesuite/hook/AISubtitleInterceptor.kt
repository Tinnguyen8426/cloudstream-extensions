package com.subtitlesuite.hook

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.subtitles.ai.hook.MediaContextManager
import com.lagradost.cloudstream3.subtitles.ai.models.MediaContext
import com.lagradost.cloudstream3.subtitles.ai.session.AITranslationSession
import com.lagradost.cloudstream3.subtitles.ai.ui.ManualTranslationButton
import com.lagradost.cloudstream3.subtitles.ai.ui.PlayerSubtitleBridge
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Bridges the unified subtitle discovery pipeline with the AI translation session.
 */
class AISubtitleInterceptor private constructor(
    val providerName: String,
    val mediaPayload: String,
    val isManualMode: Boolean,
    private val playerSubtitleCallback: (SubtitleFile) -> Unit,
    private val session: AITranslationSession
) {
    companion object {
        private const val TAG = "AISubtitleInterceptor"

        @Volatile
        var activeSession: AITranslationSession? = null
            private set

        fun create(
            providerName: String,
            mediaPayload: String,
            playerSubtitleCallback: (SubtitleFile) -> Unit,
            context: Context?,
            mediaContext: MediaContext?
        ): AISubtitleInterceptor {
            cancelActiveSession()
            val isManualMode = TranslatorConfig.translationMode == TranslatorConfig.MODE_MANUAL

            val onInterimTrack: (SubtitleFile) -> Unit = { sf ->
                try {
                    logI("Interim AI track auto-switch: '${sf.lang}' -> ${sf.url}")
                    PlayerSubtitleBridge.addAndPrefer(sf)
                } catch (t: Throwable) {
                    logW("Interim track switch failed: ${t.message}")
                }
            }
            val onFinalTrack: (SubtitleFile) -> Unit = { sf ->
                try {
                    if (isManualMode || PlayerSubtitleBridge.isPreferredOwnAiTrack()) {
                        logI("Final track auto-switch (manual=$isManualMode): '${sf.lang}'")
                        PlayerSubtitleBridge.addAndPrefer(sf)
                    } else {
                        logI("Final track emitted without auto-switch (viewer on a non-AI track).")
                    }
                } catch (t: Throwable) {
                    logW("Final track switch failed: ${t.message}")
                }
            }

            val session = AITranslationSession(
                mediaPayload = mediaPayload,
                targetLang = TranslatorConfig.targetLanguage,
                playerSubtitleCallback = playerSubtitleCallback,
                context = context,
                mediaContext = mediaContext,
                manual = isManualMode,
                playerDurationProvider = {
                    try { PlayerSubtitleBridge.duration() } catch (_: Throwable) { null }
                },
                onInterimTrack = onInterimTrack,
                onFinalTrack = onFinalTrack,
                aliasKey = MediaContextManager.buildAliasKey(
                    provider = providerName,
                    data = mediaPayload,
                    targetLang = TranslatorConfig.targetLanguage,
                    model = TranslatorConfig.getEffectiveModel()
                )
            )
            activeSession = session
            return AISubtitleInterceptor(providerName, mediaPayload, isManualMode, playerSubtitleCallback, session)
        }

        fun cancelActiveSession() {
            try { activeSession?.cancelSession() } catch (_: Throwable) {}
            activeSession = null
        }

        private fun logI(msg: String) {
            try { Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG] [INFO] $msg") }
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: Throwable) { System.err.println("[$TAG] [WARN] $msg") }
        }
    }

    private val candidateCount = AtomicInteger(0)
    private val firstAcceptedCandidate = AtomicReference<SubtitleFile?>(null)
    val capturedLinks = CopyOnWriteArrayList<ExtractorLink>()

    /** Accepted candidates so far (0 means the session has no work queued). */
    val acceptedCandidateCount: Int
        get() = try { session.acceptedCandidateCount } catch (_: Throwable) { 0 }

    /** True while a translation job is actually running. */
    val translationActive: Boolean
        get() = try { session.isTranslationActive } catch (_: Throwable) { false }

    fun beginLoadLinksWindow() {
        try { session.beginLoadLinksWindow() } catch (_: Throwable) {}
    }

    fun endLoadLinksWindow() {
        try {
            val delayMs = com.subtitlesuite.config.LowRamPolicy
                .deferralFor(com.subtitlesuite.config.SuiteConfig.liteModeEnabled)
            session.endLoadLinksWindowDeferred(delayMs)
        } catch (_: Throwable) {
            try { session.endLoadLinksWindowNow() } catch (_: Throwable) {}
        }
    }

    fun attachManualButtonIfManual() {
        if (!isManualMode) return
        try { ManualTranslationButton.attach(session) } catch (_: Throwable) {}
    }

    fun intercept(subFile: SubtitleFile) {
        if (isManualMode) {
            try {
                playerSubtitleCallback(subFile)
            } catch (t: Throwable) {
                logW("Player subtitle callback threw: ${t.message}")
            }
            return
        }

        candidateCount.incrementAndGet()
        logI("Intercepted subtitle from '$providerName': lang='${subFile.lang}', url='${subFile.url}'")

        // Path 1: synchronous 0ms passthrough to player.
        try {
            playerSubtitleCallback(subFile)
        } catch (t: Throwable) {
            logW("Player subtitle callback threw: ${t.message}")
        }

        // Path 2: asynchronous candidate recognition and AI session queueing.
        try {
            val accepted = session.queueCandidate(subFile)
            if (accepted) {
                firstAcceptedCandidate.compareAndSet(null, subFile)
            }
        } catch (t: Throwable) {
            logW("Session queueCandidate threw: ${t.message}")
        }
    }

    fun recordExtractorLink(link: ExtractorLink) {
        capturedLinks.add(link)
        try { session.recordExtractorLink(link) } catch (_: Throwable) {}
    }

    fun onBaseFinished(result: Boolean) {
        if (isManualMode) {
            logI("Manual mode passthrough finished for '$providerName' (result=$result). Awaiting Translate button.")
            try { ManualTranslationButton.syncSoon() } catch (_: Throwable) {}
            return
        }

        val accepted = try { session.acceptedCandidateCount } catch (_: Throwable) { 0 }
        logI("Base provider '$providerName' finished (result=$result, candidateCount=${candidateCount.get()}, accepted=$accepted)")

        try { ManualTranslationButton.attach(session) } catch (_: Throwable) {}
        if (!session.isCancelled && !session.isTargetLanguageBypassed) {
            try {
                session.serveAliasIfAvailable("loadLinks-done")
            } catch (t: Throwable) {
                logW("Alias serve after loadLinks failed: ${t.message}")
            }
        }
        try { ManualTranslationButton.syncSoon() } catch (_: Throwable) {}
    }

    fun onSourcesSettled(season: Int?, episode: Int?) {
        if (isManualMode) return
        if (session.isCancelled || session.isTargetLanguageBypassed) return

        val syncCandidate = firstAcceptedCandidate.get()
        if (syncCandidate != null) {
            try {
                session.preAnnounceIfNeeded(syncCandidate)
            } catch (t: Throwable) {
                logW("Pre-announce failed: ${t.message}")
            }
        }

        val accepted = try { session.acceptedCandidateCount } catch (_: Throwable) { 0 }
        if (accepted == 0) {
            logI("Provider '$providerName' produced 0 accepted candidates. Launching episode-aware fallback discovery (ep=$episode, season=$season) across ${capturedLinks.size} video links.")
            try {
                session.launchSourceFallbackDiscovery(
                    capturedLinks,
                    MediaContextManager.currentImdbId,
                    season,
                    episode
                )
            } catch (t: Throwable) {
                logW("Fallback discovery launch failed: ${t.message}")
            }
        }
        try { ManualTranslationButton.syncSoon() } catch (_: Throwable) {}
    }

    fun cancel() {
        try { session.cancelSession() } catch (_: Throwable) {}
        if (activeSession === session) activeSession = null
    }

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG] [INFO] $msg") }
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) { System.err.println("[$TAG] [WARN] $msg") }
    }
}
