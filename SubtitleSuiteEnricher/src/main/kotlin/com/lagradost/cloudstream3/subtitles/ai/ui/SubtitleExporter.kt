package com.lagradost.cloudstream3.subtitles.ai.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import com.lagradost.cloudstream3.subtitles.ai.cache.SubtitleCacheManager
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.lagradost.cloudstream3.subtitles.ai.hook.MediaContextManager
import com.lagradost.cloudstream3.subtitles.ai.server.AITranslatorLocalServer
import com.lagradost.cloudstream3.subtitles.ai.session.AITranslationSession
import java.io.File

/**
 * Exports a translated subtitle as SRT: share sheet (FileProvider) or Download folder
 * (MediaStore on API 29+, direct write below). No XML resources; everything is programmatic.
 */
object SubtitleExporter {
    private const val TAG = "SubtitleExporter"
    private const val MIME_SRT = "application/x-subrip"
    private const val DOWNLOAD_SUBDIR = "AI Subtitles"
    private const val REQ_WRITE_EXTERNAL = 0x4A53

    fun showExportDialog(activity: Activity, session: AITranslationSession?) {
        try {
            val file = resolveLatestTranslatedFile(session)
            if (file == null) {
                toast(activity, "Chưa có bản dịch để xuất.")
                return
            }
            val friendlyName = buildFriendlyName(session)
            val isPartial = file.name.contains(SubtitleCacheManager.INTERIM_SUFFIX)
            val message = if (isPartial) {
                "Bản dịch có thể chưa hoàn tất (một số câu còn nguyên bản). Vẫn xuất?"
            } else {
                "Xuất phụ đề \"$friendlyName\""
            }
            AlertDialog.Builder(activity)
                .setTitle("Xuất phụ đề")
                .setMessage(message)
                .setPositiveButton("Chia sẻ") { _, _ ->
                    runAsync(activity) { exportShare(activity, file, friendlyName) }
                }
                .setNegativeButton("Lưu vào Download") { _, _ ->
                    runAsync(activity) { exportSaveToDownloads(activity, file, friendlyName) }
                }
                .setNeutralButton("Hủy", null)
                .show()
        } catch (t: Throwable) {
            logW("showExportDialog failed: ${t.message}")
            toast(activity, "Không mở được hộp thoại xuất.")
        }
    }

