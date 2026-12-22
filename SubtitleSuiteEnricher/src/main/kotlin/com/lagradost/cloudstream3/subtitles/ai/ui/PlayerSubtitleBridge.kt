package com.lagradost.cloudstream3.subtitles.ai.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.subtitles.ai.server.AITranslatorLocalServer
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Snapshot of the subtitle track currently selected in the CloudStream player.
 */
data class PreferredSubtitleTrack(
    val name: String,
    val url: String,
    val languageCode: String,
    val originName: String,
    val headers: Map<String, String>
)

/**
 * Reflective bridge to the CloudStream player internals (4.7 - 4.9 tolerant).
 * All reflection is try/catch guarded; failures degrade to "do nothing" so the
 * emitted track remains selectable manually.
 */
object PlayerSubtitleBridge {
    private const val TAG = "PlayerSubtitleBridge"
    private const val PLAYER_VM_CLASS = "com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel"

    fun runOnMain(action: () -> Unit) {
        try {
            Handler(Looper.getMainLooper()).post {
                try { action() } catch (t: Throwable) { logW("main action failed: ${t.message}") }
            }
        } catch (_: Throwable) {}
    }

    private fun currentActivity(): Activity? = try { CommonActivity.activity } catch (_: Throwable) { null }

    private fun collectFragments(fm: Any?, depth: Int, out: MutableList<Any>) {
        if (fm == null || depth > 4) return
        val fragments = try {
            fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*>
        } catch (_: Throwable) {
            null
        } ?: return
        for (fragment in fragments) {
            if (fragment == null) continue
            out.add(fragment)
            val childFm = try {
                fragment.javaClass.getMethod("getChildFragmentManager").invoke(fragment)
            } catch (_: Throwable) {
                null
            }
            collectFragments(childFm, depth + 1, out)
        }
    }

    // Result pages also expose a `getPlayer()` (mini player), so method presence alone
    // is not enough: only fragments of the actual player hierarchy qualify.
    private val playerFragmentBaseClass: Class<*>? = try {
        Class.forName("com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment")
    } catch (_: Throwable) {
        null
    }

