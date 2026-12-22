package com.subtitlesuite.ui

import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.subtitlesuite.config.SuiteConfig

/**
 * Programmatic switch board (no XML): one checkbox per source/feature.
 * A switch that is off means the feature is never initialized or called.
 *
 * Checkbox changes are staged locally; nothing mutates global state until
 * "Lưu" is pressed. On save, servers and the provider hook are reconciled so
 * most changes apply without a CloudStream restart.
 */
object SuiteSwitchesDialog {

    private data class Toggle(
        val label: String,
        val hint: String,
        val get: () -> Boolean,
        val set: (Boolean) -> Unit
    )

    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val layout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val desc = TextView(context).apply {
            text = "Tắt công tắc nào thì phần đó không được tải, giúp máy nhẹ hơn."
            textSize = 13f
            setPadding(pad, pad, pad, (8 * density).toInt())
        }
        layout.addView(desc)

        val toggles = listOf(
            Toggle("Anime47 (nguồn phụ đề)", "Tìm phụ đề trên animevui/anime47", { SuiteConfig.anime47SubtitlesEnabled }) { SuiteConfig.anime47SubtitlesEnabled = it },
            Toggle("Kitsunekko (nguồn phụ đề)", "Tìm phụ đề tiếng Nhật + server nội bộ", { SuiteConfig.kitsunekkoEnabled }) { SuiteConfig.kitsunekkoEnabled = it },
            Toggle("Stremio (nguồn phụ đề)", "Bật/tắt toàn bộ nguồn Stremio", { SuiteConfig.stremioEnabled }) { SuiteConfig.stremioEnabled = it },
            Toggle("  ↳ Kitsu", "Phụ đề từ Kitsu", { SuiteConfig.stremioKitsuEnabled }) { SuiteConfig.stremioKitsuEnabled = it },
            Toggle("  ↳ OpenSubtitles", "Phụ đề từ OpenSubtitles", { SuiteConfig.stremioOpenSubtitlesEnabled }) { SuiteConfig.stremioOpenSubtitlesEnabled = it },
            Toggle("  ↳ Custom addons", "Addon Stremio tự nhập", { SuiteConfig.stremioCustomAddonsEnabled }) { SuiteConfig.stremioCustomAddonsEnabled = it },
            Toggle("AI Translator", "Dịch phụ đề tự động", { com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig.isEnabled }) { v ->
                com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig.isEnabled = v
            },
            Toggle("Tự chuyển sang bản dịch AI", "Tắt để không reload player", { SuiteConfig.autoSwitchToAiTrackEnabled }) { SuiteConfig.autoSwitchToAiTrackEnabled = it },
            Toggle("Tự dò phụ đề dự phòng", "Quét manifest/HLS khi không thấy phụ đề", { SuiteConfig.fallbackDiscoveryEnabled }) { SuiteConfig.fallbackDiscoveryEnabled = it },
            Toggle("Chế độ nhẹ cho TV yếu", "Giảm RAM, CPU, băng thông", { SuiteConfig.liteModeEnabled }) { SuiteConfig.liteModeEnabled = it },
            Toggle("Hoãn phụ đề tới khi player sẵn sàng", "Tránh thêm track đúng lúc player đang khởi động", { SuiteConfig.deferSubtitleEmissionEnabled }) { SuiteConfig.deferSubtitleEmissionEnabled = it },
            Toggle("Ghi chẩn đoán", "Lưu mốc cuối cùng để xem khi bị văng", { SuiteConfig.diagnosticsEnabled }) { SuiteConfig.diagnosticsEnabled = it }
        )

        val boxes = mutableListOf<Pair<Toggle, CheckBox>>()
        for (toggle in toggles) {
            val box = CheckBox(context).apply {
                text = toggle.label
                textSize = 14f
                isChecked = toggle.get()
                setPadding(pad, (4 * density).toInt(), pad, 0)
            }
            val hint = TextView(context).apply {
                text = toggle.hint
                textSize = 11f
                alpha = 0.7f
                setPadding((pad + (24 * density).toInt()), 0, pad, (4 * density).toInt())
            }
            boxes.add(toggle to box)
            layout.addView(box)
            layout.addView(hint)
        }

