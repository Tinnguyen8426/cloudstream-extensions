package com.subtitlesuite.hook

import android.content.Context
import android.util.Log
import com.anime47.enricher.Anime47Provider
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Single hook manager: ensures every external provider is wrapped at the head by
 * [SubtitleEnrichedMainAPI] exactly once, idempotently, on a 3-second reconcile loop.
 */
object UnifiedSubtitleHook {
    private const val TAG = "UnifiedSubtitleHook"
    private const val POLL_INTERVAL_MS = 3000L

    private val DELEGATE_GETTERS = listOf("getBaseApi", "getOriginal", "getDelegate", "getBase", "getInner")
    private val PREFERRED_FIELDS = listOf("baseApi", "original", "delegate", "base", "inner")
    private val LEGACY_WRAPPER_MARKERS = listOf(
        "AITranslatorEnrichedMainAPI",
        "Anime47Hook\$EnrichedMainAPI",
        "Anime47EnrichedMainAPI",
        "KitsunekkoEnrichedMainAPI",
        "StremioEnrichedMainAPI"
    )
    private val loggedLegacyClasses = ConcurrentHashMap.newKeySet<String>()
    private val loggedBlankUrlProviders = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var appContext: Context? = null

    private var scope: CoroutineScope? = null
    private var pollingJob: Job? = null

    @Volatile
    private var attached: Boolean = false

    private fun isOurWrapper(api: MainAPI): Boolean {
        return api is SubtitleEnrichedMainAPI || api.javaClass.name.contains("SubtitleEnrichedMainAPI")
    }

    private fun isLegacyWrapper(api: MainAPI): Boolean {
        val className = api.javaClass.name
        return LEGACY_WRAPPER_MARKERS.any { className.contains(it) }
    }

    private fun isKnownWrapper(api: MainAPI): Boolean = isOurWrapper(api) || isLegacyWrapper(api)

    private fun getInnerDelegate(provider: MainAPI): MainAPI? {
        if (provider is SubtitleEnrichedMainAPI) {
            val b = provider.baseApi
            return if (b !== provider) b else null
        }

        val clazz = provider.javaClass

        for (getterName in DELEGATE_GETTERS) {
            try {
                val method = clazz.getMethod(getterName)
                if (MainAPI::class.java.isAssignableFrom(method.returnType)) {
                    val candidate = method.invoke(provider) as? MainAPI
                    if (candidate != null && candidate !== provider) return candidate
                }
            } catch (_: NoSuchMethodException) {
            } catch (_: Throwable) {}
        }

        var currentClass: Class<*>? = clazz
        while (currentClass != null && currentClass != Any::class.java && currentClass != MainAPI::class.java) {
            for (fieldName in PREFERRED_FIELDS) {
                try {
                    val field = currentClass.getDeclaredField(fieldName)
                    if (Modifier.isStatic(field.modifiers)) continue
                    if (MainAPI::class.java.isAssignableFrom(field.type)) {
                        field.isAccessible = true
                        val candidate = field.get(provider) as? MainAPI
                        if (candidate != null && candidate !== provider) return candidate
                    }
                } catch (_: NoSuchFieldException) {
                } catch (_: Throwable) {}
            }
            for (field in currentClass.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (MainAPI::class.java.isAssignableFrom(field.type)) {
                    try {
                        field.isAccessible = true
                        val candidate = field.get(provider) as? MainAPI
                        if (candidate != null && candidate !== provider) return candidate
                    } catch (_: Throwable) {}
                }
            }
            currentClass = currentClass.superclass
        }
        return null
    }

    private fun getLeafProvider(provider: MainAPI): MainAPI {
        val visited = Collections.newSetFromMap(IdentityHashMap<MainAPI, Boolean>())
        var current = provider
        visited.add(current)
        while (true) {
            val inner = getInnerDelegate(current) ?: break
            if (!visited.add(inner)) break
            current = inner
        }
        return current
    }

    private fun stripKnownWrappers(root: MainAPI): MainAPI {
        val visited = Collections.newSetFromMap(IdentityHashMap<MainAPI, Boolean>())
        var current = root
        while (isKnownWrapper(current)) {
            if (!isOurWrapper(current)) {
                val name = current.javaClass.name
                if (loggedLegacyClasses.add(name)) {
                    logW("Legacy subtitle wrapper detected: $name. Uninstall the 4 old subtitle extensions to avoid conflicts.")
                }
            }
            if (!visited.add(current)) {
                logW("Cycle detected in subtitle wrapper chain at ${current.name}")
                return current
            }
            val inner = getInnerDelegate(current) ?: return current
            if (inner === current) return current
            current = inner
        }
        return current
    }

