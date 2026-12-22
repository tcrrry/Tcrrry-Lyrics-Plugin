package com.tcrrry.lyrics.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AdvancedRadioCoordinatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun migratesStandaloneStationsAndHeardOnceWithoutOverwriting() {
        val legacyDir = tmp.newFolder("com.tcrrry.artistradio")
        val targetDir = tmp.newFolder("com.tcrrry.lyrics_artist_radio")

        File(legacyDir, "stations.json").writeText("""{"groups":[{"id":"g1","name":"J-Pop"}]}""")
        File(legacyDir, "heard.json").writeText("""{"records":[]}""")
        File(legacyDir, "stations_cn_abc.json").writeText("""{"groups":[]}""")
        File(legacyDir, "ignored.txt").writeText("skip me")

        val copied = AdvancedRadioCoordinator.migrateStandaloneDataIfNeeded(targetDir, legacyDir)
        assertEquals(3, copied)
        assertTrue(File(targetDir, "stations.json").readText().contains("J-Pop"))
        assertTrue(File(targetDir, "heard.json").exists())
        assertTrue(File(targetDir, "stations_cn_abc.json").exists())
        assertFalse(File(targetDir, "ignored.txt").exists())

        // Modifying target and calling again must NOT overwrite existing merged data
        File(targetDir, "stations.json").writeText("""{"groups":[{"id":"g2","name":"Updated"}]}""")
        val secondRun = AdvancedRadioCoordinator.migrateStandaloneDataIfNeeded(targetDir, legacyDir)
        assertEquals(0, secondRun)
        assertTrue(File(targetDir, "stations.json").readText().contains("Updated"))
    }
}