    /** Walks the class hierarchy so protected/renamed getters keep working. */
    private fun findByGetPlayer(fragment: Any?): Any? {
        if (fragment == null) return null
        var cls: Class<*>? = fragment.javaClass
        while (cls != null) {
            try {
                val method = cls.getDeclaredMethod("getPlayer")
                method.isAccessible = true
                return method.invoke(fragment)
            } catch (_: NoSuchMethodException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return try {
            fragment.javaClass.getMethod("getPlayer").invoke(fragment)
        } catch (_: Throwable) {
            null
        }
    }

    private data class FragmentScan(val fragment: Any?, val diagnostics: String)

    private fun scanPlayerFragment(verbose: Boolean): FragmentScan {
        val activity = currentActivity() ?: return FragmentScan(null, "no activity")
        val fm = try {
            activity.javaClass.getMethod("getSupportFragmentManager").invoke(activity)
        } catch (_: Throwable) {
            null
        } ?: return FragmentScan(null, "no fragment manager")

        val fragments = mutableListOf<Any>()
        collectFragments(fm, 0, fragments)

        val candidates = fragments.filter { fragment ->
            val base = playerFragmentBaseClass
            if (base != null) base.isInstance(fragment) else hasGetPlayer(fragment)
        }
        // The full-screen fragment wins over the result-page mini player.
        val ordered = candidates.sortedByDescending { it.javaClass.name.contains("GeneratorPlayer") }

        var fallback: Any? = null
        val diag = StringBuilder("frags=${fragments.size} cand=${candidates.size}")
        for (fragment in ordered) {
            val player = findByGetPlayer(fragment)
            if (verbose) {
                diag.append(" [")
                    .append(fragment.javaClass.simpleName)
                    .append(": player=")
                    .append(player?.javaClass?.simpleName ?: "null")
                    .append(" active=")
                    .append(invokeNoArg(player, "isActive").value)
                    .append("]")
            }
            if (player == null) continue
            if ((invokeNoArg(player, "isActive").value as? Boolean) == true) {
                return FragmentScan(fragment, diag.toString())
            }
            if (fallback == null) fallback = fragment
        }
        return FragmentScan(fallback, diag.toString())
    }

    private fun hasGetPlayer(fragment: Any): Boolean {
        var cls: Class<*>? = fragment.javaClass
        while (cls != null) {
            try {
                cls.getDeclaredMethod("getPlayer")
                return true
            } catch (_: NoSuchMethodException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return false
            }
        }
        return false
    }

    private fun findPlayerFragment(): Any? = scanPlayerFragment(false).fragment

    private fun playerOf(fragment: Any?): Any? = findByGetPlayer(fragment)

    private fun resolveViewModel(fragment: Any?): Any? {
        if (fragment != null) {
            var cls: Class<*>? = fragment.javaClass
            while (cls != null) {
                try {
                    val field = cls.getDeclaredField("viewModel")
                    field.isAccessible = true
                    val vm = field.get(fragment)
                    if (vm != null && vm.javaClass.name.contains("PlayerGeneratorViewModel")) return vm
                } catch (_: NoSuchFieldException) {
                    // keep walking up
                } catch (_: Throwable) {
                    break
                }
                cls = cls.superclass
            }
        }

        val owner = fragment ?: currentActivity() ?: return null
        return try {
            val providerCls = Class.forName("androidx.lifecycle.ViewModelProvider")
            val ownerCls = Class.forName("androidx.lifecycle.ViewModelStoreOwner")
            val vmCls = Class.forName(PLAYER_VM_CLASS)
            val provider = providerCls.getConstructor(ownerCls).newInstance(owner)
            providerCls.getMethod("get", Class::class.java).invoke(provider, vmCls)
        } catch (_: Throwable) {
            null
        }
    }

    private data class Inv(val ok: Boolean, val value: Any?, val detail: String)

    private fun invokeOne(target: Any?, name: String, arg: Any?): Inv {
        if (target == null) return Inv(false, null, "target=null")
        val methods = try {
            target.javaClass.methods.filter { it.name == name }
        } catch (t: Throwable) {
            return Inv(false, null, "method list failed: ${t.javaClass.simpleName}")
        }
        if (methods.isEmpty()) {
            return Inv(false, null, "no method '$name' on ${target.javaClass.simpleName}")
        }
        val method = methods.firstOrNull {
            it.parameterTypes.size == 1 && arg != null && it.parameterTypes[0].isInstance(arg)
        } ?: methods.firstOrNull { it.parameterTypes.size == 1 }
        ?: return Inv(
            false, null,
            "no 1-arg overload: " + methods.joinToString { m -> m.parameterTypes.simpleSignature() }
        )
        return try {
            Inv(true, method.invoke(target, arg), "(${method.parameterTypes[0].simpleName})")
        } catch (t: InvocationTargetException) {
            Inv(false, null, "threw ${t.targetException?.javaClass?.simpleName}: ${t.targetException?.message}")
        } catch (t: Throwable) {
            Inv(false, null, "threw ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun invokeNoArg(target: Any?, name: String): Inv {
        if (target == null) return Inv(false, null, "target=null")
        return try {
            val method = target.javaClass.methods.firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            } ?: return Inv(false, null, "no 0-arg '$name'")
            Inv(true, method.invoke(target), "()")
        } catch (t: InvocationTargetException) {
            Inv(false, null, "threw ${t.targetException?.javaClass?.simpleName}: ${t.targetException?.message}")
        } catch (t: Throwable) {
            Inv(false, null, "threw ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun setFieldDeep(target: Any, fieldName: String, value: Any?): Boolean {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val field = cls.getDeclaredField(fieldName)
                field.isAccessible = true
                field.set(target, value)
                return true
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return false
            }
        }
        return false
    }

    private fun Array<Class<*>>.simpleSignature(): String =
        "(" + joinToString { it.simpleName } + ")"

    private fun createSubtitleData(subFile: SubtitleFile): Any? {
        return try {
            val helperCls = Class.forName("com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper")
            val companion = helperCls.getField("Companion").get(null)
            val method = companion.javaClass.getMethod("getSubtitleData", SubtitleFile::class.java)
            method.invoke(companion, subFile)
        } catch (t: Throwable) {
            logW("getSubtitleData unavailable: ${t.message}")
            null
        }
    }

    fun isPlayerActive(): Boolean = try { findPlayerFragment() != null } catch (_: Throwable) { false }

    fun activePlayerFragmentClass(): String? = try { findPlayerFragment()?.javaClass?.name } catch (_: Throwable) { null }

    data class PlayerUiState(val active: Boolean, val uiVisible: Boolean)

    private const val UI_SHOWING_METHOD = "isUIShowing"
    private const val IS_SHOWING_FIELD = "isShowing"
    private const val TOP_HOLDER_ID_NAME = "player_top_holder"

    private val uiShowingMethods = ConcurrentHashMap<Class<*>, Method>()
    private val uiShowingFields = ConcurrentHashMap<Class<*>, Field>()
    private val uiShowingFieldMisses = ConcurrentHashMap.newKeySet<Class<*>>()
    @Volatile private var topHolderIdCache: Int = -2
    @Volatile private var uiUndetectableWarned = false

    /**
     * Resolves player existence and controls visibility in one fragment traversal.
     * uiVisible follows the player's own controls (auto-hide after ~3s while playing).
     */
    fun readPlayerUiState(): PlayerUiState {
        val fragment = try { findPlayerFragment() } catch (_: Throwable) { null }
            ?: return PlayerUiState(false, true)
        return PlayerUiState(true, isUiVisible(fragment))
    }

    private val uiStateCache = com.subtitlesuite.util.TtlValue<PlayerUiState>(ttlMs = 1000L)
    @Volatile private var lastUiState: PlayerUiState = PlayerUiState(false, true)

    /** Poller-friendly variant: the full fragment scan runs at most once per second. */
    fun readPlayerUiStateCached(): PlayerUiState = uiStateCache.get { readPlayerUiState() }

    /**
     * Thread-safe snapshot for the poller and watchdog.
     *
     * The fragment/view walk must never run on a background thread (it touches
     * FragmentManager and View internals), so when the cached value is stale the
     * scan is posted to the main looper and the previous snapshot is returned
     * immediately. Callers only need a recent-enough answer, never a blocking one.
     */
    fun readPlayerUiStateCooperative(): PlayerUiState {
        uiStateCache.getIfFresh()?.let { return it }
        // One scan at a time: the poller and the watchdog both call this and a
        // stalled main thread must not accumulate queued fragment walks.
        if (!com.subtitlesuite.util.UiScanGate.tryBegin(com.subtitlesuite.util.UiScanGate.inFlight)) {
            return lastUiState
        }
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val state = readPlayerUiState()
                    lastUiState = state
                    uiStateCache.put(state)
                } catch (_: Throwable) {
                } finally {
                    com.subtitlesuite.util.UiScanGate.inFlight.set(false)
                }
            }
        } catch (_: Throwable) {
            com.subtitlesuite.util.UiScanGate.inFlight.set(false)
        }
        return lastUiState
    }

