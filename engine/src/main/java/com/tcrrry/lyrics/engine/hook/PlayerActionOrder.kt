package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.Context
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import dev.kifranei.ampp.media.StandaloneMoreSheetUi

internal object PlayerActionOrder {
    data class Entry(val key: String, val title: String)

    @Volatile
    private var cachedOrder: String? = null

    fun preferences(context: Context) = context.pluginPreferences("player_more_order", Context.MODE_PRIVATE)

    fun readSavedOrder(context: Context): String {
        cachedOrder?.let { return it }
        return runCatching {
            preferences(context.applicationContext).getString("order", "").orEmpty()
        }.getOrDefault("").also { cachedOrder = it }
    }

    fun saveOrder(context: Context, reset: Boolean, visibleKeys: List<String>): Boolean {
        val current = if (reset) "" else readSavedOrder(context)
        val merged = merge(current, visibleKeys)
        cachedOrder = merged
        val committed = runCatching {
            preferences(context.applicationContext).edit().putString("order", merged).commit()
        }.getOrDefault(false)
        return committed || cachedOrder == merged
    }

    internal fun clearCacheForTest() {
        cachedOrder = null
    }

    fun indices(entries: List<Entry>, saved: String): List<Int> {
        val ranks = saved.lines().filter(String::isNotBlank).withIndex().associate { it.value to it.index }
        return entries.indices.sortedBy { ranks[entries[it].key] ?: Int.MAX_VALUE }
    }

    // Retain slots for actions temporarily unavailable on the current track.
    fun merge(saved: String, visible: List<String>): String {
        val active = visible.toSet()
        val remaining = visible.iterator()
        val out = saved.lines().filter(String::isNotBlank).distinct().map {
            if (it in active) remaining.next() else it
        }
        return (out + remaining.asSequence().toList()).joinToString("\n")
    }

    fun show(
        activity: Activity,
        entries: List<Entry>,
        onSaved: (() -> Unit)? = null,
    ) {
        val app = activity.applicationContext
        val saved = readSavedOrder(app)
        val initialDraft = indices(entries, saved).map(entries::get)
        StandaloneMoreSheetUi.showActionOrderSheet(
            activity = activity,
            entries = entries,
            initialDraft = initialDraft,
            onCommit = { reset, orderedKeys ->
                saveOrder(app, reset, orderedKeys)
            },
            onSaved = onSaved,
        )
    }
}
