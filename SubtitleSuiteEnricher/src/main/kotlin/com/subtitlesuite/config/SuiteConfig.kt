package com.subtitlesuite.config

import android.content.Context

/**
 * Persistent on/off switches for every subtitle source and deep-intervention
 * feature of the suite. A switch that is off means the feature is never
 * initialized, never started and never called.
 *
 * Defaults preserve the previous always-on behavior on capable devices; lite
 * mode is pre-suggested for constrained devices (see [LowRamPolicy]).
 */
object SuiteConfig {
    private const val PREFS_NAME = "subtitle_suite_prefs"

    private const val KEY_ANIME47 = "anime47_subtitles_enabled"
    private const val KEY_KITSUNEKKO = "kitsunekko_enabled"
    private const val KEY_STREMIO = "stremio_enabled"
    private const val KEY_STREMIO_KITSU = "stremio_kitsu_enabled"
    private const val KEY_STREMIO_OPENSUBS = "stremio_opensubtitles_enabled"
    private const val KEY_STREMIO_CUSTOM = "stremio_custom_addons_enabled"
    private const val KEY_AUTO_SWITCH = "auto_switch_ai_track_enabled"
    private const val KEY_FALLBACK = "fallback_discovery_enabled"
    private const val KEY_LITE = "lite_mode_enabled"
    private const val KEY_DIAGNOSTICS = "diagnostics_enabled"
    private const val KEY_DEFER_EMISSION = "defer_subtitle_emission_enabled"

    @Volatile var anime47SubtitlesEnabled: Boolean = true
    @Volatile var kitsunekkoEnabled: Boolean = true
    @Volatile var stremioEnabled: Boolean = true
    @Volatile var stremioKitsuEnabled: Boolean = true
    @Volatile var stremioOpenSubtitlesEnabled: Boolean = true
    @Volatile var stremioCustomAddonsEnabled: Boolean = true
    @Volatile var autoSwitchToAiTrackEnabled: Boolean = true
    @Volatile var fallbackDiscoveryEnabled: Boolean = true
    @Volatile var liteModeEnabled: Boolean = false
    @Volatile var diagnosticsEnabled: Boolean = false
    @Volatile var deferSubtitleEmissionEnabled: Boolean = true

    /**
     * Loads persisted switches. When lite mode was never chosen, it is
     * pre-suggested from the device's RAM class and persisted immediately.
     */
    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        anime47SubtitlesEnabled = prefs.getBoolean(KEY_ANIME47, true)
        kitsunekkoEnabled = prefs.getBoolean(KEY_KITSUNEKKO, true)
        stremioEnabled = prefs.getBoolean(KEY_STREMIO, true)
        stremioKitsuEnabled = prefs.getBoolean(KEY_STREMIO_KITSU, true)
        stremioOpenSubtitlesEnabled = prefs.getBoolean(KEY_STREMIO_OPENSUBS, true)
        stremioCustomAddonsEnabled = prefs.getBoolean(KEY_STREMIO_CUSTOM, true)
        autoSwitchToAiTrackEnabled = prefs.getBoolean(KEY_AUTO_SWITCH, true)
        fallbackDiscoveryEnabled = prefs.getBoolean(KEY_FALLBACK, true)
        diagnosticsEnabled = prefs.getBoolean(KEY_DIAGNOSTICS, false)
        deferSubtitleEmissionEnabled = prefs.getBoolean(KEY_DEFER_EMISSION, true)
        liteModeEnabled = if (prefs.contains(KEY_LITE)) {
            prefs.getBoolean(KEY_LITE, false)
        } else {
            suggestLiteMode(context).also { suggestion ->
                prefs.edit().putBoolean(KEY_LITE, suggestion).apply()
            }
        }
    }

    /** Reads the device RAM class without ever throwing. */
    fun suggestLiteMode(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                ?: return false
            val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
            LowRamPolicy.shouldSuggestLiteMode(am.isLowRamDevice, am.memoryClass, maxHeapMb)
        } catch (_: Throwable) {
            false
        }
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().apply {
            putBoolean(KEY_ANIME47, anime47SubtitlesEnabled)
            putBoolean(KEY_KITSUNEKKO, kitsunekkoEnabled)
            putBoolean(KEY_STREMIO, stremioEnabled)
            putBoolean(KEY_STREMIO_KITSU, stremioKitsuEnabled)
            putBoolean(KEY_STREMIO_OPENSUBS, stremioOpenSubtitlesEnabled)
            putBoolean(KEY_STREMIO_CUSTOM, stremioCustomAddonsEnabled)
            putBoolean(KEY_AUTO_SWITCH, autoSwitchToAiTrackEnabled)
            putBoolean(KEY_FALLBACK, fallbackDiscoveryEnabled)
            putBoolean(KEY_LITE, liteModeEnabled)
            putBoolean(KEY_DIAGNOSTICS, diagnosticsEnabled)
            putBoolean(KEY_DEFER_EMISSION, deferSubtitleEmissionEnabled)
            apply()
        }
    }

    /** True when at least one subtitle source is enabled. */
    fun anySubtitleSourceEnabled(): Boolean =
        anime47SubtitlesEnabled || kitsunekkoEnabled || stremioEnabled
}
