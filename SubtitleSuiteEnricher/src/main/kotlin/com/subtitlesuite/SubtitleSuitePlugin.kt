package com.subtitlesuite

import android.content.Context
import android.util.Log
import com.anime47.enricher.Anime47Auth
import com.anime47.enricher.Anime47Provider
import com.anime47.enricher.Anime47Scraper
import com.kitsunekko.enricher.KitsunekkoLocalServer
import com.kitsunekko.enricher.KitsunekkoScraper
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.subtitles.ai.hook.MediaContextManager
import com.lagradost.cloudstream3.subtitles.ai.server.AITranslatorLocalServer
import com.lagradost.cloudstream3.subtitles.ai.ui.ManualTranslationButton
import com.lagradost.cloudstream3.subtitles.ai.ui.PlayerSubtitleBridge
import com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD
import com.stremio.subenricher.StremioConfig
import com.stremio.subenricher.StremioSubScraper
import com.subtitlesuite.hook.AISubtitleInterceptor
import com.subtitlesuite.hook.MediaInfoStore
import com.subtitlesuite.hook.UnifiedSubtitleHook
import com.subtitlesuite.ui.SuiteSettingsDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Single CloudStream extension entrypoint bundling Stremio, Kitsunekko, Anime47 and AI translation.
 */
@CloudstreamPlugin
class SubtitleSuitePlugin : Plugin() {
    companion object {
        private const val TAG = "SubtitleSuitePlugin"
    }

    private val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var manualButtonJob: Job? = null

