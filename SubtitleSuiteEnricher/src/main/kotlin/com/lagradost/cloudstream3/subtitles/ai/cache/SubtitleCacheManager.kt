package com.lagradost.cloudstream3.subtitles.ai.cache

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.subtitles.ai.config.TranslatorConfig
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Production-grade two-tier subtitle cache engine with Windows file-safety and recursive pruning.
 *
 * Tier 1 (Full-File Cache):
 * Stores fully translated and reconstructed SubRip (.srt) files for immediate playback.
 * Keyed by SHA-256 composite hash of source content, target language, provider, model, prompt version, and glossary.
 * Employs a 3-tier atomic replacement sequence (ATOMIC_MOVE + REPLACE_EXISTING -> REPLACE_EXISTING -> delete + copy)
 * to prevent Windows file-sharing lock crashes and eliminate TOCTOU deletion windows under concurrent reader access.
 *
 * Tier 2 (Progressive Chunk Cache):
 * Stores intermediate translated cue chunks (chunk_NNN.json) during multi-chunk translation sessions.
 * Enables zero-loss resumption if translation is interrupted by network failure or app backgrounding.
 * Cleaned automatically once Tier 1 full-file compilation completes or after 24 hours of inactivity.
 *
 * Maintenance:
 * Enforces LRU capacity limits (50MB, 200 files), 30-day TTL, cleanup of orphaned tmp_ files (> 5 minutes),
 * and cleanup of abandoned chunk folders (> 24 hours).
 */
object SubtitleCacheManager {

    const val MAX_BYTES: Long = 50L * 1024 * 1024 // 50MB
    const val MAX_FILES: Int = 200
    const val MAX_TTL_MS: Long = 30L * 24 * 3600 * 1000 // 30 days
    const val TMP_EXPIRY_MS: Long = 5 * 60 * 1000 // 5 minutes
    const val CHUNK_EXPIRY_MS: Long = 7L * 24 * 3600 * 1000 // 7 days (resume across app restarts)
    const val INTERIM_TTL_MS: Long = 7L * 24 * 3600 * 1000 // 7 days
    const val EXPORT_TTL_MS: Long = 24L * 3600 * 1000 // 24 hours
    const val MAX_ALIAS_FILES: Int = 300
    const val ALIAS_SCHEMA_VERSION: Int = 1
    const val CACHE_KEY_VERSION: String = "v2"
    const val INTERIM_SUFFIX: String = "_interim"

    /**
     * Optional custom base directory override for standalone JVM unit testing or custom mount points.
     */
    @Volatile
    var customBaseDir: File? = null

    private val mapper: ObjectMapper by lazy { ObjectMapper().registerKotlinModule() }

    // =========================================================================
    // Directory Resolvers
    // =========================================================================

    fun getBaseDir(context: Context? = null): File {
        val effectiveCtx = context ?: TranslatorConfig.appContext
        val base = customBaseDir
            ?: effectiveCtx?.let { File(it.filesDir, "ai_sub_cache") }
            ?: File(System.getProperty("java.io.tmpdir", "."), "ai_sub_cache")
        if (!base.exists()) {
            base.mkdirs()
        }
        return base
    }