    private fun isUiVisible(fragment: Any): Boolean {
        var methodSignal: Boolean? = null
        try {
            val method = uiShowingMethods[ fragment.javaClass ] ?: try {
                fragment.javaClass.getMethod(UI_SHOWING_METHOD).also {
                    uiShowingMethods[fragment.javaClass] = it
                }
            } catch (_: NoSuchMethodException) {
                null
            } catch (_: Throwable) {
                null
            }
            if (method != null) {
                methodSignal = method.invoke(fragment) as? Boolean
            }
        } catch (_: Throwable) {}

        val fieldSignal = readIsShowingField(fragment)
        val viewSignal = readTopHolderVisible(fragment)

        // "Visible if any signal says visible" — isShowing flips false during buffering/retry
        // flashes while the control bars are still on screen; trusting a single false signal
        // makes the overlay blink. Hiding requires every available signal to agree.
        if (methodSignal == true || fieldSignal == true || viewSignal == true) return true
        if (methodSignal == false || fieldSignal == false || viewSignal == false) return false

        if (!uiUndetectableWarned) {
            uiUndetectableWarned = true
            logW("Player UI visibility undetectable on ${fragment.javaClass.name}; defaulting to visible.")
        }
        return true
    }

    private fun readIsShowingField(fragment: Any): Boolean? {
        var cls: Class<*>? = fragment.javaClass
        while (cls != null) {
            val current = cls
            if (!uiShowingFieldMisses.contains(current)) {
                val field = uiShowingFields[current] ?: try {
                    val f = current.getDeclaredField(IS_SHOWING_FIELD)
                    if (f.type == Boolean::class.javaPrimitiveType || f.type == java.lang.Boolean::class.java) {
                        f.isAccessible = true
                        uiShowingFields[current] = f
                        f
                    } else {
                        uiShowingFieldMisses.add(current)
                        null
                    }
                } catch (_: NoSuchFieldException) {
                    uiShowingFieldMisses.add(current)
                    null
                } catch (_: Throwable) {
                    null
                }
                if (field != null) {
                    try {
                        (field.get(fragment) as? Boolean)?.let { return it }
                    } catch (_: Throwable) {
                        // keep walking up
                    }
                }
            }
            cls = current.superclass
        }
        return null
    }

