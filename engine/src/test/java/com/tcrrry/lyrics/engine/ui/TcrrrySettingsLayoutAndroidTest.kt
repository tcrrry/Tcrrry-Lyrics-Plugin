package com.tcrrry.lyrics.engine.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.tcrrry.lyrics.engine.CurrentSongDetails
import com.tcrrry.lyrics.engine.hook.CurrentLyricsSourceStatus
import com.tcrrry.lyrics.engine.model.ModuleSettings
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class TcrrrySettingsLayoutAndroidTest {
    @org.junit.Before fun attachPlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.attach() }
    @org.junit.After fun closePlugin() { com.tcrrry.lyrics.plugin.TestPluginContext.current.close() }

    private fun texts(view: View): List<TextView> = if (view is ViewGroup)
        (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else listOfNotNull(view as? TextView)
    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun page(activity: Activity): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        activity.pluginPreferences("lyrics_operation_guide", Context.MODE_PRIVATE).edit()
            .putBoolean("completed", true).commit()
        CurrentLyricsSourceStatus.recordNativeApplied(activity, 321)
        TcrrryLyricsSettingsUi.render(activity, this,
            CurrentSongDetails(321, "一首很长的歌曲名称用于验证卡片自适应布局", "歌手"),
            {}, ModuleSettings(), {})
    }
    private fun openMenu(page: View, heading: String) {
        val row = views(page).single { it.isClickable &&
            (it.contentDescription?.toString()?.startsWith("$heading，") == true ||
                it is TextView && it.text.toString() == heading) }
        assertTrue(row.performClick())
    }
    private fun homeSourceCard(home: View, activity: Activity, id: Long): View =
        views(home).single { it.isClickable && it.contentDescription == CurrentLyricsSourceStatus.description(activity, id) }

    @Test fun sourceOrderEditorOpensFromLyricsPreferencesWithoutPluginResources() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        openMenu(page(activity), "歌词偏好")
        openMenu(ShadowAlertDialog.getLatestAlertDialog().window!!.decorView, "自动匹配来源顺序")

        val editor = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
        val order = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.sourceOrder(activity)
        val labels = texts(editor).map { it.text.toString() }
        assertEquals(order, labels.filter { it in order })
        assertTrue("保存顺序" in labels)
        assertTrue("恢复默认" in labels)
    }

    @Test fun translationUsesInlineLiquidSegmentsAndNoManualSourceLanguage() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        activity.pluginPreferences("supplement_translation", Context.MODE_PRIVATE).edit()
            .putString("mode", "offline").putString("offline_source_language", "ko").commit()
        openMenu(page(activity), "翻译与注音")
        val root = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
        val group = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "补充翻译" }
        assertTrue(group.inlineGlass)
        assertEquals(listOf("关闭", "离线机翻", "自定义 API"), group.choices)
        assertFalse(texts(root).any { it.text.toString().startsWith("原语言：") })
        assertFalse(texts(root).any { it.text.toString().startsWith("打开离线翻译") })
        assertEquals(1,views(root).filterIsInstance<android.widget.EditText>().size)
        assertTrue(texts(root).any { it.text=="已下载语言包" })
        assertTrue(texts(root).any { it.text=="检测离线翻译" })
    }
    @Test fun simplifiedChineseUsesTheSharedLightweightToggleAndPersistsBothDirections() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        var refreshes = 0
        CurrentLyricsSourceStatus.installRefreshHandler { _, _ -> refreshes++; true }
        try {
            assertFalse(policy.simplifiedChinese(activity))
            openMenu(page(activity), "翻译与注音")
            val root = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
            val toggle = texts(root).single { it.contentDescription == "繁体转简体" }
            assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(toggle)?.kind)
            assertFalse(SettingsGlassMaterial.style(toggle)!!.accent)
            assertFalse(toggle.isSelected)
            val revision = policy.revision(activity)
            toggle.performClick()
            assertTrue(toggle.isSelected)
            assertTrue(SettingsGlassMaterial.style(toggle)!!.accent)
            assertTrue(policy.simplifiedChinese(activity))
            assertEquals(revision + 1, policy.revision(activity))
            toggle.performClick()
            assertFalse(policy.simplifiedChinese(activity))
            assertEquals(2, refreshes)
        } finally { CurrentLyricsSourceStatus.installRefreshHandler { _, _ -> false } }
    }

    @Test fun languageSearchFiltersAndSelectsWithoutResizingItsPopup() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        var selected = ""
        TcrrryLyricsSettingsUi.showLanguageSearch(activity, listOf("auto","en","ja","ko"), "auto") { selected=it }
        val dialog=ShadowAlertDialog.getLatestAlertDialog()
        val root=dialog.window!!.decorView
        val input=views(root).filterIsInstance<android.widget.EditText>().single()
        assertEquals(SettingsGlassKind.Field,SettingsGlassMaterial.style(input)?.kind)
        input.setText("Japanese")
        assertTrue(texts(root).any { it.text == "日语 · ja" })
        assertFalse(texts(root).any { it.text == "英语 · en" })
        input.setText("不存在的语言")
        assertTrue(texts(root).any { it.text == "未找到匹配语言" })
        assertEquals("",selected)
        input.setText("日语")
        texts(root).single { it.text == "日语 · ja" }.performClick()
        assertEquals("ja",selected); assertFalse(dialog.isShowing)
    }

    @Test fun updateReminderPreferencesAndPopupUseTheSharedGlassControls() {
        val activity=Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        openMenu(page(activity),"更多工具")
        val tools=ShadowAlertDialog.getLatestAlertDialog()
        val toolsTexts = texts(tools.window!!.decorView).map { it.text.toString() }
        val kifIdx = toolsTexts.indexOfFirst { it.startsWith("Kifranei 媒体插件（移植）") }
        val autoIdx = toolsTexts.indexOfFirst { it.startsWith("智能混音（自动过渡）") }
        val exportIdx = toolsTexts.indexOf("导出播放列表")
        assertTrue(kifIdx >= 0 && autoIdx > kifIdx && exportIdx > autoIdx)
        val selector=texts(tools.window!!.decorView).single { it.contentDescription == "新版本自动提醒" }
        assertTrue(selector.isSelected)
        assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(selector)?.kind)
        assertTrue(SettingsGlassMaterial.style(selector)!!.accent)
        selector.performClick()
        assertFalse(com.tcrrry.lyrics.plugin.ReleaseUpdates.automatic(activity))
        assertFalse(SettingsGlassMaterial.style(selector)!!.accent)
        selector.performClick()
        assertTrue(com.tcrrry.lyrics.plugin.ReleaseUpdates.automatic(activity))
        assertTrue(SettingsGlassMaterial.style(selector)!!.accent)
        tools.dismiss()
        var clicks=0
        val body=TcrrryLyricsSettingsUi.updateReminderBody(activity,"有新版本","当前版本",listOf("查看并下载更新" to { clicks++ },"稍后提醒" to { clicks++ }))
        val actions=texts(body).filter { it.isClickable }
        assertEquals(2,actions.size)
        assertTrue(actions.all { SettingsGlassMaterial.style(it)?.kind == SettingsGlassKind.Button })
        assertTrue(SettingsGlassMaterial.style(actions.first())!!.filled)
        actions.last().performClick(); assertEquals(1,clicks)
    }

    @Test fun pronunciationChoicesUseLightweightNativeButtonsAndPersistTheirOriginalKeys() {
        val activity=Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        activity.pluginPreferences("japanese_pronunciation",Context.MODE_PRIVATE).edit()
            .putBoolean("enabled",false).putBoolean("korean_enabled",false).putBoolean("cantonese_321",false).commit()
        openMenu(page(activity),"翻译与注音")
        val dialog=ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(1,views(dialog.window!!.decorView).filterIsInstance<SettingsSegmentedControl>().size)
        for ((heading,key) in listOf("日语注音" to "enabled","韩语注音" to "korean_enabled","当前歌曲粤语注音" to "cantonese_321")) {
            val button=texts(dialog.window!!.decorView).single { it.contentDescription == heading }
            assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(button)?.kind)
            button.performClick()
            assertTrue(activity.pluginPreferences("japanese_pronunciation",Context.MODE_PRIVATE).getBoolean(key,false))
            button.performClick()
            assertFalse(activity.pluginPreferences("japanese_pronunciation",Context.MODE_PRIVATE).getBoolean(key,true))
        }
        dialog.dismiss()
    }

    @Test fun settingsUseSoftScrollEdgesWithoutAScrollbarOrFooterDivider() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val body = page(activity)
        val dialog = TcrrryLyricsSettingsUi.mainDialog(activity, body)
        dialog.show()
        val scroll = body.parent as android.widget.ScrollView
        assertFalse(scroll.isVerticalScrollBarEnabled)
        assertTrue(scroll.isVerticalFadingEdgeEnabled)
        assertEquals((18 * activity.resources.displayMetrics.density).toInt(), scroll.verticalFadingEdgeLength)
        val footer = texts(dialog.window!!.decorView).single { it.text == "关闭" }.parent as ViewGroup
        assertEquals(1, footer.childCount)
        dialog.dismiss()
        activity.finish()
    }
    @Test fun cacheControlsLiveInACompactToolsSubmenuWithOneGbMaximum() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val body = page(activity)
        openMenu(body, "更多工具")
        val tools = ShadowAlertDialog.getLatestAlertDialog()
        openMenu(tools.window!!.decorView, "歌词缓存")
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val contents = dialog.window!!.decorView
        assertTrue(texts(contents).any { it.text == "缓存上限 · 64 MB" })
        assertTrue(texts(contents).any { it.text == "清理歌词缓存" })
        assertEquals(64, views(contents).filterIsInstance<android.widget.SeekBar>().single().max)
        dialog.dismiss(); tools.dismiss()
    }

    @Test fun compactHomeRoutesCurrentSourceToItsOwnPage() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val parent = page(activity)
        val home = texts(parent).map { it.text.toString() }
        for (heading in listOf("歌词偏好", "翻译与注音", "歌词效果", "操作说明"))
            assertTrue(home.contains(heading))
        assertTrue(home.any { it.contains("一首很长的歌曲名称") })
        assertFalse(home.any { it == "外观" || it.contains("双击寻找") || it == "恢复自动选源" })
        assertFalse(home.any { it.startsWith("当前来源") })
        assertFalse(home.any { it.contains("我的歌词源") })
        assertEquals(listOf("源", "译", "音"), texts(parent).map { it.text.toString() }.filter { it in setOf("源", "译", "音") })
        val sourceBadge = texts(parent).first { it.text == "源" }
        val transBadge = texts(parent).first { it.text == "译" }
        assertEquals(transBadge.currentTextColor, sourceBadge.currentTextColor)
        assertTrue(home.contains("›"))
        val source = homeSourceCard(parent, activity, 321L)
        assertTrue(source.isClickable)
        assertFalse(texts(parent).any { it.text == "逐字" })
        // Word-timed capability tag appears on home entry card when active lyrics are 逐字, and prefix 我的歌词源 is gone
        CurrentLyricsSourceStatus.rememberCandidate(
            activity,
            321L,
            "desktop-lyrics:QQ音乐",
            "<tt xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" itunes:timing=\"Word\"><body><div><p begin=\"1s\" end=\"2s\"><span begin=\"1s\" end=\"2s\">詞</span></p></div></body></tt>",
        )
        CurrentLyricsSourceStatus.recordApplied(activity, 321L, false)
        assertFalse(CurrentLyricsSourceStatus.description(activity, 321L).contains("我的歌词源"))
        val taggedPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            TcrrryLyricsSettingsUi.render(activity, this,
                CurrentSongDetails(321, "一首很长的歌曲名称用于验证卡片自适应布局", "歌手"),
                {}, ModuleSettings(), {})
        }
        assertTrue(texts(taggedPage).any { it.text == "逐字" })
        assertTrue(texts(taggedPage).any { it.text == "QQ音乐" })
        // Ordered translation & pronunciation tags put sourceOrder sources first and 机翻/离线注音 last
        val orderTestContext = activity
        val prevOrder = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.customSourceOrder(orderTestContext)
        val prevDoc = CurrentLyricsSourceStatus.activeDocumentProvider
        try {
            com.tcrrry.lyrics.engine.lyrics.LyricsPreference.updateSourceOrder(
                orderTestContext,
                listOf("酷狗音乐", com.tcrrry.lyrics.engine.hook.LyricsSourceMenuPolicy.AMPP, "网易云音乐", "QQ音乐"),
            )
            val mixedTtml = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins(
                translation = setOf("offline", "api", "QQ音乐", "酷狗音乐"),
                pronunciation = setOf("dictionary", "QQ音乐", "native", "酷狗音乐"),
            ).attach(
                """
                <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
                  <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                    <translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">t</text></translation></translations>
                    <transliterations><transliteration><text for="L1">p</text></transliteration></transliterations>
                  </iTunesMetadata></metadata></head>
                  <body><div><p begin="1s" end="2s" itunes:key="L1"><span begin="1s" end="2s">詞</span></p></div></body>
                </tt>
                """.trimIndent(),
            )
            CurrentLyricsSourceStatus.activeDocumentProvider = { id -> if (id == 321L) mixedTtml else null }
            val orderedSummary = TcrrryLyricsSettingsUi.resolveHomeSourceCardSummary(
                orderTestContext,
                321L,
                "酷狗音乐 · 逐字",
            )
            assertTrue(orderedSummary.isWordTimed)
            assertEquals(listOf("酷狗音乐", "QQ音乐", "API", "机翻"), orderedSummary.translations)
            assertEquals(listOf("酷狗音乐", "AM++ · 原生", "QQ音乐", "离线注音"), orderedSummary.pronunciations)

            val amppVariantsDoc = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins(
                translation = setOf("author", "ampp:amll-ttml-db"),
                pronunciation = setOf("ampp:lunabeat-ttml-hub", "custom"),
            ).attach(
                """
                <tt xmlns:itunes="http://music.apple.com/lyric-ttml-internal" itunes:timing="Word">
                  <head><metadata><iTunesMetadata xmlns="http://music.apple.com/lyric-ttml-internal">
                    <translations><translation type="subtitle" xml:lang="zh-Hans"><text for="L1">t</text></translation></translations>
                    <transliterations><transliteration><text for="L1">p</text></transliteration></transliterations>
                  </iTunesMetadata></metadata></head>
                  <body><div><p begin="1s" end="2s" itunes:key="L1"><span begin="1s" end="2s">詞</span></p></div></body>
                </tt>
                """.trimIndent(),
            )
            CurrentLyricsSourceStatus.activeDocumentProvider = { id -> if (id == 321L) amppVariantsDoc else null }
            val variantsSummary = TcrrryLyricsSettingsUi.resolveHomeSourceCardSummary(
                orderTestContext,
                321L,
                "AM++ · 原生 · 逐字",
            )
            assertEquals(listOf("AM++ · AMLL TTML 库", "AM++ · AM-Lyrics"), variantsSummary.translations)
            assertEquals(listOf("AM++ · Lunabeat", "AM++ · 自定义 TTML"), variantsSummary.pronunciations)
        } finally {
            CurrentLyricsSourceStatus.activeDocumentProvider = prevDoc
            if (prevOrder == null) com.tcrrry.lyrics.engine.lyrics.LyricsPreference.resetSourceOrder(orderTestContext)
            else com.tcrrry.lyrics.engine.lyrics.LyricsPreference.updateSourceOrder(orderTestContext, prevOrder)
        }
        CurrentLyricsSourceStatus.recordNativeApplied(activity, 321)
        assertTrue(source.performClick())
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val menu = texts(root).map { it.text.toString() }
        for (heading in listOf("自动选择", "来源顺序", "翻译与发音", "歌词偏移", "检测歌词源"))
            assertTrue("Missing $heading", menu.contains(heading))
        assertTrue(menu.indexOf("自动选择") < menu.indexOf("来源顺序"))
        assertTrue(menu.indexOf("歌词偏移") < menu.indexOf("翻译与发音"))
        assertTrue("Missing 刷新 or 刷新中", menu.contains("刷新") || menu.contains("刷新中"))
        for (removed in listOf("可用歌词源与歌词", "选择歌词源", "下一个来源", "同源下一版", "当前源最佳", "自动选择源", "匹配记录与预览", "重新装载译文和发音", "自动匹配", "自动匹配来源顺序", "翻译与发音调整", "检测译文和发音"))
            assertFalse("Unexpected removed item: $removed", menu.contains(removed))

        val tabControl = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "歌词源切换" }
        assertTrue(tabControl.inlineGlass)
        assertEquals(listOf("AM++", "网易云", "QQ", "酷狗"), tabControl.choices)
        tabControl.labels.single { it.text == "网易云" }.performClick()
        assertTrue(texts(root).any { it.text.toString().startsWith("网易云音乐 ·") })
        tabControl.labels.single { it.text == "QQ" }.performClick()
        assertTrue(texts(root).any { it.text.toString().startsWith("QQ音乐 ·") })
        tabControl.labels.single { it.text == "酷狗" }.performClick()
        assertTrue(texts(root).any { it.text.toString().startsWith("酷狗音乐 ·") })

        val checkSources = texts(root).single { it.text == "检测歌词源" }
        assertTrue(checkSources.isClickable)
        assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(checkSources)?.kind)
        dialog.dismiss()
        val width = (300 * activity.resources.displayMetrics.density).toInt()
        parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        parent.layout(0, 0, width, parent.measuredHeight)
        for (i in 1 until parent.childCount)
            assertTrue(parent.getChildAt(i - 1).bottom <= parent.getChildAt(i).top)
    }

    @Test fun sourceActionsRefreshTheSameDialogInsteadOfReturningToHome() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val sample = com.tcrrry.lyrics.sources.DirectLyricsRepository.Result(
            lyrics = "[00:01.000]Hello",
            source = "网易云音乐",
            recordId = "ne-sample-1",
            title = "Sample",
            artist = "Tester",
            score = 95,
        )
        com.tcrrry.lyrics.engine.hook.TcrrryLyricsHistory.remember(activity, 321L, sample)
        val home = page(activity)
        homeSourceCard(home, activity, 321L).performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()

        // Auto select starts active (red accent border) before manual pick, drops accent after manual pick, and resets back to auto
        val autoBefore = texts(dialog.window!!.decorView).single { it.text == "自动选择" }
        assertTrue(autoBefore.isSelected)
        assertTrue(SettingsGlassMaterial.style(autoBefore)?.accent == true)

        // Switching to 网易云 with an immediate refresh handler shows 切换中…, and notifyRefreshOutcome clears it
        var immediateRefreshes = 0
        CurrentLyricsSourceStatus.installImmediateRefreshHandler { id ->
            if (id == 321L) { immediateRefreshes++; true } else false
        }
        try {
            val tabControl = views(dialog.window!!.decorView).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "歌词源切换" }
            tabControl.labels.single { it.text == "网易云" }.performClick()
            val candidateTitle = texts(dialog.window!!.decorView).single { it.text == "Sample" }
            assertTrue((candidateTitle.parent.parent as View).performClick())
            assertEquals(1, immediateRefreshes)
            assertTrue("Must stay in source dialog", dialog.isShowing)
            assertSame(dialog, ShadowAlertDialog.getLatestAlertDialog())
            assertFalse(texts(dialog.window!!.decorView).any { it.text == "当前歌曲歌词源" })
            assertTrue(texts(dialog.window!!.decorView).any { it.text == "自动选择" })
            assertEquals("网易云音乐", CurrentLyricsSourceStatus.selectedSource(activity, 321))
            assertTrue(texts(dialog.window!!.decorView).any { it.text == "切换中…" })
            CurrentLyricsSourceStatus.notifyRefreshOutcome(321L, false)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(texts(dialog.window!!.decorView).any { it.text == "切换中…" })
            val autoAfterManual = texts(dialog.window!!.decorView).single { it.text == "自动选择" }
            assertFalse(autoAfterManual.isSelected)
            assertFalse(SettingsGlassMaterial.style(autoAfterManual)?.accent == true)
            assertTrue(autoAfterManual.performClick())
            assertNull(CurrentLyricsSourceStatus.selectedSource(activity, 321))
            val autoRestored = texts(dialog.window!!.decorView).single { it.text == "自动选择" }
            assertTrue(autoRestored.isSelected)
            assertTrue(SettingsGlassMaterial.style(autoRestored)?.accent == true)
        } finally {
            CurrentLyricsSourceStatus.installImmediateRefreshHandler(null)
        }

        // Clicking 来源顺序 opens order editor while keeping source dialog open
        val orderBtn = texts(dialog.window!!.decorView).single { it.text == "来源顺序" }
        assertTrue(orderBtn.isEnabled)
        assertTrue(orderBtn.performClick())
        val orderDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(texts(orderDialog.window!!.decorView).any { it.text == "自动匹配来源顺序" })
        orderDialog.dismiss()
        assertTrue(dialog.isShowing)
        dialog.dismiss()
        activity.finish()
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun sourceDetailsWrapTheFullDescriptionInsteadOfUsingAnotherMarquee() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val description = "Apple Music 原生 · 逐字歌词 · 网易云音乐译文 · 离线日语字词对应发音 · 补充注音信息"
        val row = TcrrryLyricsSettingsUi.sourceStatusLabel(activity, { description }, expanded = true)
        val width = (220 * activity.resources.displayMetrics.density).toInt()
        row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
        val text = texts(row).single()
        assertEquals(description, text.text.toString())
        assertNull(text.ellipsize)
        assertFalse(views(row).any { it is SmoothSourceTicker })
        assertTrue(text.layout.lineCount > 1)
        assertTrue(text.height <= row.height)
        assertTrue(row.width <= width)
        activity.finish()
    }

    @Test fun matchingDetailsKeepSelectableFullInformation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        TcrrryLyricsSettingsUi.showMatchingInformation(activity, 321)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val all = texts(dialog.window!!.decorView)
        assertTrue(all.any { it.text == "当前匹配信息" })
        assertTrue(all.any { it.isTextSelectable && it.text.toString().contains("321") })
        assertNull(dialog.listView)
        all.single { it.text == "关闭" }.performClick()
        assertFalse(dialog.isShowing)
    }

    @Test fun preferencesMoveToSecondLevelAndPreserveIndependentChoices() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        policy.update(activity, quality = true)
        policy.updateRubyPronunciation(activity, true)
        openMenu(page(activity), "歌词偏好")
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val labels = texts(dialog.window!!.decorView).map { it.text.toString() }
        for (heading in listOf("匹配优先级", "发音排版", "质量优先", "字词对应"))
            assertTrue(labels.contains(heading))
        val credits = texts(dialog.window!!.decorView).single { it.contentDescription == "隐藏开头署名" }
        assertFalse(credits.isSelected)
        credits.performClick()
        assertTrue(policy.hideOpeningCredits(activity))
        credits.performClick()
        assertFalse(policy.hideOpeningCredits(activity))
        val originalGroups = views(dialog.window!!.decorView).filterIsInstance<SettingsSegmentedControl>()
        texts(dialog.window!!.decorView).single { it.contentDescription == "发音排版：整行发音" }.performClick()
        assertSame(dialog, ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(policy.rubyPronunciation(activity))
        texts(dialog.window!!.decorView).single { it.contentDescription == "发音排版：字词对应" }.performClick()
        assertTrue(policy.rubyPronunciation(activity))
        val visible = texts(dialog.window!!.decorView).map { it.text.toString() }
        assertFalse(visible.contains("自动匹配歌词"))
        assertFalse(visible.contains("单曲循环歌词复位"))
        activity.pluginPreferences("tcrrry_lyrics_policy", Context.MODE_PRIVATE).edit()
            .putBoolean("force_repeat_reset", false).commit()
        assertTrue(policy.forceRepeatReset(activity))
        assertTrue(policy.rubyPronunciation(activity))
        assertTrue(policy.qualityFirst(activity))
        assertEquals(originalGroups, views(dialog.window!!.decorView).filterIsInstance<SettingsSegmentedControl>())
        dialog.dismiss()
    }

    @Test fun guideHasMenuIllustrationAndThreeGesturePagesAndFirstRunRequiresCompletion() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        TcrrryLyricsSettingsUi.showOperationGuide(activity, required = true)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        dialog.onBackPressed()
        assertTrue(dialog.isShowing)
        val prefs = activity.pluginPreferences("lyrics_operation_guide", Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean("completed", false))
        val root = dialog.window!!.decorView
        val flipper = views(root).filterIsInstance<android.widget.ViewFlipper>().single()
        assertEquals(0, flipper.displayedChild)
        assertEquals(4, flipper.childCount)
        assertTrue(flipper.measureAllChildren)
        val illustration = views(flipper.getChildAt(0)).filterIsInstance<GuideSourceMenuIllustration>().single()
        assertTrue(illustration.imageAvailable)
        illustration.measure(View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(210, View.MeasureSpec.EXACTLY))
        illustration.layout(0,0,240,210)
        assertTrue(illustration.sourceHighlight.left >= 0)
        assertTrue(illustration.sourceHighlight.right <= illustration.width)
        assertTrue(illustration.sourceHighlight.top > illustration.height / 2)
        assertTrue(illustration.sourceHighlight.bottom < illustration.height)
        texts(root).single { it.text == "下一页" }.performClick()
        assertEquals(1, flipper.displayedChild)
        assertNotNull(flipper.inAnimation)
        assertNotNull(flipper.outAnimation)
        assertEquals(240L, flipper.inAnimation.duration)
        texts(root).single { it.text == "上一页" }.performClick()
        assertEquals(0, flipper.displayedChild)
        texts(root).single { it.text == "下一页" }.performClick()
        texts(root).single { it.text == "下一页" }.performClick()
        assertEquals(2, flipper.displayedChild)
        texts(root).single { it.text == "下一页" }.performClick()
        assertEquals(3, flipper.displayedChild)
        texts(root).single { it.text == "开始使用" }.performClick()
        assertTrue(prefs.getBoolean("completed", false))
        assertFalse(dialog.isShowing)
    }

    @Test
    @Config(qualifiers = "w420dp-h900dp")
    fun nestedPopupsShareTheNarrowWidthWhileTheMainPageKeepsItsOriginalWidth() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val prevDocProvider = CurrentLyricsSourceStatus.activeDocumentProvider
        val baseTtml = """
            <tt xmlns:itunes="urn:itunes" itunes:timing="Word">
              <body><div><p begin="1s" end="3s" itunes:key="L1">君の声</p></div></body>
            </tt>
        """.trimIndent()
        val sampleDoc = com.tcrrry.lyrics.engine.hook.TtmlAuxiliaryOrigins(
            translation = setOf(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.QQ),
            pronunciation = setOf("native"),
        ).attach(
            com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.attachPronunciation(
                com.tcrrry.lyrics.engine.hook.TtmlSubtitleTrack.attach(baseTtml, mapOf(0 to "QQ译文"))!!,
                mapOf(0 to "kimi no koe"),
            )!!,
        )
        CurrentLyricsSourceStatus.activeDocumentProvider = { songId -> if (songId == 321L) sampleDoc else null }
        try {
            val parent = page(activity)
            homeSourceCard(parent, activity, 321L).performClick()
            val sourceDialog = ShadowAlertDialog.getLatestAlertDialog()
            assertFalse(texts(sourceDialog.window!!.decorView).any { it.text == "当前歌曲歌词源" })
            val songHeader = texts(sourceDialog.window!!.decorView).single { it.text.toString().contains("一首很长的歌曲名称") }
            assertFalse(texts(sourceDialog.window!!.decorView).single { it.text == "重置偏移" }.isEnabled)
            val sourcePanel = songHeader.parent.parent.parent.parent as View
            openMenu(sourceDialog.window!!.decorView, "翻译与发音")
            val picker = ShadowAlertDialog.getLatestAlertDialog()
            val pickerTitle = texts(picker.window!!.decorView).single { it.text == "翻译与发音" }
            val pickerPanel = pickerTitle.parent.parent.parent as View
            assertEquals(sourcePanel.layoutParams.width, pickerPanel.layoutParams.width)
            val density = activity.resources.displayMetrics.density
            assertTrue(sourcePanel.layoutParams.width < activity.resources.displayMetrics.widthPixels - (48 * density).toInt())
            assertTrue(sourceDialog.isShowing)
            val adjustRoot = picker.window!!.decorView
            val adjustLabels = texts(adjustRoot).map { it.text.toString() }
            for (expected in listOf("译文", "发音", "重新装载", "关闭")) {
                assertTrue("Missing $expected in 翻译与发音", expected in adjustLabels)
            }
            assertTrue(adjustLabels.any { it.contains("自动 · QQ音乐") })
            assertTrue(adjustLabels.any { it.contains("自动 · AM++") })
            assertTrue(adjustLabels.any { it.contains("正常 1/1") })
            assertTrue(adjustLabels.count { it == "›" } >= 2)
            assertTrue(adjustLabels.indexOf("译文") < adjustLabels.indexOf("发音"))
            assertTrue(adjustLabels.indexOf("发音") < adjustLabels.indexOf("自动用其他源补齐"))
            assertFalse("Main adjust dialog should not embed API card directly", "API 整首翻译" in adjustLabels)

            // Check translation picker: top 自动选择 toggle + 6 cards starting with AM++ (no 自动 card) + 本次使用 on QQ音乐
            val transCardTitle = texts(adjustRoot).single { it.text == "译文" }
            val transCard = transCardTitle.parent.parent as View
            assertTrue(transCard.isClickable)
            assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(transCard)?.kind)
            assertTrue(transCard.performClick())
            val transPicker = ShadowAlertDialog.getLatestAlertDialog()
            val transRoot = transPicker.window!!.decorView
            val transTexts = texts(transRoot).map { it.text.toString() }
            assertTrue("选择译文来源" in transTexts)
            val expectedTransOrder = listOf("AM++", "QQ音乐", "网易云音乐", "酷狗音乐", "API", "机翻")
            assertEquals(expectedTransOrder, transTexts.filter { it in expectedTransOrder })
            assertFalse("Picker cards must not include 自动", "自动" in transTexts)
            assertFalse("Picker cards must not include 自带", "自带" in transTexts)
            assertFalse("Contradictory copy must be removed", transTexts.any { it.contains("不跨源也不机翻") })
            val autoTransBtn = texts(transRoot).single { it.contentDescription == "自动选择" }
            assertTrue(autoTransBtn.isSelected)
            assertTrue("◉" in transTexts)
            assertTrue("本次使用" in transTexts)
            assertFalse("Unconfigured API must not claim 就绪", "就绪" in transTexts)
            assertTrue("已加载 1 句" in transTexts)
            assertTrue("未填密钥" in transTexts)

            // Clicking API enters API detail dialog
            val apiRowTitle = texts(transRoot).single { it.text == "API" }
            val apiRowCard = apiRowTitle.parent.parent as View
            assertTrue(apiRowCard.performClick())
            val apiDetailDialog = ShadowAlertDialog.getLatestAlertDialog()
            val apiDetailTexts = texts(apiDetailDialog.window!!.decorView).map { it.text.toString() }
            assertTrue("API 整首翻译" in apiDetailTexts)
            assertTrue("API 服务配置" in apiDetailTexts)
            assertTrue("本曲生成与保存" in apiDetailTexts)
            apiDetailDialog.dismiss()

            // Clicking 网易云音乐 opens platform detail dialog with offset & 强制使用 toggle; 使用此来源 applies and saves manual memory
            val neRowTitle = texts(transRoot).single { it.text == "网易云音乐" }
            assertTrue((neRowTitle.parent.parent as View).performClick())
            val neDetailDialog = ShadowAlertDialog.getLatestAlertDialog()
            val neDetailTexts = texts(neDetailDialog.window!!.decorView).map { it.text.toString() }
            assertTrue("网易云音乐 译文详情" in neDetailTexts)
            assertTrue("对齐校正与强制使用" in neDetailTexts)
            assertTrue("使用此来源" in neDetailTexts)
            val forceToggle = texts(neDetailDialog.window!!.decorView).single { it.contentDescription == "强制使用" }
            assertFalse(forceToggle.isSelected)
            forceToggle.performClick()
            assertTrue(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.platformOverride(activity, 321L, "网易云音乐").forceAlign)
            texts(neDetailDialog.window!!.decorView).single { it.text == "使用此来源" }.performClick()
            assertFalse(neDetailDialog.isShowing)
            assertEquals("网易云音乐", com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, 321L))
            val autoBtn2 = texts(transRoot).single { it.contentDescription == "自动选择" }
            assertFalse(autoBtn2.isSelected)
            autoBtn2.performClick() // Back to Auto ON
            assertNull(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, 321L))
            texts(transRoot).single { it.contentDescription == "自动选择" }.performClick() // Auto OFF restores 网易云音乐
            assertEquals("网易云音乐", com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.translationSource(activity, 321L))
            transPicker.dismiss()

            // Check pronunciation picker: top 自动选择 toggle + 5 choices starting with AM++ and NO API
            val pronCardTitle = texts(adjustRoot).single { it.text == "发音" }
            val pronCard = pronCardTitle.parent.parent as View
            assertTrue(pronCard.performClick())
            val pronPicker = ShadowAlertDialog.getLatestAlertDialog()
            val pronTexts = texts(pronPicker.window!!.decorView).map { it.text.toString() }
            assertTrue("选择发音来源" in pronTexts)
            val expectedPronOrder = listOf("AM++", "QQ音乐", "网易云音乐", "酷狗音乐", "机翻")
            assertEquals(expectedPronOrder, pronTexts.filter { it in expectedPronOrder })
            assertFalse("Pronunciation picker must not contain API", "API" in pronTexts)
            assertTrue("本次使用" in pronTexts)
            pronPicker.dismiss()

            texts(adjustRoot).single { it.text == "关闭" }.performClick()
            assertFalse(picker.isShowing)
            assertTrue(sourceDialog.isShowing)
            sourceDialog.dismiss()
            for (heading in listOf("歌词偏好", "翻译与注音", "歌词效果", "更多工具", "操作说明")) {
                openMenu(parent, heading)
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                if (heading == "翻译与注音") {
                    val langLabels = texts(dialog.window!!.decorView).map { it.text.toString() }
                    assertFalse(langLabels.contains("检测歌词源"))
                    assertFalse(langLabels.contains("检测译文和发音"))
                    assertFalse(langLabels.contains("重新装载译文和发音"))
                }
                val title = texts(dialog.window!!.decorView).single {
                    it.text == if (heading == "歌词效果") "歌词辉光增强" else heading
                }
                val panel = title.parent.parent.parent as View
                assertEquals("Width of $heading", pickerPanel.layoutParams.width, panel.layoutParams.width)
                dialog.dismiss()
            }
            val main = TcrrryLyricsSettingsUi.mainDialog(activity, parent)
            main.show()
            val mainPanel = parent.parent.parent as View
            assertEquals(activity.resources.displayMetrics.widthPixels - (48 * density).toInt(), mainPanel.layoutParams.width)
            assertTrue(mainPanel.layoutParams.width > pickerPanel.layoutParams.width)
            main.dismiss()
        } finally {
            CurrentLyricsSourceStatus.activeDocumentProvider = prevDocProvider
        }
    }

    private fun assertMeasuredPopupIsNarrowerThanMain(activity: Activity) {
        val body = page(activity)
        val main = TcrrryLyricsSettingsUi.mainDialog(activity, body)
        main.show()
        fun measure(dialog: android.app.AlertDialog) {
            val root = dialog.window!!.decorView
            val metrics = activity.resources.displayMetrics
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        measure(main)
        val mainPanel = body.parent.parent as View
        val density = activity.resources.displayMetrics.density
        assertEquals(minOf(activity.resources.displayMetrics.widthPixels - (48 * density).toInt(),
            (520 * density).toInt()), mainPanel.width)
        for (heading in listOf("歌词偏好", "翻译与注音", "歌词效果", "更多工具", "操作说明")) {
            openMenu(body, heading)
            val popup = ShadowAlertDialog.getLatestAlertDialog()
            measure(popup)
            val title = texts(popup.window!!.decorView).single {
                it.text == if (heading == "歌词效果") "歌词辉光增强" else heading
            }
            val panel = title.parent.parent.parent as View
            assertTrue("$heading must be narrower than main", panel.width < mainPanel.width)
            assertTrue("$heading must leave visible side margins", panel.width <= mainPanel.width - (24 * density).toInt())
            popup.dismiss()
        }
        main.dismiss()
    }

    @Test @Config(qualifiers = "w320dp-h800dp")
    fun narrowPhoneStillKeepsMainAndPopupWidthsDistinct() {
        assertMeasuredPopupIsNarrowerThanMain(Robolectric.buildActivity(Activity::class.java).setup().visible().get())
    }

    @Test @Config(qualifiers = "w420dp-h900dp")
    fun phoneMainAndPopupWidthsRemainDistinctAfterLayout() {
        assertMeasuredPopupIsNarrowerThanMain(Robolectric.buildActivity(Activity::class.java).setup().visible().get())
    }

    @Test @Config(qualifiers = "w720dp-h1024dp")
    fun tabletMainAndPopupWidthsRemainDistinctAfterLayout() {
        assertMeasuredPopupIsNarrowerThanMain(Robolectric.buildActivity(Activity::class.java).setup().visible().get())
    }

    @Test
    @Config(qualifiers = "w420dp-h900dp")
    fun translationModesKeepTheSamePanelBoundsAndScrollLongContent() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        openMenu(page(activity), "翻译与注音")
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val title = texts(root).single { it.text == "翻译与注音" }
        val panel = title.parent.parent.parent as View
        val metrics = activity.resources.displayMetrics
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        layout()
        val bounds = android.graphics.Rect(panel.left, panel.top, panel.right, panel.bottom)
        val originalSelector = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "补充翻译" }
        for (mode in listOf("离线机翻", "自定义 API", "关闭", "自定义 API", "离线机翻")) {
            originalSelector.labels.single { it.text == mode }.performClick()
            layout()
            assertEquals(mode, bounds, android.graphics.Rect(panel.left, panel.top, panel.right, panel.bottom))
            assertSame(originalSelector, views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "补充翻译" })
        }
        texts(root).single { it.text == "自定义 API" }.performClick()
        layout()
        val scroll = views(root).filterIsInstance<android.widget.ScrollView>().single()
        assertTrue(scroll.getChildAt(0).height > scroll.height)
        scroll.fullScroll(View.FOCUS_DOWN)
        assertTrue(scroll.scrollY > 0)
        dialog.dismiss()
    }

    @Test fun apiProfilePromptsValidateNamesAndCancelWithoutChangingProfiles() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        openMenu(page(activity), "翻译与注音")
        val languageDialog = ShadowAlertDialog.getLatestAlertDialog()
        texts(languageDialog.window!!.decorView).single { it.text == "自定义 API" }.performClick()
        val policy = com.tcrrry.lyrics.sources.TranslationApiProfiles
        val count = policy.all(activity).size
        fun addPrompt() {
            texts(languageDialog.window!!.decorView).single { it.text.toString().endsWith("⌄") }.performClick()
            val picker = ShadowAlertDialog.getLatestAlertDialog()
            texts(picker.window!!.decorView).single { it.text == "＋ 添加自定义 API" }.performClick()
        }
        addPrompt()
        val canceled = ShadowAlertDialog.getLatestAlertDialog()
        assertFalse(texts(canceled.window!!.decorView).single { it.text == "保存" }.isEnabled)
        texts(canceled.window!!.decorView).single { it.text == "取消" }.performClick()
        assertEquals(count, policy.all(activity).size)
        assertTrue(languageDialog.isShowing)
        addPrompt()
        val saved = ShadowAlertDialog.getLatestAlertDialog()
        views(saved.window!!.decorView).filterIsInstance<android.widget.EditText>().single().setText("  我的服务  ")
        texts(saved.window!!.decorView).single { it.text == "保存" }.performClick()
        assertFalse(saved.isShowing)
        assertTrue(policy.all(activity).any { it.label == "我的服务" })
        texts(languageDialog.window!!.decorView).single { it.text == "管理当前 API 配置" }.performClick()
        val management = ShadowAlertDialog.getLatestAlertDialog()
        texts(management.window!!.decorView).single { it.text == "删除此服务及其密钥" }.performClick()
        val confirmation = ShadowAlertDialog.getLatestAlertDialog()
        texts(confirmation.window!!.decorView).single { it.text == "取消" }.performClick()
        assertTrue(policy.all(activity).any { it.label == "我的服务" })
        languageDialog.dismiss()
    }

    @Test fun mainCloseButtonBackAndScrimAllWaitForTheExitAnimation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val clock = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        for (path in listOf("button", "back", "scrim")) {
            val body = page(activity)
            val dialog = TcrrryLyricsSettingsUi.mainDialog(activity, body)
            var dismissals = 0
            dialog.setOnDismissListener { dismissals++ }
            dialog.show()
            val root = dialog.window!!.decorView
            val metrics = activity.resources.displayMetrics
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
            val panel = body.parent.parent as View
            panel.viewTreeObserver.dispatchOnPreDraw()
            panel.viewTreeObserver.dispatchOnPreDraw()
            clock.idleFor(java.time.Duration.ofSeconds(1))
            assertEquals(1f, panel.alpha, .001f)
            when (path) {
                "button" -> texts(root).single { it.text == "关闭" }.performClick()
                "back" -> @Suppress("DEPRECATION") dialog.onBackPressed()
                "scrim" -> (panel.parent as ViewGroup).getChildAt(0).performClick()
            }
            assertTrue("Exit must animate: $path", dialog.isShowing)
            dialog.dismiss()
            clock.idleFor(java.time.Duration.ofSeconds(1))
            assertFalse("Exit must finish: $path", dialog.isShowing)
            assertEquals(1, dismissals)
            assertEquals(0f, panel.alpha, .001f)
        }
    }

    @Test fun mainCardAndCommandsUseGlassWhileBinaryButtonsStayNative() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val body = page(activity)
        val song = texts(body).single { it.text.toString().startsWith("一首很长的歌曲") }
        assertEquals(SettingsGlassKind.Card, SettingsGlassMaterial.style(song.parent as View)?.kind)
        fun checkCommands(root: View) {
            val commands = views(root).filter { view -> view.isClickable &&
                (view is LinearLayout || view is TextView && !view.isTextSelectable) }
            assertTrue(commands.isNotEmpty())
            commands.forEach { view ->
                val style = SettingsGlassMaterial.style(view)
                assertNotNull("Missing material: ${(view as? TextView)?.text ?: view.contentDescription}", style)
                assertEquals(if (view is android.widget.EditText) SettingsGlassKind.Field else SettingsGlassKind.Button,
                    style!!.kind)
                if (view.contentDescription in setOf("繁体转简体", "隐藏开头署名", "日语注音", "韩语注音", "当前歌曲粤语注音", "新版本自动提醒", "优化单曲循环覆盖问题", "短单元平滑", "强化睡眠定时", "自定义歌单封面修复", "Kifranei 媒体插件（移植）")) {
                    assertEquals(view.isSelected, style.accent)
                }
            }
        }
        val main = TcrrryLyricsSettingsUi.mainDialog(activity, body)
        main.show()
        checkCommands(main.window!!.decorView)
        for (heading in listOf("歌词偏好", "翻译与注音", "歌词效果", "更多工具", "操作说明")) {
            openMenu(body, heading)
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            if (heading == "翻译与注音") texts(dialog.window!!.decorView).single { it.text == "自定义 API" }.performClick()
            checkCommands(dialog.window!!.decorView)
            dialog.dismiss()
        }
        main.dismiss()
    }

    @Test
    @Config(qualifiers = "w320dp-h800dp")
    fun narrowScreenAndLargeFontsDoNotClipTranslationModeButtons() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val configuration = android.content.res.Configuration(activity.resources.configuration).apply { fontScale = 1.7f }
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(configuration, activity.resources.displayMetrics)
        openMenu(page(activity), "翻译与注音")
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val metrics = activity.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        for (caption in listOf("关闭", "离线机翻", "自定义 API")) {
            val button = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "补充翻译" }
                .labels.single { it.text == caption }
            val layout = requireNotNull(button.layout)
            assertTrue("Clipped height: $caption", button.height >= layout.height + button.compoundPaddingTop + button.compoundPaddingBottom)
            for (line in 0 until layout.lineCount) assertTrue("Clipped width: $caption",
                layout.getLineWidth(line) <= button.width - button.compoundPaddingLeft - button.compoundPaddingRight + 1)
        }
        dialog.dismiss()
    }

    @Test fun customSleepTimerDialogUsesHorizontalDialWithoutEditText() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        TcrrryLyricsSettingsUi.showCustomSleepTimerDialog(activity, 35, 0L) {}
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val dials = views(root).filterIsInstance<HorizontalMinuteDialView>()
        assertEquals(1, dials.size)
        assertEquals(35, dials.single().getMinutes())
        assertEquals(0, views(root).filterIsInstance<android.widget.EditText>().size)
        assertEquals(1, texts(root).count { it.text.toString() == "35 分钟" })
        dialog.dismiss()
    }

    @Test fun playlistExportSubmenuShowsLocationOverwriteAndPinnedFooter() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        TcrrryLyricsSettingsUi.showPlaylistExportSettings(activity)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val labels = texts(root).map { it.text.toString() }
        val overwriteBtn = texts(root).single { it.contentDescription == "覆盖同名旧文件" }
        assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(overwriteBtn)?.kind)
        val formatControl = views(root).filterIsInstance<SettingsSegmentedControl>()
            .single { it.heading == "导出格式（同步原生菜单）" }
        assertTrue(formatControl.inlineGlass)
        assertEquals("覆盖同名旧文件", overwriteBtn.text.toString())
        assertTrue(labels.contains("覆盖同名旧文件"))
        assertTrue(labels.contains("导出位置"))
        assertTrue(labels.any { it.contains("Download/TcrrryPlaylists（默认）") })
        assertTrue(labels.contains("导出选中"))
        assertTrue(labels.contains("复制文本"))
        dialog.dismiss()
    }

    @Test fun lyricsReplacementToggleInSourceDialogPersistsAndGatesControls() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        assertTrue(policy.lyricsReplacementEnabled(activity))
        val home = page(activity)
        assertTrue(homeSourceCard(home, activity, 321L).performClick())

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val allTexts = texts(root)
        val diagBtnIdx = allTexts.indexOfFirst { it.text == "检测歌词源" }
        val toggle = allTexts.single { it.contentDescription == "插件歌词源修改" }
        val toggleIdx = allTexts.indexOf(toggle)
        assertTrue(diagBtnIdx >= 0 && toggleIdx > diagBtnIdx)
        val toggleCard = toggle.parent as View
        assertEquals(SettingsGlassKind.Card, SettingsGlassMaterial.style(toggleCard)?.kind)
        assertTrue(SettingsGlassMaterial.style(toggleCard)!!.accent)
        assertTrue(toggle.isSelected)
        assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(toggle)?.kind)
        assertTrue(SettingsGlassMaterial.style(toggle)!!.accent)

        toggle.performClick()
        assertFalse(policy.lyricsReplacementEnabled(activity))
        assertTrue(CurrentLyricsSourceStatus.description(activity, 321).contains("AM++"))
        assertTrue(dialog.isShowing)
        assertFalse(texts(dialog.window!!.decorView).single { it.text == "来源顺序" }.isEnabled)
        assertTrue(views(dialog.window!!.decorView).single {
            it.isClickable && it.contentDescription?.toString()?.startsWith("翻译与发音，") == true
        }.isEnabled)

        val toggleOff = texts(dialog.window!!.decorView).single { it.contentDescription == "插件歌词源修改" }
        val toggleOffCard = toggleOff.parent as View
        assertEquals(SettingsGlassKind.Card, SettingsGlassMaterial.style(toggleOffCard)?.kind)
        assertFalse(SettingsGlassMaterial.style(toggleOffCard)!!.accent)
        assertFalse(toggleOff.isSelected)
        assertFalse(SettingsGlassMaterial.style(toggleOff)!!.accent)
        toggleOff.performClick()
        assertTrue(policy.lyricsReplacementEnabled(activity))
        assertTrue(texts(dialog.window!!.decorView).single { it.text == "来源顺序" }.isEnabled)
        openMenu(dialog.window!!.decorView, "翻译与发音")
        val auxDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(texts(auxDialog.window!!.decorView).any { it.text == "翻译与发音" })
        auxDialog.dismiss()
        dialog.dismiss()

        val noSongHome = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            TcrrryLyricsSettingsUi.render(activity, this, null, {}, ModuleSettings(), {})
        }
        assertTrue(homeSourceCard(noSongHome, activity, 0L).performClick())
        val noSongDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(texts(noSongDialog.window!!.decorView).single { it.contentDescription == "插件歌词源修改" }.isEnabled)
        noSongDialog.dismiss()
        activity.finish()
    }

    @Test fun playbackSpeedSubmenuOpensFromMoreToolsAndPersistsPreferences() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        openMenu(page(activity), "更多工具")
        val tools = ShadowAlertDialog.getLatestAlertDialog()
        val speedRow = views(tools.window!!.decorView).single {
            it.isClickable && it.contentDescription?.toString()?.startsWith("长按倍速播放，") == true
        }
        assertTrue(speedRow.performClick())

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val master = texts(root).single { it.contentDescription == "启用长按倍速播放" }
        assertFalse(master.isSelected)
        assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(master)?.kind)

        master.performClick()
        assertTrue(com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.config(activity).enabled)
        assertTrue(texts(dialog.window!!.decorView).single { it.contentDescription == "启用长按倍速播放" }.isSelected)

        val seg = views(dialog.window!!.decorView).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "触发方式" }
        assertTrue(seg.inlineGlass)
        assertEquals(listOf("松手恢复", "长按锁定"), seg.choices)

        texts(dialog.window!!.decorView).single { it.text == "2.5x" }.performClick()
        texts(dialog.window!!.decorView).single { it.text == "0.75x" }.performClick()
        val cfg = com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.config(activity)
        assertEquals(2.5f, cfg.fastSpeed, 0.001f)
        assertEquals(0.75f, cfg.slowSpeed, 0.001f)

        val pitchToggle = texts(dialog.window!!.decorView).single { it.contentDescription == "变速保持原调" }
        assertTrue(pitchToggle.isSelected)
        pitchToggle.performClick()
        assertFalse(com.tcrrry.lyrics.plugin.LongPressPlaybackSpeed.config(activity).keepPitch)

        dialog.dismiss()
        tools.dismiss()
        activity.finish()
    }

    @Test fun diagnosticLogEntryOpensFromMoreToolsWithChannelSwitchAndActions() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val lyricsLog = requireNotNull(
            com.tcrrry.lyrics.plugin.PluginDiagnosticLog.logFile(
                activity,
                com.tcrrry.lyrics.plugin.PluginDiagnosticLog.Channel.LYRICS,
            ),
        )
        lyricsLog.parentFile?.mkdirs()
        lyricsLog.writeText("11-28 00:40:00.000 [14650] 测试歌词日志记录\n", Charsets.UTF_8)

        openMenu(page(activity), "更多工具")
        val tools = ShadowAlertDialog.getLatestAlertDialog()
        val logRow = views(tools.window!!.decorView).single {
            it.isClickable && it.contentDescription?.toString()?.startsWith("诊断日志，") == true
        }
        assertTrue(logRow.performClick())

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val seg = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "日志分类" }
        assertTrue(seg.inlineGlass)
        assertEquals(listOf("歌词", "智能混音"), seg.choices)

        val allTexts = texts(root).map { it.text.toString() }
        assertTrue(allTexts.any { it.contains("测试歌词日志记录") })
        for (actionLabel in listOf("导出全部日志到下载目录", "复制当前日志", "刷新", "清空当前", "清空全部")) {
            assertTrue("Missing button: $actionLabel", actionLabel in allTexts)
        }

        texts(root).single { it.text == "智能混音" }.performClick()
        assertTrue(texts(root).any { it.text.toString().contains("automix_log.txt") })

        texts(root).single { it.text == "歌词" }.performClick()
        assertTrue(texts(root).any { it.text.toString().contains("测试歌词日志记录") })

        texts(root).single { it.text == "复制当前日志" }.performClick()
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        assertTrue(cm.primaryClip?.getItemAt(0)?.text?.toString()?.contains("测试歌词日志记录") == true)

        texts(root).single { it.text == "清空当前" }.performClick()
        assertTrue(texts(root).any { it.text.toString() == "当前暂无日志记录" })

        dialog.dismiss()
        tools.dismiss()
        activity.finish()
    }

    @Test fun moreToolsShowsUnifiedCacheMenuRowAndInlineSegmentsInPreferences() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val main = page(activity)

        openMenu(main, "歌词偏好")
        val prefsRoot = ShadowAlertDialog.getLatestAlertDialog().window!!.decorView
        val prefSegments = views(prefsRoot).filterIsInstance<SettingsSegmentedControl>()
        assertTrue(prefSegments.any { it.heading == "匹配优先级" && it.inlineGlass })
        assertTrue(prefSegments.any { it.heading == "发音排版" && it.inlineGlass })
        ShadowAlertDialog.getLatestAlertDialog().dismiss()

        openMenu(main, "更多工具")
        val toolsDialog = ShadowAlertDialog.getLatestAlertDialog()
        val toolsRoot = toolsDialog.window!!.decorView
        val cacheRow = views(toolsRoot).single {
            it.isClickable && it.contentDescription?.toString()?.startsWith("歌词缓存，") == true
        }
        val rowTexts = texts(cacheRow).map { it.text.toString() }
        assertTrue("歌词缓存" in rowTexts)
        assertTrue(rowTexts.any { it.contains("管理详情与清理") })
        assertTrue("›" in rowTexts)

        assertTrue(cacheRow.performClick())
        val cacheDialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotSame(toolsDialog, cacheDialog)
        val cacheTexts = texts(cacheDialog.window!!.decorView).map { it.text.toString() }
        assertTrue("缓存详情" in cacheTexts)
        assertTrue("清理歌词缓存" in cacheTexts)
        cacheDialog.dismiss()
        toolsDialog.dismiss()
        activity.finish()
    }

    @Test fun lyricLayoutOrderEditorOpensFromLyricsPreferencesAndPersistsOrder() {
        val baseContext = com.tcrrry.lyrics.plugin.TestPluginContext.current
        com.tcrrry.lyrics.plugin.PluginLifetime::class.java.getDeclaredField("context").apply { isAccessible = true }
            .set(null, null)
        com.tcrrry.lyrics.plugin.PluginLifetime.attach(object : dev.amenhancer.plugin.api.PluginContext by baseContext {
            override fun getHostVersionCode(): Long = 1626L
            override fun getHostVersionName(): String = "7.0.3"
        })
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val policy = com.tcrrry.lyrics.engine.lyrics.LyricsPreference
        assertEquals(com.tcrrry.lyrics.lyrickt.LyricLineSlot.DEFAULT_ORDER, policy.lyricLayoutOrder(activity))

        openMenu(page(activity), "歌词偏好")
        val prefsDialog = ShadowAlertDialog.getLatestAlertDialog()
        openMenu(prefsDialog.window!!.decorView, "歌词排版顺序")

        val editorDialog = ShadowAlertDialog.getLatestAlertDialog()
        val editor = editorDialog.window!!.decorView
        val labels = texts(editor).map { it.text.toString() }
        for (item in listOf("发音", "正文", "平假名", "翻译", "保存顺序", "恢复默认")) {
            assertTrue("Expected $item in layout editor", item in labels)
        }

        // Move "平假名" (index 2) above "正文" (index 1) via the up-arrow button, then save.
        val upKana = views(editor).single { it.isClickable && it.contentDescription?.toString() == "上移平假名" }
        assertTrue(upKana.performClick())
        val save = views(editor).single { it.isClickable && (it as? TextView)?.text == "保存顺序" }
        assertTrue(save.performClick())

        assertEquals(
            listOf(
                com.tcrrry.lyrics.lyrickt.LyricLineSlot.PRONUNCIATION,
                com.tcrrry.lyrics.lyrickt.LyricLineSlot.KANA,
                com.tcrrry.lyrics.lyrickt.LyricLineSlot.MAIN,
                com.tcrrry.lyrics.lyrickt.LyricLineSlot.TRANSLATION,
            ),
            policy.lyricLayoutOrder(activity),
        )
        prefsDialog.dismiss()
        activity.finish()
    }

    @Test fun sourceCandidatesCapAtThreePerTabAndExpandOnDemand() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        for (i in 1..5) {
            com.tcrrry.lyrics.engine.hook.TcrrryLyricsHistory.remember(
                activity,
                321L,
                com.tcrrry.lyrics.sources.DirectLyricsRepository.Result(
                    lyrics = "[00:01.000]Line $i",
                    source = "网易云音乐",
                    recordId = "cap-$i",
                    title = "Candidate-$i",
                    artist = "Artist-$i",
                    score = 90 - i,
                ),
            )
        }
        val home = page(activity)
        assertTrue(homeSourceCard(home, activity, 321L).performClick())
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        val tabControl = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "歌词源切换" }
        tabControl.labels.single { it.text == "网易云" }.performClick()

        val initialLabels = texts(root).map { it.text.toString() }
        // History is iterated in reversed insertion order (cap-5, cap-4, cap-3 shown first)
        assertEquals(3, initialLabels.count { it.startsWith("Candidate-") })
        val expandBtn = texts(root).single { it.text == "展开更多（还有 2 条） ⌄" }
        assertEquals(SettingsGlassKind.Button, SettingsGlassMaterial.style(expandBtn)?.kind)
        assertTrue(expandBtn.performClick())

        val expandedLabels = texts(root).map { it.text.toString() }
        assertEquals(5, expandedLabels.count { it.startsWith("Candidate-") })
        val collapseBtn = texts(root).single { it.text == "收起 ⌃" }
        assertTrue(collapseBtn.performClick())

        val collapsedAgain = texts(root).map { it.text.toString() }
        assertEquals(3, collapsedAgain.count { it.startsWith("Candidate-") })
        assertTrue("展开更多（还有 2 条） ⌄" in collapsedAgain)
        dialog.dismiss()
        activity.finish()
    }

    @Test fun strictSingleActiveCandidateAndLiveSongChangeRefreshSourceSettings() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val prevHost = CurrentLyricsSourceStatus.availableHostSourcesProvider
        val prevSub = CurrentLyricsSourceStatus.songChangeSubscriptionInstaller
        var songListener: ((CurrentSongDetails?) -> Unit)? = null
        CurrentLyricsSourceStatus.songChangeSubscriptionInstaller = { cb ->
            songListener = cb
            com.tcrrry.lyrics.engine.hook.HostSubscription { songListener = null }
        }
        CurrentLyricsSourceStatus.availableHostSourcesProvider = { songId ->
            if (songId == 321L) {
                listOf(
                    CurrentLyricsSourceStatus.HostSourceSnapshot("AM++ · 手动", "ampp:manual", true, false, false, false, "Line 1", false, false),
                    CurrentLyricsSourceStatus.HostSourceSnapshot("AM++ · 原生", "APPLE_NATIVE", true, false, false, false, "Line 2", false, false),
                )
            } else emptyList()
        }
        try {
            for (i in 1..2) {
                com.tcrrry.lyrics.engine.hook.TcrrryLyricsHistory.remember(
                    activity,
                    321L,
                    com.tcrrry.lyrics.sources.DirectLyricsRepository.Result(
                        lyrics = "[00:01.000]Line $i",
                        source = "网易云音乐",
                        recordId = "ne-dup-$i",
                        title = "Track-$i",
                        artist = "Tester",
                        score = 90,
                    ),
                )
            }
            // Select AM++: at most 1 host card highlights even when both HostSourceSnapshots have active=false
            CurrentLyricsSourceStatus.selectSource(activity, 321L, com.tcrrry.lyrics.engine.hook.LyricsSourceMenuPolicy.AMPP)
            val home = page(activity)
            assertTrue(homeSourceCard(home, activity, 321L).performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val root = dialog.window!!.decorView
            assertEquals(1, texts(root).count { it.text == "当前使用" || it.text == "切换中…" })

            // Switch to 网易云 with appliedRecordId == null -> ZERO cards falsely lit up as 当前使用
            val tabControl = views(root).filterIsInstance<SettingsSegmentedControl>().single { it.heading == "歌词源切换" }
            tabControl.labels.single { it.text == "网易云" }.performClick()
            assertEquals(0, texts(root).count { it.text == "当前使用" })

            // Simulate song change while showSourceSettings is open -> UI refreshes to new song
            songListener?.invoke(CurrentSongDetails(999L, "新切换的歌曲", "新歌手"))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(texts(root).any { it.text.toString().contains("新切换的歌曲 · 新歌手") })
            dialog.dismiss()
        } finally {
            CurrentLyricsSourceStatus.availableHostSourcesProvider = prevHost
            CurrentLyricsSourceStatus.songChangeSubscriptionInstaller = prevSub
        }
        activity.finish()
    }

    @Test fun autoCrossSourceSupplementToggleInAuxDialogDefaultsOnAndPersists() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setAutoCrossSourceSupplement(activity, true)
        assertTrue(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.autoCrossSourceSupplement(activity))
        val home = page(activity)
        assertTrue(homeSourceCard(home, activity, 321L).performClick())
        val sourceDialog = ShadowAlertDialog.getLatestAlertDialog()
        val sourceRoot = sourceDialog.window!!.decorView
        val auxMenuText = texts(sourceRoot).first { it.text.toString() == "翻译与发音" }
        assertTrue((auxMenuText.parent.parent as View).performClick())

        val auxDialog = ShadowAlertDialog.getLatestAlertDialog()
        val auxRoot = auxDialog.window!!.decorView
        val toggleBtn = views(auxRoot).filterIsInstance<TextView>().single {
            it.text.toString() == "自动用其他源补齐" && it.isClickable
        }
        assertTrue(texts(auxRoot).any { it.text.toString().contains("AM++ / QQ / 网易云 / 酷狗 → API → 机翻") })
        assertTrue(toggleBtn.performClick())
        assertFalse(com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.autoCrossSourceSupplement(activity))

        auxDialog.dismiss()
        sourceDialog.dismiss()
        com.tcrrry.lyrics.engine.hook.AuxiliarySourcePreference.setAutoCrossSourceSupplement(activity, true)
        activity.finish()
    }
}
