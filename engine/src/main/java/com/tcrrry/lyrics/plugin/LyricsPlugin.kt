package com.tcrrry.lyrics.plugin

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.widget.LinearLayout
import dev.amenhancer.plugin.api.*
import com.tcrrry.lyrics.engine.config.*
import com.tcrrry.lyrics.engine.hook.*
import com.tcrrry.lyrics.engine.ui.*
import com.tcrrry.lyrics.engine.model.ModuleSettings

/** Independently loaded v1.5 lyric engine; all hooks go through SDK v1. */
class LyricsPlugin : AmppPlugin() {
    private lateinit var runtime: PluginContext
    private lateinit var configuration: EmbeddedConfigurationSession
    private val currentSong=CurrentSongIdentityCache()
    private val settingsViews=java.util.Collections.newSetFromMap(java.util.WeakHashMap<View,Boolean>())
    private val dialogs=java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.app.Dialog,Boolean>())
    private var standaloneLyrics: StandaloneLyricsViewBridge? = null
    private var standaloneMenu: StandaloneLyricsMenuBridge? = null
    private var standaloneOutput: dev.kifranei.ampp.media.StandaloneAudioOutputBridge? = null
    private var standaloneQualityDialog: com.tcrrry.audioenhancer.StandaloneAudioQualityDialogBridge? = null
    private var autoLyricsCache: AutoLyricsCache? = null
    override fun onLoad(context: PluginContext) {
        com.tcrrry.lyrics.sources.LyricsTraffic.reset()
        val host1629 = (context.hostVersionCode in setOf(1629L, 1631L) && context.hostVersionName == "7.1.0-beta") ||
            (context.hostVersionCode == 1635L && context.hostVersionName == "7.1.0")
        if(context.hostPackageName !in setOf("com.apple.android.music","com.tcrrry.ampplyrics.coexist") || !(host1629 || (context.hostVersionCode in setOf(1606L,1609L,1613L) && context.hostVersionName=="7.0.0-beta") || (context.hostVersionCode==1614L && context.hostVersionName=="7.0.0") || (context.hostVersionCode==1622L && context.hostVersionName=="7.0.1") || (context.hostVersionCode==1626L && context.hostVersionName=="7.0.3")))
            throw PluginUnsupportedException("歌词插件仅适配 Apple Music 7.0.0-beta / 1606、1609、1613，7.0.0 / 1614、7.0.1 / 1622、7.0.3 / 1626、7.1.0-beta / 1629、1631 和 7.1.0 / 1635")
        runtime=context;PluginLifetime.attach(context);PluginDiagnosticLog.attach(context)
        HostResourceRecovery.install(context)
        NativeLyricsHostContract.verify(context.hostClassLoader)
        context.claimResource("com.tcrrry.lyrics.settings",true)
        val storage=HostPrivateEmbeddedStorage(context.application)
        configuration=EmbeddedConfigurationSession(storage)
        val config=TargetConfigClient(configuration) { health ->
            val line = "${health.feature}: ${health.state} ${health.message}"
            context.log(line, null)
            PluginDiagnosticLog.record(line)
        }
        val build=TargetBuild(context.hostPackageName,context.hostVersionName,context.hostVersionCode)
        val resolver=IndexedTargetSymbolResolver(build,ApkTargetClassSource(context.application,context.hostClassLoader))
        val automatic=createAutoLyricsRuntime(context.application)
        autoLyricsCache = automatic.cache
        (automatic.executor as? java.util.concurrent.ExecutorService)?.let { service -> context.onClose { service.shutdownNow() } }
        fun requireActive(label: String,result: TargetCapabilityInstall) {
            if(result !is TargetCapabilityInstall.Active) {
                PluginDiagnosticLog.record("$label 安装失败: ${result.message}")
                throw PluginUnsupportedException("$label：${result.message}")
            }
            val line = "$label: ${result.message}"
            context.log(line, null)
            PluginDiagnosticLog.record(line)
        }
        val identityTarget = AppleMusicCurrentSongIdentityTarget(resolver, currentSong)
        requireActive("曲目信息", identityTarget.install())
        CurrentLyricsSourceStatus.currentSongProvider = { currentSong.current()?.details }
        CurrentLyricsSourceStatus.songChangeSubscriptionInstaller = { listener ->
            currentSong.addListener { cur -> listener(cur?.details) }
        }
        PlayerContinuity.install(context, currentSong, automatic)
        StandaloneActionSheetGuard.install(context)
        StandalonePlayerMarginBridge.install(context)
        NativeLyricsSourceMenu.install(context.hostClassLoader,{currentSong.current()?.details?.appleMusicId},::openSettings,build)
        val standalone = StandaloneLyricsViewBridge(currentSong, config).takeIf { it.install(context) }
        standaloneLyrics = standalone
        standaloneMenu = standalone?.let { bridge ->
            StandaloneLyricsMenuBridge(currentSong, bridge, ::openSettings).takeIf { it.install(context) }
        }
        standaloneOutput = dev.kifranei.ampp.media.StandaloneAudioOutputBridge().takeIf { it.install(context) }
        standaloneQualityDialog = com.tcrrry.audioenhancer.StandaloneAudioQualityDialogBridge().takeIf { it.install(context) }
        val lyricKt = PluginLyricKtBridge(currentSong, config).takeIf { it.install() }?.also {
            it.standaloneBridge = standalone
            it.reconcileSong = identityTarget::reconcile
            it.fragmentSongId = identityTarget::fragmentItemId
        }
        if (host1629 && lyricKt == null) throw PluginUnsupportedException("Apple Music ${context.hostVersionCode} 的 LyricKt 歌词桥未加载")
        requireActive(
            "歌词匹配",
            AppleMusicCustomLyricsTarget(
                context.application,
                config,
                resolver,
                currentSong,
                automatic,
                lyricKt,
                reconcileSong = identityTarget::reconcile,
                metadataType = identityTarget.metadataType,
                converterMethod = identityTarget.converterMethod,
            ).install(),
        )
        val glowForegroundField = when (context.hostVersionCode) {
            1622L -> "Y"
            1626L -> "X"
            1609L, 1613L, 1614L -> "X"
            else -> "U"
        }
        if (lyricKt == null) {
            requireActive("辉光",AppleMusicCjkKaraokeAnimationTarget(resolver,glowForegroundField,true,config::settings).install())
            requireActive("聚焦恢复",AppleMusicBidirectionalLyricBlurTarget(resolver).install())
        }
        // Preserve English word boundaries and the real source timing.
        val parser=context.hostClassLoader.loadClass("com.apple.android.music.ttml.javanative.TTMLParser\$TTMLParserNative")
        context.hooks.hook(parser.getDeclaredMethod("songInfoFromTTML",String::class.java),false,object:PluginHook {
            override fun before(call:PluginCall) { (call.arguments[0] as? String)?.let { call.arguments[0]=TtmlNormalizer.spaces(it) } }
        })
        PlaybackModeOptimization.attach(context)
        MoreToolsCoordinator.attach(context)
        com.tcrrry.lyrics.engine.metadata.MediaTitleTranslationHook.install(context)
        context.onClose { android.os.Handler(android.os.Looper.getMainLooper()).post { onStop() } }
    }
    override fun onStart() {
        runtime.log("Tcrrry Lyrics started; baseline v1.5",null)
        PluginDiagnosticLog.record("Tcrrry Lyrics started (${PluginDiagnosticLog.PLUGIN_VERSION})")
        PlaybackModeOptimization.start()
        MoreToolsCoordinator.start()
        ReleaseUpdates.start(runtime.application)
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE) }
            val app = runtime.application
            runCatching { configuration.settings() }
            runCatching {
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.lyricsReplacementEnabled(app)
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.highlightBrightness(app)
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.baseBrightness(app)
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.auxiliaryBrightness(app)
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.rubyPronunciation(app)
                com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(app)
            }
            runCatching { autoLyricsCache?.cachedIds() }
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            prewarmSettingsGlassContext(app)
        }, "tcrrry-startup-prewarm").apply { isDaemon = true }.start()
    }
    override fun onStop() {
        StandalonePlayerMarginBridge.close()
        StandaloneActionSheetGuard.close()
        autoLyricsCache = null
        standaloneQualityDialog?.close(); standaloneQualityDialog = null
        standaloneOutput?.close(); standaloneOutput = null
        standaloneMenu?.close(); standaloneMenu = null
        standaloneLyrics?.close(); standaloneLyrics = null
        ListenTogetherLyricsChatPane.close()
        ListenTogetherChatOverlay.close()
        com.tcrrry.lyrics.engine.metadata.MediaTitleTranslationHook.close()
        MoreToolsCoordinator.close()
        PlaybackModeOptimization.close()
        RubyPronunciationRows.close()
        dialogs.toList().forEach { it.dismiss() };dialogs.clear()
        settingsViews.toList().forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) };settingsViews.clear()
        PronunciationHeaderLayout.clearAll()
        NativeLyricsSourceMenu.cleanupPluginRows()
        CurrentLyricsSourceStatus.currentSongProvider = null
        CurrentLyricsSourceStatus.songChangeSubscriptionInstaller = null
    }
    private fun activity(context:Context):Activity {
        var value=context
        repeat(12) { if(value is Activity) return value as Activity;value=(value as? ContextWrapper)?.baseContext ?: throw IllegalArgumentException("需要 Activity 设置上下文") }
        error("设置上下文嵌套过深")
    }
    private fun render(activity:Activity, hostSurface:Int?=null):LinearLayout {
        val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        if(hostSurface!=null) SettingsSurfaceContext.mark(body,hostSurface)
        var renderedSong:com.tcrrry.lyrics.engine.CurrentSongDetails?=null
        var renderedColors:SettingsColors?=null
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        fun refresh() {
            if(activity.isFinishing || activity.isDestroyed || !PluginLifetime.alive) return
            SettingsSurfaceContext.from(body) {
                val song=currentSong.current()?.details
                val colors=SettingsUiTheme.colors(activity)
                // Source status has its own content-aware poll; preference changes need no home rebuild.
                if(renderedColors==colors && renderedSong==song) return@from
                body.removeAllViews()
                val prefs=configuration.settings()
                TcrrryLyricsSettingsUi.render(activity,body,song,::refresh,prefs,{next -> configuration.saveSettings(next)},configuration::settings)
                renderedSong=song
                renderedColors=colors
            }
        }
        val scheduleRefresh = Runnable { refresh() }
        val songSub = currentSong.addListener { _ -> handler.post(scheduleRefresh) }
        val appliedSub = CurrentLyricsSourceStatus.subscribeAppliedChanges { _ -> handler.post(scheduleRefresh) }
        body.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { handler.post(scheduleRefresh) }
            override fun onViewDetachedFromWindow(v: View) {
                handler.removeCallbacks(scheduleRefresh)
                songSub.close()
                appliedSub.close()
            }
        })
        refresh();settingsViews.add(body);return body
    }
    private fun openSettings(activity:Activity) {
        dialogs.removeAll { !it.isShowing }
        if (dialogs.isNotEmpty()) return
        val dialog=TcrrryLyricsSettingsUi.mainDialog(activity,render(activity))
        dialogs.add(dialog);dialog.setOnDismissListener { dialogs.remove(dialog) };dialog.show()
    }
    override fun createSettings(context:Context):PluginSettingsSession {
        val body=render(activity(context),SettingsSurfaceContext.background(context))
        val view=SettingsHostPage(context,body)
        settingsViews.add(view)
        return object:PluginSettingsSession {
            override fun getView()=view
            override fun close() { settingsViews.remove(body);settingsViews.remove(view);view.close() }
        }
    }
}
