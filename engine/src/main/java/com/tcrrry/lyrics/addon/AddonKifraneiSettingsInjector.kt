package com.tcrrry.lyrics.addon

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import dev.amenhancer.plugin.api.PluginContext
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.PluginMethodHook
import dev.kifranei.ampp.media.PluginScope
import kotlin.jvm.functions.Function1

/**
 * Adds the media-notification lyrics switch to the stock Kifranei settings dialog at runtime.
 *
 * The official 1.4.8 DEX is kept untouched. We listen for its settings dialog, find the
 * vertical card that owns the "Kifranei 媒体插件（移植）" heading, and append controls built
 * with the official UI helper methods so the row keeps the host's own glass styling.
 */
internal class AddonKifraneiSettingsInjector(
    private val context: PluginContext,
    private val enabled: () -> Boolean,
    private val onChanged: (Boolean) -> Unit,
    private val shareLinkEnabled: (() -> Boolean)? = null,
    private val onShareLinkChanged: ((Boolean) -> Unit)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = PluginScope()

    fun install() {
        try {
            val show = Dialog::class.java.getDeclaredMethod("show")
            check(MediaRuntime.hookMethod(show, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val dialog = param.thisObject as? Dialog ?: return
                    main.post { inject(dialog) }
                }
            }, scope))
            scope.activate()
        } catch (error: Throwable) {
            scope.close()
            throw error
        }
    }

    fun close() {
        scope.close()
    }

    private fun inject(dialog: Dialog) {
        if (!dialog.isShowing || !scope.isActive) return
        val decor = dialog.window?.decorView ?: return
        val activity = findActivity(dialog.context) ?: return
        val heading = findView(decor) { view ->
            view is TextView && view.text?.toString()?.contains("Kifranei 媒体插件") == true
        } as? TextView ?: return
        val card = findCard(heading) ?: return
        if (card.findViewWithTag<View>(TAG) != null) return
        if (shareLinkEnabled != null && card.findViewWithTag<View>(TAG_SHARE) != null) return
        if (runCatching { appendControls(activity, card) }.isFailure) return
    }

    private fun appendControls(activity: Activity, card: LinearLayout) {
        val loader = javaClass.classLoader!!
        val uiClass = loader.loadClass("com.tcrrry.lyrics.engine.ui.TcrrryLyricsSettingsUi")
        val ui = uiClass.getField("INSTANCE").get(null)
        fun declared(name: String, vararg types: Class<*>): java.lang.reflect.Method {
            val direct = runCatching { uiClass.getDeclaredMethod(name, *types) }.getOrNull()
            val mangled = if (direct == null) runCatching { uiClass.getDeclaredMethod(name + "\$engine", *types) }.getOrNull() else null
            return (direct ?: mangled ?: error("TcrrryLyricsSettingsUi.$name not found")).apply { isAccessible = true }
        }
        val titleMethod = declared("title", Activity::class.java, String::class.java, java.lang.Float.TYPE)
        val choiceMethod = uiClass.getMethod(
            "binaryChoice\$engine",
            Activity::class.java,
            String::class.java,
            java.lang.Boolean.TYPE,
            java.lang.Boolean.TYPE,
            Function1::class.java,
        )
        val labelMethod = declared(
            "label",
            Activity::class.java,
            String::class.java,
            java.lang.Float.TYPE,
            java.lang.Integer.TYPE,
        )
        val fullMarginMethod = declared("fullMargin", Activity::class.java, java.lang.Integer.TYPE)
        val themeClass = loader.loadClass("com.tcrrry.lyrics.engine.ui.SettingsUiTheme")
        val theme = themeClass.getField("INSTANCE").get(null)
        val colors = themeClass.getMethod("colors", Context::class.java).invoke(theme, activity)
        val secondary = colors.javaClass.getMethod("getSecondary").invoke(colors) as Int

        val header = titleMethod.invoke(ui, activity, "媒体通知歌词", 16f) as TextView
        header.tag = TAG
        card.addView(header, fullMarginMethod.invoke(ui, activity, 16) as LinearLayout.LayoutParams)

        val toggle = choiceMethod.invoke(
            ui,
            activity,
            "写入媒体通知标题",
            enabled(),
            true,
            object : Function1<Boolean, Unit> {
                override fun invoke(value: Boolean) {
                    onChanged(value)
                }
            },
        ) as TextView
        toggle.tag = TAG
        card.addView(toggle, fullMarginMethod.invoke(ui, activity, 10) as LinearLayout.LayoutParams)

        val note = labelMethod.invoke(
            ui,
            activity,
            "把当前歌词写进媒体通知标题，供蓝牙设备、车机与系统媒体中心显示",
            12f,
            secondary,
        ) as TextView
        note.tag = TAG
        card.addView(note, fullMarginMethod.invoke(ui, activity, 4) as LinearLayout.LayoutParams)

        val shareHeader = titleMethod.invoke(ui, activity, "分享与链接", 16f) as TextView
        shareHeader.tag = TAG_SHARE
        card.addView(shareHeader, fullMarginMethod.invoke(ui, activity, 18) as LinearLayout.LayoutParams)

        val shareToggle = choiceMethod.invoke(
            ui,
            activity,
            "微信 / QQ 发送链接卡片",
            shareLinkEnabled?.invoke() ?: true,
            true,
            object : Function1<Boolean, Unit> {
                override fun invoke(value: Boolean) {
                    onShareLinkChanged?.invoke(value)
                }
            },
        ) as TextView
        shareToggle.tag = TAG_SHARE
        card.addView(shareToggle, fullMarginMethod.invoke(ui, activity, 10) as LinearLayout.LayoutParams)

        val shareNote = labelMethod.invoke(
            ui,
            activity,
            "「分享」直接发 Apple Music 链接，微信/QQ 自动显示歌曲卡片，不弹生成进度条；「分享歌词」不受影响，始终发送歌词卡片图片",
            12f,
            secondary,
        ) as TextView
        shareNote.tag = TAG_SHARE
        card.addView(shareNote, fullMarginMethod.invoke(ui, activity, 4) as LinearLayout.LayoutParams)
    }

    private fun findActivity(context: Context): Activity? {
        var current: Context? = context
        repeat(16) {
            if (current is Activity) return current
            val base = (current as? ContextWrapper)?.baseContext ?: return null
            if (base === current) return null
            current = base
        }
        return null
    }

    private fun findView(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findView(root.getChildAt(i), predicate)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findCard(heading: TextView): LinearLayout? {
        var parent = heading.parent
        while (parent is ViewGroup) {
            if (parent is LinearLayout && parent.orientation == LinearLayout.VERTICAL && parent.childCount >= 3) {
                return parent
            }
            parent = parent.parent
        }
        return null
    }

    private companion object {
        const val TAG = "tcrrry_addon_media_notification_section"
        const val TAG_SHARE = "tcrrry_addon_share_section"
    }
}
