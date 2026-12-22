package com.lagradost.cloudstream3.subtitles.ai.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.subtitles.ai.session.AITranslationSession
import java.lang.ref.WeakReference

/**
 * Floating overlay for the player: [Dịch] (manual mode) and [Xuất] (export cached SRT).
 * Follows the player's own controls visibility; programmatic views (no XML), top-left,
 * non-focusable for TV D-Pad, WeakReferences + main-thread-only view mutations.
 */
object ManualTranslationButton {
    private const val TAG = "ManualTranslationButton"
    private const val VIEW_TAG = "AITranslatorManualTranslateButton"
    private const val VIEW_TAG_TRANSLATE = "AITranslatorManualTranslateChild"
    private const val VIEW_TAG_EXPORT = "AITranslatorManualExportChild"
    private const val COLOR_BG = 0xE626A69A.toInt()
    private const val COLOR_BG_BUSY = 0xE6555566.toInt()
    private const val COLOR_BORDER = 0x66FFFFFF
    private const val COLOR_TEXT = 0xFFFFFFFF.toInt()

    private var activityRef: WeakReference<Activity>? = null
    private var containerRef: WeakReference<LinearLayout>? = null
    private var translateViewRef: WeakReference<TextView>? = null
    private var exportViewRef: WeakReference<TextView>? = null
    private var sessionRef: WeakReference<AITranslationSession>? = null
    private var lastSyncState: String? = null
    // Hysteresis: hide only after this many consecutive "controls hidden" ticks so a
    // one-tick isShowing glitch (buffering/retry flash) cannot make the pill blink.
    private var uiHiddenTicks = 0
    private val UI_HIDE_DEBOUNCE_TICKS = 3

    fun attach(session: AITranslationSession) {
        sessionRef = WeakReference(session)
        sync()
    }

    fun syncSoon() = sync()

    /**
     * Cheap cadence hint for the plugin poller: fast ticks only while the interactive
     * manual button can be on screen.
     */
    fun isFastPollNeeded(): Boolean = TranslatorConfig.isEnabled &&
        TranslatorConfig.translationMode == TranslatorConfig.MODE_MANUAL &&
        sessionRef?.get() != null

    /**
     * Idempotent tick; installs/updates the overlay and mirrors the player's controls visibility.
     */
    fun sync() {
        if (!TranslatorConfig.isEnabled && sessionRef?.get() == null) return
        postMain {
            try {
                if (!TranslatorConfig.isEnabled) {
                    logStateTransition("disabled", null, null, null)
                    detachInternal()
                    return@postMain
                }
                val session = sessionRef?.get()
                if (session == null) {
                    logStateTransition("no-session", null, null, null)
                    detachInternal()
                    return@postMain
                }
                val manual = TranslatorConfig.translationMode == TranslatorConfig.MODE_MANUAL
                val exportAvailable = session.cachedExportFile() != null
                if (!manual && !exportAvailable) {
                    logStateTransition("auto-idle", null, null, null)
                    detachInternal()
                    return@postMain
                }
                val act = currentActivity()
                if (act == null) {
                    logStateTransition("no-activity", false, null, null)
                    detachInternal()
                    return@postMain
                }
                val ui = try {
                    PlayerSubtitleBridge.readPlayerUiStateCached()
                } catch (_: Throwable) {
                    PlayerSubtitleBridge.PlayerUiState(false, true)
                }
                logStateTransition(
                    if (manual) "manual" else "auto-export",
                    true,
                    ui.active,
                    if (ui.active) PlayerSubtitleBridge.activePlayerFragmentClass() else null,
                    ui.uiVisible
                )
                if (!ui.active) {
                    detachInternal()
                    return@postMain
                }
                val container = ensureView(act) ?: return@postMain
                if (ui.uiVisible) uiHiddenTicks = 0 else uiHiddenTicks++
                val shouldShow = ui.uiVisible || uiHiddenTicks < UI_HIDE_DEBOUNCE_TICKS
                container.visibility = if (shouldShow) View.VISIBLE else View.GONE
                updateState(session, manual, exportAvailable)
            } catch (t: Throwable) {
                logW("sync failed: ${t.message}")
            }
        }
    }

    private fun logStateTransition(
        reason: String,
        activity: Boolean?,
        playerActive: Boolean?,
        playerClass: String?,
        uiVisible: Boolean? = null
    ) {
        val state = "reason=$reason, activity=$activity, playerActive=$playerActive, playerClass=$playerClass, uiVisible=$uiVisible, view=${containerRef?.get() != null}"
        if (state != lastSyncState) {
            lastSyncState = state
            logI("sync state -> $state")
        }
    }