    private fun readTopHolderVisible(fragment: Any): Boolean? {
        val root = try {
            fragment.javaClass.getMethod("getView").invoke(fragment) as? View
                ?: currentActivity()?.window?.decorView
        } catch (_: Throwable) {
            currentActivity()?.window?.decorView
        } ?: return null

        val cached = topHolderIdCache
        val id = if (cached != -2) cached else try {
            val resId = root.resources.getIdentifier(TOP_HOLDER_ID_NAME, "id", root.context.packageName)
            topHolderIdCache = resId
            resId
        } catch (_: Throwable) {
            0
        }
        if (id == 0) return null

        val holder = try { root.findViewById<View>(id) } catch (_: Throwable) { null } ?: return null
        return holder.isShown && holder.visibility == View.VISIBLE
    }


    /**
     * Reads the currently preferred subtitle track from the player (main thread recommended).
     */
    fun currentPreferredTrack(): PreferredSubtitleTrack? = currentPreferredTrackOf(findPlayerFragment())

    private fun currentPreferredTrackOf(fragment: Any?): PreferredSubtitleTrack? {
        val player = playerOf(fragment) ?: return null
        val sd = try {
            player.javaClass.getMethod("getCurrentPreferredSubtitle").invoke(player)
        } catch (_: Throwable) {
            null
        } ?: return null

        val cls = sd.javaClass
        fun str(methodName: String): String = try {
            cls.getMethod(methodName).invoke(sd) as? String ?: ""
        } catch (_: Throwable) {
            ""
        }

        val originName = try {
            val origin = cls.getMethod("getOrigin").invoke(sd)
            origin?.javaClass?.getMethod("name")?.invoke(origin) as? String ?: ""
        } catch (_: Throwable) {
            ""
        }

        val headers: Map<String, String> = try {
            val raw = cls.getMethod("getHeaders").invoke(sd) as? Map<*, *>
            raw?.entries?.mapNotNull { entry ->
                val key = entry.key as? String
                val value = entry.value as? String
                if (key != null && value != null) key to value else null
            }?.toMap() ?: emptyMap()
        } catch (_: Throwable) {
            emptyMap()
        }

        return PreferredSubtitleTrack(
            name = str("getName"),
            url = str("getUrl"),
            languageCode = str("getLanguageCode"),
            originName = originName,
            headers = headers
        )
    }

    /**
     * True when the currently preferred track is an AI loopback track served by this extension.
     */
    fun isPreferredOwnAiTrack(): Boolean {
        val url = try { currentPreferredTrack()?.url } catch (_: Throwable) { null } ?: return false
        return AITranslatorLocalServer.isOwnSubtitleUrl(url)
    }

    fun duration(): Long? {
        val player = playerOf(findPlayerFragment()) ?: return null
        return try {
            player.javaClass.getMethod("getDuration").invoke(player) as? Long
        } catch (_: Throwable) {
            null
        }
    }

