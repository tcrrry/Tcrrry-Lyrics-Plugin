package com.tcrrry.lyrics.engine.metadata

import android.os.Handler
import android.os.Looper
import android.view.View
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObserver
import java.util.WeakHashMap

internal object RegionalNames {
    // Zero is a real Core 27 selection (ORIGINAL_HYPER).
    fun alternate(primary: Int) = if (primary == 1) 0 else 1

    fun reversePair(mainland: DualCatalog.Credit?, origin: DualCatalog.Credit?): DualCatalog.Credit? {
        if (mainland == null || origin == null) return null
        val title = origin.title.takeIf { mainland.title.isNotBlank() }.orEmpty()
        val artist = origin.artist.takeIf { mainland.artist.isNotBlank() }.orEmpty()
        if (title.isBlank() && artist.isBlank()) return null
        return DualCatalog.Credit(mainland.title, mainland.artist, title, artist)
    }

    fun verifiedOrigin(mainland: DualCatalog.Credit?, cached: DualCatalog.Credit?): DualCatalog.Credit? {
        if (mainland == null || cached == null || mainland.title.isBlank() || mainland.artist.isBlank() ||
            mainland.title != cached.title || mainland.artist != cached.artist ||
            cached.originalTitle.isBlank() || cached.originalArtist.isBlank()) return null
        return DualCatalog.Credit(cached.originalTitle, cached.originalArtist)
    }
    fun accountPair(account: DualCatalog.Credit?, original: DualCatalog.Credit?): DualCatalog.Credit? {
        if (account == null || original == null || account.title.isBlank() || account.artist.isBlank() ||
            original.title.isBlank() || original.artist.isBlank()) return null
        if (different(original.title, account.title) == null &&
            different(original.artist, account.artist) == null) return null
        return account.copy(originalTitle = original.title, originalArtist = original.artist)
    }
    fun suffix(name: String, parentheses: Boolean) = when {
        name.isBlank() -> ""
        parentheses -> " ($name)"
        else -> "  $name"
    }
    fun companion(primary: Int, pair: DualCatalog.Credit?, song: Boolean): String? {
        if (pair == null) return null
        return if (primary == 1) {
            if (song) pair.originalTitle else pair.originalArtist
        } else if (song) pair.title else pair.artist
    }
    fun additions(raw: String, region: String?, translation: String?): String {
        val other = different(raw, region)
        val chinese = different(raw, translation)?.takeIf {
            MediaMetadataTranslationPolicy.containsHanzi(it) &&
                !MediaMetadataTranslationPolicy.containsKana(it) &&
                !MediaMetadataTranslationPolicy.containsHangul(it) &&
                (other == null || different(other, it) != null)
        }
        return listOfNotNull(other, chinese).joinToString(" · ")
    }
    fun different(raw: String, localized: String?): String? {
        val name = localized?.trim()?.takeIf { it.isNotBlank() } ?: return null
        fun key(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT).filterNot(Char::isWhitespace)
        return name.takeUnless { key(it) == key(raw) || key(raw).endsWith("("+key(it)+")") }
    }
}