    /**
     * Fully removes the overlay and releases the session reference (plugin unload).
     */
    fun detach() {
        postMain {
            detachInternal()
            sessionRef = null
            activityRef = null
        }
    }

    private fun detachInternal() {
        try {
            val view = containerRef?.get()
            if (view != null) {
                try {
                    (view.parent as? ViewGroup)?.removeView(view)
                } catch (_: Throwable) {}
            } else {
                // A stale copy can outlive a plugin reload; remove it by tag so it cannot stick.
                val stray = try {
                    val decor = currentActivity()?.window?.decorView as? ViewGroup
                    decor?.findViewWithTag<View>(VIEW_TAG)
                } catch (_: Throwable) {
                    null
                }
                if (stray != null) {
                    try {
                        (stray.parent as? ViewGroup)?.removeView(stray)
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
        } finally {
            containerRef = null
            translateViewRef = null
            exportViewRef = null
            activityRef = null
            uiHiddenTicks = 0
        }
    }

    private fun currentActivity(): Activity? = try { CommonActivity.activity } catch (_: Throwable) { null }

    private fun ensureView(activity: Activity): LinearLayout? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val decor = try {
            activity.window?.decorView as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return null

        val existing = try {
            decor.findViewWithTag<View>(VIEW_TAG) as? LinearLayout
        } catch (_: Throwable) {
            null
        }
        if (existing != null) {
            activityRef = WeakReference(activity)
            containerRef = WeakReference(existing)
            translateViewRef = WeakReference(existing.findViewWithTag(VIEW_TAG_TRANSLATE) as? TextView ?: return null)
            exportViewRef = WeakReference(existing.findViewWithTag(VIEW_TAG_EXPORT) as? TextView ?: return null)
            return existing
        }

        val density = try { activity.resources.displayMetrics.density } catch (_: Throwable) { 1.0f }
        val padH = (14 * density).toInt().coerceAtLeast(8)
        val padV = (7 * density).toInt().coerceAtLeast(4)

        val translateButton = TextView(activity).apply {
            tag = VIEW_TAG_TRANSLATE
            text = "Dịch"
            textSize = 13f
            paint.isFakeBoldText = true
            setTextColor(COLOR_TEXT)
            setPadding(padH, padV, padH, padV)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            background = buildBackground(activity, busy = false)
            try { elevation = 6 * density } catch (_: Throwable) {}
            setOnClickListener { onTranslateClicked() }
            setOnLongClickListener {
                onTranslateLongClicked()
                true
            }
        }

        val exportButton = TextView(activity).apply {
            tag = VIEW_TAG_EXPORT
            text = "Xuất"
            textSize = 13f
            paint.isFakeBoldText = true
            setTextColor(COLOR_TEXT)
            setPadding(padH, padV, padH, padV)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            visibility = View.GONE
            background = buildBackground(activity, busy = false)
            try { elevation = 6 * density } catch (_: Throwable) {}
            setOnClickListener { onExportClicked() }
        }

        val container = LinearLayout(activity).apply {
            tag = VIEW_TAG
            orientation = LinearLayout.HORIZONTAL
            isClickable = false
            isFocusable = false
            addView(
                translateButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * density).toInt() }
            )
            addView(
                exportButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        return try {
            val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins((16 * density).toInt(), (72 * density).toInt(), 0, 0)
            }
            decor.addView(container, lp)
            activityRef = WeakReference(activity)
            containerRef = WeakReference(container)
            translateViewRef = WeakReference(translateButton)
            exportViewRef = WeakReference(exportButton)
            logI("Player overlay buttons attached (Dịch/Xuất).")
            container
        } catch (t: Throwable) {
            logW("Failed attaching overlay: ${t.message}")
            null
        }
    }

    private fun buildBackground(activity: Activity, busy: Boolean): GradientDrawable {
        val density = try { activity.resources.displayMetrics.density } catch (_: Throwable) { 1.0f }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20 * density
            setColor(if (busy) COLOR_BG_BUSY else COLOR_BG)
            setStroke((1 * density).toInt().coerceAtLeast(1), COLOR_BORDER)
        }
    }

    private fun updateState(session: AITranslationSession, manual: Boolean, exportAvailable: Boolean) {
        val translate = translateViewRef?.get()
        if (translate != null) {
            translate.visibility = if (manual) View.VISIBLE else View.GONE
            if (manual) {
                val busy = session.isTranslationInFlight
                val label = if (busy) "Đang dịch…" else "Dịch"
                if (translate.text.toString() != label) {
                    translate.text = label
                    translate.isEnabled = !busy
                    translate.alpha = if (busy) 0.8f else 1.0f
                    try {
                        val act = activityRef?.get()
                        if (act != null) translate.background = buildBackground(act, busy)
                    } catch (_: Throwable) {}
                }
            }
        }
        val export = exportViewRef?.get()
        if (export != null) {
            export.visibility = if (exportAvailable) View.VISIBLE else View.GONE
        }
    }

    private fun onTranslateClicked() {
        try {
            val act = currentActivity()
            val session = sessionRef?.get()
            if (act == null || session == null) {
                toast(act, "AI Translator chưa sẵn sàng cho phim này.")
                return
            }
            if (!TranslatorConfig.isEnabled) {
                toast(act, "AI Translator đang tắt trong Cài đặt.")
                return
            }
            if (session.isTranslationInFlight) return

            val result = evaluateSelectedTrack(act) ?: return
            when (result) {
                ManualSubtitleSelector.Result.NotSelected -> {
                    toast(act, "Hãy chọn phụ đề trước khi bấm Dịch.")
                }
                ManualSubtitleSelector.Result.Embedded,
                ManualSubtitleSelector.Result.NonHttp -> {
                    toast(act, "Phụ đề này nằm trong video. Hãy chọn phụ đề dạng URL (softsub).")
                }
                ManualSubtitleSelector.Result.AlreadyTarget -> {
                    val langName = AITranslationSession.getTargetLanguageDisplayName(TranslatorConfig.targetLanguage)
                    toast(act, "Phụ đề đang chọn đã là $langName, không cần dịch.")
                }
                ManualSubtitleSelector.Result.AlreadyAi -> {
                    toast(act, "Đây là bản dịch AI, không cần dịch lại.")
                }
                is ManualSubtitleSelector.Result.Ready -> {
                    logI("Manual translation requested for '${result.subtitleFile.lang}' -> ${result.subtitleFile.url}")
                    session.startSession(result.subtitleFile)
                    syncSoon()
                }
            }
        } catch (t: Throwable) {
            logW("Translate click failed: ${t.message}")
        }
    }

    private fun onTranslateLongClicked() {
        try {
            val act = currentActivity() ?: return
            val session = sessionRef?.get() ?: return
            if (!TranslatorConfig.isEnabled || session.isTranslationInFlight) return
            val result = evaluateSelectedTrack(act) ?: return
            if (result !is ManualSubtitleSelector.Result.Ready) {
                toast(act, "Không tìm thấy phụ đề nguồn để dịch lại.")
                return
            }
            AlertDialog.Builder(act)
                .setTitle("Dịch lại từ đầu?")
                .setMessage("Bỏ qua bộ nhớ đệm của tập này và dịch lại toàn bộ phụ đề?")
                .setPositiveButton("Dịch lại") { _, _ ->
                    try {
                        logI("Force re-translate requested for '${result.subtitleFile.lang}'")
                        session.startSession(result.subtitleFile, forceRetranslate = true)
                        syncSoon()
                    } catch (t: Throwable) {
                        logW("Force re-translate failed: ${t.message}")
                    }
                }
                .setNegativeButton("Hủy", null)
                .show()
        } catch (t: Throwable) {
            logW("Translate long-click failed: ${t.message}")
        }
    }

    private fun evaluateSelectedTrack(act: Activity): ManualSubtitleSelector.Result? {
        return try {
            val preferred = PlayerSubtitleBridge.currentPreferredTrack()
            ManualSubtitleSelector.evaluate(
                name = preferred?.name,
                url = preferred?.url,
                languageCode = preferred?.languageCode,
                originName = preferred?.originName,
                targetLang = TranslatorConfig.targetLanguage,
                headers = preferred?.headers ?: emptyMap()
            )
        } catch (t: Throwable) {
            logW("Track evaluation failed: ${t.message}")
            null
        }
    }

    private fun onExportClicked() {
        try {
            val act = currentActivity()
            if (act == null) return
            SubtitleExporter.showExportDialog(act, sessionRef?.get())
        } catch (t: Throwable) {
            logW("Export click failed: ${t.message}")
        }
    }

    private fun toast(activity: Activity?, message: String) {
        try {
            val ctx = activity ?: TranslatorConfig.appContext
            if (ctx != null) {
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            } else {
                logI(message)
            }
        } catch (_: Throwable) {
            logI(message)
        }
    }

    private fun postMain(block: () -> Unit) {
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    block()
                } catch (t: Throwable) {
                    logW("main action failed: ${t.message}")
                }
            }
        } catch (_: Throwable) {}
    }

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG] [INFO] $msg") }
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) { System.err.println("[$TAG] [WARN] $msg") }
    }
}
