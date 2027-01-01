package com.tcrrry.lyrics.engine.hook

import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.player.LyricHost
import dev.amenhancer.plugin.api.PluginCall
import io.github.zennmn.lyrickt.LyricInkView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class StandaloneLayoutHookTest {
    @Test fun nativeRendererRepositionsBothVoicesOnlyInPlayerAndRestoresOnStop() {
        TestPluginContext.attach()
        val plugin = TestPluginContext.current
        val view = LyricInkView(plugin.application)
        try {
            StandaloneLyricLayout.install(plugin)
            val method = view.javaClass.getDeclaredMethod("build", Int::class.javaPrimitiveType)
            val hook = plugin.callbacks.getValue(method)
            fun layout() {
                val call = PluginCall(method, view, arrayOf(500), null, null)
                hook.before(call)
                hook.after(call)
            }
            layout()
            assertEquals(80f, view.blocks[1].y, 0f)
            LyricHost(plugin.application).addView(view)
            layout()
            assertEquals(0f, view.blocks[1].y, 0.01f)
            assertEquals(8f, view.blocks[1].pivotY, 0.01f)
            assertEquals(180f, view.blocks[3].y, 0.01f)
        } finally { plugin.close() }
        assertTrue(view.invalidations > 0)
    }
}
