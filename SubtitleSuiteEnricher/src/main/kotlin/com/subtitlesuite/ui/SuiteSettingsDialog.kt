package com.subtitlesuite.ui

import android.app.AlertDialog
import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import com.anime47.enricher.Anime47SettingsDialog
import com.kitsunekko.enricher.KitsunekkoSettingsDialog
import com.lagradost.cloudstream3.subtitles.ai.ui.AITranslatorSettingsDialog
import com.stremio.subenricher.StremioSettingsDialog

/**
 * Settings hub listing the 4 subtitle feature dialogs.
 */
object SuiteSettingsDialog {
    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        val pad = (16 * density).toInt()

        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val desc = TextView(context).apply {
            text = "Chọn phần cần cài đặt:"
            textSize = 14f
            setPadding(pad, pad, pad, (8 * density).toInt())
        }
        layout.addView(desc)

        val entries = listOf(
            "Công tắc & chế độ nhẹ" to { SuiteSwitchesDialog.show(context) },
            "AI Subtitle Translator" to { AITranslatorSettingsDialog.show(context) },
            "Anime47 (tài khoản VIP)" to { Anime47SettingsDialog.show(context) },
            "Kitsunekko (cache & danh mục)" to { KitsunekkoSettingsDialog.show(context) },
            "Stremio (ngôn ngữ & addons)" to { StremioSettingsDialog.show(context) }
        )

        val dialogRef = arrayOfNulls<AlertDialog>(1)
        for ((label, action) in entries) {
            val btn = TextView(context).apply {
                text = label
                textSize = 15f
                paint.isFakeBoldText = true
                setPadding(pad, (14 * density).toInt(), pad, (14 * density).toInt())
                isClickable = true
                setOnClickListener {
                    try { dialogRef[0]?.dismiss() } catch (_: Throwable) {}
                    try { action() } catch (_: Throwable) {}
                }
            }
            layout.addView(btn)
        }

        dialogRef[0] = AlertDialog.Builder(context)
            .setTitle("Cài đặt Subtitle Suite")
            .setView(layout)
            .setNegativeButton("Đóng", null)
            .show()
    }
}
