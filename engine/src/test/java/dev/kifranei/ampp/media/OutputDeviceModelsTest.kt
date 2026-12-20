package dev.kifranei.ampp.media

import android.bluetooth.BluetoothClass
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class OutputDeviceModelsTest {
    @Test fun catalogueModelsAndCommonNameVariationsMatchTheirPhysicalForm() {
        val rows = checkNotNull(javaClass.getResourceAsStream("/output-device-models.tsv"))
            .bufferedReader().use { it.readLines() }.filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(rows.size > 400)
        rows.forEach { row ->
            val (category, brand, name) = row.split('\t')
            val expected = OutputDeviceIcon.valueOf(category)
            val variations = mutableListOf(name, name.lowercase(Locale.ROOT), name.uppercase(Locale.ROOT))
            if (name !in setOf("Air 2", "Air 2s")) variations += "我的${name}耳机"
            variations.forEach { variation ->
                assertEquals("$brand / $variation", expected, BluetoothOutputName.icon(listOf(variation),
                    deviceClass = BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET))
            }
        }
    }
    @Test fun exceptionsAndChineseAliasesWinOverBaseSeries() {
        val cases = mapOf(
            "华为 FreeBuds 7i" to OutputDeviceIcon.IN_EAR,
            "华为 FreeBuds 7" to OutputDeviceIcon.EARBUDS,
            "华为 FreeBuds SE 4 ANC" to OutputDeviceIcon.IN_EAR,
            "华为 FreeBuds SE 3" to OutputDeviceIcon.EARBUDS,
            "荣耀亲选 Earbuds X3" to OutputDeviceIcon.IN_EAR,
            "荣耀 Earbuds X8" to OutputDeviceIcon.EARBUDS,
            "荣耀 Earbuds A Pro" to OutputDeviceIcon.IN_EAR,
            "荣耀 Earbuds 5e" to OutputDeviceIcon.EARBUDS,
            "小米 Buds 5 Pro Wi-Fi" to OutputDeviceIcon.IN_EAR,
            "小米 Buds 6" to OutputDeviceIcon.EARBUDS,
            "红米 Buds 6 活力版" to OutputDeviceIcon.EARBUDS,
            "REDMI Buds 6 Lite" to OutputDeviceIcon.IN_EAR,
            "OPPO Enco Air4" to OutputDeviceIcon.IN_EAR,
            "OPPO Enco Air4 新声版" to OutputDeviceIcon.EARBUDS,
            "OPPO Enco Air4s" to OutputDeviceIcon.IN_EAR,
            "OPPO Enco Air5s" to OutputDeviceIcon.EARBUDS,
            "一加 Nord Buds CE" to OutputDeviceIcon.EARBUDS,
            "一加 Buds 3" to OutputDeviceIcon.IN_EAR,
            "真我 Buds Air" to OutputDeviceIcon.EARBUDS,
            "真我 Buds Air 3 Neo" to OutputDeviceIcon.IN_EAR,
            "vivo TWS Air Pro" to OutputDeviceIcon.EARBUDS,
            "vivo TWS 4 Hi-Fi" to OutputDeviceIcon.IN_EAR,
            "iQOO TWS Air2 Pro" to OutputDeviceIcon.EARBUDS,
            "iQOO TWS 2" to OutputDeviceIcon.IN_EAR,
            "漫步者 LolliPods Pro" to OutputDeviceIcon.IN_EAR,
            "漫步者 LolliPods" to OutputDeviceIcon.EARBUDS,
            "声阔 C40i" to OutputDeviceIcon.EARCLIP,
            "索尼 WF-1000XM6" to OutputDeviceIcon.IN_EAR,
            "SONY WH-1000XM6" to OutputDeviceIcon.OVER_EAR,
            "Beats Studio Buds +" to OutputDeviceIcon.IN_EAR,
            "Beats Studio Pro" to OutputDeviceIcon.OVER_EAR,
            "Galaxy Buds Live" to OutputDeviceIcon.EARBUDS,
            "Galaxy Buds 3 Pro" to OutputDeviceIcon.IN_EAR,
        )
        cases.forEach { (name, icon) -> assertEquals(name, icon, OutputDeviceModels.icon(listOf(name))) }
    }
    @Test fun unknownModelsDoNotInheritTheCategoryOfAShorterModelName() {
        listOf("HUAWEI FreeBuds 40", "HONOR Earbuds X50", "Xiaomi Buds 99", "OPPO Enco Air9",
            "Beats Studio Buds 99", "AirPods Maxwell", "JBL Clip 5", "paperclip", "vivo", "TWS", "Pro")
            .forEach { assertNull(it, OutputDeviceModels.icon(listOf(it))) }
        assertEquals(OutputDeviceIcon.HEADPHONES, BluetoothOutputName.icon(listOf("我的耳机")))
        assertEquals(OutputDeviceIcon.SPEAKER, BluetoothOutputName.icon(listOf("JBL Clip 5"),
            deviceClass = BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER))
    }
    @Test fun knownOriginalModelsOverrideGenericAliasesAndNormalizeUnicode() {
        assertEquals(OutputDeviceIcon.IN_EAR, OutputDeviceModels.icon(listOf("我的耳夹耳机", "FreeBuds Pro 4")))
        assertEquals(OutputDeviceIcon.EARCLIP, OutputDeviceModels.icon(listOf("HUAWEI FreeClip", "我的AirPods")))
        assertEquals(OutputDeviceIcon.EARCLIP, OutputDeviceModels.icon(listOf("ＨＵＡＷＥＩ　ＦｒｅｅＣｌｉｐ　２")))
        assertEquals(OutputDeviceIcon.EARBUDS, OutputDeviceModels.icon(listOf("半入耳耳机")))
    }
    @Test fun legacyManualChoicesBecomeGenericCategoriesAndKeepTheirDeviceIdentity() {
        assertEquals(OutputDeviceIcon.EARCLIP, OutputDevicePreferences.category(OutputDeviceIcon.XIAOMI_CLIP))
        assertEquals(OutputDeviceIcon.IN_EAR, OutputDevicePreferences.category(OutputDeviceIcon.AIRPODS_PRO))
        assertEquals(OutputDeviceIcon.EARBUDS, OutputDevicePreferences.category(OutputDeviceIcon.AIRPODS))
        val first = AudioOutputRoute(AudioOutputKind.BLUETOOTH, "Old name", "AA:BB:CC:00:11:22")
        assertEquals(OutputDevicePreferences.key(first), OutputDevicePreferences.key(first.copy(name = "New name")))
        assertNotEquals(OutputDevicePreferences.key(first), OutputDevicePreferences.key(first.copy(address = "AA:BB:CC:00:11:23")))
    }
    @Test fun manualChoicePersistsForTheDeviceAndReadsLegacyPreviewValues() {
        val plugin = com.tcrrry.lyrics.plugin.TestPluginContext
        plugin.attach()
        try {
            val context = plugin.current.getApplication()
            val route = AudioOutputRoute(AudioOutputKind.BLUETOOTH, "FreeClip", "AA:BB:CC:00:11:22")
            val key = OutputDevicePreferences.key(route)
            OutputDevicePreferences.save(context, key, OutputDeviceIcon.EARCLIP)
            assertEquals(OutputDeviceIcon.EARCLIP, OutputDevicePreferences.selected(context,
                OutputDevicePreferences.key(route.copy(name = "Renamed"))))
            with(com.tcrrry.lyrics.plugin.PluginStorage) {
                context.pluginPreferences("output_device_icons", android.content.Context.MODE_PRIVATE)
                    .edit().putString(key, "XIAOMI_CLIP").commit()
            }
            assertEquals(OutputDeviceIcon.EARCLIP, OutputDevicePreferences.selected(context, key))
            OutputDevicePreferences.save(context, key, null)
            assertNull(OutputDevicePreferences.selected(context, key))
        } finally { plugin.current.close() }
    }

    @Test fun wiredTransportTakesPriorityOverTheModelName() {
        assertEquals(OutputDeviceIcon.WIRED, AudioOutputRouting.presentation(AudioOutputRoute(AudioOutputKind.HEADPHONES, "WH-1000XM5")).icon)
        assertEquals("USB DAC", AudioOutputRouting.presentation(AudioOutputRoute(AudioOutputKind.HEADPHONES, "USB DAC")).name)
    }

    @Test fun outputLabelAnchorsToIconCenterRegardlessOfButtonHeightAndSupportsTwoLines() {
        val density = 3f
        // Two buttons whose 24dp route icon shares the exact same visual center Y=2220px,
        // even though Lyrics button is 48dp (144px) tall and Queue button is 56dp (168px) tall with different padding.
        val lyricsPlacement = AudioOutputLabelGeometry.place(
            buttonLeft = 468, buttonTop = 2148, buttonWidth = 144, buttonHeight = 144,
            paddingLeft = 0, paddingTop = 0, paddingRight = 0, paddingBottom = 0,
            parentWidth = 1080, parentHeight = 2400, measuredLabelHeight = 84, density = density,
        )
        val queuePlacement = AudioOutputLabelGeometry.place(
            buttonLeft = 468, buttonTop = 2136, buttonWidth = 144, buttonHeight = 168,
            paddingLeft = 0, paddingTop = 0, paddingRight = 0, paddingBottom = 0,
            parentWidth = 1080, parentHeight = 2400, measuredLabelHeight = 84, density = density,
        )
        assertEquals(lyricsPlacement.top, queuePlacement.top)
        assertEquals(lyricsPlacement.left, queuePlacement.left)
        // Icon center 2220 + 12dp (36px) + 2dp gap (6px) = 2262px (closer to icon than old bottom-3dp = 2283px)
        assertEquals(2262, lyricsPlacement.top)
        assertEquals(432, lyricsPlacement.width) // 144dp * 3
        assertEquals(84, lyricsPlacement.height)
    }
}
