package com.tcrrry.lyrics.sources

import java.util.concurrent.atomic.AtomicLong
import java.io.FilterInputStream
import java.io.InputStream

/** Session totals of body bytes at our own HTTP call sites. Never count the host UID. */
internal object LyricsTraffic {
    enum class Source(val caption:String) {
        LYRICS("直连歌词"), ONLINE("在线歌词"), NAMES("曲名与歌手"), API("补充翻译"),
        SING("模型与运行库"), OTHER("更新与一起听查询");
        val attempts=AtomicLong()
        val rx=AtomicLong()
        val tx=AtomicLong()
    }
    fun begin(source:Source=Source.LYRICS) { source.attempts.incrementAndGet() }
    fun received(bytes:Int) { if(bytes>0) Source.LYRICS.rx.addAndGet(bytes.toLong()) }
    fun sent(bytes:Int,source:Source=Source.LYRICS) { if(bytes>0) source.tx.addAndGet(bytes.toLong()) }
    fun count(stream:InputStream,source:Source) = object: FilterInputStream(stream) {
        private var bytes=0L
        override fun read():Int = super.read().also { if(it>=0) bytes++ }
        override fun read(b:ByteArray,off:Int,len:Int):Int = super.read(b,off,len).also { if(it>0) bytes+=it }
        override fun close() {
            if(bytes>0) { source.rx.addAndGet(bytes); bytes=0 }
            super.close()
        }
    }
    val changes=AtomicLong()
    val lyricMerges=AtomicLong()
    val reused=AtomicLong()
    val merged=AtomicLong()
    val stale=AtomicLong()
    val warmed=AtomicLong()
    val used=AtomicLong()
    val reads=AtomicLong()
    val hits=AtomicLong()
    val parses=AtomicLong()
    val elapsed=AtomicLong()
    val longest=AtomicLong()
    val region=AtomicLong()
    val resolved=AtomicLong()
    val recovered=AtomicLong()
    val mic=AtomicLong()
    val artist=AtomicLong()
    val unsupported=AtomicLong()
    fun parsed(ms:Long) {
        parses.incrementAndGet()
        elapsed.addAndGet(ms)
        longest.updateAndGet { maxOf(it,ms) }
    }
    fun reset() {
        Source.values().forEach { it.attempts.set(0);it.rx.set(0);it.tx.set(0) }
        listOf(changes,lyricMerges,reused,merged,stale,warmed,used,reads,hits,parses,elapsed,longest,region,resolved,recovered,mic,artist,unsupported).forEach { it.set(0) }
    }
    fun diagnostics() = "本次插件启动以来\n曲目切换 $changes 次 · 合并重复通知 $merged 次\n" +
        "合并歌词请求 $lyricMerges 次 · 复用解析 $reused 次\n" +
        "歌词缓存命中 $hits / $reads · 下一首预读命中 $used / $warmed\n" +
        "原生歌词解析 $parses 次 · 平均 ${elapsed.get()/parses.get().coerceAtLeast(1)} ms · 最长 $longest ms\n" +
        "第二地区返回 $resolved / $region · 本地配对补全 $recovered 次\n" +
        "拦截过期结果 $stale 次 · 人声按键请求 $mic 次 · 歌手直达 $artist 次\n" +
        "可选接口接入失败 $unsupported 项\n\n" + summary()
    fun summary():String = buildString {
        val all=Source.values()
        append("本次插件启动以来 · 请求 ${all.sumOf { it.attempts.get() }} 次\n")
        append("响应正文 ${size(all.sumOf { it.rx.get() })}，提交正文 ${size(all.sumOf { it.tx.get() })}\n")
        for (s in all) if(s.attempts.get()>0) append("${s.caption} · ${s.attempts} 次 ↓${size(s.rx.get())} ↑${size(s.tx.get())}\n")
        append("仅统计插件直接读写的 HTTP 正文，可能已解压。不含协议、宿主代查、音频、其他插件或代理流量。")
    }
    private fun size(n:Long) = when {
        n < 1024 -> "$n B"
        n < 1048576 -> "%.1f KiB".format(n / 1024.0)
        else -> "%.2f MiB".format(n / 1048576.0)
    }
}