    private fun unwrapOurWrappers(root: MainAPI): MainAPI {
        val visited = Collections.newSetFromMap(IdentityHashMap<MainAPI, Boolean>())
        var current = root
        while (isOurWrapper(current)) {
            if (!visited.add(current)) break
            val inner = getInnerDelegate(current) ?: break
            if (inner === current) break
            current = inner
        }
        return current
    }

    private fun isNativeAnime47(provider: MainAPI): Boolean {
        if (provider is Anime47Provider) return true
        if (provider.name.contains("Anime47", ignoreCase = true)) return true
        return provider.javaClass.name.contains("Anime47", ignoreCase = true)
    }

    fun syncPluginMapping(provider: MainAPI) {
        try {
            APIHolder.apis.withLock {
                APIHolder.apis = APIHolder.apis.filter { it.name != provider.name }
            }
            APIHolder.addPluginMapping(provider)
        } catch (_: Throwable) {
            try {
                APIHolder.addPluginMapping(provider)
            } catch (_: Throwable) {}
        }
    }

    fun deduplicateApis() {
        try {
            APIHolder.apis.withLock {
                APIHolder.apis = APIHolder.apis.distinctBy { it.name }
            }
        } catch (_: Throwable) {}
    }

    private fun prioritizeDomainProviders(providers: List<MainAPI>): List<MainAPI> =
        providers.filter { it.mainUrl.isNotBlank() } + providers.filter { it.mainUrl.isBlank() }

    @Synchronized
    fun reconcile() {
        val allProviders = APIHolder.allProviders
        allProviders.withLock {
            val seenNames = mutableSetOf<String>()
            var idx = 0
            while (idx < allProviders.size) {
                val p = allProviders.getOrNull(idx) ?: break
                if (!seenNames.add(p.name)) {
                    allProviders.removeAt(idx)
                } else {
                    idx++
                }
            }

            for (i in 0 until allProviders.size) {
                val current = allProviders.getOrNull(i) ?: continue
                val clean = stripKnownWrappers(current)
                val leaf = getLeafProvider(clean)

                if (isNativeAnime47(leaf)) {
                    if (clean !== current) {
                        allProviders[i] = clean
                        syncPluginMapping(clean)
                    }
                    continue
                }

                if (current is SubtitleEnrichedMainAPI && current.baseApi === clean && current.baseApi !== current) {
                    // Already normalized; no churn.
                    continue
                }

                val wrapped = SubtitleEnrichedMainAPI(clean)
                allProviders[i] = wrapped
                syncPluginMapping(wrapped)
                logI("Attached SubtitleSuite enricher to provider: ${leaf.name}")
            }

            val ordered = prioritizeDomainProviders(allProviders.toList())
            for (i in ordered.indices) {
                if (allProviders[i] !== ordered[i]) allProviders[i] = ordered[i]
            }
            val blankNames = ordered.filter { it.mainUrl.isBlank() }.map { it.name }.distinct()
            for (name in blankNames) {
                if (loggedBlankUrlProviders.add(name)) {
                    logI("URL-resolution priority: blank-mainUrl provider moved last: $name")
                }
            }
        }
        deduplicateApis()
    }

    fun attach(context: Context) {
        appContext = try { context.applicationContext ?: context } catch (_: Throwable) { context }
        if (attached) {
            try { reconcile() } catch (t: Throwable) { logW("Reconcile error: ${t.message}") }
            return
        }
        attached = true

        try { reconcile() } catch (t: Throwable) { logW("Initial reconcile error: ${t.message}") }

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        pollingJob = newScope.launch {
            while (isActive) {
                try {
                    reconcile()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logW("Reconcile error: ${e.message}")
                }
                delay(POLL_INTERVAL_MS)
            }
        }
        logI("Unified subtitle hook attached (providers=${APIHolder.allProviders.size})")
    }

    @Synchronized
    fun detach() {
        pollingJob?.cancel()
        pollingJob = null
        try { scope?.cancel() } catch (_: Throwable) {}
        scope = null
        attached = false

        try {
            val allProviders = APIHolder.allProviders
            allProviders.withLock {
                for (i in 0 until allProviders.size) {
                    val current = allProviders.getOrNull(i) ?: continue
                    val unwrapped = unwrapOurWrappers(current)
                    if (unwrapped !== current) {
                        allProviders[i] = unwrapped
                        try { syncPluginMapping(unwrapped) } catch (_: Throwable) {}
                    }
                }
            }
            deduplicateApis()
        } catch (t: Throwable) {
            logW("Detach restore error: ${t.message}")
        }

        try { MediaInfoStore.clear() } catch (_: Throwable) {}
        logI("Unified subtitle hook detached")
    }

    private fun logI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) { println("[$TAG] [INFO] $msg") }
    }

    private fun logW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) { System.err.println("[$TAG] [WARN] $msg") }
    }
}