    private val VERIFY_ATTEMPTS_MS = longArrayOf(1200L, 2500L, 4500L, 7000L)
    private const val MAX_RECENT_RELOADS = 32
    private val recentReloads = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_RECENT_RELOADS
        }
    )

    @Volatile private var bootGuardUntilMs: Long = 0L
    private val mediaGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val loadLinksToken = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var reloadRequested: Boolean = false

    /**
     * Marks the start of one loadLinks call (one video) and returns its token.
     * The token does not change at handoff, so deferred tracks queued while the
     * sources were scraping still belong to the same video in the player.
     */
    fun beginLoadLinks(): Long = loadLinksToken.incrementAndGet()

    fun currentLoadLinksToken(): Long = loadLinksToken.get()

    /** Call whenever a new video/session starts; invalidates deferred reloads. */
    fun markNewMediaGeneration(): Long {
        reloadRequested = false
        return mediaGeneration.incrementAndGet()
    }

    /** Current media generation; a deferred action captured an older one is discarded. */
    fun currentGeneration(): Long = mediaGeneration.get()

    /** True once a reload happened after the last new-media mark. */
    fun reloadRequestedSinceBoot(): Boolean = reloadRequested

    fun clearReloadRequested() {
        reloadRequested = false
    }

    /**
     * Marks the player boot window: no reload may happen until it elapses.
     * Called at the loadLinks -> player handoff.
     */
    fun markPlayerBootWindow(guardMs: Long) {
        val until = System.currentTimeMillis() + guardMs.coerceAtLeast(0L)
        if (until > bootGuardUntilMs) bootGuardUntilMs = until
    }

    fun bootGuardActive(): Boolean = System.currentTimeMillis() < bootGuardUntilMs

    /** Milliseconds left in the boot guard (0 when it has already elapsed). */
    fun bootGuardRemainingMs(): Long = (bootGuardUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)

    /** True when auto-switch is disabled or the player is still booting. */
    fun shouldSkipReload(url: String): Boolean {
        val now = System.currentTimeMillis()
        val last = recentReloads[url]
        val recent = last != null && now - last < 45_000L
        return !com.subtitlesuite.config.LowRamPolicy.shouldReloadPlayer(
            nowMs = now,
            bootGuardUntilMs = bootGuardUntilMs,
            autoSwitchEnabled = com.subtitlesuite.config.SuiteConfig.autoSwitchToAiTrackEnabled,
            recentlyReloaded = recent
        )
    }

    /**
     * Mirrors CloudStream's own GeneratorPlayer.addAndSelectSubtitles flow:
     *   1. viewModel.addSubtitles(set)            -> appears in the subtitle list
     *   2. player.setActiveSubtitles(state subs)  -> joins the player's subtitle catalog
     *   3. player.setPreferredSubtitles(data)     -> stores currentSubtitles, reports reload need
     *   4. player.saveData() + reloadPlayer(ctx)  -> media pipeline picks the new track
     *   5. onRenderFirst re-applies currentSubtitles -> track actually shows
     * The reload happens at most once per URL, then a verify loop (fresh fragment/player
     * resolution each attempt) confirms the preference on the reloaded player.
     */
    fun addAndPrefer(subFile: SubtitleFile) {
        runOnMain {
            com.subtitlesuite.config.SuiteDiagnostics.mark("prefer:start")
            try {
                val scan = scanPlayerFragment(true)
                val fragment = scan.fragment
                val player = playerOf(fragment)
                val vm = resolveViewModel(fragment)
                logI(
                    "addAndPrefer '${subFile.lang}': ${scan.diagnostics} -> fragment=" +
                        "${fragment?.javaClass?.name ?: "null"}, player=${player?.javaClass?.name ?: "null"}, vm=${vm != null}"
                )

                val subtitleData = createSubtitleData(subFile)
                if (subtitleData == null) {
                    logW("Cannot build SubtitleData for '${subFile.lang}'; track stays manually selectable.")
                    return@runOnMain
                }

                if (vm != null) {
                    val added = invokeOne(vm, "addSubtitles", setOf(subtitleData))
                    logI("addSubtitles '${subFile.lang}': ok=${added.ok} ${added.detail}")
                } else {
                    logW("PlayerGeneratorViewModel unresolved; '${subFile.lang}' may not appear in the subtitle list.")
                }
                com.subtitlesuite.config.SuiteDiagnostics.mark("prefer:add")

                if (!com.subtitlesuite.config.LowRamPolicy.mayPreferTrackDuringBoot(
                        liteMode = com.subtitlesuite.config.SuiteConfig.liteModeEnabled,
                        bootGuardActive = bootGuardActive()
                    )) {
                    // Lite device during player boot: the track is in the list, but
                    // rebuilding the media pipeline now is the riskiest allocation
                    // spike of the whole handoff window. Select it manually instead.
                    com.subtitlesuite.config.SuiteDiagnostics.mark("prefer:deferred")
                    logI("Track '${subFile.lang}' added to the list; preference deferred until the player finishes booting (lite).")
                    return@runOnMain
                }

                if (player == null) {
                    logW("Player unresolved; '${subFile.lang}' added to the list only (select manually).")
                    return@runOnMain
                }

                if (shouldSkipReload(subFile.url)) {
                    // Track is in the list already; preferring/reloading now would
                    // tear down a booting player. Retry once after the guard.
                    val waited = try { preferDeferred(subFile) } catch (_: Throwable) { false }
                    logI("Reload suppressed for '${subFile.lang}' (boot/auto-switch/recent); deferred=$waited")
                    return@runOnMain
                }

                val catalog = buildCatalog(vm, subtitleData)
                val catalogSet = invokeOne(player, "setActiveSubtitles", catalog)
                logI("setActiveSubtitles(${catalog.size}): ok=${catalogSet.ok} ${catalogSet.detail}")

                val prefer = invokeOne(player, "setPreferredSubtitles", subtitleData)
                val status = subtitleStatusOf(player, subtitleData)
                logI(
                    "setPreferredSubtitles '${subFile.lang}': ok=${prefer.ok} value=${prefer.value} " +
                        "status=${status ?: "unknown"} ${prefer.detail}"
                )
                if (!prefer.ok) {
                    val fieldSet = setFieldDeep(player, "currentSubtitles", subtitleData)
                    logI("fallback currentSubtitles field set=$fieldSet")
                }

                val needsReload = !(prefer.ok && (prefer.value as? Boolean) == false && status == "IS_ACTIVE")
                if (!needsReload) {
                    logI("Track already active in the media pipeline; no reload needed: '${subFile.lang}'")
                    return@runOnMain
                }

                val now = System.currentTimeMillis()
                val last = recentReloads[subFile.url]
                if (last != null && now - last < 45_000L) {
                    logI("Skipping reload for '${subFile.lang}' (already reloaded ${(now - last) / 1000}s ago)")
                    scheduleVerify(subFile, 0)
                    return@runOnMain
                }
                val activity = (fragment?.let { invokeNoArg(it, "getActivity").value }) as? Activity
                    ?: currentActivity()
                if (activity == null) {
                    logW("No activity for reloadPlayer; '${subFile.lang}' remains in the list only.")
                    scheduleVerify(subFile, 0)
                    return@runOnMain
                }

                invokeNoArg(player, "saveData")
                com.subtitlesuite.config.SuiteDiagnostics.mark("prefer:reload")
                val reload = invokeOne(player, "reloadPlayer", activity)
                recentReloads[subFile.url] = now
                reloadRequested = true
                com.subtitlesuite.config.SuiteDiagnostics.mark("player:reload '${subFile.lang}'")
                logI("reloadPlayer for '${subFile.lang}': ok=${reload.ok} ${reload.detail}")
                scheduleVerify(subFile, 0)
            } catch (t: Throwable) {
                logW("addAndPrefer failed for '${subFile.lang}': ${t.message}")
            }
        }
    }

    private fun preferDeferred(subFile: SubtitleFile): Boolean {
        val delayMs = (bootGuardUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (delayMs <= 0L || !com.subtitlesuite.config.SuiteConfig.autoSwitchToAiTrackEnabled) return false
        val generation = mediaGeneration.get()
        try {
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    val stillValid = com.subtitlesuite.config.LowRamPolicy.shouldRunDeferred(
                        capturedGeneration = generation,
                        currentGeneration = mediaGeneration.get(),
                        autoSwitchEnabled = com.subtitlesuite.config.SuiteConfig.autoSwitchToAiTrackEnabled
                    )
                    if (stillValid) addAndPrefer(subFile) else Unit
                } catch (_: Throwable) {}
            }, delayMs + 500L)
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    private fun buildCatalog(vm: Any?, subtitleData: Any): Set<Any?> {
        val catalog = LinkedHashSet<Any?>()
        try {
            val state = vm?.let { invokeNoArg(it, "getState").value }
            val subs = state?.let { invokeNoArg(it, "getSubtitles").value } as? Iterable<*>
            subs?.forEach { if (it != null) catalog.add(it) }
        } catch (_: Throwable) {
        }
        catalog.add(subtitleData)
        return catalog
    }

    private fun subtitleStatusOf(player: Any?, subtitleData: Any): String? {
        if (player == null) return null
        return try {
            var cls: Class<*>? = player.javaClass
            var helper: Any? = null
            while (cls != null) {
                try {
                    val field = cls.getDeclaredField("subtitleHelper")
                    field.isAccessible = true
                    helper = field.get(player)
                    break
                } catch (_: NoSuchFieldException) {
                    cls = cls.superclass
                }
            }
            val method = helper?.javaClass?.methods?.firstOrNull {
                it.name == "subtitleStatus" && it.parameterTypes.size == 1
            } ?: return null
            val status = method.invoke(helper, subtitleData) as? Enum<*>
            status?.name
        } catch (_: Throwable) {
            null
        }
    }

    private fun scheduleVerify(subFile: SubtitleFile, attempt: Int) {
        if (attempt >= VERIFY_ATTEMPTS_MS.size) {
            logW("Auto-select verify ended without confirmation for '${subFile.lang}'; track remains in the subtitle list.")
            return
        }
        val delayMs = VERIFY_ATTEMPTS_MS[attempt]
        val action = Runnable {
            if (bootGuardActive()) {
                logI("verify #${attempt + 1}: player boot guard active; stopping verify for '${subFile.lang}'")
                return@Runnable
            }
            try {
                val scan = scanPlayerFragment(false)
                val player = playerOf(scan.fragment)
                if (player == null) {
                    logW("verify #${attempt + 1}: player unresolved; retrying")
                    scheduleVerify(subFile, attempt + 1)
                    return@Runnable
                }
                val current = currentPreferredTrackOf(scan.fragment)
                if (current?.url == subFile.url) {
                    logI("Preferred track verified after reload (#${attempt + 1}): '${subFile.lang}'")
                    return@Runnable
                }
                val subtitleData = createSubtitleData(subFile)
                if (subtitleData == null) {
                    logW("verify #${attempt + 1}: SubtitleData build failed")
                    scheduleVerify(subFile, attempt + 1)
                    return@Runnable
                }
                val prefer = invokeOne(player, "setPreferredSubtitles", subtitleData)
                val status = subtitleStatusOf(player, subtitleData)
                logI(
                    "verify #${attempt + 1} '${subFile.lang}': setPreferred ok=${prefer.ok} value=${prefer.value} " +
                        "status=${status ?: "unknown"} current=${current?.url?.takeLast(48)}"
                )
                if (prefer.ok && (prefer.value as? Boolean) == false && status == "IS_ACTIVE") {
                    logI("AI track active in media pipeline; override applied: '${subFile.lang}'")
                    return@Runnable
                }
                scheduleVerify(subFile, attempt + 1)
            } catch (t: Throwable) {
                logW("verify #${attempt + 1} failed: ${t.message}")
                scheduleVerify(subFile, attempt + 1)
            }
        }
        if (delayMs <= 0L) {
            action.run()
        } else {
            try {
                Handler(Looper.getMainLooper()).postDelayed(action, delayMs)
            } catch (_: Throwable) {
                action.run()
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
