package dev.kifranei.ampp.addon.share

import dev.kifranei.ampp.media.CardRenderDayMode
import dev.kifranei.ampp.media.CardRenderWindow
import dev.kifranei.ampp.media.CardSharingDexResolver
import dev.kifranei.ampp.media.MediaDiag
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.PluginMethodHook
import dev.kifranei.ampp.media.PluginProfiles
import dev.kifranei.ampp.media.PluginScope
import dev.kifranei.ampp.media.TargetBuild
import dev.kifranei.ampp.media.TargetCapabilityInstall


import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import java.io.File
import java.lang.reflect.Executable
import java.util.Collections
import java.util.WeakHashMap

/** Extend the native picker and deliver its original image through Android's share sheet. */
internal class AddonCardSharingIntegration(
    private val application: Application,
    private val loader: ClassLoader,
    private val build: TargetBuild,
) {
    fun install(
        export: (AddonNativeShareImage, AddonShareTarget) -> Unit,
        shareLink: (Activity, String, String, String) -> Unit,
    ): TargetCapabilityInstall {
        val names = PluginProfiles.find(build.packageName, build.versionName, build.versionCode)
            ?.document?.optJSONObject("cardSharing")
            ?: return TargetCapabilityInstall.Unsupported("No verified card-sharing contract for ${build.displayName}")
        // JSON remains primary; DexKit repairs observerClass only when structure validation fails.
        val resolved = when (val outcome = CardSharingDexResolver.resolve(application, loader, names)) {
            is CardSharingDexResolver.Outcome.Unsupported -> return TargetCapabilityInstall.Unsupported(outcome.message)
            is CardSharingDexResolver.Outcome.Ok -> outcome.symbols
        }
        names.put("observerClass", resolved.observerClass)
        names.put("observerProgressField", resolved.observerProgressField)
        MediaRuntime.log("card_sharing: using observer=${resolved.observerClass} field=${resolved.observerProgressField} via ${resolved.source}")
        val fragment = loader.loadClass(names.getString("fragmentClass"))
        val source = loader.loadClass(names.getString("sourceClass"))
        val option = loader.loadClass(names.getString("optionClass"))
        val item = loader.loadClass(names.getString("itemClass"))
        val viewModel = loader.loadClass(names.getString("viewModelClass"))
        val progress = loader.loadClass(names.getString("progressClass"))
        val observer = loader.loadClass(names.getString("observerClass"))
        val result = loader.loadClass(names.getString("resultClass"))
        val sourceList = source.getDeclaredField(names.getString("sourceListField")).apply { isAccessible = true }
        val optionId = item.getMethod("getId")
        val contentType = item.getMethod("getContentType")
        val songTypes = names.getJSONArray("songContentTypes").let { types ->
            (0 until types.length()).map(types::getInt).toSet()
        }
        val songItem = PluginProfiles.field("song-sharing-item")
        val optionConstructor = option.getConstructor(java.lang.Long.TYPE, String::class.java, String::class.java,
            String::class.java, String::class.java)
        val viewCreated = fragment.getDeclaredMethod("onCreateView", LayoutInflater::class.java, ViewGroup::class.java, Bundle::class.java)
        val sourceConstructor = source.getConstructor(Context::class.java, String::class.java, java.util.HashSet::class.java)
        val setDetails = viewModel.getDeclaredMethod("setShareItemDetails", item, item, Array<String>::class.java, String::class.java)
        val owningProgress = observer.getDeclaredField(names.getString("observerProgressField")).apply { isAccessible = true }
        val progressOption = progress.getDeclaredField(names.getString("progressOptionField")).apply { isAccessible = true }
        val progressItem = progress.getDeclaredField(names.getString("progressItemField")).apply { isAccessible = true }
        val getTitle = item.getMethod("getTitle")
        // The progress item exposes several link/id accessors depending on host build; probe them
        // once and use whichever actually yields an Apple Music URL at share time.
        val linkAccessors = listOf(
            "getUrl", "getShortUrl", "getAssetAdamId", "getId", "getPersistentId",
        ).mapNotNull { name -> runCatching { item.getMethod(name) }.getOrNull()?.let { name to it } }
        // The real song item only reaches the click handler and setShareItemDetails; keep the
        // newest canonical link so the progress fragment can reuse it.
        val pendingLinks = java.util.concurrent.ConcurrentHashMap<String, String>()
        val lastSongLink = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val getActivity = progress.getMethod("getActivity")
        val dismiss = progress.getMethod("dismissAllowingStateLoss")
        val unwrap = result.getDeclaredMethod(names.getString("resultValueMethod"))
        val fileProvider = loader.loadClass(names.getString("fileProviderClass"))
            .getDeclaredMethod(names.getString("fileProviderMethod"), Context::class.java, File::class.java, String::class.java)
        val main = Handler(Looper.getMainLooper())
        val scope = PluginScope()
        val contexts = ThreadLocal.withInitial { ArrayList<AddonSharedCardKind?>() }
        fun creationStack() = checkNotNull(contexts.get())
        scope.onClose { contexts.remove(); pendingLinks.clear(); main.removeCallbacksAndMessages(null) }
        fun hook(member: Executable, callback: PluginMethodHook) {
            check(MediaRuntime.hookMethod(member, callback, scope))
        }
        fun customAction(target: Any?) = target?.takeIf(item::isInstance)
            ?.let { AddonSharedCardAction.fromId(optionId.invoke(it) as? String) }
        fun probeLinkSources(target: Any?): String {
            if (target == null) return "null"
            return linkAccessors.joinToString(",") { (name, method) ->
                val value = runCatching { method.invoke(target) }.getOrNull()
                "$name=${if (value is String && value.length > 80) value.take(80) else value}"
            }
        }
        fun songLink(target: Any?): String? {
            if (target == null) return null
            val candidates = StringBuilder()
            for ((name, method) in linkAccessors) {
                val value = runCatching { method.invoke(target) }.getOrNull()
                candidates.append(name.removePrefix("get")).append('=')
                    .append(if (value is String && value.length > 90) value.take(90) else value).append(';')
                val url = when (value) {
                    is String -> when {
                        value.startsWith("http") -> value
                        value.startsWith("/song/") || value.startsWith("/album/") ->
                            "https://music.apple.com$value"
                        value.length >= 6 && value != "0" && value.all { it.isDigit() } ->
                            "https://music.apple.com/cn/song/x/$value"
                        else -> null
                    }
                    is Long -> value.takeIf { it > 0L }
                        ?.let { "https://music.apple.com/cn/song/x/$it" }
                    else -> null
                }
                if (url != null) {
                    MediaRuntime.log("card_sharing: song link resolved via $name -> $url")
                    return url
                }
            }
            MediaRuntime.log("card_sharing: no usable song link; candidates [$candidates]")
            return null
        }
        // WeChat/QQ can either deliver the song page link or the rendered story card; the user
        // picks the behaviour in settings.
        fun linkSharingEnabled(): Boolean =
            AddonSharePreferences.linkSharingEnabled(application)

        /**
         * Sharing a song and sharing its lyrics are two different things: a song share can be a
         * pointer to the track, which WeChat/QQ unfurl into their own card, while a lyrics share
         * is the card image the user picked lines for. The 微信/QQ 发送链接卡片 switch therefore
         * only governs the song row; the lyrics row always delivers the image (also to the
         * direct WeChat/QQ entries injected on that row).
         */
        fun linkSharingApplies(action: AddonSharedCardAction): Boolean =
            action.kind == AddonSharedCardKind.SONG &&
                (action.target == AddonShareTarget.WECHAT || action.target == AddonShareTarget.QQ) &&
                linkSharingEnabled()
        fun trackCreation(member: Executable, kind: (Any?) -> AddonSharedCardKind?) {
            hook(member, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    creationStack().add(runCatching { kind(param.thisObject) }.getOrElse {
                        MediaRuntime.log("card_sharing: share sheet classification failed", it); null
                    })
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val stack = creationStack()
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    if (stack.isEmpty()) contexts.remove()
                }
            })
        }
        // Template descriptors this plugin substituted; the renderer is pinned to day mode only for them.
        val renderTemplates: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
        try {
            trackCreation(viewCreated) { AddonSharedCardKind.LYRICS }
            trackCreation(PluginProfiles.method("song-sharing-create-view")) { owner ->
                val target = songItem.get(owner)
                if (item.isInstance(target) && (contentType.invoke(target) as Int) in songTypes) AddonSharedCardKind.SONG else null
            }
            hook(sourceConstructor, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val kind = creationStack().lastOrNull() ?: return
                    if (param.throwable != null) return
                    // The lyrics sheet builds two sources (app row + action row). Only the app-row
                    // one carries the installed-app filter; injecting into both rendered two
                    // identical sets of entries.
                    val filter = param.args.getOrNull(2) as? Set<*>
                    if (kind == AddonSharedCardKind.LYRICS && filter?.contains("com.instagram.android") != true) return
                    @Suppress("UNCHECKED_CAST")
                    val options = sourceList.get(param.thisObject) as MutableList<Any>
                    val context = param.args.firstOrNull() as? Context ?: application
                    val language = context.resources.configuration.locales[0].language
                    val existing = options.map { optionId.invoke(it) as? String }.toSet()
                    val actions = ArrayList<AddonSharedCardAction>()
                    // Both the song row and the lyrics row expose direct WeChat/QQ targets
                    // alongside the system chooser and album save. A song share honours the
                    // "send link card" switch; a lyrics share always delivers the rendered card
                    // image to WeChat/QQ, because the user picked specific lines for that image.
                    actions += AddonSharedCardAction(kind, AddonShareTarget.SYSTEM)
                    actions += AddonSharedCardAction(kind, AddonShareTarget.SAVE)
                    // Android 11+ package-visibility hides other apps from this host process, so
                    // pre-detecting installs via getApplicationInfo fails silently. Always add the
                    // WeChat/QQ entries and let resolveActivity() validate at tap time instead.
                    actions += AddonSharedCardAction(kind, AddonShareTarget.WECHAT)
                    actions += AddonSharedCardAction(kind, AddonShareTarget.QQ)
                    val albumSheet = param.args.getOrNull(1)?.toString() == context.getString(0x7f1409ad)
                    if (albumSheet) {
                        actions.removeAt(0)
                        actions.removeAt(0)
                    }
                    // Reuse a native entry's template id when there is one: an option whose id the
                    // sheet's renderer cannot resolve never produces a card.
                    val templateId = options.mapNotNull { nativeTemplateId(it) }.firstOrNull() ?: 0L
                    MediaRuntime.log("card_sharing: ${kind.filenameTag} sheet native=$existing templateId=$templateId")
                    actions.forEach { action ->
                        if (action.id !in existing) options.add(optionConstructor.newInstance(templateId, action.id,
                            actionLabel(action, language), build.packageName, ""))
                    }
                    MediaRuntime.log("card_sharing: ${actions.size} share actions added to native ${kind.filenameTag} app row")
                }
            })
            hook(option.getMethod("getIconDrawable"), object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val action = customAction(param.thisObject) ?: return
                    param.result = actionIcon(action)
                }
            })
            hook(setDetails, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val action = customAction(param.args.getOrNull(1)) ?: return
                    MediaRuntime.log("card_sharing: ${action.kind.filenameTag} item probe [${probeLinkSources(param.args.getOrNull(0))}]")
                    // args[0] is the real song item; the progress fragment only carries a
                    // synthetic share entry, so capture the canonical link here.
                    runCatching { songLink(param.args.getOrNull(0)) }.getOrNull()
                        ?.let { pendingLinks[action.id] = it }
                    // AM chooses its social card template from this descriptor. Keep the
                    // progress fragment's original custom action for delivery, and replace
                    // only the renderer's input. No platform app is installed or launched.
                    val template = optionConstructor.newInstance(15000L, "instagram", "", "com.instagram.android", "")
                    param.args[1] = template
                    renderTemplates.add(template)
                    MediaRuntime.log("card_sharing: native ${action.kind.filenameTag} card generation requested")
                }
            })
            // The native click handler resolves the canonical page link from the real song item;
            // capture it there so link sharing never depends on the synthetic progress entry.
            runCatching {
                // `song-sharing-item` is declared by the share sheet fragment; its click callback
                // is the nested `$b` class right next to it.
                val clickHandler = loader.loadClass(songItem.declaringClass.name + "\$b")
                val click = clickHandler.getDeclaredMethod("w", Integer.TYPE, View::class.java, item)
                hook(click, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val clicked = param.args.getOrNull(2)
                        runCatching { songLink(clicked) }.getOrNull()?.let { lastSongLink.set(it) }
                    }
                })
            }.onFailure { MediaRuntime.log("card_sharing: native share click handler not captured", it) }
            // Link targets do not need a rendered card at all: deliver the link when the progress
            // fragment is about to build its story view, and suppress that view so the native
            // rendering progress indicator never appears.
            val progressCreated = progress.getDeclaredMethod(
                "onCreateView", LayoutInflater::class.java, ViewGroup::class.java, Bundle::class.java,
            )
            hook(progressCreated, object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val owner = param.thisObject
                    val action = customAction(progressOption.get(owner)) ?: return
                    if (!linkSharingApplies(action)) return
                    val shareItem = progressItem.get(owner)
                    val link = lastSongLink.get() ?: pendingLinks.remove(action.id) ?: songLink(shareItem) ?: return
                    val activity = getActivity.invoke(owner) as? Activity ?: return
                    val title = getTitle.invoke(shareItem) as? String ?: ""
                    val inflater = param.args.getOrNull(0) as? LayoutInflater
                    param.result = View(inflater?.context ?: application)
                    val pkg = if (action.target == AddonShareTarget.WECHAT) "com.tencent.mm" else "com.tencent.mobileqq"
                    MediaRuntime.log("card_sharing: ${action.target} link share requested link=$link (story renderer skipped)")
                    main.post {
                        runCatching { dismiss.invoke(owner) }
                        shareLink(activity, title, link, pkg)
                    }
                }
            })
            hook(observer.getDeclaredMethod("onChanged", Any::class.java), object : PluginMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // 1607 and later merge this observer into a shared synthetic lambda class; only
                    // instances whose captured owner is the share progress fragment are ours.
                    val owner = owningProgress.get(param.thisObject)?.takeIf(progress::isInstance) ?: return
                    val action = customAction(progressOption.get(owner)) ?: return
                    // This observer runs on the main thread after AM finishes generating
                    // the image. Suppress only our action's platform launch, including the
                    // native error result, and always close the native progress dialog.
                    param.result = null
                    val activity = getActivity.invoke(owner) as? Activity
                    val shareItem = progressItem.get(owner)
                    val title = getTitle.invoke(shareItem) as? String ?: ""
                    if (linkSharingApplies(action)) {
                        runCatching { dismiss.invoke(owner) }
                            .onFailure { MediaRuntime.log("native card share progress dismissal failed", it) }
                        val active = activity
                        if (active != null) {
                            val pkg = if (action.target == AddonShareTarget.WECHAT) "com.tencent.mm" else "com.tencent.mobileqq"
                            val link = pendingLinks.remove(action.id) ?: songLink(shareItem).orEmpty()
                            MediaRuntime.log("card_sharing: ${action.target} link share requested link=$link")
                            shareLink(active, title, link, pkg)
                        }
                        return
                    }
                    val image = runCatching {
                        val intent = param.args.firstOrNull()?.let { unwrap.invoke(it) } as? Intent
                            ?: error("Native card generation returned no image")
                        @Suppress("DEPRECATION")
                        // The story Intent's data URI is only the gradient background.
                        // Its interactive asset is the complete native song/lyrics card.
                        val uri = intent.getParcelableExtra<Uri>(names.getString("cardUriExtra"))
                            ?: error("Native card intent contains no card URI")
                        require(uri.scheme == "content") { "Native card image is not a content URI" }
                        val background = checkNotNull(intent.data) { "Native story has no background URI" }
                        require(background.scheme == "content" && background != uri) { "Invalid native card background" }
                        val active = checkNotNull(activity)
                        AddonNativeShareImage(active, title, uri, background, action.kind) { file ->
                            fileProvider.invoke(null, active, file, uri.authority) as Uri
                        }
                    }
                    runCatching { dismiss.invoke(owner) }
                        .onFailure { MediaRuntime.log("native card share progress dismissal failed", it) }
                    main.post {
                        image.onSuccess { card ->
                            if (!card.activity.isFinishing && !card.activity.isDestroyed) {
                                runCatching { export(card, action.target) }.onFailure {
                                    MediaRuntime.log("native card image delivery failed", it)
                                    Toast.makeText(application, action.kind.failureMessage(application.resources.configuration.locales[0].language), Toast.LENGTH_SHORT).show()
                                }
                            }
                        }.onFailure {
                            MediaRuntime.log("native ${action.kind.filenameTag} card generation failed", it)
                            Toast.makeText(application, action.kind.failureMessage(application.resources.configuration.locales[0].language, generation = true), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            })
            // Optional: a host without these contracts keeps sharing/saving, only with the native night colours.
            val dayMode = runCatching { installDayModeRenderer(names, viewModel, scope, renderTemplates, ::hook) }
                .onFailure { MediaDiag.event("card-sharing", "day-mode card renderer unavailable; cards follow system night mode",
                    it, key = "card-sharing|day-mode-install") }
                .isSuccess
            scope.activate()
            return TargetCapabilityInstall.Active("Native Apple Music song and lyrics cards support system sharing and saving" +
                if (dayMode) "" else " (night-mode card colours not pinned)")
        } catch (error: Throwable) { scope.close(); throw error }
    }

    /**
     * The card-template id a native share entry carries. Injected entries used to be built with 0,
     * which the sheet's renderer cannot resolve into a template, so no card was ever produced.
     */
    private fun nativeTemplateId(option: Any): Long? = runCatching {
        option.javaClass.declaredFields
            .filter { it.type == java.lang.Long.TYPE }
            .onEach { it.isAccessible = true }
            .map { it.getLong(option) }
            .firstOrNull { it > 0L }
    }.getOrNull()

    private fun actionLabel(action: AddonSharedCardAction, language: String): String = when (action.target) {
        AddonShareTarget.SYSTEM -> if (language == "zh") "分享图片" else "Share image"
        AddonShareTarget.SAVE -> action.kind.saveLabel(language)
        AddonShareTarget.WECHAT -> "微信"
        AddonShareTarget.QQ -> "QQ"
    }

    /**
     * Use the real WeChat/QQ icons. Android 11+ package-visibility may hide the app from
     * getApplicationIcon, so fall back to resolving its share Activity and loading that icon.
     */
    private fun actionIcon(action: AddonSharedCardAction): android.graphics.drawable.Drawable? {
        when (action.target) {
            AddonShareTarget.SAVE -> return application.getDrawable(android.R.drawable.ic_menu_save)?.mutate()
            AddonShareTarget.SYSTEM -> return application.getDrawable(android.R.drawable.ic_menu_share)?.mutate()
            AddonShareTarget.WECHAT, AddonShareTarget.QQ -> {
                val pkg = if (action.target == AddonShareTarget.WECHAT) "com.tencent.mm" else "com.tencent.mobileqq"
                val pm = application.packageManager
                val direct = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                if (direct != null) return direct.mutate()
                val resolved = runCatching {
                    @Suppress("DEPRECATION")
                    pm.resolveActivity(Intent(Intent.ACTION_SEND).setType("image/png").setPackage(pkg), 0)
                }.getOrNull()
                if (resolved != null) return runCatching { resolved.activityInfo.loadIcon(pm) }.getOrNull()?.mutate()
            }
        }
        return application.getDrawable(android.R.drawable.ic_menu_share)?.mutate()
    }

    /**
     * AM's `ShareSheetViewModel.subscribeToSharePlatformIntent()` constructs the sticker views (profile
     * `stickerViewClass`, e.g. 1613 `common.views.m0`, and its lyrics/background subclasses) from the
     * Application context, so the off-screen card resolves its resources with the system night mode. While
     * that method renders a card for one of this plugin's actions, the sticker constructor receives a
     * NIGHT_NO wrapper of its context instead; native Instagram/Facebook/Snapchat shares are untouched.
     */
    private fun installDayModeRenderer(
        names: org.json.JSONObject,
        viewModel: Class<*>,
        scope: PluginScope,
        templates: Set<Any>,
        hook: (Executable, PluginMethodHook) -> Unit,
    ) {
        val sticker = loader.loadClass(names.getString("stickerViewClass"))
        check(ViewGroup::class.java.isAssignableFrom(sticker)) { "${sticker.name} is not a ViewGroup" }
        val render = viewModel.getDeclaredMethod(names.getString("rendererMethod"))
        val option = viewModel.getMethod(names.getString("rendererOptionGetter"))
        val constructor = sticker.getDeclaredConstructor(Context::class.java, android.util.AttributeSet::class.java, Integer.TYPE)
        val window = CardRenderWindow()
        scope.onClose(window::clear)
        hook(render, object : PluginMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                // getShareOptionItem() throws while the lateinit descriptor is unset; that render is not ours.
                val target = runCatching { option.invoke(param.thisObject) }.getOrNull()
                window.enter(target != null && target in templates)
            }
            override fun afterHookedMethod(param: MethodHookParam) = window.exit()
        })
        hook(constructor, object : PluginMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!window.isActive) return
                val base = param.args.firstOrNull() as? Context ?: return
                if (!CardRenderDayMode.isNight(base.resources.configuration.uiMode)) return
                param.args[0] = CardRenderDayMode.context(base)
                MediaDiag.event("card-sharing", "${param.thisObject?.javaClass?.name ?: sticker.name} rendered with day configuration " +
                    "(system night mode)", key = "card-sharing|day-mode|${param.thisObject?.javaClass?.name}")
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!window.isActive || param.throwable != null) return
                (param.thisObject as? View)?.let(CardRenderDayMode::disallowForceDark)
            }
        })
        MediaRuntime.log("card_sharing: day-mode card renderer on ${sticker.name} via ${viewModel.simpleName}.${render.name}")
    }
}
