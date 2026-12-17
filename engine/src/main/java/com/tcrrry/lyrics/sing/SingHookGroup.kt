package com.tcrrry.lyrics.sing

import dev.amenhancer.plugin.api.PluginRegistration

/** Holds only registrations owned by one running Sing feature instance. */
internal class SingHookGroup : AutoCloseable {
    private val entries = ArrayList<PluginRegistration>()

    fun add(registration: PluginRegistration) {
        entries.add(registration)
    }

    override fun close() {
        for (i in entries.size - 1 downTo 0) {
            runCatching { entries[i].close() }
        }
        entries.clear()
    }
}
