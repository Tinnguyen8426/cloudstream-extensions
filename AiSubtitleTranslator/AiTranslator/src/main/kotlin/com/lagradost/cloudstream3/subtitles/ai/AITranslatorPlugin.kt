package com.lagradost.cloudstream3.subtitles.ai

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.subtitles.ai.hook.AITranslatorHook
import com.lagradost.cloudstream3.subtitles.ai.server.AITranslatorLocalServer
import com.lagradost.cloudstream3.subtitles.ai.ui.ManualTranslationButton
import com.lagradost.cloudstream3.subtitles.ai.ui.TranslationProgressHUD
import kotlinx.coroutines.*

/**
 * CloudStream Extension Entrypoint for AI Subtitle Translator.
 *
 * Coordinates extension lifecycle:
 * 1. Initializing persistent configuration from SharedPreferences.
 * 2. Starting embedded loopback HTTP server (127.0.0.1:<ephemeral-port>) for ExoPlayer streaming.
 * 3. Registering pure Kotlin AlertDialog Settings UI dialog launcher.
 * 4. Launching continuous 3-second self-hoisting hook scanner ensuring outermost decorator placement.
 * 5. Cleanly unwrapping provider chains and restoring APIHolder mappings upon unload.
 */
@CloudstreamPlugin
class AITranslatorPlugin : Plugin() {
    companion object {
        private const val TAG = "AITranslatorPlugin"
        private const val HOIST_POLLING_INTERVAL_MS = 3000L
        private const val MANUAL_BUTTON_POLL_INTERVAL_MS = 1000L
        // Fast cadence only while the manual button can be on screen; mirrors the
        // player's ~3s controls auto-hide with imperceptible latency.
        private const val MANUAL_BUTTON_FAST_POLL_INTERVAL_MS = 250L
    }

    private val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var hookPollingJob: Job? = null
    private var manualButtonJob: Job? = null

    override fun load(context: Context) {
        logI(TAG, "Initializing AI Subtitle Translator Plugin...")

        val appCtx = context.applicationContext ?: context
        TranslatorConfig.appContext = appCtx
        AITranslatorHook.appContext = appCtx

        // 1. Initialize persistent configuration from SharedPreferences
        try {
            TranslatorConfig.init(appCtx)
        } catch (e: Throwable) {
            logW(TAG, "Failed initializing TranslatorConfig: ${e.message}")
        }

        // 2. Start embedded HTTP loopback server for ExoPlayer streaming
        try {
            val serverPort = AITranslatorLocalServer.start(appCtx)
            logI(TAG, "AITranslatorLocalServer active on port: $serverPort")
        } catch (e: Throwable) {
            logW(TAG, "Failed starting local loopback server: ${e.message}")
        }

        // 3. Register Settings Dialog launcher
        openSettings = { activityContext ->
            showSettings(activityContext)
        }

        // 4. Initial immediate hook scan & hoist
        try {
            AITranslatorHook.scanAndHoistHooks()
        } catch (e: Throwable) {
            logW(TAG, "Initial hook hoisting encountered: ${e.message}")
        }

        // 5. Launch continuous 3-second self-hoisting hook scanner
        hookPollingJob = pluginScope.launch {
            while (isActive) {
                try {
                    AITranslatorHook.scanAndHoistHooks()
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    logW(TAG, "Hook scanning error: ${e.message}")
                }
                delay(HOIST_POLLING_INTERVAL_MS)
            }
        }

        // 6. Manual-mode overlay driver (fast while interactable; no-ops outside manual mode)
        manualButtonJob = pluginScope.launch {
            while (isActive) {
                try {
                    ManualTranslationButton.sync()
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    logW(TAG, "Manual button sync error: ${e.message}")
                }
                val interval = if (ManualTranslationButton.isFastPollNeeded()) {
                    MANUAL_BUTTON_FAST_POLL_INTERVAL_MS
                } else {
                    MANUAL_BUTTON_POLL_INTERVAL_MS
                }
                delay(interval)
            }
        }
    }

    override fun beforeUnload() {
        logI(TAG, "Unloading AI Subtitle Translator Plugin...")

        // 1. Cancel background polling and active plugin coroutines
        hookPollingJob?.cancel()
        hookPollingJob = null
        manualButtonJob?.cancel()
        manualButtonJob = null
        try {
            ManualTranslationButton.detach()
        } catch (_: Throwable) {}
        try {
            TranslationProgressHUD.dismiss()
        } catch (_: Throwable) {}
        try {
            pluginScope.cancel()
        } catch (_: Throwable) {}

        // 2. Detach all hooks cleanly: restore original provider chain and plugin mappings
        try {
            AITranslatorHook.detachHooks()
        } catch (e: Throwable) {
            logW(TAG, "Error restoring providers during unload: ${e.message}")
        }

        // 3. Stop loopback HTTP server
        try {
            AITranslatorLocalServer.stop()
        } catch (e: Throwable) {
            logW(TAG, "Error stopping local server: ${e.message}")
        }
    }

    /**
     * Invokes the Settings UI Dialog.
     * Uses reflective resolution to invoke AITranslatorSettingsDialog if present (Milestone 5),
     * providing a safe fallback if Milestone 5 is not yet compiled.
     */
    private fun showSettings(context: Context) {
        try {
            val clazz = Class.forName("com.lagradost.cloudstream3.subtitles.ai.ui.AITranslatorSettingsDialog")
            val method = clazz.getMethod("show", Context::class.java)
            method.invoke(null, context)
        } catch (_: ClassNotFoundException) {
            // Milestone 5 stub fallback
            try {
                android.widget.Toast.makeText(
                    context,
                    "AI Subtitle Translator Settings (Configured via SharedPreferences)",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            logW(TAG, "Failed to open settings dialog: ${e.message}")
        }
    }

    private fun logI(tag: String, msg: String) {
        try { Log.i(tag, msg) } catch (_: Throwable) { println("[$tag] [INFO] $msg") }
    }

    private fun logW(tag: String, msg: String) {
        try { Log.w(tag, msg) } catch (_: Throwable) { System.err.println("[$tag] [WARN] $msg") }
    }
}
