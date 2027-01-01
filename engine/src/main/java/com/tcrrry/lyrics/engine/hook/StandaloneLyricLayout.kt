package com.tcrrry.lyrics.engine.hook

import android.os.Handler
import android.os.Looper
import android.text.StaticLayout
import android.view.View
import com.tcrrry.lyrics.engine.lyrics.LyricsPreference
import com.tcrrry.lyrics.lyrickt.LyricLineSlot
import com.tcrrry.lyrics.lyrickt.LyricLineSlot.*
import dev.amenhancer.plugin.api.PluginContext
import java.util.WeakHashMap

/** Reorder already measured bands, leaving the host's clock and horizontal word alignment intact. */
internal object StandaloneLyricLayout {
    data class Band(val slot: LyricLineSlot, val top: Float, val bottom: Float)

    fun offsets(rows: List<Band>, order: List<LyricLineSlot>): FloatArray {
        val delta = FloatArray(rows.size)
        if (rows.size < 2 || rows.none { it.slot == MAIN }) return delta
        if (rows.zipWithNext().any { (a,b) -> a.bottom > b.top + 0.01f }) return delta
        // Wrapped timed lines have a separate reading directly under each main row.
        val groups = mutableListOf<MutableList<Int>>()
        for (i in rows.indices) {
            val group = groups.lastOrNull()
            if (group == null || (rows[i].slot == MAIN && group.any { rows[it].slot == MAIN }) ||
                (rows[i].slot == KANA && group.any { rows[it].slot == MAIN })) {
                groups.add(mutableListOf(i))
            } else group.add(i)
        }
        val paired = groups.size > 1 && rows.count { it.slot == PRONUNCIATION } > 1
        val sorted = if (paired) {
            val text = groups.flatMap { group ->
                group.filter { rows[it].slot != TRANSLATION }.sortedBy { order.indexOf(rows[it].slot) }
            }
            val translation = rows.indices.filter { rows[it].slot == TRANSLATION }
            if (order.indexOf(TRANSLATION) < order.indexOf(MAIN)) translation + text else text + translation
        } else rows.indices.sortedBy { order.indexOf(rows[it].slot) }
        var y = rows.first().top
        for ((position, index) in sorted.withIndex()) {
            if (position > 0) y += rows[position].top - rows[position - 1].bottom
            delta[index] = y - rows[index].top
            y += rows[index].bottom - rows[index].top
        }
        return delta
    }

    fun install(context: PluginContext) {
        val loader = context.javaClass.classLoader ?: return
        val host = runCatching { loader.loadClass("dev.amenhancer.player.LyricHost") }.getOrNull() ?: return
        runCatching {
            val ink = loader.loadClass("io.github.zennmn.lyrickt.LyricInkView")
            val block = loader.loadClass("io.github.zennmn.lyrickt.LyricInkView\$Block")
            fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
            val blocks = ink.field("blocks")
            val typography = ink.field("typography")
            val promoted = typography.type.field("pronunciationAsPrimary")
            val y = block.field("y")
            val pivot = block.field("pivotY")
            val layout = block.field("layout")
            val backing = block.field("backing")
            val translation = block.field("translation")
            val reading = block.field("pronunciation")
            val credit = block.field("writerCredit")
            val attribution = block.field("attribution")
            val rebuild = ink.getDeclaredMethod("invalidateLayout").apply { isAccessible = true }
            val build = ink.getDeclaredMethod("build", Int::class.javaPrimitiveType).apply { isAccessible = true }
            val app = context.application
            var order = LyricsPreference.lyricLayoutOrder(app)
            var kana = LyricsPreference.kanjiKanaBelowMain(app)
            val views = WeakHashMap<View, Boolean>()
            val main = Handler(Looper.getMainLooper())
            val scope = HookRegistrationScope()
            data class Cell(val target: Any, val top: Float, val anchor: Float, val text: StaticLayout)
            fun arrange(view: View) {
                if (generateSequence(view.parent) { it.parent }.none(host::isInstance)) return
                views[view] = true
                if (promoted.getBoolean(typography.get(view))) return
                val items = (blocks.get(view) as List<*>).filterNotNull().filterNot {
                    credit.getBoolean(it) || attribution.getBoolean(it)
                }
                if (items.size < 2) return
                val moves = mutableListOf<Pair<Cell, Float>>()
                for (voice in items.groupBy { backing.getBoolean(it) }.values) {
                    val cells = voice.map { Cell(it, y.getFloat(it), pivot.getFloat(it), layout.get(it) as StaticLayout) }
                    val mainSize = cells.filterNot { reading.getBoolean(it.target) || translation.getBoolean(it.target) }
                        .maxOfOrNull { it.text.paint.textSize } ?: continue
                    val lines = cells.groupBy {
                        val kind = when {
                            translation.getBoolean(it.target) -> TRANSLATION
                            reading.getBoolean(it.target) -> PRONUNCIATION
                            it.text.paint.textSize <= mainSize * 0.55f -> KANA
                            else -> MAIN
                        }
                        kind to (it.top + it.text.getLineBaseline(0))
                    }.entries.sortedBy { it.value.minOf(Cell::top) }
                    val bands = lines.map { entry ->
                        Band(entry.key.first, entry.value.minOf(Cell::top), entry.value.maxOf { it.top + it.text.height })
                    }
                    val slots = if (kana) order else order.flatMap { slot ->
                        when (slot) {
                            MAIN -> listOf(KANA, MAIN)
                            KANA -> emptyList()
                            else -> listOf(slot)
                        }
                    }
                    val offsets = offsets(bands, slots)
                    lines.forEachIndexed { i, line ->
                        if (offsets[i] != 0f) line.value.forEach { moves.add(it to offsets[i]) }
                    }
                }
                try {
                    for ((cell, shift) in moves) {
                        y.setFloat(cell.target, cell.top + shift)
                        pivot.setFloat(cell.target, cell.anchor + shift)
                    }
                } catch (failure: Throwable) {
                    for ((cell, _) in moves) {
                        y.setFloat(cell.target, cell.top)
                        pivot.setFloat(cell.target, cell.anchor)
                    }
                    throw failure
                }
            }
            fun refresh() {
                views.keys.toList().forEach { runCatching { rebuild.invoke(it) } }
            }
            var failed = false
            check(ModernXposedRuntime.hookMethod(build, object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (failed || param.throwable != null || Looper.myLooper() !== main.looper) return
                    runCatching { arrange(param.thisObject as View) }.onFailure {
                        failed = true
                        context.log("AM++ 歌词排版已回退", it)
                        main.post { refresh() }
                    }
                }
            }, scope))
            scope.activate()
            val observer = LyricsPreference.observeAppearance(app) {
                val next = LyricsPreference.lyricLayoutOrder(app)
                val below = LyricsPreference.kanjiKanaBelowMain(app)
                if (order != next || kana != below) {
                    order = next
                    kana = below
                    refresh()
                }
            }
            context.onClose {
                scope.close()
                observer.close()
                main.post { refresh(); views.clear() }
            }
            context.log("AM++ 独立播放器歌词排版已接入", null)
        }.onFailure { context.log("AM++ 独立播放器排版接口不可用", it) }
    }
}
