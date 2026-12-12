package dev.kifranei.ampp.media

import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.module.hook.AutoMixPlayback
import dev.amenhancer.plugin.api.PluginObservation
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class HostMixTest {
    @Test fun hostTakesPriorityAndReleasesWithoutChangingLocalPreference() {
        TestPluginContext.attach()
        val runtime = TestPluginContext.current
        MediaRuntime.context = runtime
        val scope = PluginScope()
        try {
            var local = true
            val mix = AutoTransitionIntegration(TargetBuild("com.apple.android.music", "7.1.0-beta", 1631),
                javaClass.classLoader!!, { local }, { 6 }, { false }, { false })
            mix.observeHostMix(scope)
            scope.activate()
            val host = AutoMixPlayback(true)
            fun emit(name: String) {
                val method = runtime.observers.keys.single { it.name == name }
                val call = PluginObservation(method, host, arrayOf(Any()), null, null)
                val observer = runtime.observers.getValue(method)
                observer.before(call)
                observer.after(call)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
            emit("onWork")
            assertTrue(scope.suspended!!.invoke())
            assertFalse(AutoTransitionUi.showButton)
            assertTrue(local)
            host.setEnabled(false)
            emit("setEnabled")
            assertFalse(scope.suspended!!.invoke())
            assertTrue(AutoTransitionUi.showButton)
            assertTrue(local)
            local = false
            mix.syncExternalEnabled(false)
            host.setEnabled(true)
            emit("setEnabled")
            assertTrue(mix.yieldsToHost())
            assertFalse(AutoTransitionUi.showButton)
            assertFalse(local)
            host.setEnabled(false)
            emit("setEnabled")
            assertFalse(mix.yieldsToHost())
            assertTrue(AutoTransitionUi.showButton)
            assertFalse(AutoTransitionUi.enabled)
            scope.close()
            assertTrue(runtime.observers.isEmpty())
        } finally { scope.close(); runtime.close() }
    }
}
