package com.tcrrry.lyrics.engine.hook

import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration

/**
 * Tracks when AM++ 1.7.6's [dev.amenhancer.module.hook.StandaloneActionSheet] is headlessly
 * attaching or extracting native Apple Music ActionSheet rows.
 *
 * `StandaloneActionSheet.extract` asserts `check((count - actions.size) in 0..1)`. Any plugin
 * hook that injects extra rows into Apple Music's ActionSheet adapter (`gh.getItemCount` /
 * `getItemAtIndex`) MUST yield while [isActive] returns `true` so the standalone player's
 * top-right "..." More button opens reliably.
 */
internal object StandaloneActionSheetGuard {
    private val depth = ThreadLocal<Int>()
    private val lock = Any()
    private val registrations = ArrayList<PluginRegistration>()

    @JvmStatic
    fun isActive(): Boolean = (depth.get() ?: 0) > 0

    internal fun enter() {
        depth.set((depth.get() ?: 0) + 1)
    }

    internal fun exit() {
        val next = (depth.get() ?: 0) - 1
        if (next <= 0) {
            depth.remove()
            actionsApplied.remove()
        } else {
            depth.set(next)
        }
    }

    private const val ORDER = 0x746304
    private val requestMenus = ArrayDeque<Pair<java.lang.ref.WeakReference<Any>, List<PlayerActionOrder.Entry>>>()
    private val actionsApplied = ThreadLocal<Boolean>()
    @Volatile private var lastMoreSessionRef: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var sessionShowMoreMethod: java.lang.reflect.Method? = null
    private const val TIMER = 0x746301
    private const val RADIO = 0x746302
    private const val SING = 0x746303

    // beta.4 reads page.overlay repeatedly in the same composition. Only the
    // availability check at the verified line for each build may see through More. Keep the sheet, input
    // gate, gesture dismissal and playback session's actual overlay untouched.
    private fun keepVocalControl(context: PluginContext, loader: ClassLoader) {
        val vocalLine = if (runCatching {
            loader.loadClass("dev.amenhancer.module.hook.StandaloneLyricsReceiver").getDeclaredField("displayedSource")
        }.isSuccess) 275 else 263
        val page = loader.loadClass("dev.amenhancer.player.contract.PlayerPageState")
        val overlay = page.getDeclaredMethod("getOverlay")
        val more = overlay.returnType.getField("More").get(null)
        val detail = page.getDeclaredMethod("getDetail")
        val lyrics = detail.returnType.getField("Lyrics").get(null)
        registrations += context.hooks.hook(overlay, false, object : PluginHook {
            override fun after(call: PluginCall) {
                // With the shared lyrics tool layer, More always keeps its actual overlay.
                // Older hosts without that layer still use the legacy compatibility path.
                if (com.tcrrry.lyrics.sing.StandaloneSingVisibility.bound) return
                if (call.result !== more || android.os.Looper.myLooper() !== android.os.Looper.getMainLooper()) return
                if (detail.invoke(call.receiver) !== lyrics) return
                val frame = Throwable().stackTrace.firstOrNull {
                    it.className == "dev.amenhancer.player.StandalonePlayerRootKt"
                } ?: return
                if (frame.methodName == "StandalonePlayerRoot" && frame.lineNumber == vocalLine) call.returnResult(null)
            }
        })
    }

