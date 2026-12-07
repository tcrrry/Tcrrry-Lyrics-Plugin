package com.tcrrry.lyrics.engine.hook

import dev.amenhancer.module.hook.AppleMusicLyricsComponentTarget
import dev.amenhancer.module.hook.LyricsPlaybackRuntimeRegistry
import dev.amenhancer.module.hook.OpaqueTtmlParser
import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.plugin.api.PluginCall
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35])
class HostLyricsDocumentBridgeTest {
    @Test fun legacyHostRelaysOnlyItsFinalSelectionAndNeverAnUnselectedParse() {
        TestPluginContext.attach()
        val runtime = TestPluginContext.current
        val scope = HookRegistrationScope()
        try {
            val loader = object : ClassLoader(runtime.javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == "dev.amenhancer.module.hook.AppleMusicLyricsComponentTarget") throw ClassNotFoundException(name)
                    return super.loadClass(name, resolve)
                }
            }
            val context = java.lang.reflect.Proxy.newProxyInstance(loader,
                arrayOf(dev.amenhancer.plugin.api.PluginContext::class.java)) { _, method, args ->
                method.invoke(runtime, *(args ?: emptyArray()))
            }
            com.tcrrry.lyrics.plugin.PluginLifetime::class.java.getDeclaredField("context")
                .apply { isAccessible = true }.set(null, context)
            val received = mutableListOf<HostLyricsDocument?>()
            assertTrue(HostLyricsDocumentBridge.install(scope, { 10L }, deliver = received::add))
            scope.activate()
            val parser = OpaqueTtmlParser().apply { xml = "<tt><body><p>手动</p></body></tt>" }
            val bridge = dev.amenhancer.module.hook.LyricsResultSubmissionBridge()
            LyricsPlaybackRuntimeRegistry.runtime.source = "manual"
            LyricsPlaybackRuntimeRegistry.runtime.preferred = "automatic"
            val pointer = Any()
            fun emit(receiver: Any, name: String, result: Any?) {
                val method = runtime.callbacks.keys.single { it.declaringClass == receiver.javaClass && it.name == name }
                val call = PluginCall(method, receiver, arrayOf(pointer), result, null)
                runtime.callbacks.getValue(method).before(call)
                runtime.callbacks.getValue(method).after(call)
                assertFalse(call.isOutcomeChanged)
            }
            emit(parser, "unwrap", pointer)
            assertTrue(received.isEmpty())
            bridge.songId = 11L
            emit(bridge, "rememberSelection", null)
            assertTrue(received.isEmpty())
            bridge.songId = 10L
            emit(bridge, "rememberSelection", null)
            assertEquals(parser.xml, received.single()!!.ttml)
            assertTrue(received.single()!!.explicit)
            scope.close()
            assertTrue(runtime.callbacks.isEmpty())
        } finally { scope.close(); runtime.close() }
    }
    @Test fun relaysDirectOnlyTtmlAndNativeFallbackWithoutChangingHostOutcomes() {
        TestPluginContext.attach()
        val scope = HookRegistrationScope()
        try {
            var id: Long? = 10
            val received = mutableListOf<HostLyricsDocument?>()
            assertTrue(HostLyricsDocumentBridge.install(scope, { id }, { it.contains("plugin-owned") }, deliver = received::add))
            scope.activate()
            val component = AppleMusicLyricsComponentTarget()
            val fragment = Any()
            val callbacks = TestPluginContext.current.callbacks
            val methods = callbacks.keys.filter { it.declaringClass == component.javaClass }
            assertEquals(2, methods.size)
            fun emit(name: String, song: Long, xml: String?, result: Any? = true) {
                val method = methods.single { it.name == name }
                val args: Array<Any?> = if (name == "offerDirect")
                    arrayOf(fragment, song, xml?.let(OpaqueTtmlParser::Document), {}) else arrayOf(fragment, song, xml)
                val call = PluginCall(method, component, args, result, null)
                callbacks.getValue(method).before(call)
                callbacks.getValue(method).after(call)
                assertFalse(call.isOutcomeChanged)
            }
            val xml = "<tt><body><p begin=\"1s\" end=\"2s\">自定义</p></body></tt>"
            LyricsPlaybackRuntimeRegistry.runtime.source = "manual"
            LyricsPlaybackRuntimeRegistry.runtime.preferred = "automatic"
            component.direct = true
            emit("offerDirect", 10, xml)
            assertEquals(xml, received.single()!!.ttml)
            assertEquals("ampp:manual", received.single()!!.provenance)
            assertTrue(received.single()!!.explicit)
            emit("onInstalled", 10, xml.replace("自定义", "迟到的原生"))
            emit("offerDirect", 11, xml)
            emit("offerDirect", 10, xml, false)
            assertEquals(1, received.size)
            component.direct = false
            emit("offerDirect", 10, null, false)
            assertNull(received.last())
            LyricsPlaybackRuntimeRegistry.runtime.source = "am-native"
            emit("onInstalled", 10, xml)
            assertEquals("ampp:am-native", received.last()!!.provenance)
            assertFalse(received.last()!!.explicit)
            val count = received.size
            emit("onInstalled", 10, xml.replace("自定义", "plugin-owned"))
            id = 12
            emit("offerDirect", 10, xml)
            assertEquals(count, received.size)
            scope.close()
            assertTrue(methods.none { callbacks.containsKey(it) })
        } finally { scope.close(); TestPluginContext.current.close() }
    }
}
