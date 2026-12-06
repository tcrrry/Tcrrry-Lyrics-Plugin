package com.tcrrry.lyrics.plugin

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FilePreferencesTest {
    @Test fun diskUpdateFromAnotherInstanceReloadsValueAndNotifiesListeners() {
        val dir = Files.createTempDirectory("file_prefs_test").toFile()
        try {
            val file = File(dir, "policy.json")
            val reader = FilePreferences(file)
            assertFalse(reader.getBoolean("kanji_kana_below_main", false))

            val changedKeys = mutableListOf<String?>()
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changedKeys += key }
            reader.registerOnSharedPreferenceChangeListener(listener)

            Thread.sleep(170)
            val writer = FilePreferences(file)
            assertTrue(writer.edit().putBoolean("kanji_kana_below_main", true).commit())
            file.setLastModified(System.currentTimeMillis() + 1000L)

            assertTrue(reader.getBoolean("kanji_kana_below_main", false))
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(listOf("kanji_kana_below_main"), changedKeys)
        } finally {
            dir.deleteRecursively()
        }
    }
}
