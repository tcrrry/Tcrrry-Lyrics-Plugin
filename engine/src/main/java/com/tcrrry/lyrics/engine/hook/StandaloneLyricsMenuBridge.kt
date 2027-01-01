package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.tcrrry.lyrics.engine.lyrics.LyricsPreference
import com.tcrrry.lyrics.listentogether.ListenTogetherManager
import com.tcrrry.lyrics.plugin.PluginLifetime
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import dev.amenhancer.plugin.api.PluginContext
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Integrates Tcrrry's bottom-left lyrics menu directly into AM++ 1.7.6's native
 * [dev.amenhancer.glass.LiquidTranslationMenu] container and liquid glass morph animation.
 */
internal class StandaloneLyricsMenuBridge(
    private val currentSong: CurrentSongIdentityCache,
    private val lyricsBridge: StandaloneLyricsViewBridge,
    private val openSettings: (Activity) -> Unit,
) : AutoCloseable {
    internal enum class EntryAction {
        SOURCE_CYCLE,
        EXCLUDE_MATCH,
        LISTEN_CHAT,
        TOGGLE_PRONUNCIATION,
        TOGGLE_TRANSLATION,
        TOGGLE_EMPHASIS,
        OPEN_SETTINGS,
        OPEN_HOST_MENU,
        TOGGLE_MORE,
    }

    internal data class MenuEntry(
        val action: EntryAction,
        val label: String,
        val iconName: String? = null,
        val songId: Long = 0L,
    )

    private val main = Handler(Looper.getMainLooper())
    private val scope = HookRegistrationScope()
    @Volatile private var closed = false
    @Volatile private var installed = false
    @Volatile private var moreExpanded = false
    @Volatile private var lastMenuOpensAbove = true
    @Volatile private var menuCurrentlyExpanded = false
    @Volatile private var activeEntries: List<MenuEntry> = emptyList()
    @Volatile private var activeSongId: Long = 0L
    private var resizeAnchor: Pair<Float, Float>? = null
    @Volatile private var lastMenuLeft = 0f
    @Volatile private var lastMenuTop = 0f
    @Volatile private var lastMenuRight = 0f
    @Volatile private var lastMenuBottom = 0f
    private var openMaxEnvelope: Any? = null
    private var openMaxEnvelopeLeft = 0
    private var openMaxEnvelopeTop = 0
    private var openMaxEnvelopeRight = 0
    private var openMaxEnvelopeBottom = 0
    private val suppressHostMenuAction = ThreadLocal<Boolean>()
    private val inHandleRowTap = ThreadLocal<Boolean>()
    private val activeMorphContext = ThreadLocal<MorphContext?>()
    private var lastMenuTarget: WeakReference<Any>? = null
    private var lastMenuActivity: WeakReference<Activity>? = null
    private var openStandaloneMethod: Method? = null
    private var endIconField: java.lang.reflect.Field? = null

    private data class MorphContext(val originX: Float, val originY: Float, val frameProvider: Any)

    val isActive: Boolean get() = installed && !closed

    private class MenuStateAccess(loader: ClassLoader) {
        val stateClass: Class<*> = loader.loadClass("dev.amenhancer.player.PlayerLyricsMenuState")
        val setExpanded: Method = stateClass.getMethod("setExpanded", Boolean::class.javaPrimitiveType)
    }

    private class LiquidMenuAccess(loader: ClassLoader) {
        val liquidMenuKt: Class<*> = loader.loadClass("dev.amenhancer.glass.LiquidTranslationMenuKt")
        val composable: Method = liquidMenuKt.declaredMethods.first {
            it.name == "LiquidTranslationMenu" && it.parameterTypes.size >= 12
        }.apply { isAccessible = true }
        val function1Interface: Class<*> = composable.parameterTypes[11]
        val invokeMethod: Method = function1Interface.getMethod("invoke", Any::class.java)
        val performActionMethod: Method? = runCatching {
            loader.loadClass("dev.amenhancer.module.hook.StandalonePlayerSession")
                .declaredMethods.firstOrNull { it.name == "performLyricsMenuAction" && it.parameterTypes.size == 3 }
        }.getOrNull()
        val boundsClass: Class<*>? = runCatching {
            loader.loadClass("dev.amenhancer.glass.LiquidTranslationBounds")
        }.getOrNull()
        val boundsGetAnchor: Method? = runCatching { boundsClass?.getMethod("getAnchor") }.getOrNull()
        val boundsGetTouch: Method? = runCatching { boundsClass?.getMethod("getTouch") }.getOrNull()
        val boundsGetCircle: Method? = runCatching { boundsClass?.getMethod("getCircle") }.getOrNull()
        val boundsGetMenu: Method? = runCatching { boundsClass?.getMethod("getMenu") }.getOrNull()
        val boundsGetEnvelope: Method? = runCatching { boundsClass?.getMethod("getEnvelope") }.getOrNull()
        val intRectClass: Class<*>? = boundsGetMenu?.returnType
        val intRectCtor: Constructor<*>? = runCatching {
            intRectClass?.getDeclaredConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )?.apply { isAccessible = true }
        }.getOrNull()
        val intRectGetLeft: Method? = runCatching { intRectClass?.getMethod("getLeft") }.getOrNull()
        val intRectGetTop: Method? = runCatching { intRectClass?.getMethod("getTop") }.getOrNull()
        val intRectGetRight: Method? = runCatching { intRectClass?.getMethod("getRight") }.getOrNull()
        val intRectGetBottom: Method? = runCatching { intRectClass?.getMethod("getBottom") }.getOrNull()
        val boundsCopy: Method? = runCatching {
            if (boundsClass != null && intRectClass != null && boundsGetAnchor != null) {
                boundsClass.getMethod(
                    "copy",
                    intRectClass,
                    intRectClass,
                    intRectClass,
                    intRectClass,
                    boundsGetAnchor.returnType,
                )
            } else null
        }.getOrNull()
        val onEnvelopeInterface: Class<*>? = composable.parameterTypes.getOrNull(14)
        val morphContentMethod: Method? = runCatching {
            liquidMenuKt.declaredMethods.firstOrNull {
                it.name.startsWith("morphMenuContent") && it.parameterTypes.size == 3
            }?.apply { isAccessible = true }
        }.getOrNull()
        val graphicsLayerMethod: Method? = runCatching {
            loader.loadClass("androidx.compose.ui.graphics.GraphicsLayerModifierKt")
                .declaredMethods.firstOrNull {
                    it.name == "graphicsLayer" && it.parameterTypes.size == 2
                }?.apply { isAccessible = true }
        }.getOrNull()
        val frameInvoke: Method? = runCatching {
            morphContentMethod?.parameterTypes?.get(2)?.getMethod("invoke")
        }.getOrNull()
        val frameClass: Class<*>? = runCatching {
            loader.loadClass("dev.amenhancer.glass.LiquidMenuMorphFrame")
        }.getOrNull()
        val frameGetBounds: Method? = runCatching { frameClass?.getMethod("getBounds") }.getOrNull()
        val frameGetProgress: Method? = runCatching { frameClass?.getMethod("getContentProgress") }.getOrNull()
        val frameGetZoom: Method? = runCatching { frameClass?.getMethod("getContentZoom") }.getOrNull()
        val rectClass: Class<*>? = frameGetBounds?.returnType
        val rectGetLeft: Method? = runCatching { rectClass?.getMethod("getLeft") }.getOrNull()
        val rectGetTop: Method? = runCatching { rectClass?.getMethod("getTop") }.getOrNull()
        val rectGetRight: Method? = runCatching { rectClass?.getMethod("getRight") }.getOrNull()
        val rectGetBottom: Method? = runCatching { rectClass?.getMethod("getBottom") }.getOrNull()
        val scopeClass: Class<*>? = runCatching {
            loader.loadClass("androidx.compose.ui.graphics.GraphicsLayerScope")
        }.getOrNull()
        val scopeGetSize: Method? = runCatching {
            scopeClass?.declaredMethods?.firstOrNull { it.name.startsWith("getSize") && it.parameterTypes.isEmpty() }
        }.getOrNull()
        val scopeSetScaleX: Method? = runCatching { scopeClass?.getMethod("setScaleX", Float::class.javaPrimitiveType) }.getOrNull()
        val scopeSetScaleY: Method? = runCatching { scopeClass?.getMethod("setScaleY", Float::class.javaPrimitiveType) }.getOrNull()
        val scopeSetTranslationX: Method? = runCatching { scopeClass?.getMethod("setTranslationX", Float::class.javaPrimitiveType) }.getOrNull()
        val scopeSetTranslationY: Method? = runCatching { scopeClass?.getMethod("setTranslationY", Float::class.javaPrimitiveType) }.getOrNull()
    }

    private class TabletMenuAccess(loader: ClassLoader) {
        val targetClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.AppleMusicLyricsMenuTarget")
        val standaloneGlassMenu: Method = targetClass.declaredMethods.first {
            it.name == "standaloneGlassMenu" && it.parameterTypes.size == 4
        }.apply { isAccessible = true }
        val openStandalone: Method = targetClass.getMethod("openStandalone", Activity::class.java)
        val resourceId: Method? = runCatching {
            targetClass.getDeclaredMethod("resourceId", Context::class.java, String::class.java, String::class.java)
                .apply { isAccessible = true }
        }.getOrNull()
        val endIconNameField: java.lang.reflect.Field? = runCatching {
            targetClass.getDeclaredField("endIconName").apply { isAccessible = true }
        }.getOrNull()
        val menuClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.TabletTranslationMenu")
        val menuCtor: Constructor<*> = menuClass.getDeclaredConstructor(
            java.lang.Long::class.java,
            Boolean::class.javaPrimitiveType,
            List::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
        ).apply { isAccessible = true }
        val rowClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.TabletTranslationMenu\$Row")
        val actionClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.TabletTranslationAction")
        val actionLyricsMenu: Any = actionClass.enumConstants!!.first { (it as Enum<*>).name == "LYRICS_MENU" }
        val rowCtor: Constructor<*> = rowClass.getDeclaredConstructor(
            actionClass,
            String::class.java,
            Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }
    }

    fun install(context: PluginContext): Boolean {
        val loader = context.javaClass.classLoader ?: return false
        val stateAccess = runCatching { MenuStateAccess(loader) }.getOrNull() ?: return false
        val menuAccess = runCatching { TabletMenuAccess(loader) }.getOrNull() ?: return false
        val liquidAccess = runCatching { LiquidMenuAccess(loader) }.getOrNull() ?: return false
        return runCatching {
            openStandaloneMethod = menuAccess.openStandalone
            endIconField = menuAccess.endIconNameField

            check(ModernXposedRuntime.hookMethod(menuAccess.standaloneGlassMenu, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (closed || param.throwable != null) return
                    runCatching {
                        val target = param.thisObject ?: return@runCatching
                        lastMenuTarget = WeakReference(target)
                        val ctx = param.args[0] as? Context ?: return@runCatching
                        findActivity(ctx)?.takeIf { !it.isFinishing && !it.isDestroyed }?.let {
                            lastMenuActivity = WeakReference(it)
                        }
                        val songId = (param.args[1] as? Number)?.toLong() ?: 0L
                        if (activeSongId != songId) {
                            activeSongId = songId
                            moreExpanded = false
                            resizeAnchor = null
                        }
                        val endIcon = runCatching { endIconField?.get(target) as? String }.getOrNull().orEmpty()
                        val entries = buildEntries(ctx.applicationContext, songId, moreExpanded, endIcon)
                        activeEntries = entries
                        val active = lyricsBridge.isAnnotationActiveForButton(songId)
                        fun iconRes(name: String?): Int {
                            if (name.isNullOrBlank()) return 0
                            return runCatching {
                                (menuAccess.resourceId?.invoke(target, ctx, "drawable", name) as? Int)
                            }.getOrNull()?.takeIf { it != 0 }
                                ?: ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
                        }
                        val buttonIcon = iconRes("ic_navbar_translate_24x24")
                        if (buttonIcon == 0) return@runCatching
                        val hostRows = entries.map { entry ->
                            menuAccess.rowCtor.newInstance(
                                menuAccess.actionLyricsMenu,
                                entry.label,
                                iconRes(entry.iconName),
                            )
                        }
                        param.result = menuAccess.menuCtor.newInstance(
                            songId,
                            active,
                            hostRows,
                            buttonIcon,
                            "歌词菜单",
                        )
                    }.onFailure { ModernXposedRuntime.log("Standalone native lyrics menu build failed", it) }
                }
            }, scope))

            // beta.4 measures N rows but Compose also lays out N-1 dividers.
            // Include them in the target bounds so verticalScroll has no excess range.
            runCatching {
                val companion = loader.loadClass("dev.amenhancer.glass.LiquidTranslationBounds\$Companion")
                val sizeMethod = companion.declaredMethods.single {
                    it.name.startsWith("menuSize-") && it.parameterCount == 3 &&
                        it.returnType == Long::class.javaPrimitiveType
                }
                ModernXposedRuntime.hookMethod(sizeMethod, object : ModernMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (closed || param.throwable != null) return
                        val count = param.args[1] as? Int ?: return
                        if (count < 2 || count != activeEntries.size) return
                        if ((param.args[2] as? Enum<*>)?.name != "BottomStart") return
                        val density = param.args[0] as? Float ?: return
                        val packed = param.result as? Long ?: return
                        param.result = includeDividers(packed, density, count)
                    }
                }, scope)
            }.onFailure { context.log("歌词菜单分隔线高度适配不可用", it) }

            check(ModernXposedRuntime.hookMethod(liquidAccess.composable, object : ModernMethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (closed) return
                    val expandedArg = param.args.getOrNull(6) as? Boolean
                    if (expandedArg != null) {
                        menuCurrentlyExpanded = expandedArg
                    }
                    val boundsObj = param.args.getOrNull(1)
                    if (boundsObj != null) {
                        syncMenuGeometryAndEnvelope(param, boundsObj, liquidAccess)
                    }
                    val originalOnSelect = param.args.getOrNull(11) ?: return
                    if (!Proxy.isProxyClass(originalOnSelect.javaClass)) {
                        val proxy = Proxy.newProxyInstance(
                            liquidAccess.function1Interface.classLoader,
                            arrayOf(liquidAccess.function1Interface),
                        ) { _, method, args ->
                            if (method.name == "invoke" && args != null && args.size == 1 && args[0] is Int) {
                                val index = args[0] as Int
                                handleRowTap(index, originalOnSelect, liquidAccess.invokeMethod)
                                Unit
                            } else {
                                method.invoke(originalOnSelect, *(args ?: emptyArray()))
                            }
                        }
                        param.args[11] = proxy
                    }

                    val onEnvInterface = liquidAccess.onEnvelopeInterface
                    val originalOnEnvelope = param.args.getOrNull(14)
                    if (onEnvInterface != null && originalOnEnvelope != null && !Proxy.isProxyClass(originalOnEnvelope.javaClass)) {
                        param.args[14] = Proxy.newProxyInstance(
                            onEnvInterface.classLoader,
                            arrayOf(onEnvInterface),
                        ) { _, method, args ->
                            val out = method.invoke(originalOnEnvelope, *(args ?: emptyArray()))
                            if (method.name == "invoke" && args != null && args.size == 1 && args[0] is Boolean) {
                                val usingEnvelope = args[0] as Boolean
                                if (!usingEnvelope && !menuCurrentlyExpanded) {
                                    onEnvelopeFullyClosed()
                                }
                            }
                            out
                        }
                    }
                }
            }, scope))

            installUnstretchedResizeHook(liquidAccess)

            liquidAccess.performActionMethod?.let { performMethod ->
                check(ModernXposedRuntime.hookMethod(performMethod, object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!closed && suppressHostMenuAction.get() == true) {
                            param.result = null
                        }
                    }
                }, scope))
            }

            check(ModernXposedRuntime.hookMethod(stateAccess.setExpanded, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (closed || param.throwable != null) return
                    val expanded = param.args.firstOrNull() as? Boolean ?: return
                    menuCurrentlyExpanded = expanded
                    // Do NOT reset moreExpanded or triggerMenuRefresh() here!
                    // Changing row count while the absorb-to-circle closing spring is running
                    // cancels the animation mid-flight and causes a visible stutter. Instead,
                    // onEnvelopeFullyClosed() resets cleanly once the circle has fully landed.
                }
            }, scope))

            scope.activate()
            context.onClose(::close)
            installed = true
            context.log("AM++ 独立播放器原生液态玻璃歌词菜单已接入", null)
            true
        }.onFailure {
            close()
            context.log("AM++ 独立播放器原生液态玻璃歌词菜单接入失败", it)
        }.getOrDefault(false)
    }

    internal fun buildEntries(
        app: Context,
        songId: Long,
        expandedMore: Boolean,
        hostMenuIconName: String = "",
    ): List<MenuEntry> {
        val replacementOn = LyricsPreference.lyricsReplacementEnabled(app)
        val applied = CurrentLyricsSourceStatus.appliedSource(app, songId)
        val caption = when {
            !replacementOn -> if (LyricsSourceMenuPolicy.provider(applied) == LyricsSourceMenuPolicy.AMPP)
                LyricsSourceMenuPolicy.caption(applied) else "AM++"
            songId > 0L -> LyricsSourceMenuPolicy.caption(applied).substringBefore('／')
            else -> "暂无歌曲"
        }
        val inRoom = ListenTogetherManager.isInRoom()
        val unread = if (inRoom) ListenTogetherManager.unreadChatCount() else 0
        val coreEntries = mutableListOf<MenuEntry>()
        coreEntries += MenuEntry(EntryAction.SOURCE_CYCLE, "歌词源 · $caption", null, songId)
        if (inRoom) {
            coreEntries += MenuEntry(
                EntryAction.LISTEN_CHAT,
                if (unread > 0) "聊天 · $unread" else "聊天",
                null,
                songId,
            )
        }
        coreEntries += MenuEntry(EntryAction.OPEN_SETTINGS, "插件设置", null, songId)
        if (!expandedMore) {
            coreEntries += MenuEntry(EntryAction.TOGGLE_MORE, "更多", null, songId)
            return coreEntries
        }
        val extraEntries = mutableListOf<MenuEntry>()
        if (replacementOn && songId > 0L) {
            extraEntries += MenuEntry(EntryAction.EXCLUDE_MATCH, "换一个匹配", null, songId)
        }
        val lookup = lyricsBridge.activeLookup(songId)
        if (lookup.hasPronunciation) {
            val selected = lyricsBridge.isPronunciationEnabled()
            extraEntries += MenuEntry(
                EntryAction.TOGGLE_PRONUNCIATION,
                if (selected) "隐藏发音" else "显示发音",
                if (selected) "ic_hide_pronunciation" else "ic_pronunciation",
                songId,
            )
        }
        if (lookup.hasTranslation) {
            val selected = lyricsBridge.isTranslationEnabled()
            extraEntries += MenuEntry(
                EntryAction.TOGGLE_TRANSLATION,
                if (selected) "隐藏翻译" else "显示翻译",
                if (selected) "ic_hide_translation" else "ic_translation",
                songId,
            )
        }
        val canEmphasize = songId > 0L &&
            CurrentLyricsSourceStatus.canEmphasizePronunciation(app, songId) &&
            NativeLyricsEmphasisVisibility.visible(app)
        if (canEmphasize) {
            val primary = app.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
                .getBoolean("primary", false)
            extraEntries += MenuEntry(
                EntryAction.TOGGLE_EMPHASIS,
                if (primary) "突出：发音" else "突出：歌词",
                null,
                songId,
            )
        }
        extraEntries += MenuEntry(
            EntryAction.OPEN_HOST_MENU,
            "AM++ 歌词菜单",
            hostMenuIconName.takeIf { it.isNotBlank() },
            songId,
        )
        // On phone (BottomStart, menu grows upward), keep core rows + "收起" anchored at the
        // exact same bottom slots so expanding/collapsing never shifts existing rows or finger position.
        return if (lastMenuOpensAbove) {
            buildList(extraEntries.size + coreEntries.size + 1) {
                addAll(extraEntries)
                addAll(coreEntries)
                add(MenuEntry(EntryAction.TOGGLE_MORE, "收起", null, songId))
            }
        } else {
            buildList(coreEntries.size + extraEntries.size + 1) {
                addAll(coreEntries)
                addAll(extraEntries)
                add(MenuEntry(EntryAction.TOGGLE_MORE, "收起", null, songId))
            }
        }
    }

    private fun syncMenuGeometryAndEnvelope(
        param: ModernMethodHook.MethodHookParam,
        boundsObj: Any,
        liquidAccess: LiquidMenuAccess,
    ) {
        runCatching {
            val anchor = liquidAccess.boundsGetAnchor?.invoke(boundsObj) as? Enum<*>
            if (anchor != null) {
                lastMenuOpensAbove = anchor.name == "BottomStart"
            }
            val menuRect = liquidAccess.boundsGetMenu?.invoke(boundsObj)
            val getL = liquidAccess.intRectGetLeft
            val getT = liquidAccess.intRectGetTop
            val getR = liquidAccess.intRectGetRight
            val getB = liquidAccess.intRectGetBottom
            if (menuRect != null && getL != null && getT != null && getR != null && getB != null) {
                lastMenuLeft = (getL.invoke(menuRect) as Int).toFloat()
                lastMenuTop = (getT.invoke(menuRect) as Int).toFloat()
                lastMenuRight = (getR.invoke(menuRect) as Int).toFloat()
                lastMenuBottom = (getB.invoke(menuRect) as Int).toFloat()
            }
            // Keep the liquid-glass envelope at the session's high-water mark while open/closing
            // so collapsing from "更多" -> "收起" never clips the shrinking glass lobe or forces
            // Android to destroy and reallocate the regularGlass RenderNode mid-animation.
            val envRect = liquidAccess.boundsGetEnvelope?.invoke(boundsObj) ?: return@runCatching
            if (getL == null || getT == null || getR == null || getB == null) return@runCatching
            val el = getL.invoke(envRect) as Int
            val et = getT.invoke(envRect) as Int
            val er = getR.invoke(envRect) as Int
            val eb = getB.invoke(envRect) as Int
            val existing = openMaxEnvelope
            if (existing == null) {
                if (menuCurrentlyExpanded) {
                    openMaxEnvelope = envRect
                    openMaxEnvelopeLeft = el
                    openMaxEnvelopeTop = et
                    openMaxEnvelopeRight = er
                    openMaxEnvelopeBottom = eb
                }
                return@runCatching
            }
            val ul = minOf(openMaxEnvelopeLeft, el)
            val ut = minOf(openMaxEnvelopeTop, et)
            val ur = maxOf(openMaxEnvelopeRight, er)
            val ub = maxOf(openMaxEnvelopeBottom, eb)
            val merged = if (ul == openMaxEnvelopeLeft && ut == openMaxEnvelopeTop &&
                ur == openMaxEnvelopeRight && ub == openMaxEnvelopeBottom
            ) {
                existing
            } else {
                val created = liquidAccess.intRectCtor?.newInstance(ul, ut, ur, ub) ?: envRect
                openMaxEnvelope = created
                openMaxEnvelopeLeft = ul
                openMaxEnvelopeTop = ut
                openMaxEnvelopeRight = ur
                openMaxEnvelopeBottom = ub
                created
            }
            if (ul != el || ut != et || ur != er || ub != eb) {
                val copyMethod = liquidAccess.boundsCopy ?: return@runCatching
                val touch = liquidAccess.boundsGetTouch?.invoke(boundsObj) ?: return@runCatching
                val circle = liquidAccess.boundsGetCircle?.invoke(boundsObj) ?: return@runCatching
                if (menuRect != null && anchor != null) {
                    param.args[1] = copyMethod.invoke(boundsObj, touch, circle, menuRect, merged, anchor)
                }
            }
        }
    }

    internal fun onEnvelopeFullyClosed() {
        resizeAnchor = null
        openMaxEnvelope = null
        if (moreExpanded) {
            moreExpanded = false
            lyricsBridge.triggerMenuRefresh()
        }
    }

    private fun installUnstretchedResizeHook(liquidAccess: LiquidMenuAccess) {
        val morphMethod = liquidAccess.morphContentMethod ?: return
        val glMethod = liquidAccess.graphicsLayerMethod ?: return
        val frameInvoke = liquidAccess.frameInvoke ?: return
        val frameGetBounds = liquidAccess.frameGetBounds ?: return
        val frameGetProgress = liquidAccess.frameGetProgress ?: return
        val frameGetZoom = liquidAccess.frameGetZoom ?: return
        val rectGetLeft = liquidAccess.rectGetLeft ?: return
        val rectGetTop = liquidAccess.rectGetTop ?: return
        val rectGetRight = liquidAccess.rectGetRight ?: return
        val rectGetBottom = liquidAccess.rectGetBottom ?: return
        val scopeGetSize = liquidAccess.scopeGetSize ?: return
        val scopeSetScaleX = liquidAccess.scopeSetScaleX ?: return
        val scopeSetScaleY = liquidAccess.scopeSetScaleY ?: return
        val scopeSetTx = liquidAccess.scopeSetTranslationX ?: return
        val scopeSetTy = liquidAccess.scopeSetTranslationY ?: return
        val blockInterface = glMethod.parameterTypes[1]

        ModernXposedRuntime.hookMethod(morphMethod, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (closed) return
                val originPacked = (param.args.getOrNull(1) as? Long) ?: return
                val frameProvider = param.args.getOrNull(2) ?: return
                val ox = Float.fromBits((originPacked ushr 32).toInt())
                val oy = Float.fromBits((originPacked and 0xFFFFFFFFL).toInt())
                activeMorphContext.set(MorphContext(ox, oy, frameProvider))
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                activeMorphContext.remove()
            }
        }, scope)

        ModernXposedRuntime.hookMethod(glMethod, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (closed) return
                val ctx = activeMorphContext.get() ?: return
                val originalBlock = param.args.getOrNull(1) ?: return
                val proxy = Proxy.newProxyInstance(
                    blockInterface.classLoader,
                    arrayOf(blockInterface),
                ) { _, method, args ->
                    val out = method.invoke(originalBlock, *(args ?: emptyArray()))
                    if (method.name == "invoke" && args != null && args.size == 1 && args[0] != null) {
                        val layerScope = args[0]
                        runCatching {
                            val pose = frameInvoke.invoke(ctx.frameProvider) ?: return@runCatching
                            val progress = (frameGetProgress.invoke(pose) as? Float) ?: return@runCatching
                            if (progress < 0.90f) return@runCatching
                            val rect = frameGetBounds.invoke(pose) ?: return@runCatching
                            val lobeLeft = (rectGetLeft.invoke(rect) as? Float) ?: return@runCatching
                            val lobeTop = (rectGetTop.invoke(rect) as? Float) ?: return@runCatching
                            val lobeRight = (rectGetRight.invoke(rect) as? Float) ?: return@runCatching
                            val lobeBottom = (rectGetBottom.invoke(rect) as? Float) ?: return@runCatching
                            val lobeW = lobeRight - lobeLeft
                            val lobeH = lobeBottom - lobeTop
                            val sizePacked = (scopeGetSize.invoke(layerScope) as? Long) ?: return@runCatching
                            val sizeW = Float.fromBits((sizePacked ushr 32).toInt())
                            val sizeH = Float.fromBits((sizePacked and 0xFFFFFFFFL).toInt())
                            if (sizeW <= 1f || sizeH <= 1f) return@runCatching
                            val zoom = if (resizeAnchor != null) 1f else (frameGetZoom.invoke(pose) as? Float) ?: 1f
                            val anchor = resizeAnchor
                            val adjustment = computeResizeLayerAdjustment(
                                menuExpanded = menuCurrentlyExpanded,
                                contentProgress = progress,
                                contentZoom = zoom,
                                lobeLeft = lobeLeft,
                                lobeRight = lobeRight,
                                menuLeft = anchor?.first?.minus(sizeW / 2f) ?: lastMenuLeft,
                                menuTop = if (!lastMenuOpensAbove) anchor?.second ?: lastMenuTop else lastMenuTop,
                                menuRight = anchor?.first?.plus(sizeW / 2f) ?: lastMenuRight,
                                menuBottom = if (lastMenuOpensAbove) anchor?.second ?: lastMenuBottom else lastMenuBottom,
                                originX = ctx.originX,
                                originY = ctx.originY,
                                sizeW = sizeW,
                                sizeH = sizeH,
                                opensAbove = lastMenuOpensAbove,
                            ) ?: return@runCatching
                            scopeSetScaleX.invoke(layerScope, adjustment.scale)
                            scopeSetScaleY.invoke(layerScope, adjustment.scale)
                            scopeSetTx.invoke(layerScope, adjustment.translationX)
                            scopeSetTy.invoke(layerScope, adjustment.translationY)
                        }
                    }
                    out
                }
                param.args[1] = proxy
            }
        }, scope)
    }

    internal fun handleRowTap(index: Int, originalOnSelect: Any, invokeOriginal: Method) {
        if (inHandleRowTap.get() == true) return
        val entries = activeEntries
        val entry = entries.getOrNull(index)
        if (entry == null) {
            runCatching { invokeOriginal.invoke(originalOnSelect, index) }
            return
        }
        inHandleRowTap.set(true)
        try {
            if (entry.action == EntryAction.TOGGLE_MORE) {
                // Keep AM++'s native LiquidTranslationMenu open so it morphs smoothly in place!
                if (lastMenuRight > lastMenuLeft && lastMenuBottom > lastMenuTop) {
                    resizeAnchor = (lastMenuLeft + lastMenuRight) * 0.5f to
                        if (lastMenuOpensAbove) lastMenuBottom else lastMenuTop
                }
                moreExpanded = !moreExpanded
                lyricsBridge.triggerMenuRefresh()
                return
            }
            // Let AM++'s native close animation run without executing AM++'s default row handler.
            suppressHostMenuAction.set(true)
            try {
                runCatching { invokeOriginal.invoke(originalOnSelect, index) }
            } finally {
                suppressHostMenuAction.remove()
            }
            main.post { executeEntry(entry) }
        } finally {
            inHandleRowTap.remove()
        }
    }

    private fun executeEntry(entry: MenuEntry) {
        if (closed || !PluginLifetime.alive) return
        val activity = lyricsBridge.activeActivity()
            ?: lastMenuActivity?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
            ?: return
        val app = activity.applicationContext
        val songId = entry.songId.takeIf { it > 0L } ?: (currentSong.current()?.details?.appleMusicId ?: 0L)
        fun toast(message: String) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
        fun valid(): Boolean {
            if (LyricsSourceMenuPolicy.canAct(songId, currentSong.current()?.details?.appleMusicId)) return true
            toast("歌曲已切换或尚未加载，请重新打开菜单")
            return false
        }
        when (entry.action) {
            EntryAction.SOURCE_CYCLE -> {
                if (!valid()) return
                if (!LyricsPreference.lyricsReplacementEnabled(app)) {
                    toast("已关闭插件歌词源修改，请打开插件设置开启")
                    return
                }
                val next = CurrentLyricsSourceStatus.beginSourceCycle(app, songId) ?: return
                val started = CurrentLyricsSourceStatus.refresh(songId)
                if (!started) CurrentLyricsSourceStatus.cancelSourceCycle(songId)
                toast(if (started) "正在匹配 · $next" else "请重新打开歌词页后生效")
                lyricsBridge.triggerMenuRefresh()
            }
            EntryAction.EXCLUDE_MATCH -> {
                if (!valid()) return
                if (!LyricsPreference.lyricsReplacementEnabled(app)) {
                    toast("已关闭插件歌词源修改，请打开插件设置开启")
                    return
                }
                if (CurrentLyricsSourceStatus.excludeCurrentRecord(app, songId)) {
                    CurrentLyricsSourceStatus.cancelSourceCycle(songId)
                    val applied = CurrentLyricsSourceStatus.appliedSource(app, songId)
                    val started = CurrentLyricsSourceStatus.refresh(songId)
                    toast(if (started) "正在匹配 · ${LyricsSourceMenuPolicy.caption(applied)}" else "请重新打开歌词页后生效")
                } else {
                    toast("当前来源没有可切换的其他匹配")
                }
            }
            EntryAction.LISTEN_CHAT -> {
                com.tcrrry.lyrics.engine.ui.TcrrryLyricsSettingsUi.showListenTogetherDirectKeyboardInput(activity)
            }
            EntryAction.TOGGLE_PRONUNCIATION -> {
                if (!valid()) return
                val next = !lyricsBridge.isPronunciationEnabled()
                lyricsBridge.setPronunciationEnabled(songId, next)
            }
            EntryAction.TOGGLE_TRANSLATION -> {
                if (!valid()) return
                val next = !lyricsBridge.isTranslationEnabled()
                lyricsBridge.setTranslationEnabled(next)
            }
            EntryAction.TOGGLE_EMPHASIS -> {
                if (!valid()) return
                val prefs = app.pluginPreferences("japanese_pronunciation", Context.MODE_PRIVATE)
                val primary = !prefs.getBoolean("primary", false)
                prefs.edit().putBoolean("primary", primary).apply()
                CurrentLyricsSourceStatus.refreshImmediately(songId)
                toast(if (primary) "突出发音" else "突出歌词")
                lyricsBridge.triggerMenuRefresh()
            }
            EntryAction.OPEN_SETTINGS -> {
                openSettings(activity)
            }
            EntryAction.OPEN_HOST_MENU -> {
                val target = lastMenuTarget?.get()
                val openMethod = openStandaloneMethod
                if (target != null && openMethod != null) {
                    runCatching { openMethod.invoke(target, activity) }
                        .onFailure { ModernXposedRuntime.log("AM++ 宿主歌词菜单打开失败", it) }
                }
            }
            EntryAction.TOGGLE_MORE -> Unit
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        installed = false
        moreExpanded = false
        resizeAnchor = null
        menuCurrentlyExpanded = false
        openMaxEnvelope = null
        activeEntries = emptyList()
        scope.close()
    }

    companion object {
        internal fun includeDividers(packed: Long, density: Float, count: Int): Long {
            if (count < 2 || density <= 0f || !density.isFinite()) return packed
            val divider = kotlin.math.floor(density * 0.5f + 0.5f).toInt().coerceAtLeast(1)
            return packed + (count - 1L) * divider
        }

        internal data class ResizeLayerAdjustment(
            val scale: Float,
            val translationX: Float,
            val translationY: Float,
        )

        /**
         * While the menu is open (`menuExpanded == true`) and already at full width, lock content
         * scale to 1:1 (`contentZoom`) and anchor `translationX`/`translationY` to the stationary
         * target `menu` rect edges instead of the oscillating `lobe` bounds. This completely
         * eliminates both vertical text stretching and micro-shifts during "更多" <-> "收起",
         * while handing 100% pure native control back to AM++ the instant `menuExpanded` turns
         * `false` (absorb-to-circle close) or during initial circle-to-panel opening.
         */
        internal fun computeResizeLayerAdjustment(
            menuExpanded: Boolean,
            contentProgress: Float,
            contentZoom: Float,
            lobeLeft: Float,
            lobeRight: Float,
            menuLeft: Float,
            menuTop: Float,
            menuRight: Float,
            menuBottom: Float,
            originX: Float,
            originY: Float,
            sizeW: Float,
            sizeH: Float,
            opensAbove: Boolean,
        ): ResizeLayerAdjustment? {
            if (!menuExpanded || contentProgress < 0.92f || sizeW <= 1f || sizeH <= 1f) return null
            val lobeW = lobeRight - lobeLeft
            if (lobeW < sizeW * 0.90f) return null
            if (menuRight <= menuLeft || menuBottom <= menuTop) return null
            val tx = (menuLeft + menuRight) * 0.5f - originX - sizeW * 0.5f
            val ty = if (opensAbove) (menuBottom - originY - sizeH) else (menuTop - originY)
            return ResizeLayerAdjustment(scale = contentZoom, translationX = kotlin.math.round(tx), translationY = kotlin.math.round(ty))
        }

        private fun findActivity(context: Context): Activity? {
            var current: Context? = context
            repeat(16) {
                if (current is Activity) return current
                val next = (current as? ContextWrapper)?.baseContext ?: return null
                if (next === current) return null
                current = next
            }
            return null
        }
    }
}
