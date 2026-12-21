package com.stremio.subenricher

import android.content.Context
import android.content.SharedPreferences

/**
 * SharedPreferences configuration manager for Stremio Subtitle Enricher.
 */
object StremioConfig {
    private const val PREFS_NAME = "stremio_enricher_prefs"
    private const val KEY_LANG_MODE = "lang_mode"
    private const val KEY_CUSTOM_LANGS = "custom_langs"
    private const val KEY_CUSTOM_ADDONS = "custom_addons"
    private const val KEY_SUBSENSE_ENABLED = "subsense_enabled"

    const val MODE_ALL = 0
    const val MODE_VI_EN = 1
    const val MODE_VI_ONLY = 2
    const val MODE_EN_ONLY = 3
    const val MODE_CUSTOM = 4

    var langMode: Int = MODE_VI_EN
        private set
    var customLangs: String = "vi, en"
        private set
    var customAddonsRaw: String = ""
        private set
    var subsenseEnabled: Boolean = true
        private set

    fun init(context: Context) {
        val prefs = getPrefs(context)
        langMode = prefs.getInt(KEY_LANG_MODE, MODE_VI_EN)
        customLangs = prefs.getString(KEY_CUSTOM_LANGS, "vi, en") ?: "vi, en"
        customAddonsRaw = prefs.getString(KEY_CUSTOM_ADDONS, "") ?: ""
        subsenseEnabled = prefs.getBoolean(KEY_SUBSENSE_ENABLED, true)
        applyToScraper()
    }

    fun save(context: Context, mode: Int, customL: String, addons: String, subsense: Boolean = true) {
        langMode = mode
        customLangs = customL
        customAddonsRaw = addons
        subsenseEnabled = subsense

        getPrefs(context).edit().apply {
            putInt(KEY_LANG_MODE, mode)
            putString(KEY_CUSTOM_LANGS, customL)
            putString(KEY_CUSTOM_ADDONS, addons)
            putBoolean(KEY_SUBSENSE_ENABLED, subsense)
            apply()
        }
        applyToScraper()
    }

    fun resetToDefaults(context: Context) {
        save(context, MODE_VI_EN, "vi, en", "", true)
    }

    private fun applyToScraper() {
        StremioSubScraper.activeLanguageFilter = when (langMode) {
            MODE_ALL -> LanguageFilterMode.ALL
            MODE_VI_EN -> LanguageFilterMode.VI_EN
            MODE_VI_ONLY -> LanguageFilterMode.VI_ONLY
            MODE_EN_ONLY -> LanguageFilterMode.EN_ONLY
            MODE_CUSTOM -> LanguageFilterMode.CUSTOM
            else -> LanguageFilterMode.VI_EN
        }
        StremioSubScraper.customLanguageCodes = customLangs
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .toSet()
        StremioSubScraper.customAddonUrls = getCustomAddonsList()
        StremioSubScraper.isSubSenseEnabled = subsenseEnabled
        StremioSubScraper.isKitsuEnabled = com.subtitlesuite.config.SuiteConfig.stremioKitsuEnabled
        StremioSubScraper.isOpenSubtitlesEnabled = com.subtitlesuite.config.SuiteConfig.stremioOpenSubtitlesEnabled
        if (!com.subtitlesuite.config.SuiteConfig.stremioCustomAddonsEnabled) {
            StremioSubScraper.customAddonUrls = emptyList()
        }
    }

    fun isLanguageAllowed(iso2or3: String): Boolean {
        val clean = iso2or3.lowercase().trim()
        return when (langMode) {
            MODE_ALL -> true
            MODE_VI_EN -> clean in setOf("vi", "vie", "en", "eng")
            MODE_VI_ONLY -> clean in setOf("vi", "vie")
            MODE_EN_ONLY -> clean in setOf("en", "eng")
            MODE_CUSTOM -> {
                val allowed = customLangs.split(",").map { it.trim().lowercase() }.filter { it.isNotBlank() }
                allowed.isEmpty() || clean in allowed
            }
            else -> true
        }
    }

    fun getCustomAddonsList(): List<String> {
        return customAddonsRaw.lines()
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
