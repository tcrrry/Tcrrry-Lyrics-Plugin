package com.tcrrry.lyrics.engine.hook

/** Optional AM++ delivery adapters; SDK registrations only, no host config/store access. */
internal object HostLyricsDocumentBridge {
    fun install(
        scope: HookRegistrationScope,
        currentId: () -> Long?,
        isPluginDocument: (String) -> Boolean = { false },
        nativeDocument: (Any) -> String? = { null },
        deliver: (HostLyricsDocument?) -> Unit,
    ): Boolean {
        val loader = com.tcrrry.lyrics.plugin.PluginLifetime.context.javaClass.classLoader ?: return false
        val adapter = HookRegistrationScope()
        scope.onClose(adapter::close)
        return runCatching {
            val registry = loader.loadClass("dev.amenhancer.module.hook.LyricsPlaybackRuntimeRegistry")
            fun snapshot(id: Long): Any? = runCatching {
                val owner = registry.getField("INSTANCE").get(null)
                val runtime = registry.getMethod("controls").invoke(owner) ?: return@runCatching null
                runtime.javaClass.getMethod("snapshot", java.lang.Long.TYPE).invoke(runtime, id)
            }.getOrNull()
            fun accept(id: Long, xml: String?) {
                if (id <= 0L || currentId() != id || xml.isNullOrBlank() ||
                    !com.tcrrry.lyrics.engine.lyrics.TtmlInputPolicy.isAcceptable(xml)) return
                val status = snapshot(id)
                fun value(name: String) = runCatching { status?.javaClass?.getMethod(name)?.invoke(status) }.getOrNull()
                val source = value("getActiveSource") as? String
                val preferred = value("getPreferredSource") as? String
                val explicit = source == "manual" || (preferred != null && preferred != "automatic")
                if (!explicit && (source == null || source == "am-native") && isPluginDocument(xml)) return
                deliver(HostLyricsDocument(id, xml, source, explicit))
            }
            fun observe(method: java.lang.reflect.Method, action: (ModernMethodHook.MethodHookParam) -> Unit) {
                method.isAccessible = true
                ModernXposedRuntime.hookMethod(method, object : ModernMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!scope.isActive || param.throwable != null) return
                        runCatching { action(param) }.onFailure {
                            ModernXposedRuntime.log("AM++ final TTML observation failed", it)
                        }
                    }
                }, adapter)
            }
            val component = runCatching {
                loader.loadClass("dev.amenhancer.module.hook.AppleMusicLyricsComponentTarget")
            }.getOrNull()
            if (component != null) {
                // Audited 1.7.2 component contract: its accepted direct result never needs a native pointer.
                // AM++ 1.7.5+: offerDirect(fragment, id, source, document, onFallback);
                // audited 1.7.2 contract was offerDirect(fragment, id, document, onFallback).
                val offer = component.declaredMethods.single { it.name == "offerDirect" && it.parameterCount in 4..5 }
                val installed = component.declaredMethods.single { it.name == "onInstalled" && it.parameterCount == 3 }
                val hasDirect = component.getDeclaredMethod("hasDirect", Any::class.java, java.lang.Long.TYPE)
                val documentIndex = offer.parameterCount - 2
                val getTtml = offer.parameterTypes[documentIndex].getMethod("getTtml")
                observe(offer) { call ->
                    val id = (call.args[1] as? Number)?.toLong() ?: return@observe
                    val document = call.args[documentIndex]
                    if (document != null && call.result == true) accept(id, getTtml.invoke(document) as? String)
                    else if (document == null && currentId() == id &&
                        hasDirect.invoke(call.thisObject, call.args[0], id) != true) deliver(null)
                }
                observe(installed) { call ->
                    val id = (call.args[1] as? Number)?.toLong() ?: return@observe
                    if (hasDirect.invoke(call.thisObject, call.args[0], id) != true)
                        accept(id, call.args[2] as? String)
                }
            } else {
                // Audited legacy contract: observe the selected result, never an unselected parse/readiness probe.
                val parser = loader.loadClass("dev.amenhancer.module.hook.OpaqueTtmlParser")
                val unwrap = parser.getDeclaredMethod("unwrap", Any::class.java)
                val documentOf = parser.getDeclaredMethod("documentOf", Any::class.java).apply { isAccessible = true }
                val bridge = loader.loadClass("dev.amenhancer.module.hook.LyricsResultSubmissionBridge")
                val remember = bridge.getDeclaredMethod("rememberSelection", Any::class.java)
                val requestId = bridge.getDeclaredMethod("requestIdSnapshot").apply { isAccessible = true }
                val documents = com.tcrrry.lyrics.metadata.amprovider.xposed.internal.WeakIdentityMap<Any, String>()
                observe(unwrap) { call ->
                    val pointer = call.result ?: return@observe
                    val payload = call.args[0] ?: return@observe
                    (documentOf.invoke(call.thisObject, payload) as? String)?.let { documents[pointer] = it }
                }
                observe(remember) { call ->
                    val id = (requestId.invoke(call.thisObject) as? Number)?.toLong() ?: return@observe
                    if (currentId() != id) return@observe
                    val pointer = call.args[0]
                    if (pointer == null) deliver(null)
                    else accept(id, documents[pointer] ?: nativeDocument(pointer))
                }
            }
            adapter.activate()
            ModernXposedRuntime.log("AM++ final TTML delivery adapter installed")
            true
        }.getOrElse {
            adapter.close()
            ModernXposedRuntime.log("AM++ final TTML delivery unavailable; native observation retained", it)
            false
        }
    }
}
