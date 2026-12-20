package com.tcrrry.lyrics.engine.hook

import android.os.SystemClock
import android.view.View
import com.tcrrry.lyrics.engine.CurrentSongDetails
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Publishes the verified current-item identity for custom-lyrics hooks and
 * Apple Music's embedded AM++ settings. Reuses [CurrentItemIdentitySeam] and
 * never falls back to title or metadata matching.
 */
internal class AppleMusicCurrentSongIdentityTarget(
    private val symbols: TargetSymbolResolver,
    private val cache: CurrentSongIdentityCache,
) : CurrentSongIdentityTarget {
    private var installedResult: TargetCapabilityInstall? = null
    private val registration = HookRegistrationScope()
    private val browserMetadataMethods = ConcurrentHashMap<Class<*>, Method>()
    private val ambiguousBrowserClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val reconciling = ThreadLocal<Boolean>()
    private var seam: CurrentItemIdentitySeam? = null
    private var fragmentClass: Class<*>? = null
    private var browserGetter: Method? = null
    private var fragmentViewGetter: Method? = null
    private var fragmentAddedGetter: Method? = null
    private var fragmentResumedGetter: Method? = null
    private var fragmentRemovingGetter: Method? = null
    private var fragmentDetachedGetter: Method? = null
    @Volatile private var lastPublishUptimeMs: Long = 0L
    @Volatile private var lastPublishedMetaRef: WeakReference<Any>? = null
    @Volatile private var lastPublishedId: Long = 0L

    @Volatile internal var metadataType: Class<*>? = null
        private set
    @Volatile internal var converterMethod: Method? = null
        private set

    @Synchronized override fun install(): TargetCapabilityInstall {
        installedResult?.let { return it }
        return try {
            installOnce().also { result ->
                if (result is TargetCapabilityInstall.Active) registration.activate()
                else if (false) registration.activate()
                else registration.close()
                installedResult = result
            }
        } catch (error: Throwable) { registration.close(); throw error }
    }

    private fun hook(method: java.lang.reflect.Executable, callback: ModernMethodHook): Boolean =
        ModernXposedRuntime.hookMethod(method, callback, registration)

    private fun publishMetadata(metadata: Any?, source: String): Long? {
        val converter = converterMethod ?: return null
        val localSeam = seam ?: return null
        val item = metadata?.let { converter.invoke(null, it) }
        val details = localSeam.detailsOfItem(item)
        val newId = details?.appleMusicId ?: 0L
        val current = cache.current()
        if (metadata != null && newId > 0L && current != null &&
            current.details.appleMusicId == newId &&
            lastPublishedId == newId &&
            lastPublishedMetaRef?.get() === metadata
        ) {
            lastPublishUptimeMs = SystemClock.uptimeMillis()
            return newId
        }
        val oldId = current?.details?.appleMusicId
        cache.publish(item, details, metadata)
        lastPublishUptimeMs = SystemClock.uptimeMillis()
        lastPublishedId = newId
        lastPublishedMetaRef = metadata?.let(::WeakReference)
        if (oldId != newId && newId > 0L) {
            ModernXposedRuntime.log("current song updated via $source old=${oldId ?: 0L} new=$newId")
            LyricsPlaybackDiagnostics.record("identity-$source", "old=${oldId ?: 0L} new=$newId")
        }
        return newId.takeIf { it > 0L }
    }

    /** Returns the verified BaseContentItem Adam ID currently attached to [fragment]. */
    fun fragmentItemId(fragment: Any?): Long? {
        val cls = fragmentClass ?: return null
        if (fragment == null || !cls.isInstance(fragment)) return null
        return seam?.currentItemAdamIdOf(fragment)
    }

    private fun isFragmentForegroundUsable(fragment: Any): Boolean {
        val added = fragmentAddedGetter?.let { runCatching { it.invoke(fragment) as? Boolean }.getOrNull() }
        if (added == false) return false
        val removing = fragmentRemovingGetter?.let { runCatching { it.invoke(fragment) as? Boolean }.getOrNull() }
        if (removing == true) return false
        val detached = fragmentDetachedGetter?.let { runCatching { it.invoke(fragment) as? Boolean }.getOrNull() }
        if (detached == true) return false
        val resumed = fragmentResumedGetter?.let { runCatching { it.invoke(fragment) as? Boolean }.getOrNull() }
        if (resumed == false) return false
        val view = fragmentViewGetter?.let { runCatching { it.invoke(fragment) as? View }.getOrNull() }
        return view == null || view.isAttachedToWindow || view.isShown
    }

    private fun resolveLiveBrowserMetadata(fragment: Any): Any? {
        val getter = browserGetter ?: return null
        val targetType = metadataType ?: return null
        val browser = runCatching { getter.invoke(fragment) }.getOrNull() ?: return null
        val browserClass = browser.javaClass
        val method = browserMetadataMethods[browserClass] ?: run {
            if (browserClass in ambiguousBrowserClasses) return null
            val candidates = linkedMapOf<String, Method>()
            browserClass.methods.filter {
                !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == targetType
            }.forEach { candidates.putIfAbsent(it.name, it) }
            generateSequence(browserClass as Class<*>?) { it.superclass }.forEach { cls ->
                cls.declaredMethods.filter {
                    !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == targetType
                }.forEach { candidates.putIfAbsent(it.name, it) }
            }
            val chosen = candidates["i0"] ?: candidates.values.singleOrNull()
            if (chosen == null) {
                if (ambiguousBrowserClasses.add(browserClass) && candidates.size > 1) {
                    ModernXposedRuntime.log(
                        "live browser metadata getter ambiguous on ${browserClass.name}: " +
                            candidates.keys.joinToString(),
                    )
                }
                return null
            }
            chosen.isAccessible = true
            browserMetadataMethods[browserClass] = chosen
            chosen
        }
        return runCatching { method.invoke(browser) }.getOrNull()?.takeIf(targetType::isInstance)
    }

    /**
     * Reconciles [cache] when a background track switch left the player metadata
     * funnel stale. Prefers the live MediaBrowser metadata singleton; only falls
     * back to a resumed/visible fragment's item or metadata hint once the last
     * funnel publish is stale (or empty), so a stale Fragment A can never clobber
     * a fresh foreground skip to B.
     */
    @JvmOverloads
    fun reconcile(fragment: Any, metadataHint: Any? = null): Long? {
        if (!registration.isActive || reconciling.get() == true) return cache.current()?.details?.appleMusicId
        val cls = fragmentClass ?: return cache.current()?.details?.appleMusicId
        val localSeam = seam ?: return cache.current()?.details?.appleMusicId
        if (!cls.isInstance(fragment)) return cache.current()?.details?.appleMusicId
        reconciling.set(true)
        try {
            val liveMeta = resolveLiveBrowserMetadata(fragment)
            if (liveMeta != null) {
                val converter = converterMethod
                val liveItem = converter?.let { runCatching { it.invoke(null, liveMeta) }.getOrNull() }
                val liveDetails = localSeam.detailsOfItem(liveItem)
                val liveId = liveDetails?.appleMusicId
                if (liveId != null && liveId > 0L) {
                    if (cache.current()?.details?.appleMusicId != liveId || cache.current()?.nativeMetadata == null) {
                        publishMetadata(liveMeta, "live-browser")
                    }
                    return liveId
                }
            }
            val current = cache.current()
            if (current == null) {
                if (metadataHint != null && metadataType?.isInstance(metadataHint) == true) {
                    publishMetadata(metadataHint, "fragment-bootstrap")?.let { return it }
                }
                if (recoverCurrentSongFromLyricsPage(fragment, localSeam, cache)) {
                    lastPublishUptimeMs = SystemClock.uptimeMillis()
                    lastPublishedId = cache.current()?.details?.appleMusicId ?: 0L
                    lastPublishedMetaRef = null
                    LyricsPlaybackDiagnostics.record("identity-restored", "id=${cache.current()?.details?.appleMusicId}")
                }
                return cache.current()?.details?.appleMusicId
            }
            val publishAgeMs = SystemClock.uptimeMillis() - lastPublishUptimeMs
            val stalePublish = publishAgeMs >= STALE_PUBLISH_FALLBACK_MS
            if (!stalePublish || !isFragmentForegroundUsable(fragment)) {
                return current.details.appleMusicId
            }
            fun allowFallbackId(candidateId: Long): Boolean {
                if (candidateId <= 0L || candidateId == current.details.appleMusicId) return false
                // A brand-new unseen song on a resumed foreground fragment can reconcile after 1.5s.
                // A recently seen song (possible stale Fragment A after foreground skip A -> B)
                // requires a longer quiet period unless live MediaBrowser confirmed it above.
                val recentlySeen = cache.canRebind(candidateId, current.details.appleMusicId)
                return !recentlySeen || publishAgeMs >= RECENT_SONG_FALLBACK_MS
            }
            if (metadataHint != null && metadataType?.isInstance(metadataHint) == true) {
                val hintItem = converterMethod?.let { runCatching { it.invoke(null, metadataHint) }.getOrNull() }
                val hintDetails = localSeam.detailsOfItem(hintItem)
                val hintId = hintDetails?.appleMusicId
                if (hintId != null && allowFallbackId(hintId)) {
                    publishMetadata(metadataHint, "fragment-metadata")
                    return hintId
                }
            }
            val pageItem = localSeam.currentItemOf(fragment)
            val pageDetails = localSeam.detailsOfItem(pageItem)
            val pageId = pageDetails?.appleMusicId
            if (pageItem != null && pageDetails != null && pageId != null && allowFallbackId(pageId)) {
                val oldId = current.details.appleMusicId
                cache.publish(pageItem, pageDetails, null)
                lastPublishUptimeMs = SystemClock.uptimeMillis()
                lastPublishedId = pageId
                lastPublishedMetaRef = null
                ModernXposedRuntime.log("current song updated via fragment-fallback old=$oldId new=$pageId ageMs=$publishAgeMs")
                LyricsPlaybackDiagnostics.record("identity-fragment-fallback", "old=$oldId new=$pageId")
                return pageId
            }
            return current.details.appleMusicId
        } finally {
            reconciling.remove()
        }
    }

    private fun installOnce(): TargetCapabilityInstall {
        val installMethodResolution = symbols.resolve(AppleMusicSymbols.LyricsInstallMethod)
        val installMethod = installMethodResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(installMethodResolution.summary)
        val metadataPublishResolution = symbols.resolve(AppleMusicSymbols.PlayerMetadataPublishMethod)
        val metadataPublishMethod = metadataPublishResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(metadataPublishResolution.summary)
        val converterResolution = symbols.resolve(AppleMusicSymbols.MetadataToPlaybackItemMethod)
        val resolvedConverter = converterResolution.valueOrNull()
            ?: return TargetCapabilityInstall.Degraded(converterResolution.summary)
        if (!runCatching {
                metadataPublishMethod.isAccessible = true
                resolvedConverter.isAccessible = true
                true
            }.getOrDefault(false)
        ) {
            return TargetCapabilityInstall.Degraded(
                "Player metadata identity surface could not be made accessible; " +
                    listOf(metadataPublishResolution.summary, converterResolution.summary)
                        .joinToString("; "),
            )
        }
        val resolvedSeam = CurrentItemIdentitySeam(symbols)
        resolvedSeam.resolve(installMethod)?.let { diagnostic ->
            return TargetCapabilityInstall.Degraded(diagnostic)
        }
        val resolvedMetaType = resolvedConverter.parameterTypes.singleOrNull()
            ?: return TargetCapabilityInstall.Degraded("Metadata converter parameter contract invalid")
        seam = resolvedSeam
        converterMethod = resolvedConverter
        metadataType = resolvedMetaType
        val targetFragmentClass = installMethod.declaringClass
        fragmentClass = targetFragmentClass
        browserGetter = runCatching { targetFragmentClass.getMethod("getMediaBrowser").apply { isAccessible = true } }.getOrNull()
        fragmentViewGetter = runCatching { targetFragmentClass.getMethod("getView").apply { isAccessible = true } }.getOrNull()
        fragmentAddedGetter = runCatching { targetFragmentClass.getMethod("isAdded").apply { isAccessible = true } }.getOrNull()
        fragmentResumedGetter = runCatching { targetFragmentClass.getMethod("isResumed").apply { isAccessible = true } }.getOrNull()
        fragmentRemovingGetter = runCatching { targetFragmentClass.getMethod("isRemoving").apply { isAccessible = true } }.getOrNull()
        fragmentDetachedGetter = runCatching { targetFragmentClass.getMethod("isDetached").apply { isAccessible = true } }.getOrNull()

        val hooked = runCatching {
            hook(metadataPublishMethod, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        publishMetadata(param.args.getOrNull(0), "publish")
                    }.onFailure { error ->
                        ModernXposedRuntime.log("current song identity publish failed: $error")
                    }
                }
            })
        }.isSuccess
        if (!hooked) {
            return TargetCapabilityInstall.Degraded(
                "Player metadata publish method could not be hooked; ${metadataPublishResolution.summary}",
            )
        }

        val extraListeners = mutableListOf<String>()
        fun hookMetadataListener(ownerClass: Class<*>, methodName: String, label: String) {
            runCatching {
                val m = ownerClass.getDeclaredMethod(methodName, resolvedMetaType).apply { isAccessible = true }
                if (m == metadataPublishMethod || Modifier.isStatic(m.modifiers) || m.returnType != Void.TYPE) return@runCatching
                if (hook(m, object : ModernMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            val meta = param.args.getOrNull(0) ?: return
                            runCatching { publishMetadata(meta, label) }
                                .onFailure { ModernXposedRuntime.log("current song listener $label failed: $it") }
                        }
                    })
                ) {
                    extraListeners += label
                }
            }
        }
        hookMetadataListener(metadataPublishMethod.declaringClass, "onMediaMetadataChanged", "hub-listener")
        val loader = targetFragmentClass.classLoader
        if (loader != null) {
            for ((clsName, label) in listOf(
                "com.apple.android.music.player.fragment.PlayerMainFragment\$m" to "player-main-listener",
                "com.apple.android.music.player.fragment.PlayerSongViewFragment\$PlayerListener" to "player-song-listener",
            )) {
                runCatching { loader.loadClass(clsName) }.getOrNull()?.let { cls ->
                    hookMetadataListener(cls, "onMediaMetadataChanged", label)
                }
            }
        }

        val itemUpdate = symbols.resolve(AppleMusicSymbols.LyricsItemUpdateMethod).valueOrNull()
        if (itemUpdate != null && itemUpdate.parameterTypes.firstOrNull() == resolvedMetaType) {
            runCatching {
                itemUpdate.isAccessible = true
                if (hook(itemUpdate, object : ModernMethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            val fragment = param.thisObject ?: return
                            reconcile(fragment, metadataHint = param.args.getOrNull(0))
                        }
                    })
                ) {
                    extraListeners += "lyrics-item-update"
                }
            }
        }

        // A background-changed or cold-start restored track need not re-fire the hub.
        // Reconcile against live MediaBrowser (or the foreground lyrics page if stale).
        val recoverPage: (Any) -> Unit = { fragment ->
            if (registration.isActive && targetFragmentClass.isInstance(fragment)) runCatching {
                reconcile(fragment)
            }.onFailure { ModernXposedRuntime.log("Restored song identity failed open", it) }
        }
        val pageSubscription = CurrentLyricsSourceStatus.installIdentityPageHandler(recoverPage)
        registration.onClose(pageSubscription::close)
        runCatching {
            hook(targetFragmentClass.getMethod("onResume"), object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    param.thisObject?.let(recoverPage)
                }
            })
        }.onFailure { ModernXposedRuntime.log("Startup song lifecycle fallback unavailable", it) }
        return TargetCapabilityInstall.Active(
            "Current song identity cache installed for embedded settings; " +
                listOfNotNull(
                    installMethodResolution.summary,
                    metadataPublishResolution.summary,
                    converterResolution.summary,
                    resolvedSeam.fieldSummary.orEmpty(),
                    resolvedSeam.metadataSummary,
                    extraListeners.takeIf { it.isNotEmpty() }?.joinToString(prefix = "extra=", separator = ","),
                ).joinToString("; "),
        )
    }

    private companion object {
        const val STALE_PUBLISH_FALLBACK_MS = 1_500L
        const val RECENT_SONG_FALLBACK_MS = 10_000L
    }
}

internal fun recoverCurrentSongFromLyricsPage(fragment: Any, seam: CurrentItemIdentitySeam, cache: CurrentSongIdentityCache): Boolean {
    val item = seam.currentItemOf(fragment) ?: return false
    return cache.bootstrap(item, seam.detailsOfItem(item))
}