        val diagnostics = TextView(context).apply {
            text = "Xem chẩn đoán (mốc cuối trước khi văng)"
            textSize = 13f
            setPadding(pad, (12 * density).toInt(), pad, (12 * density).toInt())
            setTextColor(0xFF1565C0.toInt())
            isClickable = true
            setOnClickListener {
                try {
                    val lines = com.subtitlesuite.config.SuiteDiagnostics.read()
                    val breadcrumbs = if (lines.isEmpty()) {
                        "Chưa có dữ liệu. Bật \"Ghi chẩn đoán\", tái hiện lỗi, rồi mở lại mục này."
                    } else {
                        lines.joinToString("\n")
                    }
                    val inMemory = com.subtitlesuite.config.CrashEvidence.readInMemory()
                    val onDiskRaw = com.subtitlesuite.config.CrashEvidence.readFromDisk(context)
                    val onDisk = if (onDiskRaw != null && onDiskRaw != inMemory) {
                        com.subtitlesuite.config.CrashEvidence.summarize(onDiskRaw).joinToString("\n")
                    } else null
                    val rt = Runtime.getRuntime()
                    val runtimeLine = try {
                        com.subtitlesuite.config.CrashEvidence.runtimeSummary(
                            maxHeapMb = rt.maxMemory() / 1048576,
                            usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / 1048576,
                            liteMode = SuiteConfig.liteModeEnabled,
                            diagnosticsEnabled = SuiteConfig.diagnosticsEnabled,
                            bootGuardActive = com.lagradost.cloudstream3.subtitles.ai.ui.PlayerSubtitleBridge.bootGuardActive()
                        )
                    } catch (_: Throwable) { "" }
                    val body = buildString {
                        append("=== Mốc chẩn đoán ===\n").append(breadcrumbs)
                        if (runtimeLine.isNotBlank()) append("\n\n").append(runtimeLine)
                        append("\n\n=== Crash gần nhất (bộ nhớ) ===\n")
                        append(com.subtitlesuite.config.CrashEvidence.explainMissing(inMemory))
                        if (onDisk != null) {
                            append("\n\n=== Crash gần nhất (file) ===\n").append(onDisk)
                        }
                    }
                    AlertDialog.Builder(context)
                        .setTitle("Chẩn đoán gần nhất")
                        .setMessage(body)
                        .setPositiveButton("Đóng", null)
                        .show()
                } catch (_: Throwable) {}
            }
        }
        layout.addView(diagnostics)

        val scroll = ScrollView(context).apply { addView(layout) }

        AlertDialog.Builder(context)
            .setTitle("Công tắc & chế độ nhẹ")
            .setView(scroll)
            .setPositiveButton("Lưu") { _, _ ->
                boxes.forEach { (toggle, box) -> try { toggle.set(box.isChecked) } catch (_: Throwable) {} }
                try { SuiteConfig.save(context) } catch (_: Throwable) {}
                reconcileRuntime(context)
            }
            .setNegativeButton("Hủy") { _, _ ->
                // Discard staged edits by reloading persisted values.
                try { SuiteConfig.init(context) } catch (_: Throwable) {}
                try {
                    com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig.init(context)
                } catch (_: Throwable) {}
            }
            .show()
    }

    /**
     * Applies switch changes to already-running components without a restart:
     * local servers start/stop on demand and the provider hook attaches only
     * when something is enabled.
     */
    private fun reconcileRuntime(context: Context) {
        val aiOn = com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig.isEnabled
        try {
            if (aiOn) com.lagradost.cloudstream3.subtitles.ai.server.AITranslatorLocalServer.start(context)
            else com.lagradost.cloudstream3.subtitles.ai.server.AITranslatorLocalServer.stop()
        } catch (_: Throwable) {}

        try {
            if (SuiteConfig.kitsunekkoEnabled) com.kitsunekko.enricher.KitsunekkoLocalServer.start(context)
            else com.kitsunekko.enricher.KitsunekkoLocalServer.stop()
        } catch (_: Throwable) {}

        try {
            if (SuiteConfig.anySubtitleSourceEnabled() || aiOn) {
                com.subtitlesuite.hook.UnifiedSubtitleHook.attach(context)
            } else {
                com.subtitlesuite.hook.UnifiedSubtitleHook.detach()
            }
        } catch (_: Throwable) {}

        try {
            com.stremio.subenricher.StremioConfig.init(context)
        } catch (_: Throwable) {}

        try {
            com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig.save(context)
        } catch (_: Throwable) {}
    }
}
