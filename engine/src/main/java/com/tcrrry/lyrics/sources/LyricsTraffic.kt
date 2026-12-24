package com.tcrrry.lyrics.sources

import java.util.concurrent.atomic.AtomicLong

/** Direct repository payload only. No URLs, track names or account data. */
internal object LyricsTraffic {
    private val attempts = AtomicLong()
    private val rx = AtomicLong()
    private val tx = AtomicLong()
    fun begin() { attempts.incrementAndGet() }
    fun received(bytes: Int) { rx.addAndGet(bytes.toLong()) }
    fun sent(bytes: Int) { tx.addAndGet(bytes.toLong()) }
    fun reset() { attempts.set(0); rx.set(0); tx.set(0) }

    fun summary(): String = "本次插件启动以来 · 歌词源请求 ${attempts.get()} 次\n" +
        "响应正文 ${size(rx.get())}，提交正文 ${size(tx.get())}\n" +
        "仅统计直连歌词库，不含协议开销、音频、独立翻译等流量。"

    private fun size(n: Long) = when {
        n < 1024 -> "$n B"
        n < 1048576 -> "%.1f KiB".format(n / 1024.0)
        else -> "%.2f MiB".format(n / 1048576.0)
    }
}
