package com.tcrrry.lyrics.engine.metadata

import android.os.Looper
import android.view.View
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import java.lang.reflect.Field
import java.util.WeakHashMap

/** Read-only adapter for Apple Music 1635's Epoxy bind, using the same model contract as HLE. */
internal class EarlyRowBinding(
    private val context: PluginContext,
    private val enabled: () -> Boolean,
    private val bind: (View, String?) -> Unit,
    private val render: (View) -> Unit,
    private val albumArtist: (String, String) -> Unit = { _, _ -> },
) : AutoCloseable {
    private val handles = arrayListOf<AutoCloseable>()
    private val modelFields = mutableMapOf<Class<*>, Field?>()
    private val bound = WeakHashMap<Any, View>()
    @Volatile private var surfaces: Any? = null
    @Volatile private var closed = false

    fun install() {
        if (context.hostVersionCode != 1635L) return
        val loader = context.hostClassLoader
        val pkg = "io.github.proify.lyricon.amprovider.xposed."
        fun host(name: String) = Class.forName(pkg + name, false, PluginContext::class.java.classLoader)
        val owner = host("AppleCollectionSurfaceHooks")
        val library = owner.getDeclaredField("librarySurfaceHooks").apply { isAccessible = true }
        val binding = owner.getDeclaredField("dataBindingHooks").apply { isAccessible = true }
        val mediaId = library.type.getDeclaredMethod("entityMediaId", Any::class.java)
        val itemView = binding.type.getDeclaredMethod("itemViewFromHolder", Any::class.java)
        val model = loader.loadClass("af7")
        val song = loader.loadClass("com.apple.android.music.mediaapi.models.MediaEntity")
        val playlist = loader.loadClass("ln3")
        val album = loader.loadClass("hi3")
        val finalBind = loader.loadClass("sf7").getDeclaredMethod("t", model, model, List::class.java, Int::class.javaPrimitiveType)
        val register = owner.declaredMethods.single { it.name == "registerSongEntities" }
        handles += context.hooks.observe(register, object : PluginObserver {
            override fun after(call: PluginObservation) {
                if (!closed && call.throwable == null) surfaces = call.receiver
            }
        })
        handles += context.hooks.observe(finalBind, object : PluginObserver {
            override fun before(call: PluginObservation) {
                if (closed || !enabled() || Looper.myLooper() != Looper.getMainLooper()) return
                val surface = surfaces ?: return
                val holder = call.receiver ?: return
                val row = call.arguments.firstOrNull() ?: return
                if (!playlist.isInstance(row) && !album.isInstance(row)) return
                runCatching {
                    val root = itemView.invoke(binding.get(surface), holder) as? View ?: return
                    val field = modelFields.getOrPut(row.javaClass) {
                        generateSequence<Class<*>>(row.javaClass) { it.superclass }
                            .flatMap { it.declaredFields.asSequence() }
                            .firstOrNull { song.isAssignableFrom(it.type) }?.apply { isAccessible = true }
                    }
                    val entity = field?.get(row)
                    val id = entity?.let { mediaId.invoke(library.get(surface), it) as? String }
                    if (id != null && album.isInstance(row)) {
                        runCatching {
                            val attrs = entity.javaClass.getMethod("getAttributes").invoke(entity)
                            val artist = attrs.javaClass.getMethod("getArtistName").invoke(attrs) as? String
                            if (!artist.isNullOrBlank()) albumArtist(id, artist)
                        }
                    }
                    bind(root, id)
                    if (id != null) bound[holder] = root
                }
            }
            override fun after(call: PluginObservation) {
                if (closed || Looper.myLooper() != Looper.getMainLooper()) return
                val root = bound.remove(call.receiver) ?: return
                if (call.throwable == null && enabled()) runCatching { render(root) }
            }
        })
    }
    override fun close() {
        closed = true
        handles.forEach { runCatching { it.close() } }
        surfaces = null
        bound.clear()
        modelFields.clear()
    }
}