    private fun reopenMoreSheet() {
        val session = lastMoreSessionRef?.get() ?: return
        val method = sessionShowMoreMethod ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (!com.tcrrry.lyrics.plugin.PluginLifetime.alive) return@postDelayed
            runCatching { method.invoke(session) }
        }, 120L)
    }

    private fun installActions(context: PluginContext, sheet: Class<*>, loader: ClassLoader) {
        val row = loader.loadClass("dev.amenhancer.module.hook.PlaybackMoreAction")
        val create = row.declaredConstructors.single { it.parameterCount == 6 }.apply { isAccessible = true }
        val extractMethods = sheet.declaredMethods.filter {
            (it.name == "extract" && it.parameterCount == 3) ||
                (it.name == "access\$extract" && it.parameterCount == 4)
        }.onEach { it.isAccessible = true }
        check(extractMethods.isNotEmpty())
        val request = loader.loadClass(sheet.name + "\$Request")
        val select = request.getDeclaredMethod("select", Int::class.javaPrimitiveType, android.view.View::class.java)
        val items = request.getDeclaredField("items").apply { isAccessible = true }
        val position = row.getMethod("getPosition")
        val title = row.getMethod("getTitle")
        val album = row.getMethod("isAlbum")
        val read = sheet.declaredMethods.single { it.name == "read" && it.parameterCount == 2 }.apply { isAccessible = true }
        val invokeHost = sheet.declaredMethods.single { it.name == "call" && it.parameterCount == 3 }.apply { isAccessible = true }
        val tools = com.tcrrry.lyrics.plugin.MoreToolsCoordinator
        val sing = com.tcrrry.lyrics.sing.SingCoordinator

        // Track active StandalonePlayerSession so saving a new custom order can immediately reopen "...".
        runCatching {
            val sessionClass = loader.loadClass("dev.amenhancer.module.hook.StandalonePlayerSession")
            val showMore = sessionClass.getMethod("showMore")
            sessionShowMoreMethod = showMore
            registrations += context.hooks.hook(showMore, false, object : PluginHook {
                override fun before(call: PluginCall) {
                    call.receiver?.let { lastMoreSessionRef = java.lang.ref.WeakReference(it) }
                }
            })
        }

        val selection = context.hooks.hook(select, false, object : PluginHook {
            override fun before(call: PluginCall) {
                val id = call.arguments[0] as? Int ?: return
                if (id !in TIMER..ORDER) return
                val entries = if (id == ORDER) requestMenus.lastOrNull { it.first.get() === items.get(call.receiver) }?.second else null
                val anchor = call.arguments[1] as android.view.View
                call.returnResult(null)
                anchor.post {
                    if (!com.tcrrry.lyrics.plugin.PluginLifetime.alive) return@post
                    val activity = generateSequence(anchor.context) { (it as? android.content.ContextWrapper)?.baseContext?.takeUnless { base -> base === it } }
                        .filterIsInstance<android.app.Activity>().firstOrNull() ?: return@post
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    runCatching {
                        when (id) {
                            ORDER -> entries?.let { PlayerActionOrder.show(activity, it, onSaved = ::reopenMoreSheet) }
                            TIMER -> tools.showPlayerTimer(activity)
                            RADIO -> android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                if (com.tcrrry.lyrics.plugin.PluginLifetime.alive && !activity.isFinishing && !activity.isDestroyed) {
                                    tools.openAdvancedRadioQuickSheet(activity, null)
                                }
                            }, 120L)
                            SING -> com.tcrrry.lyrics.engine.ui.showSingMixerOverlay(activity, anchor)
                        }
                    }.onFailure { context.log("播放器菜单操作失败", it) }
                }
            }
        })
        registrations += selection

        fun createReorderHook(isBridge: Boolean) = object : PluginHook {
            override fun after(call: PluginCall) {
                if (call.throwable != null || actionsApplied.get() == true) return
                val rows = call.result as? List<*> ?: return
                if (rows.isEmpty() || !rows.all(row::isInstance)) return
                val sheetObj = if (isBridge) call.arguments[0] else call.receiver
                val fragmentObj = if (isBridge) call.arguments[1] else call.arguments[0]
                val mapObj = if (isBridge) call.arguments[3] else call.arguments[2]
                if (sheetObj == null || fragmentObj == null || mapObj == null) return
                actionsApplied.set(true)
                val result = ArrayList<Any?>(rows)
                fun add(id: Int, label: String, icon: Int) {
                    result.add(create.newInstance(id, label, icon, true, false, false))
                }
                if (tools.isSleepTimerSupported())
                    add(TIMER, "定时关闭", android.R.drawable.ic_lock_idle_alarm)
                if (tools.isAdvancedRadioSupported())
                    add(RADIO, "高级电台", android.R.drawable.ic_menu_compass)
                if (sing.isSupported() && sing.isModuleEnabled(context.application))
                    add(SING, "人声分离", android.R.drawable.ic_btn_speak_now)
                runCatching {
                    val model = read.invoke(sheetObj, "viewModel", fragmentObj)
                    val data = invokeHost.invoke(sheetObj, "dataSource", model, emptyArray<Any>())
                    val actions = read.invoke(sheetObj, "actions", data) as List<*>
                    val nativeCount = runCatching {
                        invokeHost.invoke(sheetObj, "count", data, emptyArray<Any>()) as Int
                    }.getOrNull()
                    val headerCount = if (nativeCount != null && (nativeCount - actions.size) in 0..1) {
                        nativeCount - actions.size
                    } else {
                        (rows.size - actions.size).coerceIn(0, 1)
                    }
                    val seen = mutableMapOf<String, Int>()
                    val entries = result.map { item ->
                        val index = position.invoke(item) as Int
                        val itemTitle = title.invoke(item) as? String ?: "前往专辑"
                        val key = when (index) {
                            TIMER -> "timer"
                            RADIO -> "radio"
                            SING -> "sing"
                            else -> if (album.invoke(item) == true) "album" else {
                                val action = actions.getOrNull(index - headerCount) as? Enum<*>
                                if (action != null) "host." + action.name else "title." + itemTitle
                            }
                        }
                        val occurrence = seen.getOrDefault(key, 0)
                        seen[key] = occurrence + 1
                        PlayerActionOrder.Entry("$key#$occurrence", itemTitle)
                    }
                    val savedOrder = PlayerActionOrder.readSavedOrder(context.application)
                    val indices = PlayerActionOrder.indices(entries, savedOrder)
                    val arranged = indices.mapTo(arrayListOf<Any?>()) { result[it] }
                    requestMenus.removeAll { it.first.get() == null || it.first.get() === mapObj }
                    if (requestMenus.size >= 8) requestMenus.removeFirst()
                    requestMenus.addLast(java.lang.ref.WeakReference(mapObj) to entries)
                    arranged.add(create.newInstance(ORDER, "自定义排序", android.R.drawable.ic_menu_sort_by_size, true, false, false))
                    call.returnResult(arranged)
                }.onFailure {
                    context.log("自定义排序加载失败", it)
                    if (result.size != rows.size) call.returnResult(result)
                }
            }
        }
        for (m in extractMethods) {
            registrations += context.hooks.hook(m, false, createReorderHook(m.name == "access\$extract"))
        }
    }

    @JvmStatic
    fun install(context: PluginContext): Boolean = synchronized(lock) {
        if (registrations.isNotEmpty()) return true
        val loader = context.javaClass.classLoader ?: return false
        val sheetClass = runCatching {
            loader.loadClass("dev.amenhancer.module.hook.StandaloneActionSheet")
        }.getOrNull() ?: return false

        val hook = object : PluginHook {
            override fun before(call: PluginCall) = enter()
            override fun after(call: PluginCall) = exit()
        }

        val targetNames = setOf("extract", "access\$extract", "attach", "access\$attach")
        var hooked = 0
        for (method in sheetClass.declaredMethods) {
            if (method.name in targetNames) {
                runCatching {
                    method.isAccessible = true
                    registrations += context.hooks.hook(method, false, hook)
                    hooked++
                }
            }
        }
        if (hooked > 0) {
            runCatching { keepVocalControl(context, loader) }
                .onFailure { context.log("人声控件显示适配不可用", it) }
            runCatching { installActions(context, sheetClass, loader) }
                .onFailure { context.log("独立播放器扩展菜单不可用", it) }
            context.onClose(::close)
        }
        hooked > 0
    }

    fun close() = synchronized(lock) {
        registrations.forEach { runCatching { it.close() } }
        registrations.clear()
        requestMenus.clear()
        lastMoreSessionRef = null
        sessionShowMoreMethod = null
        actionsApplied.remove()
        depth.remove()
    }
}
