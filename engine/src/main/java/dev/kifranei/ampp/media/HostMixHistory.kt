package dev.kifranei.ampp.media

import java.io.File
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** One bounded queue per hook lifetime. Playback callbacks never touch storage. */
internal class HostMixHistory(resolve: () -> File) {
    internal class Entry(val decision: HostMixPolicy.Decision, val line: String, val ticket: MixMemory.Ticket? = null) {
        val created = System.currentTimeMillis()
        var started = -1L
    }
    private val events = Channel<() -> Unit>(128)
    private val rows = ArrayDeque<Pair<Entry?,String>>()
    private val clock = SimpleDateFormat("MM-dd HH:mm:ss",Locale.ROOT)
    @Volatile var snapshot = ""
        private set
    private val job = CoroutineScope(Dispatchers.IO).launch {
        val file = runCatching { resolve() }.getOrNull()
        runCatching {
            if (file != null && file.length() in 1L..250000L)
                file.readLines().takeLast(100).forEach { rows.addLast(null to it) }
        }
        publish()
        for (event in events) {
            event()
            delay(350)
            while (true) (events.tryReceive().getOrNull() ?: break).invoke()
            publish()
            if (file != null) runCatching {
                val tmp = File(file.parentFile,file.name+".tmp")
                tmp.writeText(rows.joinToString("\n") { it.second })
                check(tmp.renameTo(file))
            }
        }
    }
    private fun publish() {
        snapshot = rows.asReversed().joinToString("\n\n") { it.second }
    }
    fun update(entry: Entry, status: String, now: Long = android.os.SystemClock.elapsedRealtime()) {
        events.trySend {
            if (status == "开始") entry.started = now
            val elapsed = if (entry.started >= 0 && (status.startsWith("完成") || status.startsWith("中断")))
                " · 经过${(now-entry.started)/1000.0}秒" else ""
            val text = "${clock.format(Date(entry.created))}  $status$elapsed · ${entry.line}"
            val index = rows.indexOfLast { it.first === entry }
            if (index >= 0) {
                rows[index] = entry to text
            } else if (status == "计划" && rows.lastOrNull()?.first?.let { it.started < 0L && it.line == entry.line } == true) {
                rows[rows.lastIndex] = entry to text
            } else {
                if (rows.size >= 100) rows.removeFirst()
                rows.addLast(entry to text)
            }
        }
    }
    fun close() { events.close() }
    suspend fun awaitClose() { close(); job.join() }
}