/** AM++ 1.7.5 HLE uses per-request storefronts. Do not change the account or its active profile. */
internal class DualCatalog(
    private val context: PluginContext,
    private val active: () -> Boolean,
    private val refresh: () -> Unit,
    private val store: RegionalCreditStore? = null,
    private val renderRow: (View) -> Unit = {},
    private val translations: RegionalTranslations? = null,
) : AutoCloseable {
    data class Credit(val title: String, val artist: String,
        val originalTitle: String = "", val originalArtist: String = "")
    private val original get() = primary == 0 || primary == 1
    private var primary = 0
    private var epoch = 0
    private val recovered = android.util.LruCache<String, Credit>(256)
    // Only verified, same-ID account pairs. Recheck both mainland fields after a mode change.
    private val recentPairs = android.util.LruCache<String, Credit>(256)
    private val confirmed = android.util.LruCache<String, Credit>(3000)
    private fun withOriginal(id: String, pair: Credit): Credit {
        if (primary != 0 && primary != 6) return pair
        val source = confirmed.get(id) ?: return pair
        return pair.copy(originalTitle = source.title.ifBlank { pair.originalTitle },
            originalArtist = source.artist.ifBlank { pair.originalArtist })
    }
    private fun rememberOriginal(id: String, source: Credit) {
        if (stopped || !active() || id.toLongOrNull() == null) return
        if ((primary != 0 && primary != 6) || confirmed.put(id, source) == source) return
        // An original alias can arrive after a same-region miss.
        if (misses.remove(id) != null && results.get(id) == null) {
            ahead.add(id)
            enqueue(id)
        }
        val old = results.get(id) ?: store?.get(key(id))?.value ?: return
        val combined = withOriginal(id, old)
        if (combined == old) return
        results.put(id, combined)
        store?.put(key(id), combined, true)
        translations?.prepare(id, combined)
        requestRefresh()
    }
    private val albumArtists = android.util.LruCache<String, String>(1024)
    fun songArtist(view: View): String? = identity(view)?.let { albumArtists.get(it) }
    private val hints = android.util.LruCache<String, Credit>(512)
    fun companionName(pair: Credit?, isSong: Boolean) = RegionalNames.companion(primary, pair, isSong)
    private fun resetProfile() {
        epoch++
        results.evictAll()
        recovered.evictAll()
        fallback.evictAll()
        misses.evictAll()
        pending.clear()
        ahead.clear()
        running.clear()
        secondary = RegionalNames.alternate(primary)
        triedHost.evictAll()
        hints.evictAll()
        translations?.cancel()
        if (resolver != null) {
            com.tcrrry.lyrics.plugin.PluginDiagnosticLog.record("双地区名称 primary=$primary secondary=$secondary original=$original")
            currentPage?.let(::warm)
            requestRefresh()
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private val handles = mutableListOf<AutoCloseable>()
    private val playerViews = WeakHashMap<View, String>()
    private val nativeLookups = android.util.LruCache<String, Any>(3000)
    private val roots = WeakHashMap<View, String>()
    private val pending = linkedSetOf<String>()
    private val ahead = linkedSetOf<String>()
    private class Page {
        val ids = arrayListOf<String>()
        val positions = hashMapOf<String, Int>()
        var anchor = 0
    }
    private val pages = WeakHashMap<Any, Page>()
    private var currentPage: Page? = null

    private fun preparePage(owner: Any, ids: List<String>) {
        if (stopped || !active()) return
        val page = pages.getOrPut(owner) { Page() }
        currentPage = page
        for (id in ids) {
            if (id.toLongOrNull() == null || id in page.positions) continue
            page.positions[id] = page.ids.size
            page.ids.add(id)
        }
        if (page.ids.size <= 32 || ids.size > 1) warm(page)
    }
    private fun warm(page: Page) {
        if (!active() || secondary < 0 || resolver == null || stopped) return
        val now = android.os.SystemClock.uptimeMillis()
        val distance = 10
        for (i in (page.anchor - 2).coerceAtLeast(0) until minOf(page.ids.size, page.anchor + distance)) {
            val id = page.ids[i]
            val available = cached(id)
            if (available != null) {
                if (i in page.anchor..(page.anchor + 11)) translations?.prepare(id, available)
                continue
            }
            if ((running[id] ?: 0L) > now || (misses.get(id) ?: 0L) > now) continue
            if (ahead.size >= 32) break
            ahead.add(id)
            enqueue(id)
        }
    }
    private fun enqueue(id: String) {
        if (pending.add(id) && pending.size == 1) main.post(drain)
    }
    private fun key(id: String) = "$primary-$secondary-$original:$id"
    private val triedHost = android.util.LruCache<String, Boolean>(3000)
    private val hostCached by lazy {
        resolverType.declaredMethods.firstOrNull {
            it.name == "cachedLocalizedMetadata" && it.parameterCount == 3
        } ?: resolverType.declaredMethods.firstOrNull {
            it.name.substringBefore('$') == "cachedLocalizedMetadata" && it.parameterCount in 3..4
        }
    }
    private fun hostCachedModeArg(method: java.lang.reflect.Method): Any? {
        val firstParam = method.parameterTypes.firstOrNull() ?: return secondary
        if (firstParam == Int::class.javaPrimitiveType || firstParam == Integer::class.java) return secondary
        val constants = firstParam.enumConstants ?: return null
        val selectionMethod = runCatching { firstParam.getMethod("getContentUiLanguageSelection") }.getOrNull()
        return constants.firstOrNull { entry ->
            selectionMethod != null && (selectionMethod.invoke(entry) as? Int) == secondary
        }
    }
    @Volatile private var hostStore: Any? = null
    private val hostStoreType by lazy { type("AppleMetadataOverrideStore") }
    private val accountRead by lazy { hostStoreType.getMethod("accountMetadata", String::class.java) }
    private val aliasRead by lazy { hostStoreType.getMethod("resolvedSongAlias", String::class.java, Boolean::class.javaPrimitiveType) }
    private val accountLocale by lazy { resolverType.getDeclaredMethod("accountLocale", Boolean::class.javaPrimitiveType).apply { isAccessible = true } }
    private val engine by lazy { type("AppleMetadataResolutionEngine") }
    private val localeMatch by lazy { engine.declaredMethods.first { it.name.startsWith("accountLocaleMatches") && it.parameterCount == 3 } }
    private fun sameRegion(native: Any): Boolean = runCatching {
        val locale = accountLocale.invoke(native, true)
        localeMatch.invoke(engine.getField("INSTANCE").get(null), "zh-Hans-CN", "cn", locale) == true
    }.onFailure(::report).getOrDefault(false)

    // Core 27 can skip CN before regionalAliasForDisplay. Read both sides by
    // the exact same ID. Do not seed the persistent catalog with an account snapshot.
    private fun localPair(id: String): Credit? = runCatching {
        val host = hostStore ?: return null
        val account = readCredit(accountRead.invoke(host, id)) ?: return null
        val alias = readCredit(aliasRead.invoke(host, id, primary == 0)) ?: confirmed.get(id)
        RegionalNames.accountPair(account, alias)
    }.onFailure(::report).getOrNull()

    private fun fromHost(id: String): Credit? {
        val native = resolver ?: return null
        val method = hostCached ?: return null
        if (secondary < 0 || primary == 1 || triedHost.get(key(id)) != null) return null
        triedHost.put(key(id), true)
        val alias = runCatching {
            val modeArg = hostCachedModeArg(method) ?: return null
            val item = nativeLookups.get(id)
            val kind = item?.javaClass?.getMethod("getEntityType")?.invoke(item) ?: song
            // 1.7.6 adds an optional derived artist. Let the resolver use its own verified metadata.
            readCredit(if (method.parameterCount == 4) method.invoke(native, modeArg, kind, id, null)
                else method.invoke(native, modeArg, kind, id))
        }.getOrNull() ?: return null
        val pair = withOriginal(id, alias)
        if (pair.title.isBlank() && pair.artist.isBlank()) return null
        results.put(id, pair)
        store?.put(key(id), pair, original)
        return pair
    }
    private fun cached(id: String): Credit? {
        results.get(id)?.let { return it }
        val row = store?.get(key(id)) ?: return fromHost(id)
        if (row.expires <= System.currentTimeMillis() && (running[id] ?: 0L) <= android.os.SystemClock.uptimeMillis()) {
            ahead.add(id)
            enqueue(id)
        }
        val pair = withOriginal(id, row.value)
        if (pair != row.value) store?.put(key(id), pair, true)
        results.put(id, pair)
        return pair
    }
    fun cacheSize() = store?.size() ?: 0
    fun clearCache() {
        translations?.cancel()
        store?.clear()
        recentPairs.evictAll()
        triedHost.evictAll()
        epoch++
        results.evictAll()
        fallback.evictAll()
        recovered.evictAll()
        misses.evictAll()
        running.clear()
        pending.clear()
        ahead.clear()
    }
    private val running = mutableMapOf<String, Long>()
    private val results = android.util.LruCache<String, Credit>(3000)
    private val misses = android.util.LruCache<String, Long>(512)
    @Volatile private var resolver: Any? = null
    @Volatile private var secondary = -1
    @Volatile private var stopped = false
    private val prefix = "io.github.proify.lyricon.amprovider.xposed."
    private fun type(name: String) = Class.forName(prefix + name, false, PluginContext::class.java.classLoader)
    private val resolverType by lazy { type("AppleInternalCatalogResolver") }
    private val selection by lazy { resolverType.getDeclaredField("contentUiLanguageSelection").apply { isAccessible = true } }
    private val lookup by lazy { type("AppleInternalCatalogResolver\$LocalizedLookup").declaredConstructors.single { it.parameterCount == 3 } }
    private val song by lazy { type("AppleInternalCatalogResolver\$LocalizedEntityType").enumConstants!!.first { (it as Enum<*>).name == "SONG" } }
    private val priority by lazy { type("AppleInternalCatalogResolver\$RequestPriority").enumConstants!!.first { (it as Enum<*>).name == "VISIBLE" } }
    private val resolve by lazy { resolverType.getDeclaredMethod("resolveManyForContentUiLanguage",
        Collection::class.java, Int::class.javaPrimitiveType, priority.javaClass, Function2::class.java) }
    private val originalBatch by lazy {
        resolverType.declaredMethods.firstOrNull {
            it.name.startsWith("resolveCachedOriginalLocalizedMetadataBatch") && it.parameterCount == 3
        }
    }
    private val originalUsable by lazy {
        resolverType.declaredMethods.firstOrNull {
            it.name.startsWith("isOriginalSongAliasUsable") && it.parameterCount == 4
        }
    }
    private val hostEntity by lazy { hostStoreType.getMethod("entityType", String::class.java) }
    private fun kind(id: String): Any = runCatching {
        val item = nativeLookups.get(id)
        item?.javaClass?.getMethod("getEntityType")?.invoke(item) ?: hostStore?.let { hostEntity.invoke(it, id) }
    }.getOrNull() ?: song

    private fun mainland(id: String, same: Boolean): Credit? = runCatching {
        val host = hostStore ?: return null
        readCredit(aliasRead.invoke(host, id, false))
            ?: if (same) readCredit(accountRead.invoke(host, id)) else null
    }.onFailure(::report).getOrNull()

    private fun readCredit(alias: Any?) = alias?.let {
        Credit(it.javaClass.getMethod("getTitle").invoke(it) as? String ?: "",
            it.javaClass.getMethod("getArtist").invoke(it) as? String ?: "")
    }
    fun profile() = if (resolver == null) "等待读取 AM++ 地区" else when (primary) {
        1 -> "中国大陆主名称 · 原地区副名称"
        0 -> "原地区主名称 · 中国大陆副名称"
        6 -> "日本主名称 · 中国大陆副名称"
        else -> "AM++ 主名称 · 中国大陆副名称"
    }

    private var reported = false
    private fun report(t: Throwable) {
        if (!reported) { reported = true; context.log("双地区名称：当前 AM++ 解析接口不可用", t) }
    }
    private fun observe(owner: Class<*>, name: String, count: Int, cb: (PluginObservation) -> Unit) {
        val method = owner.declaredMethods.single { it.name == name && it.parameterCount == count }
        handles += context.hooks.observe(method, object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (!stopped && call.throwable == null) runCatching { cb(call) }.onFailure(::report)
            }
        })
    }
    private fun capture(instance: Any?) {
        if (instance == null || instance === resolver || stopped) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { if (!stopped) capture(instance) }
            return
        }
        if (resolver != null) confirmed.evictAll()
        primary = selection.getInt(instance)
        resolver = instance
        resetProfile()
    }
    private var scheduled = false
    private val repaint = Runnable {
        scheduled = false
        if (!stopped && active()) refresh()
    }
    private fun requestRefresh() {
        if (!scheduled) {
            scheduled = true
            main.postDelayed(repaint, 16L)
        }
    }
    private fun bind(root: View?, id: String?) {
        if (root == null || stopped || Looper.myLooper() != Looper.getMainLooper()) return
        if (id == null || id.toLongOrNull() == null || id.startsWith("0")) {
            if (roots.remove(root) == null) return
        } else if (roots.put(root, id) == id) return
        if (id != null && active()) {
            val page = currentPage?.takeIf { id in it.positions } ?: pages.values.firstOrNull { id in it.positions }
            if (page != null) {
                currentPage = page
                page.anchor = page.positions.getValue(id)
                warm(page)
            }
        }
        if (active() && root.isAttachedToWindow) requestRefresh()
    }
    fun install() {
        // Core 27 reuses a different resolver for each mode. Observe the active
        // coordinator, including when a previously used mode is restored.
        runCatching {
            val runtime = Class.forName("dev.amenhancer.module.hook.HleMetadataRuntime", false, context.javaClass.classLoader)
            val resolution = runtime.getDeclaredField("resolution").apply { isAccessible = true }
            val owner = type("AppleInAppMetadataResolutionCoordinator")
            val field = owner.getDeclaredField("catalogResolver").apply { isAccessible = true }
            val data = owner.getDeclaredField("metadataStore").apply { isAccessible = true }
            observe(runtime, "setMode", 1) { call ->
                if (Looper.myLooper() != Looper.getMainLooper()) return@observe
                val coordinator = resolution.get(call.receiver)
                if (coordinator == null) {
                    resolver = null
                    hostStore = null
                    confirmed.evictAll()
                    resetProfile()
                    secondary = -1
                    requestRefresh()
                } else {
                    hostStore = data.get(coordinator)
                    capture(field.get(coordinator))
                }
            }
        }.onFailure(::report)
        // Core 27 hides equivalent account aliases. Observe the validated CN result
        // before the host drops it; never modify its return value or account profile.
        runCatching {
            val request = type("AppleInternalCatalogResolver\$LocalizedRequest")
            val selection = request.getMethod("getSelection")
            val mediaId = request.getMethod("getMediaId")
            observe(type("CatalogOriginalResolutionKt"), "regionalAliasForDisplay", 3) { call ->
                if (call.result?.javaClass?.simpleName != "Unchanged") return@observe
                val args = call.arguments
                val region = selection.invoke(args[0]) as? Int ?: return@observe
                if (region != secondary) return@observe
                val id = mediaId.invoke(args[0]) as? String ?: return@observe
                val cn = readCredit(args[1]) ?: return@observe
                main.post {
                    if (!stopped && secondary == region && active() && running.containsKey(id)) {
                        recovered.put(id, cn)
                    }
                }
            }
        }.onFailure(::report)
        runCatching {
            val owner = type("AppleMetadataOverrideStore")
            observe(owner, "cacheAlias", 3) { call ->
                hostStore = call.receiver
                val args = call.arguments
                val id = args[0] as? String ?: return@observe
                val source = readCredit(call.result) ?: return@observe
                main.post {
                    if ((primary == 0 && args[2] == true) || (primary == 6 && args[2] == false))
                        rememberOriginal(id, source)
                }
            }
            observe(owner, "commitAlias", 3) { call ->
                hostStore = call.receiver
                if (call.result != true) return@observe
                val args = call.arguments
                val id = args[0] as? String ?: return@observe
                val source = readCredit(args[1]) ?: return@observe
                main.post {
                    if (!stopped && primary == 1 && args[2] == false && misses.remove(id) != null && active()) {
                        ahead.add(id)
                        enqueue(id)
                    }
                    if ((primary == 0 && args[2] == true) || (primary == 6 && args[2] == false))
                        rememberOriginal(id, source)
                }
            }
        }.onFailure(::report)
        runCatching {
            val early = EarlyRowBinding(context, active, ::bind, { root ->
                if (root.isAttachedToWindow) renderRow(root)
            }, { id, artist -> albumArtists.put(id, artist) })
            handles += early
            early.install()
        }.onFailure { context.log("双地区：使用标准行绑定", it) }
        runCatching {
            observe(type("AppleMetadataOverrideStore"), "rememberOriginalMetadata", 3) { call ->
                val args = call.arguments
                if (active() && primary == 0 && args[2] == true) {
                    val id = args[0] as? String ?: return@observe
                    val source = readCredit(args[1]) ?: return@observe
                    if (Looper.myLooper() == Looper.getMainLooper()) rememberOriginal(id, source)
                    else main.post { rememberOriginal(id, source) }
                }
            }
        }.onFailure(::report)
        runCatching {
            val owner = type("AppleMetadataOverrideStore")
            observe(owner, "rememberConfiguredMetadata", 2) { call ->
                if (active() && primary == 6) {
                    val args = call.arguments
                    val id = args[0] as? String ?: return@observe
                    val source = readCredit(args[1]) ?: return@observe
                    if (Looper.myLooper() == Looper.getMainLooper()) rememberOriginal(id, source)
                    else main.post { if (primary == 6) rememberOriginal(id, source) }
                }
            }
        }.onFailure(::report)
        store?.load {
            if (!stopped) {
                com.tcrrry.lyrics.plugin.PluginDiagnosticLog.record("双地区本地缓存已加载 count=" + cacheSize())
                requestRefresh()
            }
        }
        handles += com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus.subscribeSongChanges {
            if (!stopped) main.post { if (!stopped) requestRefresh() }
        }
        runCatching {
            val owner = type("AppleInAppMetadataResolutionCoordinator")
            val field = owner.getDeclaredField("catalogResolver").apply { isAccessible = true }
            val data = owner.getDeclaredField("metadataStore").apply { isAccessible = true }
            owner.declaredMethods.firstOrNull { it.name == "effectiveAlias" && it.parameterCount == 1 }?.let { m ->
                handles += context.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (!stopped && call.throwable == null && resolver == null) runCatching { capture(field.get(call.receiver)) }
                    }
                })
            }
            owner.declaredMethods.filter { it.name in setOf("ensureOverrides", "ensureCurrentSong") }.forEach { m ->
                handles += context.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (!stopped && call.throwable == null) runCatching {
                            hostStore = data.get(call.receiver)
                            capture(field.get(call.receiver))
                        }
                    }
                })
            }
        }.onFailure(::report)
        runCatching {
            observe(resolverType, "applyContentUiLanguage", 1) { call ->
                val instance = call.receiver ?: return@observe
                main.post {
                    if (!stopped && resolver === instance) {
                        val next = selection.getInt(instance)
                        if (next != primary) {
                            primary = next
                            confirmed.evictAll()
                            resetProfile()
                        }
                    }
                }
            }
        }.onFailure(::report)
        runCatching {
            resolverType.declaredMethods.filter { it.name.substringBefore('$') == "cachedLocalizedMetadata" && it.parameterCount in 3..4 }.forEach { method ->
                handles += context.hooks.observe(method, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (!stopped && call.throwable == null && resolver == null) runCatching { capture(call.receiver) }
                    }
                })
            }
        }
        runCatching {
            observe(resolverType, "resolveManyForContentUiLanguage", 4) { call ->
                if (resolver == null) capture(call.receiver)
                if (resolver != null && resolver !== call.receiver) return@observe
                val args = call.arguments
                if (args[1] != secondary && active()) {
                    // Keep the host's exact entity type and alternate catalog IDs for library items.
                    (args[0] as? Collection<*>)?.filterNotNull()?.forEach { item ->
                        val id = item.javaClass.getMethod("getMediaId").invoke(item) as String
                        nativeLookups.put(id, item)
                    }
                }
            }
        }.onFailure(::report)
        // AM++ 1.7.6 Epoxy & Collection hooks: warm visible pages automatically.
        runCatching {
            val epoxy = type("AppleEpoxyMetadataHooks")
            val record = epoxy.declaredMethods.firstOrNull { it.name == "record" && it.parameterCount == 2 }
            if (record != null) {
                handles += context.hooks.observe(record, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (!stopped && call.throwable == null && active()) {
                            val id = call.arguments.firstOrNull() as? String ?: return
                            if (id.toLongOrNull() != null) {
                                val alias = call.arguments.getOrNull(1)?.let { runCatching { readCredit(it) }.getOrNull() }
                                if (alias != null && primary == 0) {
                                    if (Looper.myLooper() == Looper.getMainLooper()) rememberOriginal(id, alias)
                                    else main.post { rememberOriginal(id, alias) }
                                }
                                val owner = call.receiver ?: return
                                if (Looper.myLooper() == Looper.getMainLooper()) preparePage(owner, listOf(id))
                                else main.post { preparePage(owner, listOf(id)) }
                            }
                        }
                    }
                })
            }
        }
        runCatching {
            val coll = type("AppleCollectionMetadataHooks")
            val record = coll.declaredMethods.firstOrNull { it.name == "record" && it.parameterCount == 2 }
            if (record != null) {
                handles += context.hooks.observe(record, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (!stopped && call.throwable == null && active()) {
                            val id = call.arguments.firstOrNull() as? String ?: return
                            if (id.toLongOrNull() != null) {
                                val owner = call.receiver ?: return
                                if (Looper.myLooper() == Looper.getMainLooper()) preparePage(owner, listOf(id))
                                else main.post { preparePage(owner, listOf(id)) }
                            }
                        }
                    }
                })
            }
        }
        runCatching {
            val owner = type("AppleCollectionSurfaceHooks")
            observe(owner, "registerPlaylistRowBinding", 7) { call ->
                val args = call.arguments
                val root = args[0] as? View ?: return@observe
                bind(root, args[1] as? String)
                if (active() && root.isAttachedToWindow && Looper.myLooper() == Looper.getMainLooper() && ready(root)) renderRow(root)
            }
            observe(owner, "clearPlaylistRowBinding", 1) { bind(it.arguments[0] as? View, null) }
            observe(owner, "schedulePageMetadataResolution", 3) { call ->
                if (active()) {
                    val args = call.arguments
                    val controller = args[0] ?: return@observe
                    val ids = (args[1] as? Collection<*>)?.filterIsInstance<String>() ?: return@observe
                    if (Looper.myLooper() == Looper.getMainLooper()) preparePage(controller, ids)
                    else main.post { preparePage(controller, ids) }
                }
            }
        }
        runCatching {
            val owner = type("AppleDataBindingMetadataHooks")
            val root = owner.getDeclaredMethod("root", Any::class.java)
            observe(owner, "register", 3) {
                val item = root.invoke(it.receiver, it.arguments[1]) as? View ?: return@observe
                bind(item, it.arguments[0] as? String)
                if (active() && Looper.myLooper() == Looper.getMainLooper() && item.isAttachedToWindow) renderRow(item)
            }
            observe(owner, "clearMediaId", 1) { bind(root.invoke(it.receiver, it.arguments[0]) as? View, null) }
        }
    }
    private fun identity(view: View): String? {
        var v: View = view
        repeat(5) {
            roots[v]?.let { return it }
            v = v.parent as? View ?: return null
            if (v.javaClass.name.contains("RecyclerView")) return null
        }
        return null
    }
    private val drain = Runnable { flush() }
    fun get(view: View, player: Boolean, title: String = "", artist: String = ""): Credit? {
        if (player) {
            val id = com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus.currentSongProvider?.invoke()?.appleMusicId
            if (id == null || id <= 0L) {
                playerViews.remove(view)
                return null
            }
            playerViews[view] = id.toString()
        } else playerViews.remove(view)
        if (stopped || secondary < 0 || resolver == null) return null
        val id = playerViews[view] ?: identity(view) ?: return null
        if (title.isNotBlank()) hints.put(id, Credit(title, artist))
        cached(id)?.let {
            val enriched = it.copy(originalTitle = it.originalTitle.ifBlank { title },
                originalArtist = it.originalArtist.ifBlank { artist })
            translations?.prepare(id, enriched)
            return it
        }
        val now = android.os.SystemClock.uptimeMillis()
        if ((misses.get(id) ?: 0L) > now || (running[id] ?: 0L) > now) return null
        enqueue(id)
        return null
    }
    private fun logBatch(count: Int, hits: Int, originals: Int, same: Boolean, paired: Int) {
        com.tcrrry.lyrics.plugin.PluginDiagnosticLog.record(
            "双地区批次 count=$count region=$secondary hits=$hits originalHits=$originals sameRegion=$same store=${hostStore != null} accountPairs=$paired")
    }
    private fun flush() {
        val ids = pending.toList()
        val prefetched = ahead.toSet()
        ahead.clear()
        pending.clear()
        val native = resolver ?: return
        if (!active() || stopped) return
        val visible = roots.entries.filter { it.key.isAttachedToWindow }.map { it.value }.toSet()
        val players = playerViews.entries.filter { it.key.isAttachedToWindow }.map { it.value }
        ids.filter { it in visible || it in players || it in prefetched }.sortedByDescending { it in visible || it in players }.chunked(25).forEach { batch ->
            val ticket = epoch
            val deadline = android.os.SystemClock.uptimeMillis() + 20000L
            com.tcrrry.lyrics.sources.LyricsTraffic.region.addAndGet(batch.size.toLong())
            batch.forEach { recovered.remove(it); running[it] = deadline }
            main.postDelayed({
                if (!stopped && ticket == epoch && batch.any { running[it] == deadline }) {
                    batch.filter { running[it] == deadline }.forEach {
                        running.remove(it)
                        misses.put(it, android.os.SystemClock.uptimeMillis() + 60000L)
                    }
                    requestRefresh()
                }
            }, 20000L)
            val reverse = primary == 1
            val accountIsTarget = (reverse || primary == 0 || primary == 6) && sameRegion(native)
            var paired = 0
            var hits = 0
            var originals = 0
            var finished = 0
            fun complete(id: String, cn: Credit?, source: Credit?) {
                if (stopped || ticket != epoch || running[id] != deadline) return
                running.remove(id)
                if (cn != null) hits++
                if ((if (reverse) source else cn) != null)
                    com.tcrrry.lyrics.sources.LyricsTraffic.resolved.incrementAndGet()
                if (source != null) originals++
                if (cn == null && source == null) {
                    misses.put(id, android.os.SystemClock.uptimeMillis() + 60000L)
                    hints.get(id)?.let { translations?.prepare(id, it) }
                }
                else {
                    val pair = withOriginal(id, Credit(cn?.title.orEmpty(), cn?.artist.orEmpty(),
                        source?.title.orEmpty(), source?.artist.orEmpty()))
                    store?.put(key(id), pair, original)
                    translations?.prepare(id, pair)
                    // Stale hits keep their current layout. Refreshed data is used on the next cold bind.
                    results.put(id, store?.get(key(id))?.value ?: pair)
                }
                if (++finished == batch.size) logBatch(finished, hits, originals, accountIsTarget, paired)
                requestRefresh()
            }
            val callback: (String, Any?) -> Unit = { id, alias ->
                main.post {
                    if (stopped || ticket != epoch || running[id] != deadline) return@post
                    if (reverse) {
                        val origin = runCatching { readCredit(alias) }.getOrNull() ?: recovered.remove(id)
                        val pair = RegionalNames.reversePair(mainland(id, accountIsTarget), origin)
                        if (pair == null) complete(id, null, null)
                        else complete(id, Credit(pair.title, pair.artist), Credit(pair.originalTitle, pair.originalArtist))
                        return@post
                    }
                    if (alias == null && accountIsTarget) {
                        val pair = localPair(id)
                        if (pair != null) {
                            paired++
                            if (primary == 0) recentPairs.put(id, pair)
                            results.put(id, pair)
                            translations?.prepare(id, pair)
                            com.tcrrry.lyrics.sources.LyricsTraffic.recovered.incrementAndGet()
                            running.remove(id)
                            misses.remove(id)
                            if (++finished == batch.size) logBatch(finished, hits, originals, accountIsTarget, paired)
                            requestRefresh()
                            return@post
                        }
                    }
                    val cn = runCatching { readCredit(alias) }.getOrNull() ?: recovered.remove(id)?.also {
                        com.tcrrry.lyrics.sources.LyricsTraffic.recovered.incrementAndGet()
                    }
                    complete(id, cn, null)
                }
                Unit
            }

            fun live(id: String) = !stopped && active() && ticket == epoch && running[id] == deadline
            fun request(ids: List<String>) {
                val remaining = ids.filter(::live)
                if (remaining.isEmpty()) return
                runCatching {
                    val lookups = remaining.map { nativeLookups.get(it) ?: lookup.newInstance(it, listOf(it), kind(it)) }
                    resolve.invoke(native, lookups, secondary, priority, callback)
                }.onFailure { err -> report(err); remaining.forEach { callback(it, null) } }
            }
            if (!reverse) {
                request(batch)
                return@forEach
            }
            // Read Core 27's original-region cache without changing the global profile.
            // Only unresolved IDs enter the regular, coalesced per-selection resolver.
            val unresolved = batch.filter { id ->
                val prior = recentPairs.get(id) ?: store?.get("0-1-true:$id")
                    ?.takeIf { it.expires > System.currentTimeMillis() }?.value
                val cn = if (prior != null) mainland(id, accountIsTarget) else null
                val source = RegionalNames.verifiedOrigin(cn, prior) ?: return@filter true
                paired++
                com.tcrrry.lyrics.sources.LyricsTraffic.recovered.incrementAndGet()
                complete(id, cn, source)
                false
            }
            if (unresolved.isEmpty()) return@forEach
            val songs = unresolved.filter { kind(it) == song }
            val cachedBatch = originalBatch
            val usable = originalUsable
            val mode = cachedBatch?.let { hostCachedModeArg(it) }
            if (songs.isEmpty() || cachedBatch == null || mode == null || usable == null) {
                request(unresolved)
                return@forEach
            }
            val cachedDone: (Map<String, Any?>) -> Unit = { aliases ->
                main.post {
                    val missing = unresolved.filter { id ->
                        if (!live(id)) return@filter false
                        val alias = aliases[id] ?: return@filter true
                        if (runCatching { usable.invoke(native, mode, id, alias, true) }.getOrNull() != true)
                            return@filter true
                        callback(id, alias)
                        false
                    }
                    request(missing)
                }
                Unit
            }
            runCatching { cachedBatch.invoke(native, mode, songs, cachedDone) }
                .onFailure { report(it); request(unresolved) }
        }
    }
    /** Lookup/prefetch multi-region credit directly by numeric catalog ID (for AM++ 1.7.6 standalone Compose player). */
    fun getById(id: String, title: String = "", artist: String = ""): Credit? {
        if (stopped || secondary < 0 || resolver == null || id.toLongOrNull() == null) return null
        val current = com.tcrrry.lyrics.plugin.PlayerContinuity.queueSong
            ?: com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus.currentSongProvider?.invoke()?.appleMusicId
        if (id.toLongOrNull() != current && id.toLongOrNull() != com.tcrrry.lyrics.plugin.PlayerContinuity.upcoming &&
            id.toLongOrNull() != com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus.currentSongProvider?.invoke()?.appleMusicId)
            return results.get(id)
        if (title.isNotBlank()) hints.put(id, Credit(title, artist))
        cached(id)?.let {
            val enriched = it.copy(
                originalTitle = it.originalTitle.ifBlank { title },
                originalArtist = it.originalArtist.ifBlank { artist },
            )
            translations?.prepare(id, enriched)
            return it
        }
        val now = android.os.SystemClock.uptimeMillis()
        if ((misses.get(id) ?: 0L) > now || (running[id] ?: 0L) > now) return fallback.get(id)
        ahead.add(id)
        enqueue(id)
        return fallback.get(id)
    }

    fun knownTitle(text: String, artist: String) =
        store?.label(MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.SONG, text, artist))

    fun observePlayerPair(id: String, account: Credit, displayed: Credit) {
        if (account == displayed || account.title.isBlank() || account.artist.isBlank() ||
            displayed.title.isBlank() || displayed.artist.isBlank() || id.toLongOrNull() == null) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { observePlayerPair(id, account, displayed) }
            return
        }
        if (stopped || !active() || primary != 0 || secondary != 1 || resolver == null) return
        rememberOriginal(id, displayed)
        // Session only: account credit is a fallback, never persist it as a verified storefront.
        if (cached(id) != null) return
        val pair = withOriginal(id, account)
        if (fallback.put(id, pair) != pair) com.tcrrry.lyrics.sources.LyricsTraffic.recovered.incrementAndGet()
    }
    private val fallback = android.util.LruCache<String, Credit>(128)

    fun translationById(id: String, role: MediaTextRole): RegionalCreditStore.Translation? =
        if (id.toLongOrNull() == null) null else store?.translation(id, role)

    fun ready(view: View): Boolean {
        val id = playerViews[view] ?: identity(view) ?: return false
        return cached(id) != null
    }
    fun onSettingsChanged() {
        translations?.cancel()
        currentPage?.let(::warm)
    }
    fun translation(view: View, role: MediaTextRole): RegionalCreditStore.Translation? {
        val id = playerViews[view] ?: identity(view) ?: return null
        return store?.translation(id, role)
    }
    fun knownArtist(text: String): String? {
        val label = store?.label(MediaMetadataTranslationPolicy.cacheKey(MediaTextRole.ARTIST, text))
        return label?.takeUnless { it.source == "jp-artist" }?.text
    }
    fun boundId(view: View) = playerViews[view] ?: identity(view)
    fun waiting(view: View): Boolean {
        val id = playerViews[view] ?: identity(view) ?: return false
        return id in pending || (running[id] ?: 0L) > android.os.SystemClock.uptimeMillis()
    }
    override fun close() {
        stopped = true
        translations?.close()
        store?.close()
        handles.forEach { runCatching { it.close() } }
        main.removeCallbacksAndMessages(null)
        resolver = null
        recentPairs.evictAll()
        hostStore = null
        roots.clear()
        nativeLookups.evictAll()
        pages.clear()
        currentPage = null
        playerViews.clear()
        results.evictAll()
        confirmed.evictAll()
    }
}