    /**
     * Resolution order: live session file → preferred AI track backing file → persisted alias → newest alias.
     */
    fun resolveLatestTranslatedFile(session: AITranslationSession?): File? {
        try {
            session?.cachedExportFile()?.let { if (isUsable(it)) return it }
        } catch (_: Throwable) {}

        try {
            val preferred = PlayerSubtitleBridge.currentPreferredTrack()
            val url = preferred?.url.orEmpty()
            if (url.isNotBlank() && AITranslatorLocalServer.isOwnSubtitleUrl(url)) {
                val name = url.substringAfterLast('/').substringBefore('?')
                AITranslatorLocalServer.resolveFileByName(name)?.let { if (isUsable(it)) return it }
            }
        } catch (_: Throwable) {}

        val ctx = TranslatorConfig.appContext
        try {
            val key = session?.sessionKey
            if (!key.isNullOrBlank()) {
                SubtitleCacheManager.resolveAliasFile(ctx, key)?.let { if (isUsable(it)) return it }
            }
            val stableKey = session?.aliasKey
            if (!stableKey.isNullOrBlank()) {
                SubtitleCacheManager.resolveAliasFile(ctx, stableKey)?.let { if (isUsable(it)) return it }
            }
        } catch (_: Throwable) {}

        // Settings entry (no live session): newest valid alias in the index.
        return try {
            val indexDir = SubtitleCacheManager.getIndexDir(ctx)
            val newest = indexDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
                ?.maxByOrNull { it.lastModified() }
            if (newest != null) {
                val key = newest.name.removeSuffix(".json")
                SubtitleCacheManager.resolveAliasFile(ctx, key)?.let { if (isUsable(it)) return it }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isUsable(file: File): Boolean = try {
        file.exists() && file.isFile && file.length() > 0L
    } catch (_: Throwable) {
        false
    }

    /**
     * "<Title> S01E02 [vi].srt" with filesystem-hostile characters stripped.
     */
    fun buildFriendlyName(session: AITranslationSession?): String {
        val title = try {
            MediaContextManager.currentContext?.title?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }.ifBlank { "Subtitle" }
        val (season, episode) = try {
            session?.mediaPayload?.let { MediaContextManager.resolveEpisode(it) } ?: (null to null)
        } catch (_: Throwable) {
            null to null
        }
        val lang = try { TranslatorConfig.targetLanguage } catch (_: Throwable) { "" }
        val suffix = when {
            season != null && episode != null -> "S%02dE%02d".format(season, episode)
            episode != null -> "E%02d".format(episode)
            else -> ""
        }
        val raw = buildString {
            append(title)
            if (suffix.isNotEmpty()) append(' ').append(suffix)
            if (lang.isNotBlank()) append(" [").append(lang).append(']')
        }
        val sanitized = raw.map { c ->
            when {
                c.code < 0x20 -> ' '
                c in "\\/:*?\"<>|" -> '-'
                else -> c
            }
        }.joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(96)
        return "${sanitized.ifBlank { "subtitle" }}.srt"
    }

    // ------------------------------------------------------------------
    // Share via FileProvider (fully reflective: classes.jar ships no androidx.core class)
    // ------------------------------------------------------------------

    private fun exportShare(activity: Activity, source: File, friendlyName: String) {
        try {
            val exportDir = SubtitleCacheManager.getExportDir(activity)
            if (!exportDir.exists()) exportDir.mkdirs()
            val staged = File(exportDir, friendlyName)
            source.copyTo(staged, overwrite = true)

            val uri = buildFileProviderUri(activity, staged)
            if (uri == null) {
                toast(activity, "Chia sẻ thất bại: không tạo được URI tệp.")
                return
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(activity.contentResolver, friendlyName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "Chia sẻ phụ đề").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            logI("Share prepared for ${staged.name} -> $uri")
            runOnMain { activity.startActivity(chooser) }
        } catch (t: Throwable) {
            logW("exportShare failed: ${t.message}")
            toast(activity, "Chia sẻ thất bại: ${t.message ?: "lỗi không xác định"}")
        }
    }

    private fun buildFileProviderUri(activity: Activity, file: File): Uri? {
        val authorities = listOf(
            "${activity.packageName}.provider",
            "com.lagradost.cloudstream3.provider"
        )
        for (authority in authorities) {
            try {
                val cls = Class.forName("androidx.core.content.FileProvider")
                val method = cls.getMethod(
                    "getUriForFile",
                    Context::class.java,
                    String::class.java,
                    File::class.java
                )
                return method.invoke(null, activity, authority, file) as? Uri
            } catch (t: Throwable) {
                logW("FileProvider authority '$authority' unusable: ${t.message}")
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Save to Download
    // ------------------------------------------------------------------

    private fun exportSaveToDownloads(activity: Activity, source: File, friendlyName: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(activity, source, friendlyName)
            } else {
                saveLegacy(activity, source, friendlyName)
            }
        } catch (t: Throwable) {
            logW("exportSaveToDownloads failed: ${t.message}")
            toast(activity, "Lưu thất bại: ${t.message ?: "lỗi không xác định"}")
        }
    }

    private fun saveViaMediaStore(activity: Activity, source: File, friendlyName: String) {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, friendlyName)
            put(MediaStore.Downloads.MIME_TYPE, MIME_SRT)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUBDIR")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            toast(activity, "Lưu thất bại: không tạo được mục trong Download.")
            return
        }
        try {
            resolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("openOutputStream returned null")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            logI("Saved via MediaStore: Download/$DOWNLOAD_SUBDIR/$friendlyName")
            toast(activity, "Đã lưu: Download/$DOWNLOAD_SUBDIR/$friendlyName")
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(activity: Activity, source: File, friendlyName: String) {
        val hasPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        if (!hasPermission) {
            runOnMain {
                try {
                    activity.requestPermissions(
                        arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                        REQ_WRITE_EXTERNAL
                    )
                } catch (_: Throwable) {}
                toast(activity, "Hãy cấp quyền bộ nhớ rồi bấm Xuất lại.")
            }
            return
        }
        val downloadDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            DOWNLOAD_SUBDIR
        )
        if (!downloadDir.exists() && !downloadDir.mkdirs()) {
            throw IllegalStateException("cannot create $downloadDir")
        }
        var target = File(downloadDir, friendlyName)
        var counter = 1
        while (target.exists()) {
            val base = friendlyName.removeSuffix(".srt")
            target = File(downloadDir, "$base ($counter).srt")
            counter++
        }
        source.copyTo(target, overwrite = false)
        logI("Saved directly: ${target.absolutePath}")
        toast(activity, "Đã lưu: Download/$DOWNLOAD_SUBDIR/${target.name}")
    }

    // ------------------------------------------------------------------

    private fun runAsync(activity: Activity, block: () -> Unit) {
        try {
            Thread({
                try {
                    block()
                } catch (t: Throwable) {
                    logW("background export failed: ${t.message}")
                    toast(activity, "Xuất thất bại: ${t.message ?: "lỗi không xác định"}")
                }
            }, "AISubtitleExporter").apply { isDaemon = true }.start()
        } catch (_: Throwable) {}
    }

    private fun runOnMain(block: () -> Unit) {
        try {
            Handler(Looper.getMainLooper()).post {
                try { block() } catch (t: Throwable) { logW("main action failed: ${t.message}") }
            }
        } catch (_: Throwable) {}
    }

    private fun toast(activity: Activity?, message: String) {
        runOnMain {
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
    }

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG] [INFO] $msg") }
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) { System.err.println("[$TAG] [WARN] $msg") }
    }
}
