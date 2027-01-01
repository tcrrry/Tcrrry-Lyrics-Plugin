package dev.amenhancer.plugin.runtime
import java.io.File
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
class FullPluginImportTest {
    @get:Rule val temporary=TemporaryFolder()
    private fun fixture():File {
        val path=System.getProperty("fullPluginFixture")
        Assume.assumeTrue("Supply the built full plugin ZIP with -PfullPluginFixture",path!=null)
        return File(path!!)
    }
    @Test fun upgradeFromPreview32AndRollback() {
        val current = fixture()
        val old = File(current.parentFile.parentFile, "build/rollback/Tcrrry-Lyrics-Plugin-1.5.4-preview.32.zip")
        Assume.assumeTrue(old.isFile)
        val store = PluginStore(temporary.newFolder(), processAbis = { listOf("arm64-v8a") })
        val id = "com.tcrrry.lyrics"
        fun load(zip: File, version: Int) {
            store.prepare(zip.inputStream(), 35).use(store::commit)
            assertEquals(version.toLong(), store.installed().single().manifest.versionCode)
        }
        load(old, 252)
        store.setEnabled(id, true)
        val config = File(store.dataDirectory(id), "settings").apply { writeText("kept") }
        load(current, 256)
        assertTrue(store.installed().single().enabled)
        assertEquals("kept", config.readText())
        load(old, 252)
        assertEquals("kept", config.readText())
    }
    @Test fun trialCanBeReplacedByStableWithoutDeletingSettings() {
        val trial = fixture()
        val stable = File(trial.parentFile.parentFile, "build/rollback/Tcrrry-Lyrics-Plugin-1.5.3.1.zip")
        Assume.assumeTrue(stable.isFile)
        val store = PluginStore(temporary.newFolder(), processAbis = { listOf("arm64-v8a") })
        fun install(zip: File) {
            store.prepare(zip.inputStream(), 35).use(store::commit)
        }
        install(stable)
        val id = "com.tcrrry.lyrics"
        val settings = File(store.dataDirectory(id), "settings").apply { writeText("kept") }
        install(trial)
        assertEquals("1.5.4", store.installed().single().manifest.versionName)
        install(stable)
        assertEquals("1.5.3.1", store.installed().single().manifest.versionName)
        assertEquals("kept", settings.readText())
    }
    @Test fun actualFullPluginCanBeImportedEnabledAndDeletedByAuthorsUnmodifiedStore() {
        val store=PluginStore(temporary.newFolder(), processAbis = { listOf("arm64-v8a") })
        store.prepare(fixture().inputStream(),35).use { prepared ->
            assertEquals("com.tcrrry.lyrics",prepared.manifest.id)
            assertEquals("com.tcrrry.lyrics.plugin.LyricsPlugin",prepared.manifest.entryClass)
            store.commit(prepared)
        }
        var installed=store.installed().single()
        assertFalse(installed.enabled)
        assertTrue(File(installed.directory,"code.jar").isFile)
        assertTrue(File(installed.directory,"assets/kuromoji/tokenInfoDictionary.bin").length()>1_000_000)
        assertTrue(File(installed.directory,"assets/pronunciation-modules.json").isFile)
        store.setEnabled(installed.manifest.id,true);installed=store.installed().single();assertTrue(installed.enabled)
        val ownSettings=File(store.dataDirectory(installed.manifest.id),"settings").apply { writeText("kept") }
        store.prepare(fixture().inputStream(),35).use(store::commit)
        assertEquals("kept",ownSettings.readText())
        store.delete(installed.manifest.id);assertTrue(store.installed().isEmpty())
    }
    @Test fun actualZipRejectsUnsupportedAndroidWithoutCommittingPartialPlugin() {
        val store=PluginStore(temporary.newFolder(), processAbis = { listOf("arm64-v8a") })
        try { store.prepare(fixture().inputStream(),30).close();fail("Expected API rejection") } catch(_:IllegalArgumentException){}
        assertTrue(store.installed().isEmpty())
    }
}
