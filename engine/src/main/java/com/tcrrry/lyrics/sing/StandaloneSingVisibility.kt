package com.tcrrry.lyrics.sing

import android.os.Bundle
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Proxy

/** AM++ 1.7.6 phone lyrics tools. Never change the sheet, overlay, or shared input gates. */
internal object StandaloneSingVisibility {
    private const val REMOTE = "com.apple.android.music.IS_REMOTE_PLAYBACK"
    private const val STATE = "com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_STATE"

    fun localFallback(hasExtras: Boolean, remote: Boolean, video: Boolean, state: Int?): Boolean =
        hasExtras && !remote && !video && (state == null || state == 0 || state == 1)

    fun allowMissingState(extras: Bundle?, video: Boolean): Boolean {
        if (extras == null || video) return false
        return runCatching {
            localFallback(true, extras.containsKey(REMOTE), video,
                if (extras.containsKey(STATE)) extras.getInt(STATE, -1) else null)
        }.getOrDefault(false)
    }

    // Use the exact State<Boolean> captured by the left button. The host decides when its
    // lyrics menu exists (detail, sheet, queue, visibility) and drives both anchors and alpha.
    @Volatile private var passiveGesture: Any? = null
    val bound: Boolean get() = passiveGesture != null
    fun passive(gesture: Any?): Boolean = gesture != null && gesture === passiveGesture

    // This object is exclusively for visual presentation. Never attach a toggle, a slider
    // command or an accessibility click to it even if an overlay is in its closing frame.
    fun disablePassiveInput(args: Array<Any?>): Boolean {
        if (args.size <= 5 || !passive(args[1])) return false
        args[5] = false
        return true
    }

    fun install(context: PluginContext, loader: ClassLoader, active: () -> Boolean): PluginRegistration {
        val root = "dev.amenhancer.player."
        val layer = loader.loadClass(root + "StandalonePlayerRootKt\$StandalonePlayerRoot\$19")
        val ctor = layer.declaredConstructors.single().apply { isAccessible = true }
        val types = ctor.parameterTypes
        check(types.size == 28)
        val names = listOf(
            "toolsVisible", "menuState", "moreOpen", "state", "actions", "locale", "hostResourceContext",
            "chrome", "dismissMore\$delegate", "titleOpen", "bars", "cutout", "tablet", "sing", "vocal",
            "toolsGlass", "expanded", "focused", "sheet", "translationMenu", "layout", "queueId", "ui",
            "singVisible\$delegate", "menuVisible\$delegate", "page\$delegate", "titleAnchor\$delegate",
            "dismissTitle\$delegate",
        )
        check(names.indices.all { layer.getDeclaredField("$" + names[it]).type == types[it] })
        check(types[13].name == root + "PlayerSingGesture" && types[23] == types[24])
        val getVocal = types[3].getMethod("getVocalAttenuation")
        check(getVocal.returnType == types[14])
        val getQueue = types[3].getMethod("getCurrentQueueId")
        val isVideo = types[3].getMethod("isVideo")
        val function = loader.loadClass("kotlin.jvm.functions.Function1")
        val gesture = types[13].getDeclaredConstructor(function).apply { isAccessible = true }
        val unit = loader.loadClass("kotlin.Unit").getField("INSTANCE").get(null)
        val inert = Proxy.newProxyInstance(loader, arrayOf(function)) { self, method, args ->
            when (method.name) {
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "PassiveSingLevel"
                else -> unit
            }
        }
        val passive = gesture.newInstance(inert)
        val hook = context.hooks.hook(ctor, false, object : PluginHook {
            override fun before(call: PluginCall) {
                val a = call.arguments
                // translationMenu is already filtered by AM++ for the current lyrics page.
                // Do not create a layer when the host has not mounted the left tool.
                if (a.size != 28 || a[0] != true || a[12] != false || a[19] == null ||
                    a[21] == null || a[24] == null || passiveGesture !== passive) return
                runCatching {
                    val state = a[3] ?: return
                    if (isVideo.invoke(state) != false || getQueue.invoke(state) != a[21]) return
                    val vocal = getVocal.invoke(state) ?: return
                    if ((a[13] == null) != (a[14] == null) || !active()) return

                    // Preserve the real native gesture whenever it exists. Otherwise supply
                    // the same native renderer with a stable, inert presentation object.
                    // No sheet status, focus, overlay type or source line participates here.
                    if (a[13] == null) {
                        a[13] = passive
                        a[14] = vocal
                    }
                    a[23] = a[24]
                }
            }
        })
        passiveGesture = passive
        return PluginRegistration {
            if (passiveGesture === passive) passiveGesture = null
            hook.close()
        }
    }
}
