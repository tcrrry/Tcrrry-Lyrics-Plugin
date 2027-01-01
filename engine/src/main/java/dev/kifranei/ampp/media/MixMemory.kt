package dev.kifranei.ampp.media

import android.database.sqlite.SQLiteDatabase
import dev.kifranei.ampp.media.HostMixPolicy.Decision
import dev.kifranei.ampp.media.HostMixPolicy.Feature
import dev.kifranei.ampp.media.HostMixPolicy.Grid
import dev.kifranei.ampp.media.HostMixPolicy.Plan
import dev.kifranei.ampp.media.HostMixPolicy.Voice
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** In-memory lookups on the host analysis worker. Only the serial IO dispatcher touches SQLite. */
internal class MixMemory(private val file: File, legacy: () -> Map<String,Feature>) {
    data class Song(val duration:Double, val start:Double?, val end:Double?, val info:Feature?,
                    val head:Double?, val tail:Double?, val voice:Voice?)
    data class Sample(val song: Song, val hit:Boolean)
    data class Ticket(val pair:String,val signature:String,val epoch:Long)
    data class Result(val ticket:Ticket?,val prior:Decision?,val hits:Int)
    private data class Saved(val signature:String,val decision:Decision)
    private val songs = LinkedHashMap<String,Song>()
    private val pairs = LinkedHashMap<String,Saved>()
    private var count = LongArray(5)
    private var epoch = 0L
    private var db: SQLiteDatabase? = null
    @Volatile private var ready = false
    @Volatile private var failed = false
    @Volatile private var closed = false
    private val jobs = CoroutineScope(SupervisorJob() + serial)
    private fun io(block: () -> Unit) = jobs.launch {
        try { block() } catch (_: Exception) { failed = true }
    }
    private val loading = io {
        val old = runCatching { legacy() }.getOrDefault(emptyMap())
        try {
            val sql = SQLiteDatabase.openOrCreateDatabase(file,null)
            db = sql
            sql.execSQL("CREATE TABLE IF NOT EXISTS records(k TEXT PRIMARY KEY,v TEXT NOT NULL)")
            val loaded = LinkedHashMap<String,Song>()
            val saved = LinkedHashMap<String,Saved>()
            var stats = LongArray(5)
            sql.rawQuery("SELECT k,v FROM records ORDER BY rowid",null).use { c ->
                while (c.moveToNext()) runCatching {
                    val k = c.getString(0)
                    val j = JSONObject(c.getString(1))
                    when (k.first()) {
                        's' -> loaded[k.drop(1)] = decode(j)
                        'p' -> {
                            val a = j.getJSONArray("p")
                            val plan = Plan(a.getDouble(0),a.getDouble(1),a.getDouble(2),a.getDouble(3),a.getDouble(4))
                            saved[k.drop(1)] = Saved(j.getString("sig"),Decision(plan,j.getString("why")))
                        }
                        'n' -> stats = LongArray(5) { j.optLong(it.toString()) }
                    }
                }
            }
            synchronized(this) {
                if (epoch == 0L) { songs.putAll(loaded); pairs.putAll(saved); count=stats }
            }
        } finally {
            synchronized(this) {
                if (epoch == 0L) for ((id,f) in old) {
                    if (songs.size >= 4000) break
                    if (f.key != null || f.energy != null || f.dance != null)
                        songs.putIfAbsent(id,Song(0.0,null,null,f,null,null,null))
                }
                ready = true
            }
        }
    }
    private fun JSONObject.num(k:String) = optDouble(k).takeIf { it.isFinite() }
    private fun decode(j:JSONObject):Song {
        val f = Feature(j.optString("k","").ifBlank { null },j.num("e"),j.num("d"))
        return Song(j.getDouble("t"),j.num("a"),j.num("b"),f.takeUnless { it == Feature(null,null,null) },
            j.num("h"),j.num("l"),j.num("f")?.let { Voice(it,j.getDouble("z")) })
    }
    private fun encode(s:Song) = JSONObject().put("t",s.duration).put("a",s.start).put("b",s.end)
        .put("k",s.info?.key).put("e",s.info?.energy).put("d",s.info?.dance)
        .put("h",s.head).put("l",s.tail).put("f",s.voice?.first).put("z",s.voice?.last)
    private fun write(key:String,j:JSONObject,evict:String?=null) {
        val sql = db ?: return
        if (evict != null) sql.delete("records","k=?", arrayOf(evict))
        sql.execSQL("INSERT OR REPLACE INTO records(k,v) VALUES(?,?)",arrayOf(key,j.toString()))
    }
    private fun save(id:String,s:Song) {
        if (songs[id] == s) return
        songs.remove(id)
        val drop = if (songs.size >= 4000) songs.keys.first().also { songs.remove(it) } else null
        songs[id] = s
        io { write("s$id",encode(s),drop?.let { "s$it" }) }
    }
    @Synchronized fun learn(id:String,duration:Double,a:Grid,b:Grid,info:Feature?,voice:Voice?):Sample? {
        if (!ready || closed || id.toLongOrNull() == null || duration !in 1.0..86400.0) return null
        val prev = songs[id]?.takeIf { it.duration == 0.0 || kotlin.math.abs(it.duration-duration)<.5 }
        val f = Feature(info?.key ?: prev?.info?.key,info?.energy ?: prev?.info?.energy,info?.dance ?: prev?.info?.dance)
        val s = Song(duration,b.bpm ?: prev?.start,a.bpm ?: prev?.end,
            f.takeUnless { it == Feature(null,null,null) },
            HostMixPolicy.edgeDb(b,0.0,1) ?: prev?.head,HostMixPolicy.edgeDb(a,duration,-1) ?: prev?.tail,
            voice ?: prev?.voice)
        save(id,s)
        return Sample(s,prev != null)
    }
    @Synchronized fun lyrics(id:String,voice:Voice) {
        if (!ready || closed) return
        val s = songs[id] ?: return
        if (voice.last <= s.duration + .5) save(id,s.copy(voice=voice))
    }
    @Synchronized fun lookup(x:String?,y:String?,a:Sample?,b:Sample?,sig:String):Result {
        if (!ready || closed) return Result(null,null,0)
        val hits = (if (a?.hit == true) 1 else 0) + (if (b?.hit == true) 1 else 0)
        val ticket = if (x!=null && y!=null && a!=null && b!=null && x!=y) Ticket("$x>$y",sig,epoch) else null
        val prior = ticket?.let { pairs[it.pair]?.takeIf { row -> row.signature == sig }?.decision }
        count[0]++
        count[1] += hits.toLong()
        if (hits==2) count[2]++
        if (prior!=null) count[3]++
        if (ticket!=null) count[4]++
        val copy = count.clone()
        io {
            val j=JSONObject()
            copy.forEachIndexed { i,n -> j.put(i.toString(),n) }
            write("n",j)
        }
        return Result(ticket,prior,hits)
    }
    @Synchronized fun completed(ticket:Ticket,decision:Decision) {
        if (closed || ticket.epoch!=epoch) return
        val saved = Saved(ticket.signature,decision)
        if (pairs[ticket.pair] == saved) return
        pairs.remove(ticket.pair)
        val drop = if (pairs.size>=1000) pairs.keys.first().also { pairs.remove(it) } else null
        pairs[ticket.pair]=saved
        io {
            val p=decision.plan
            write("p"+ticket.pair,JSONObject().put("sig",ticket.signature).put("why",decision.reason)
                .put("p",JSONArray(listOf(p.out,p.into,p.length,p.a,p.b))),drop?.let { "p$it" })
        }
    }
    @Synchronized fun stats():String {
        if (!ready) return "正在读取特征库"
        fun rate(n:Long,d:Long) = if (d==0L) "暂无样本" else "${n*100/d}% ($n/$d)"
        return "歌曲特征 ${songs.size} 首 · 已完成配对 ${pairs.size} 组\n" +
            "单曲命中 ${rate(count[1],count[0]*2)} · 双曲命中 ${rate(count[2],count[0])}\n" +
            "方案复用 ${rate(count[3],count[4])}" + if (failed) "\n本地读写异常，统计可能不完整" else ""
    }
    @Synchronized fun clear() {
        epoch++; songs.clear(); pairs.clear(); count.fill(0)
        io { db?.delete("records",null,null) }
    }
    @Synchronized fun close():Job {
        closed=true
        return io { db?.close(); db=null }
    }
    suspend fun awaitReady() = loading.join()
    companion object {
        private val serial = Dispatchers.IO.limitedParallelism(1)
        fun delete(file:File) { CoroutineScope(serial).launch { SQLiteDatabase.deleteDatabase(file) } }
    }
}