    override fun load(context: Context) {
        logI("Initializing Subtitle Suite Plugin...")
        val appCtx = try { context.applicationContext ?: context } catch (_: Throwable) { context }

        try {
            TranslatorConfig.appContext = appCtx
            TranslatorConfig.init(appCtx)
        } catch (t: Throwable) {
            logW("Failed initializing TranslatorConfig: ${t.message}")
        }

        try { com.subtitlesuite.config.SuiteConfig.init(appCtx) } catch (t: Throwable) {
            logW("Failed initializing SuiteConfig: ${t.message}")
        }
        try { com.subtitlesuite.config.SuiteDiagnostics.init(appCtx) } catch (_: Throwable) {}
        com.subtitlesuite.config.SuiteDiagnostics.mark("plugin:load")
        try {
            // The system tells us when memory is tight (LMK pressure); without this
            // listener a silent kill leaves no trace of how close we were.
            appCtx.registerComponentCallbacks(object : android.content.ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    try {
                        com.subtitlesuite.config.SuiteDiagnostics.mark(
                            com.subtitlesuite.config.LowRamPolicy.trimLine(level)
                        )
                    } catch (_: Throwable) {}
                }
                override fun onLowMemory() {
                    try {
                        com.subtitlesuite.config.SuiteDiagnostics.mark(
                            com.subtitlesuite.config.LowRamPolicy.trimLine(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
                        )
                    } catch (_: Throwable) {}
                }
                override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}
            })
        } catch (_: Throwable) {}

        try { StremioConfig.init(appCtx) } catch (t: Throwable) {
            logW("Failed initializing StremioConfig: ${t.message}")
        }

        try { Anime47Auth.initFromPreferences(appCtx) } catch (t: Throwable) {
            logW("Failed initializing Anime47Auth: ${t.message}")
        }

        // Log in ahead of playback: on the TV one login takes ~4 s and used to
        // run inside the 6 s source window, so Anime47 lost its token whenever
        // other sources competed for CPU. Warming it here makes the token a
        // cache hit at scrape time.
        if (com.subtitlesuite.config.SuiteConfig.anime47SubtitlesEnabled) {
            pluginScope.launch {
                try {
                    val token = Anime47Auth.getValidToken()
                    com.subtitlesuite.config.SuiteDiagnostics.mark(
                        if (token != null) "anime47:token-ready" else "anime47:login-fail"
                    )
                } catch (_: Throwable) {}
            }
        }

        if (com.subtitlesuite.config.SuiteConfig.kitsunekkoEnabled) {
            try { KitsunekkoScraper.init(appCtx) } catch (t: Throwable) {
                logW("Failed initializing KitsunekkoScraper: ${t.message}")
            }
        }

        if (com.subtitlesuite.config.LowRamPolicy.shouldStartLocalServer(
                aiEnabled = TranslatorConfig.isEnabled,
                hasApiKey = TranslatorConfig.apiKey.isNotBlank(),
                hasCustomUrl = TranslatorConfig.customBaseUrl.isNotBlank()
            )) {
            try {
                val aiPort = AITranslatorLocalServer.start(appCtx)
                logI("AITranslatorLocalServer active on port: $aiPort")
            } catch (t: Throwable) {
                logW("Failed starting AITranslatorLocalServer: ${t.message}")
            }
        }

        if (com.subtitlesuite.config.SuiteConfig.kitsunekkoEnabled) {
            try {
                val kitsuPort = KitsunekkoLocalServer.start(appCtx)
                logI("KitsunekkoLocalServer active on port: $kitsuPort")
            } catch (t: Throwable) {
                logW("Failed starting KitsunekkoLocalServer: ${t.message}")
            }
        }

        try {
            registerMainAPI(Anime47Provider())
        } catch (t: Throwable) {
            logW("Failed registering Anime47Provider: ${t.message}")
        }

        openSettings = { activityContext ->
            SuiteSettingsDialog.show(activityContext)
        }

        if (com.subtitlesuite.config.SuiteConfig.anySubtitleSourceEnabled() || TranslatorConfig.isEnabled) {
            try {
                UnifiedSubtitleHook.attach(appCtx)
            } catch (t: Throwable) {
                logW("Failed attaching UnifiedSubtitleHook: ${t.message}")
            }
        }

        startBootWatchdog()

        if (TranslatorConfig.isEnabled) {
            manualButtonJob = pluginScope.launch {
                var lastScanDecision: Boolean? = null
                while (isActive) {
                    val profile = com.subtitlesuite.config.LowRamPolicy
                        .profileFor(com.subtitlesuite.config.SuiteConfig.liteModeEnabled)
                    val sessionActive = try {
                        AISubtitleInterceptor.activeSession != null || TranslationProgressHUD.isShowing()
                    } catch (_: Throwable) {
                        false
                    }
                    val manualVisible = try { ManualTranslationButton.isFastPollNeeded() } catch (_: Throwable) { false }
                    val needsScan = com.subtitlesuite.config.LowRamPolicy.pollNeedsUiScan(
                        liteMode = com.subtitlesuite.config.SuiteConfig.liteModeEnabled,
                        sessionActive = sessionActive,
                        manualButtonVisible = manualVisible,
                        bootGuardActive = try { PlayerSubtitleBridge.bootGuardActive() } catch (_: Throwable) { true }
                    )
                    if (lastScanDecision != needsScan) {
                        lastScanDecision = needsScan
                        com.subtitlesuite.config.SuiteDiagnostics.mark(if (needsScan) "poll:on" else "poll:off")
                    }
                    if (!needsScan) {
                        // Nothing from this suite can be on screen; do not walk the
                        // FragmentManager while the player boots on a weak device.
                        delay(profile.pollIntervalMs)
                        continue
                    }
                    val ui = try {
                        PlayerSubtitleBridge.readPlayerUiStateCooperative()
                    } catch (_: Throwable) {
                        PlayerSubtitleBridge.PlayerUiState(false, true)
                    }
                    val mayPoll = try {
                        com.subtitlesuite.config.LowRamPolicy.shouldPollManualButton(
                            liteMode = com.subtitlesuite.config.SuiteConfig.liteModeEnabled,
                            bootGuardActive = PlayerSubtitleBridge.bootGuardActive(),
                            playerActive = ui.active
                        )
                    } catch (_: Throwable) {
                        true
                    }
                    if (mayPoll) {
                        try {
                            ManualTranslationButton.sync()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            logW("Manual button sync error: ${e.message}")
                        }
                    }
                    val interval = try {
                        if (ManualTranslationButton.isFastPollNeeded()) profile.fastPollIntervalMs
                        else profile.pollIntervalMs
                    } catch (_: Throwable) {
                        profile.pollIntervalMs
                    }
                    delay(interval)
                }
            }
        }

        logI("Subtitle Suite Plugin loaded (stremioMode=${StremioConfig.langMode}, addons=${StremioConfig.getCustomAddonsList().size}, subsense=${StremioSubScraper.isSubSenseEnabled})")
    }

    private fun startBootWatchdog() {
        pluginScope.launch {
            try {
                var lastVerdict: String? = null
                var playerSeen = false
                while (isActive) {
                    delay(3000L)
                    // Keeps watching for the whole plugin lifetime: at load time no boot
                    // window exists yet, so an idle exit would kill it before playback.
                    val guardActive = PlayerSubtitleBridge.bootGuardActive()
                    val reloadPending = PlayerSubtitleBridge.reloadRequestedSinceBoot()
                    if (!guardActive && !reloadPending) {
                        lastVerdict = null
                        playerSeen = false
                        continue
                    }
                    val active = try {
                        PlayerSubtitleBridge.readPlayerUiStateCooperative().active
                    } catch (_: Throwable) {
                        false
                    }
                    // First proof that the player fragment exists inside this boot
                    // window: the crash log then separates "player never started"
                    // from "player started and the process died later".
                    if (guardActive && active && !playerSeen) {
                        playerSeen = true
                        com.subtitlesuite.config.SuiteDiagnostics.mark("player:seen")
                    } else if (playerSeen && !active) {
                        // The player fragment was there and is gone: either the user
                        // left or the player crashed its own view. Recorded once.
                        playerSeen = false
                        com.subtitlesuite.config.SuiteDiagnostics.mark("player:left")
                    }
                    val verdict = com.subtitlesuite.config.LowRamPolicy.watchdogVerdict(
                        bootGuardActive = guardActive,
                        playerActive = active,
                        reloadRequested = reloadPending
                    )
                    if (verdict == "wait" || verdict == "idle" || verdict == lastVerdict) continue
                    lastVerdict = verdict
                    com.subtitlesuite.config.SuiteDiagnostics.mark(verdict)
                    PlayerSubtitleBridge.clearReloadRequested()
                }
            } catch (_: Throwable) {}
        }
    }

    override fun beforeUnload() {
        logI("Unloading Subtitle Suite Plugin...")

        manualButtonJob?.cancel()
        manualButtonJob = null
        try { ManualTranslationButton.detach() } catch (_: Throwable) {}
        try { TranslationProgressHUD.dismiss() } catch (_: Throwable) {}
        try { AISubtitleInterceptor.cancelActiveSession() } catch (_: Throwable) {}
        try { pluginScope.cancel() } catch (_: Throwable) {}

        try { UnifiedSubtitleHook.detach() } catch (t: Throwable) {
            logW("Failed detaching UnifiedSubtitleHook: ${t.message}")
        }

        try { AITranslatorLocalServer.stop() } catch (t: Throwable) {
            logW("Failed stopping AITranslatorLocalServer: ${t.message}")
        }
        try { KitsunekkoLocalServer.stop() } catch (t: Throwable) {
            logW("Failed stopping KitsunekkoLocalServer: ${t.message}")
        }

        try { StremioSubScraper.clearCaches() } catch (_: Throwable) {}
        try { Anime47Scraper.clearCaches() } catch (_: Throwable) {}
        try { KitsunekkoScraper.clearMemoryCache() } catch (_: Throwable) {}
        try { MediaInfoStore.clear() } catch (_: Throwable) {}
        try { MediaContextManager.clear() } catch (_: Throwable) {}

        logI("Subtitle Suite Plugin unloaded")
    }

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG] [INFO] $msg") }
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) { System.err.println("[$TAG] [WARN] $msg") }
    }
}