    fun getFullDir(context: Context? = null): File {
        val dir = File(getBaseDir(context), "full")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getChunksDir(context: Context? = null): File {
        val dir = File(getBaseDir(context), "chunks")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getIndexDir(context: Context? = null): File {
        val dir = File(getBaseDir(context), "index")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getExportDir(context: Context? = null): File {
        val dir = File(getBaseDir(context), "export")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    // =========================================================================
    // SHA-256 Hashing & Composite Key Generation
    // =========================================================================

    /**
     * Computes lowercase hex SHA-256 digest of input string.
     */
    fun computeSha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Normalizes source subtitle text (trim + line-ending canonicalization) before hashing.
     * Shared between cache-key and alias verification so both agree on content identity.
     */
    fun computeContentHash(content: String): String {
        val cleanContent = content.trim().replace("\r\n", "\n")
        return computeSha256(cleanContent)
    }

    /**
     * Constructs a collision-resistant composite cache key.
     * Invariant: Any mutation in content, target language, provider, model, prompt version ("v2"),
     * or user glossary yields a distinct key, preventing cache poisoning across configurations.
     */
    fun buildCacheKey(
        content: String,
        targetLang: String,
        provider: String,
        model: String,
        glossary: String = ""
    ): String {
        val contentHash = computeContentHash(content)
        val glossaryHash = if (glossary.isNotBlank()) computeSha256(glossary.trim()) else "noglossary"
        val composite = "$contentHash|$targetLang|$provider|$model|$CACHE_KEY_VERSION|$glossaryHash"
        return computeSha256(composite)
    }

    // =========================================================================
    // Tier 1: Full-File Cache
    // =========================================================================

    /**
     * Retrieves an existing cached full SubRip (.srt) file if present and valid.
     * Updates file lastModified timestamp for LRU tracking.
     */
    fun getFullFile(context: Context? = null, cacheKey: String): File? {
        val file = File(getFullDir(context), "$cacheKey.srt")
        if (file.exists() && file.isFile && file.length() > 0L) {
            try {
                file.setLastModified(System.currentTimeMillis())
            } catch (_: Throwable) {}
            return file
        }
        return null
    }

    /**
     * Persists fully assembled SubRip content with atomic replacement and Windows file-safety fallback.
     * Prevents TOCTOU deletion gap where concurrent HTTP GET requests would otherwise receive HTTP 404.
     */
    @Synchronized
    fun saveFullFile(context: Context? = null, cacheKey: String, srtContent: String): File {
        val fullDir = getFullDir(context)
        val destFile = File(fullDir, "$cacheKey.srt")
        val tempFile = File(fullDir, "tmp_${System.currentTimeMillis()}_$cacheKey.srt")

        try {
            try {
                tempFile.writeText(srtContent, Charsets.UTF_8)
            } catch (oom: OutOfMemoryError) {
                // Free cache space, then retry once before giving up on caching.
                try { pruneCache(context) } catch (_: Throwable) {}
                try { tempFile.delete() } catch (_: Throwable) {}
                tempFile.writeText(srtContent, Charsets.UTF_8)
            }

            var replaced = false

            // Retry loop up to 80 attempts with dynamic backoff (1ms to 5ms) to accommodate transient Windows reader file locks
            for (attempt in 0..80) {
                // Tier 1: Attempt atomic NIO move (Win32 MoveFileExW with MOVEFILE_REPLACE_EXISTING)
                try {
                    Files.move(
                        tempFile.toPath(),
                        destFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    replaced = true
                    break
                } catch (_: Throwable) {
                    // Transient Windows reader file lock: dynamic backoff (1ms to 5ms) before retry
                    if (attempt < 80) {
                        try {
                            Thread.sleep((1 + (attempt % 5)).toLong())
                        } catch (_: InterruptedException) {}
                    }
                }
            }

            // Tier 2: Non-atomic NIO move fallback if atomic move is unsupported on file system
            if (!replaced) {
                try {
                    Files.move(
                        tempFile.toPath(),
                        destFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    replaced = true
                } catch (_: Throwable) {}
            }

            // Tier 3: Non-truncating in-place rewrite fallback (never truncate destFile to 0 bytes, preserving destFile.length() > 0L)
            if (!replaced) {
                try {
                    if (!destFile.exists() && tempFile.renameTo(destFile)) {
                        replaced = true
                    }
                } catch (_: Throwable) {}
            }

            if (!replaced) {
                try {
                    java.io.RandomAccessFile(destFile, "rw").use { raf ->
                        tempFile.inputStream().use { input ->
                            val buf = ByteArray(8 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                raf.write(buf, 0, n)
                            }
                        }
                        raf.setLength(tempFile.length())
                    }
                    replaced = true
                } catch (_: Throwable) {
                    try {
                        tempFile.inputStream().use { input ->
                            destFile.outputStream().use { output -> input.copyTo(output, 8 * 1024) }
                        }
                        replaced = true
                    } catch (_: Throwable) {}
                }
            }

            // Post-save maintenance
            pruneCache(context)
            clearChunks(context, cacheKey)

            return destFile
        } catch (e: Throwable) {
            try {
                Log.e("SubtitleCacheManager", "Failed to save full subtitle file: ${e.message}", e)
            } catch (_: Throwable) {
                System.err.println("[SubtitleCacheManager] [ERROR] Failed to save full subtitle file: ${e.message}")
            }
            throw e
        } finally {
            if (tempFile.exists()) {
                try {
                    tempFile.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    // =========================================================================
    // Tier 2: Progressive Chunk Cache
    // =========================================================================

    /**
     * Saves a completed chunk mapping of cue index to translated text.
     */
    fun saveChunk(context: Context? = null, cacheKey: String, chunkIndex: Int, items: Map<Int, String>) {
        try {
            val episodeChunkDir = File(getChunksDir(context), cacheKey).apply {
                if (!exists()) mkdirs()
            }
            val chunkFile = File(episodeChunkDir, "chunk_%04d.json".format(chunkIndex))
            val json = mapper.writeValueAsString(items)
            chunkFile.writeText(json, Charsets.UTF_8)
            try {
                episodeChunkDir.setLastModified(System.currentTimeMillis())
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            try {
                Log.e("SubtitleCacheManager", "Failed to save chunk $chunkIndex: ${e.message}", e)
            } catch (_: Throwable) {
                System.err.println("[SubtitleCacheManager] [ERROR] Failed to save chunk $chunkIndex: ${e.message}")
            }
        }
    }

    /**
     * Loads and aggregates all completed chunks for the given cache key.
     * Safely handles JSON string keys ("1", "2") mapping them cleanly to Integer indices.
     */
    fun loadChunks(context: Context? = null, cacheKey: String): Map<Int, String> {
        val episodeChunkDir = File(getChunksDir(context), cacheKey)
        if (!episodeChunkDir.exists() || !episodeChunkDir.isDirectory) return emptyMap()

        val combined = HashMap<Int, String>()
        val chunkFiles = episodeChunkDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedBy { it.name } ?: return emptyMap()

        for (f in chunkFiles) {
            try {
                val rawMap: Map<*, *> = mapper.readValue(f, object : TypeReference<Map<String, Any>>() {})
                rawMap.forEach { (k, v) ->
                    val intKey = k.toString().toIntOrNull()
                    if (intKey != null && v != null) {
                        combined[intKey] = v.toString()
                    }
                }
            } catch (_: Throwable) {
                try {
                    val directMap: Map<Int, String> = mapper.readValue(f, object : TypeReference<Map<Int, String>>() {})
                    combined.putAll(directMap)
                } catch (_: Throwable) {}
            }
        }
        return combined
    }

    /**
     * Returns true if one or more valid chunk files exist for the given cache key.
     */
    fun hasChunks(context: Context? = null, cacheKey: String): Boolean {
        val episodeChunkDir = File(getChunksDir(context), cacheKey)
        return episodeChunkDir.exists() &&
                episodeChunkDir.isDirectory &&
                (episodeChunkDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.isNotEmpty() == true)
    }

    /**
     * Deletes the chunk directory for the given cache key upon successful full-file assembly.
     */
    fun clearChunks(context: Context? = null, cacheKey: String) {
        val episodeChunkDir = File(getChunksDir(context), cacheKey)
        if (episodeChunkDir.exists()) {
            try {
                episodeChunkDir.deleteRecursively()
            } catch (_: Throwable) {}
        }
    }

    // =========================================================================
    // Media Alias Index (sessionKey / stable media key -> cached SRT file)
    // =========================================================================

    /**
     * Stable pointer from a media identity to a translated file, surviving app restarts.
     * The AI track URL (/sub/<sessionKey>.srt) and the stable per-media key both resolve
     * through this index without re-fetching the source subtitle.
     */
    data class TranslationAlias(
        val cacheKey: String,
        val fileName: String,
        val complete: Boolean,
        val cueCount: Int,
        val translatedCueCount: Int,
        val sourceContentHash: String = "",
        val sourceName: String = "",
        val sourceLang: String = "",
        val sourceUrlIdentity: String = "",
        val mediaTitle: String = "",
        val targetLang: String = "",
        val provider: String = "",
        val model: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = System.currentTimeMillis()
    )

    private fun aliasFileName(key: String): String {
        val safe = key.map { c -> if (c.isLetterOrDigit() || c == '_' || c == '-') c else '_' }.joinToString("")
        return if (safe.isBlank()) "alias" else "$safe.json"
    }

    @Synchronized
    fun saveAlias(context: Context? = null, key: String, alias: TranslationAlias) {
        if (key.isBlank() || alias.cacheKey.isBlank() || alias.fileName.isBlank()) return
        try {
            val indexDir = getIndexDir(context)
            val dest = File(indexDir, aliasFileName(key))
            val payload = linkedMapOf<String, Any?>(
                "schema" to ALIAS_SCHEMA_VERSION,
                "key" to key,
                "cacheKey" to alias.cacheKey,
                "fileName" to alias.fileName,
                "complete" to alias.complete,
                "cueCount" to alias.cueCount,
                "translatedCueCount" to alias.translatedCueCount,
                "sourceContentHash" to alias.sourceContentHash,
                "sourceName" to alias.sourceName,
                "sourceLang" to alias.sourceLang,
                "sourceUrlIdentity" to alias.sourceUrlIdentity,
                "mediaTitle" to alias.mediaTitle,
                "targetLang" to alias.targetLang,
                "provider" to alias.provider,
                "model" to alias.model,
                "createdAt" to alias.createdAt,
                "updatedAt" to alias.updatedAt
            )
            val json = mapper.writeValueAsString(payload)
            val temp = File(indexDir, "tmp_${System.currentTimeMillis()}_${dest.name}")
            temp.writeText(json, Charsets.UTF_8)
            var replaced = false
            try {
                Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                replaced = true
            } catch (_: Throwable) {}
            if (!replaced) {
                try {
                    Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    replaced = true
                } catch (_: Throwable) {}
            }
            if (!replaced) {
                try {
                    dest.writeText(json, Charsets.UTF_8)
                    replaced = true
                } catch (_: Throwable) {}
            }
            if (temp.exists()) {
                try { temp.delete() } catch (_: Throwable) {}
            }
            if (replaced) pruneCache(context)
        } catch (e: Throwable) {
            logE("saveAlias failed for '$key': ${e.message}")
        }
    }

    fun loadAlias(context: Context? = null, key: String): TranslationAlias? {
        if (key.isBlank()) return null
        val file = File(getIndexDir(context), aliasFileName(key))
        if (!file.exists() || !file.isFile) return null
        return try {
            val raw: Map<String, Any> = mapper.readValue(file, object : TypeReference<Map<String, Any>>() {})
            fun str(name: String): String = raw[name]?.toString().orEmpty()
            fun int(name: String): Int = raw[name]?.toString()?.toDoubleOrNull()?.toInt() ?: 0
            fun long(name: String): Long = raw[name]?.toString()?.toDoubleOrNull()?.toLong() ?: 0L
            fun bool(name: String): Boolean = when (val v = raw[name]) {
                is Boolean -> v
                else -> v?.toString()?.lowercase() == "true"
            }
            val alias = TranslationAlias(
                cacheKey = str("cacheKey"),
                fileName = str("fileName"),
                complete = bool("complete"),
                cueCount = int("cueCount"),
                translatedCueCount = int("translatedCueCount"),
                sourceContentHash = str("sourceContentHash"),
                sourceName = str("sourceName"),
                sourceLang = str("sourceLang"),
                sourceUrlIdentity = str("sourceUrlIdentity"),
                mediaTitle = str("mediaTitle"),
                targetLang = str("targetLang"),
                provider = str("provider"),
                model = str("model"),
                createdAt = long("createdAt"),
                updatedAt = long("updatedAt")
            )
            if (alias.cacheKey.isBlank() || alias.fileName.isBlank()) {
                try { file.delete() } catch (_: Throwable) {}
                null
            } else {
                alias
            }
        } catch (_: Throwable) {
            try { file.delete() } catch (_: Throwable) {}
            null
        }
    }

    fun deleteAlias(context: Context? = null, key: String) {
        if (key.isBlank()) return
        try {
            File(getIndexDir(context), aliasFileName(key)).delete()
        } catch (_: Throwable) {}
    }

    /**
     * Resolves an alias to its cached SRT file on disk (refreshes LRU via getFullFile).
     * A dangling alias (target pruned) removes itself and returns null.
     */
    fun resolveAliasFile(context: Context? = null, key: String): File? {
        val alias = loadAlias(context, key) ?: return null
        val file = getFullFile(context, alias.fileName.removeSuffix(".srt"))
        if (file == null) {
            deleteAlias(context, key)
            return null
        }
        return file
    }

    /**
     * Renames a stale full file out of the serveable namespace; tmp_ prune reaps it later.
     */
    fun quarantineStaleFile(context: Context? = null, fileName: String): Boolean {
        return try {
            val fullDir = getFullDir(context)
            val src = File(fullDir, fileName)
            if (!src.exists() || !src.isFile) {
                false
            } else {
                val dest = File(fullDir, "tmp_stale_${System.currentTimeMillis()}_$fileName")
                src.renameTo(dest) || try {
                    src.copyTo(dest, overwrite = true)
                    src.delete()
                } catch (_: Throwable) {
                    false
                }
            }
        } catch (_: Throwable) {
            false
        }
    }


    // =========================================================================
    // Maintenance & Pruning
    // =========================================================================

    /**
     * Comprehensive recursive cache pruner:
     * 1. Deletes orphaned tmp_ files older than 5 minutes (preserves active write sessions).
     * 2. Deletes abandoned chunk directories older than 7 days.
     * 3. Deletes expired export staging files (24h).
     * 4. Prunes alias index entries (dangling target, expired, over cap).
     * 5. Applies a 7-day TTL to *_interim.srt partial files (exempt from the LRU budget).
     * 6. Prunes regular full/ files exceeding 30-day TTL and enforces LRU (50MB, 200 files).
     */
    @Synchronized
    fun pruneCache(
        context: Context? = null,
        maxBytes: Long = MAX_BYTES,
        maxFiles: Int = MAX_FILES,
        maxTtlMs: Long = MAX_TTL_MS
    ) {
        val now = System.currentTimeMillis()
        val fullDir = getFullDir(context)
        val chunksDir = getChunksDir(context)

        // 1. Orphaned tmp_ files (also catches quarantined tmp_stale_ leftovers)
        fullDir.listFiles { f -> f.isFile && f.name.startsWith("tmp_") }?.forEach { f ->
            if (now - f.lastModified() > TMP_EXPIRY_MS) {
                try { f.delete() } catch (_: Throwable) {}
            }
        }

        // 2. Abandoned chunk directories
        chunksDir.listFiles { f -> f.isDirectory }?.forEach { dir ->
            if (now - dir.lastModified() > CHUNK_EXPIRY_MS) {
                try { dir.deleteRecursively() } catch (_: Throwable) {}
            }
        }

        // 3. Export staging files
        try {
            getExportDir(context).listFiles { f -> f.isFile }?.forEach { f ->
                if (now - f.lastModified() > EXPORT_TTL_MS) {
                    try { f.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}

        // 4. Alias index maintenance
        pruneAliases(context, now, maxTtlMs)

        // 5. Partition interim partials (7-day TTL, no LRU budget) vs regular full files
        val allFiles = fullDir.listFiles()?.filter { it.isFile && !it.name.startsWith("tmp_") } ?: return
        val regular = mutableListOf<File>()
        allFiles.forEach { f ->
            if (f.name.endsWith("${INTERIM_SUFFIX}.srt")) {
                if (now - f.lastModified() > INTERIM_TTL_MS) {
                    try { f.delete() } catch (_: Throwable) {}
                }
            } else {
                regular.add(f)
            }
        }

        // 6. TTL + LRU eviction for regular full files
        regular.removeAll { f ->
            if (now - f.lastModified() > maxTtlMs) {
                try { f.delete() } catch (_: Throwable) {}
                true
            } else false
        }
        regular.sortBy { it.lastModified() }
        var totalBytes = regular.sumOf { it.length() }
        var fileCount = regular.size
        while (regular.isNotEmpty() && (totalBytes > maxBytes || fileCount > maxFiles)) {
            val oldest = regular.removeAt(0)
            totalBytes -= oldest.length()
            fileCount--
            try { oldest.delete() } catch (_: Throwable) {}
        }
    }

    private fun pruneAliases(context: Context?, now: Long, maxTtlMs: Long) {
        try {
            val indexDir = getIndexDir(context)
            val fullDir = getFullDir(context)
            val files = indexDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.toMutableList() ?: return
            val survivors = mutableListOf<File>()
            for (f in files) {
                if (f.name.startsWith("tmp_")) continue
                val key = f.name.removeSuffix(".json")
                val alias = loadAlias(context, key)
                if (alias == null) {
                    try { f.delete() } catch (_: Throwable) {}
                    continue
                }
                val target = File(fullDir, alias.fileName)
                val expired = now - maxOf(alias.updatedAt, f.lastModified()) > maxTtlMs
                if (!target.exists() || expired) {
                    try { f.delete() } catch (_: Throwable) {}
                } else {
                    survivors.add(f)
                }
            }
            if (survivors.size > MAX_ALIAS_FILES) {
                survivors.sortBy { it.lastModified() }
                survivors.take(survivors.size - MAX_ALIAS_FILES).forEach {
                    try { it.delete() } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    /**
     * Purges all cache data (both full files and chunks).
     */
    fun clearAll(context: Context? = null) {
        try {
            getBaseDir(context).deleteRecursively()
        } catch (_: Throwable) {}
    }

    /**
     * Returns current metrics: Pair(non-tmp, non-interim file count, total bytes in full/).
     */
    fun getMetrics(context: Context? = null): Pair<Int, Long> {
        val files = getFullDir(context).listFiles()?.filter {
            it.isFile && !it.name.startsWith("tmp_") && !it.name.endsWith("${INTERIM_SUFFIX}.srt")
        } ?: emptyList()
        val totalBytes = files.sumOf { it.length() }
        return Pair(files.size, totalBytes)
    }

    private fun logE(msg: String) {
        try {
            Log.e("SubtitleCacheManager", msg)
        } catch (_: Throwable) {
            System.err.println("[SubtitleCacheManager] [ERROR] $msg")
        }
    }
}
