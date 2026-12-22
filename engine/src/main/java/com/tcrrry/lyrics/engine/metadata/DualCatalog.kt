package com.tcrrry.lyrics.engine.metadata

import android.os.Handler
import android.os.Looper
import android.view.View
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObserver
import java.util.WeakHashMap

internal object RegionalNames {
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
    private val confirmed = android.util.LruCache<String, Credit>(3000)
    private fun withOriginal(id: String, pair: Credit): Credit {
        if (primary != 0 && primary != 6) return pair
        val source = confirmed.get(id) ?: return pair
        return pair.copy(originalTitle = source.title.ifBlank { pair.originalTitle },
            originalArtist = source.artist.ifBlank { pair.originalArtist })
    }
    private fun rememberOriginal(id: String, source: Credit) {
        if (stopped || !active() || id.toLongOrNull() == null) return
        if (confirmed.put(id, source) == source || (primary != 0 && primary != 6)) return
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
        misses.evictAll()
        pending.clear()
        ahead.clear()
        running.clear()
        secondary = 1 // CN supplies the alternate, or the seed for original-region lookup.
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
        if (!active() || secondary == 0 || resolver == null || stopped) return
        val now = android.os.SystemClock.uptimeMillis()
        val distance = if (original && primary != 0) 18 else 32
        for (i in (page.anchor - 6).coerceAtLeast(0) until minOf(page.ids.size, page.anchor + distance)) {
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
    private val hostCached by lazy { resolverType.declaredMethods.single {
        it.name == "cachedLocalizedMetadata" && it.parameterCount == 3
    } }
    private fun fromHost(id: String): Credit? {
        val native = resolver ?: return null
        if (secondary == 0 || (original && primary != 0) || triedHost.get(key(id)) != null) return null
        triedHost.put(key(id), true)
        val alias = runCatching {
            val item = nativeLookups.get(id)
            val kind = item?.javaClass?.getMethod("getEntityType")?.invoke(item) ?: song
            readCredit(hostCached.invoke(native, secondary, kind, id))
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
        triedHost.evictAll()
        epoch++
        results.evictAll()
        misses.evictAll()
        running.clear()
        pending.clear()
        ahead.clear()
    }
    private val running = mutableMapOf<String, Long>()
    private val results = android.util.LruCache<String, Credit>(3000)
    private val misses = android.util.LruCache<String, Long>(512)
    @Volatile private var resolver: Any? = null
    @Volatile private var secondary = 0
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
    private val metadata by lazy { type("MediaMetadataCache\$Metadata").declaredConstructors.single { it.parameterCount == 10 } }
    private val originalMethod by lazy { resolverType.declaredMethods.single {
        it.name == "resolveOriginalMetadata" && it.parameterCount == 3
    } }
    private fun readCredit(alias: Any?) = alias?.let {
        Credit(it.javaClass.getMethod("getTitle").invoke(it) as String,
            it.javaClass.getMethod("getArtist").invoke(it) as String)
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
    private val originIds = linkedSetOf<String>()
    private val prepareOriginals = Runnable {
        val ids = originIds.toList()
        originIds.clear()
        if (!stopped && active() && original && primary == 0 && secondary == 1) {
            val now = android.os.SystemClock.uptimeMillis()
            for (id in ids) {
                if (ahead.size >= 32) break
                if (cached(id) == null && (running[id] ?: 0L) <= now && (misses.get(id) ?: 0L) <= now) {
                    ahead.add(id)
                    enqueue(id)
                }
            }
        }
    }
    private fun onOriginalLookup(call: PluginObservation) {
        capture(call.receiver)
        if (!active() || !original || primary != 0) return
        val metadata = call.arguments.firstOrNull() ?: return
        val id = metadata.javaClass.getMethod("getId").invoke(metadata) as? String ?: return
        if (id.toLongOrNull() == null) return
        fun schedule() {
            if (stopped || originIds.size >= 32) return
            if (originIds.add(id)) {
                if (originIds.size <= 12 && results.get(id) == null) {
                    val title = runCatching { metadata.javaClass.getMethod("getTitle").invoke(metadata) as? String }.getOrNull()
                    val artist = runCatching { metadata.javaClass.getMethod("getArtist").invoke(metadata) as? String }.getOrNull()
                    if (!title.isNullOrBlank() && !artist.isNullOrBlank()) {
                        val hint = Credit(title, artist)
                        hints.put(id, hint)
                        translations?.prepare(id, hint)
                    }
                }
                if (originIds.size == 1) main.post(prepareOriginals)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) schedule() else main.post { schedule() }
    }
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
            observe(owner, "effectiveAlias", 1) { if (resolver == null) capture(field.get(it.receiver)) }
        }.onFailure(::report)
        runCatching {
            resolverType.declaredMethods.filter { it.name == "resolveOriginalMetadata" }.forEach { method ->
                observe(resolverType, method.name, method.parameterCount, ::onOriginalLookup)
            }
            observe(resolverType, "cachedLocalizedMetadata", 3) { capture(it.receiver) }
            observe(resolverType, "resolveManyForContentUiLanguage", 4) { call ->
                capture(call.receiver)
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
        }.onFailure(::report)
        runCatching {
            val owner = type("AppleDataBindingMetadataHooks")
            val root = owner.getDeclaredMethod("root", Any::class.java)
            observe(owner, "register", 3) {
                val item = root.invoke(it.receiver, it.arguments[1]) as? View ?: return@observe
                bind(item, it.arguments[0] as? String)
                if (active() && Looper.myLooper() == Looper.getMainLooper() && item.isAttachedToWindow) renderRow(item)
            }
            observe(owner, "clearMediaId", 1) { bind(root.invoke(it.receiver, it.arguments[0]) as? View, null) }
        }.onFailure(::report)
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
        if (stopped || secondary == 0 || resolver == null) return null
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
            batch.forEach { running[it] = deadline }
            main.postDelayed({
                if (!stopped && ticket == epoch && batch.any { running[it] == deadline }) {
                    batch.filter { running[it] == deadline }.forEach {
                        running.remove(it)
                        misses.put(it, android.os.SystemClock.uptimeMillis() + 60000L)
                    }
                    requestRefresh()
                }
            }, 20000L)
            var hits = 0
            var originals = 0
            var finished = 0
            fun complete(id: String, cn: Credit?, source: Credit?) {
                if (stopped || ticket != epoch || running[id] != deadline) return
                running.remove(id)
                if (cn != null) hits++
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
                    if (results.get(id) == null) results.put(id, store?.get(key(id))?.value ?: pair)
                }
                if (++finished == batch.size) com.tcrrry.lyrics.plugin.PluginDiagnosticLog.record(
                    "双地区批次 count=$finished region=$secondary hits=$hits originalHits=$originals")
                requestRefresh()
            }
            val callback: (String, Any?) -> Unit = { id, alias ->
                main.post {
                    if (stopped || ticket != epoch || running[id] != deadline) return@post
                    val cn = runCatching { readCredit(alias) }.getOrNull()
                    val hint = hints.get(id)
                    val title = cn?.title?.takeIf { it.isNotBlank() } ?: hint?.title.orEmpty()
                    val artist = cn?.artist?.takeIf { it.isNotBlank() } ?: hint?.artist.orEmpty()
                    val item = nativeLookups.get(id)
                    val isSong = item == null || runCatching {
                        item.javaClass.getMethod("getEntityType").invoke(item) == song
                    }.getOrDefault(false)
                    // In ORIGINAL_HYPER the host already supplies the main name.
                    if (!original || primary == 0 || !isSong || title.isBlank() || !active()) {
                        complete(id, cn, null)
                        return@post
                    }
                    runCatching {
                        val data = metadata.newInstance(id, title, artist, null, null, null, null, false, 0L, 0L)
                        val done: (Any?) -> Unit = { resolution ->
                            main.post {
                                val source = runCatching {
                                    resolution?.let { readCredit(it.javaClass.getMethod("getAlias").invoke(it)) }
                                }.getOrNull()
                                complete(id, cn, source)
                            }
                            Unit
                        }
                        originalMethod.invoke(native, data, priority, done)
                    }.onFailure { report(it); complete(id, cn, null) }
                }
                Unit
            }
            runCatching {
                val lookups = batch.map { nativeLookups.get(it) ?: lookup.newInstance(it, listOf(it), song) }
                resolve.invoke(native, lookups, secondary, priority, callback)
            }.onFailure { err -> report(err); batch.forEach { callback(it, null) } }
        }
    }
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
        roots.clear()
        nativeLookups.evictAll()
        pages.clear()
        currentPage = null
        playerViews.clear()
        results.evictAll()
        originIds.clear()
        confirmed.evictAll()
    }
}
