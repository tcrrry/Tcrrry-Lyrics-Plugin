package dev.kifranei.ampp.media

import com.tcrrry.lyrics.lyrickt.LyricSong
import dev.kifranei.ampp.media.HostMixPolicy.Feature
import dev.kifranei.ampp.media.HostMixPolicy.Voice
import dev.kifranei.ampp.media.HostMixPolicy.Plan
import dev.kifranei.ampp.media.HostMixPolicy.Grid
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.*
import org.json.JSONObject

internal object HostMixTuner {
    @Volatile var options = HostMixOptions()
    @Volatile var installed = false
        private set
    @Volatile var applied = false
        private set
    private enum class RecordState { PLANNED, STARTED, COMPLETED, ABORTED, SKIPPED }
    private data class Record(
        val decision: HostMixPolicy.Decision,
        val state: RecordState,
        val detail: String = "",
    )
    @Volatile private var recent: Record? = null
    @Volatile private var active: HostMixPolicy.Decision? = null

    internal fun describeEventDetail(
        detail: String?,
        yieldReason: AutoMixDualDeckGuard.YieldReason = AutoMixDualDeckGuard.currentYieldReason(),
    ): String {
        val raw = detail?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        return when (raw) {
            "clockStalled" -> if (yieldReason == AutoMixDualDeckGuard.YieldReason.USB_EXCLUSIVE) {
                "音频时钟停滞·USB独占冲突"
            } else {
                "音频时钟停滞"
            }
            "followNotReady" -> "下一轨未就绪"
            "preRollStalled" -> "预卷超时"
            "leadEnded" -> "当前曲已播完"
            "leadNotReady" -> "当前轨未就绪"
            "latePositioned" -> "已过切入点"
            "incomingMismatch" -> "切入点未对齐"
            "lateInsufficient" -> "剩余时长不足"
            "decksNotReady" -> "双轨缓冲未就绪"
            "mediaBounds" -> "超出曲目边界"
            "repeatOne" -> "单曲循环"
            "sequential" -> when (yieldReason) {
                AutoMixDualDeckGuard.YieldReason.USB_EXCLUSIVE -> "USB独占避让"
                AutoMixDualDeckGuard.YieldReason.SING_SEPARATION -> "人声分离避让"
                AutoMixDualDeckGuard.YieldReason.NONE -> "同专辑连续曲目"
            }
            "seek" -> "手动拖动"
            "queueChanged" -> "播放队列变化"
            "periodChanged" -> "音轨切换"
            "disabled" -> "已关闭"
            "repeatChanged" -> "循环模式变化"
            "shuffleChanged" -> "随机模式变化"
            "hostModeChanged" -> "宿主模式变化"
            "videoTrack" -> "视频曲目"
            "unsupportedPcmA", "unsupportedPcmB" -> "多声道/不支持PCM"
            "core27Declined" -> "Core27无合适方案"
            "unseekableA", "unseekableB" -> "音轨不可定位"
            "singleRenderer" -> "仅单渲染器"
            "hostUnavailable" -> "宿主不支持淡入淡出"
            else -> raw
        }
    }

    fun summary(): String {
        val yieldNote = AutoMixDualDeckGuard.shortLabel()
        val r = recent
        if (r == null) {
            return if (yieldNote != null) {
                "$yieldNote · 当前采用无缝连播"
            } else {
                "等待 AM++ 生成智能转场计划"
            }
        }
        val state = when (r.state) {
            RecordState.PLANNED -> "计划"
            RecordState.STARTED -> "已触发"
            RecordState.COMPLETED -> "已完成"
            RecordState.ABORTED -> if (r.detail.isNotEmpty()) "已中断(${r.detail})" else "已中断"
            RecordState.SKIPPED -> if (r.detail.isNotEmpty()) "已跳过(${r.detail})" else "已跳过"
        }
        val prefix = if (yieldNote != null) "[$yieldNote] " else ""
        return "$prefix$state · ${r.decision.badge}\n${r.decision.reason}"
    }
    @Volatile private var history: HostMixHistory? = null
    @Volatile private var memory: MixMemory? = null
    private const val DATABASE = "automix-memory-v1.db"
    fun clearCacheSnapshot(folder:File?) {
        val live = memory
        if (live != null) live.clear() else if (folder!=null) MixMemory.delete(File(folder,DATABASE))
    }
    fun stats() = memory?.stats() ?: if (options.cache) "启用增强后载入特征库" else "特征库已关闭"
    fun historyText(): String {
        return stats() + "\n按生成计划统计，首次学习不计命中。方案复用按可识别的有序歌曲对统计。\n原版计划 → 插件计划，经过时间取自开始和结束事件。\n\n" +
            history?.snapshot.orEmpty().ifBlank { "暂无记录" }
    }
    private val voices = LinkedHashMap<String, Voice>()
    fun lyrics(id: Long, song: LyricSong) {
        if (!installed || !options.vocals || id <= 0) return
        val first = song.lines.firstOrNull { it.main.text.isNotBlank() && it.end > it.begin } ?: return
        val last = song.lines.lastOrNull { it.main.text.isNotBlank() && it.end > it.begin } ?: return
        synchronized(voices) {
            voices.remove(id.toString())
            if (last.end > first.begin && first !== last) voices[id.toString()] = Voice(first.begin / 1000.0, last.end / 1000.0)
            voices[id.toString()]?.let { memory?.lyrics(id.toString(),it) }
            if (voices.size > 32) voices.remove(voices.keys.first())
        }
    }

    private fun readCache(file: File): Map<String,Feature> {
        if (!file.isFile || file.length() !in 1L..2_000_000L) return emptyMap()
        val data = JSONObject(file.readText())
        val result = HashMap<String,Feature>()
        for (id in data.keys()) {
            if (result.size >= 4000) break
            val row = data.optJSONObject(id) ?: continue
            fun number(name: String) = row.optDouble(name).takeIf { it in 0.0..1.0 }
            result[id] = Feature(row.optString("key", "").ifBlank { null }, number("energy"), number("danceability"))
        }
        return result
    }

    fun install(file: File) {
        val scope = PluginScope()
        try {
            val loader = requireNotNull(MediaRuntime.context.javaClass.classLoader)
            fun type(name: String) = loader.loadClass("dev.amenhancer.module.automix." + name)
            val linkName = "dev.amenhancer.module.hook.CoreMixLink"
            val custom = runCatching { loader.loadClass(linkName) }.getOrNull()
            val stock = if (custom == null && runCatching {
                    loader.loadClass("dev.amenhancer.module.hook.AutoMixPlayback\$PlanningInputs")
                }.isSuccess) StockMixAdapter(loader, scope) else null
            val link = custom ?: stock?.javaClass
            val analysis = if (stock != null) StockMixAdapter.Side::class.java else if (link == null) type("AutoMixAnalysis") else loader.loadClass(linkName + "\$Side")
            val plan = if (stock != null) StockMixAdapter.Window::class.java else if (link == null) type("AutoMixPlan") else loader.loadClass(linkName + "\$Window")
            val d = java.lang.Double.TYPE
            val smart = stock?.method ?: link?.getDeclaredMethod("smartPlan",d,d,analysis,analysis,plan) ?: type("AutoMixPlanner").getDeclaredMethod("smartPlan", d,d,analysis,analysis,java.lang.Boolean.TYPE)
            check(stock != null || smart.returnType == plan)
            val constructor = plan.getDeclaredConstructor(d,d,d,d,d).apply { isAccessible = true }
            fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
            val fields = listOf("outgoingStart","incomingStart","duration","outgoingEndRate","incomingStartRate").map { plan.field(it) }
            val beats = analysis.field("beats")
            val bars = analysis.field("bars")
            val beginning = analysis.field("beginningBpm")
            val ending = analysis.field("endingBpm")
            val main = analysis.field("mainBpm")
            val curve = runCatching { analysis.field("loudness") }.getOrNull()
            val step = runCatching { analysis.field("loudnessStep") }.getOrNull()
            @Suppress("UNCHECKED_CAST")
            fun grid(item: Any, outgoing: Boolean) = Grid(beats.get(item) as List<Double>, bars.get(item) as List<Double>,
                ((if (outgoing) ending else beginning).get(item) ?: main.get(item)) as? Double,
                curve?.get(item) as? List<Double> ?: emptyList(), step?.getDouble(item) ?: 0.0)
            val store = if (options.cache) MixMemory(File(file.parentFile,DATABASE)) { readCache(file) } else null
            memory=store
            scope.onClose { store?.close(); if (memory === store) memory=null }
            data class Bound(val key:String,val sample:MixMemory.Sample?)
            val ids = ArrayDeque<Pair<WeakReference<Any>,Bound>>()
            val sideFields = if (link == null) emptyMap() else listOf("catalog","duration","contextKey","genre",
                "key","energy","dance","first","last").associateWith { analysis.field(it) }
            fun Any.side(name:String) = sideFields[name]?.get(this)
            fun region(item:Any):Voice? {
                val start = item.side("first") as? Double ?: return null
                val end = item.side("last") as? Double ?: return null
                return if (start >= 0 && end > start) Voice(start,end) else null
            }
            fun extra(item:Any) = Feature(item.side("key") as? String,
                (item.side("energy") as? Double)?.takeIf { it in 0.0..1.0 },
                (item.side("dance") as? Double)?.takeIf { it in 0.0..1.0 })
            fun id(item: Any):Bound? {
                if (link==null) return synchronized(ids) { ids.lastOrNull { it.first.get() === item }?.second }
                val key = item.side("catalog") as? String ?: return null
                return Bound(key,store?.learn(key,item.side("duration") as Double,grid(item,true),grid(item,false),
                    extra(item),region(item) ?: synchronized(voices) { voices[key] }))
            }
            // Associate by analysis object identity only. Missing IDs never inherit the playing song.
            if (link==null) runCatching {
                val playback = loader.loadClass("dev.amenhancer.module.hook.AutoMixPlayback")
                val method = playback.declaredMethods.single { it.name == "analysis" && it.returnType == analysis && it.parameterCount == 2 }
                val catalog = method.parameterTypes[1].field("catalog")
                val duration = method.parameterTypes[1].field("duration")
                val media = method.parameterTypes[1].field("item")
                val probe = if (store==null) null else runCatching { MixRawProbe().also { it.install(scope) } }.getOrNull()
                MediaRuntime.observeMethod(method, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param:MethodHookParam) {
                        probe?.begin(media.get(param.args[1]) ?: return)
                    }
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val extra = probe?.finish()
                        val item = param.result ?: return
                        val key = catalog.get(param.args[1]) as? String ?: return
                        val sample = store?.learn(key,duration.getDouble(param.args[1]),grid(item,true),grid(item,false),
                            extra,synchronized(voices) { voices[key] })
                        synchronized(ids) {
                            if (ids.size >= 12) ids.removeFirst()
                            ids.addLast(WeakReference(item) to Bound(key,sample))
                        }
                    }
                }, scope)
            }.onFailure { MediaRuntime.log("AutoMix 仅使用宿主节拍数据", it) }
            val application = MediaRuntime.context.application
            val log = HostMixHistory { File(application.getExternalFilesDir(null) ?: file.parentFile, "tcrrry_mix_history.txt") }
            history = log
            scope.onClose { log.close(); if (history === log) history = null }
            val pending = ArrayDeque<Pair<WeakReference<Any>,HostMixHistory.Entry>>()
            val pairEntries = object : LinkedHashMap<Any, HostMixHistory.Entry>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, HostMixHistory.Entry>?): Boolean = size > 16
            }
            var playing: HostMixHistory.Entry? = null
            var playingId: Any? = null
            runCatching {
                val playback = loader.loadClass("dev.amenhancer.module.hook.AutoMixPlayback")
                val event = playback.declaredMethods.single { it.name == "event" && it.parameterCount == 5 }
                val mix = event.parameterTypes[0].field("mix")
                val candidateField = runCatching { event.parameterTypes[0].field("candidate") }.getOrNull()
                val candidateDecisionField = runCatching {
                    candidateField?.type?.field(if (link == null) "plan" else "decision")
                }.getOrNull()
                val selected = mix.type.field(if (link==null) "plan" else "decision")
                val marker = if (link==null || stock!=null) null else selected.type.field("pluginWindow")
                fun resolvePendingEntry(selectedObject: Any?): HostMixHistory.Entry? {
                    if (selectedObject == null) return null
                    val key = if (marker == null) selectedObject else marker.get(selectedObject) ?: return null
                    return synchronized(pending) {
                        pending.lastOrNull { it.first.get() === key }?.second
                    }
                }
                MediaRuntime.observeMethod(event, object : PluginMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val eventName = param.args[2] as? String ?: return
                        val pairId = param.args[1]
                        val detail = param.args.getOrNull(3) as? String
                        when (eventName) {
                            "planReady" -> {
                                if (pairId == null || candidateField == null || candidateDecisionField == null) return
                                val candObj = candidateField.get(param.args[0]) ?: return
                                val candDecision = candidateDecisionField.get(candObj) ?: return
                                val matched = resolvePendingEntry(candDecision) ?: return
                                synchronized(pairEntries) { pairEntries[pairId] = matched }
                            }
                            "skip" -> {
                                if (pairId == null) return
                                val matched = synchronized(pairEntries) { pairEntries.remove(pairId) } ?: return
                                if (matched.started >= 0L) return
                                val reason = describeEventDetail(detail)
                                val label = if (reason.isNotEmpty()) "跳过($reason)" else "跳过"
                                log.update(matched, label)
                                if (recent?.decision == matched.decision && recent?.state == RecordState.PLANNED) {
                                    recent = Record(matched.decision, RecordState.SKIPPED, reason)
                                }
                            }
                            "abort", "complete" -> if (playingId == pairId) {
                                val done = eventName == "complete"
                                val reason = if (done) "" else describeEventDetail(detail)
                                if (done) playing?.let { e ->
                                    e.ticket?.let { store?.completed(it,e.decision) }
                                }
                                val statusText = when {
                                    done -> "完成"
                                    reason.isNotEmpty() -> "中断($reason)"
                                    else -> "中断"
                                }
                                playing?.let { e ->
                                    log.update(e, statusText)
                                    recent = Record(
                                        e.decision,
                                        if (done) RecordState.COMPLETED else RecordState.ABORTED,
                                        reason,
                                    )
                                }
                                if (pairId != null) synchronized(pairEntries) { pairEntries.remove(pairId) }
                                active = null
                                playing = null
                                playingId = null
                            }
                            "start" -> {
                                active = null
                                val selectedObject = selected.get(mix.get(param.args[0]) ?: return) ?: return
                                val key = if (marker==null) selectedObject else marker.get(selectedObject) ?: return
                                val entry = synchronized(pending) {
                                    pending.lastOrNull { it.first.get() === key }?.second
                                } ?: run {
                                    if (link!=null || detail == "smart") return
                                    val planNow = Plan(fields[0].getDouble(key),fields[1].getDouble(key),
                                        fields[2].getDouble(key),fields[3].getDouble(key),fields[4].getDouble(key))
                                    val fallback = HostMixPolicy.Decision(planNow,"宿主兜底或未关联计划")
                                    HostMixHistory.Entry(fallback,"宿主 · ${fallback.badge} · ${fallback.reason}")
                                }
                                playingId = pairId
                                playing = entry
                                log.update(entry,"开始")
                                val decision = entry.decision
                                active = decision
                                recent = Record(decision, RecordState.STARTED)
                            }
                        }
                    }
                },scope)
                HostMixBadge.install(loader,scope) { active }
            }.onFailure { MediaRuntime.log("播放页混音提示不可用，保留设置页决策",it) }
            MediaRuntime.hookMethod(smart, object : PluginMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val o = options
                    if (!o.enabled || param.throwable != null) return
                    val base = param.result ?: return
                    val request = if (stock != null) stock.readPlan(param.thisObject ?: return, base,
                        param.args[1] as Long) ?: return else null
                    val old = request?.window ?: base
                    val a = request?.a ?: param.args[2] ?: return
                    val b = request?.b ?: param.args[3] ?: return
                    val ax = id(a)
                    val byId = id(b)
                    val x = ax?.key
                    val y = byId?.key
                    val sa = ax?.sample?.song
                    val sb = byId?.sample?.song
                    val l = sa?.info ?: if (o.cache && link!=null) extra(a) else null
                    val r = sb?.info ?: if (o.cache && link!=null) extra(b) else null
                    val v = synchronized(voices) { (region(a) ?: voices[x] ?: sa?.voice) to (region(b) ?: voices[y] ?: sb?.voice) }
                    val coreKey = a.side("contextKey") as? String
                    val nativeFallback = coreKey?.contains("/Fallback") == true
                    fun value(i: Int) = fields[i].getDouble(old)
                    val p = Plan(value(0),value(1),value(2),value(3),value(4))
                    val ga = grid(a,true).let { it.copy(bpm=it.bpm ?: sa?.end,cachedDb=sa?.tail) }
                    val gb = grid(b,false).let { it.copy(bpm=it.bpm ?: sb?.start,cachedDb=sb?.head) }
                    val end = request?.a?.duration ?: param.args[0] as Double
                    val next = request?.b?.duration ?: param.args[1] as Double
                    val lookup = store?.lookup(x,y,ax?.sample,byId?.sample,buildString {
                        append("2|$o|$p|$end|$next|${coreKey ?: param.args[4]}|$v|$l|$r")
                        append("|${a.side("genre")}|${b.side("genre")}")
                        fun gridKey(g:Grid,tail:Boolean) {
                            append("|${g.bpm}|${g.step}|${g.cachedDb}|${g.db.size}")
                            for ((list,n) in listOf(g.db to 32,g.beats to 64,g.bars to 24)) {
                                val size=minOf(n,list.size)
                                val offset=if (tail) list.size-size else 0
                                append('|').append(list.subList(offset,offset+size).hashCode())
                            }
                        }
                        gridKey(ga,true); gridKey(gb,false)
                    })
                    val decision = lookup?.prior ?: when {
                        nativeFallback -> HostMixPolicy.Decision(p,"保留宿主安全过渡")
                        else -> {
                            val tuned = HostMixPolicy.decide(o,p,end,next,ga,gb,l,r,v.first,v.second)
                            when {
                                link==null || tuned.plan == p -> tuned
                                o.smart && !o.manual && o.blend>=1 && tuned.plan.length >= .70*p.length ->
                                    HostMixPolicy.Decision(p,"保留原版双轨效果")
                                else -> tuned.copy(plan=tuned.plan.copy(a=1.0,b=1.0),reason=tuned.reason+" · 等功率")
                            }
                        }
                    }
                    val t = decision.plan
                    val key = when {
                        t == p -> base
                        stock != null && request != null -> stock.apply(base, request,
                            StockMixAdapter.Window(t.out,t.into,t.length,t.a,t.b)) ?: return
                        else -> constructor.newInstance(t.out,t.into,t.length,t.a,t.b)
                    }
                    if (!scope.isActive || options != o) return
                    val mode = when {
                        o.manual -> "手动 ${o.seconds}秒/提前${o.lead}秒/灵敏度${o.sensitivity}%"
                        o.smart -> listOf("克制","稍轻","均衡","稍强","沉浸")[o.blend.coerceIn(-2,2)+2]
                        else -> listOf("更早","稍早","正常","稍晚","更晚")[o.timingBias.coerceIn(-2,2)+2] +
                            "/" + listOf("宽松","稍宽","正常","稍严","严格")[o.strictness.coerceIn(-2,2)+2]
                    }
                    val cache = when {
                        !o.cache -> "关闭"
                        !o.manual && !o.smart && o.timingBias == -2 && o.strictness == -2 -> "直通"
                        l == null || r == null -> if (l == null && r == null) "未命中" else "仅单曲"
                        else -> listOfNotNull(
                            if (l.key != null && r.key != null) "调性" else null,
                            if (l.energy != null && r.energy != null) "能量" else null,
                            if (l.dance != null && r.dance != null) "律动" else null
                        ).joinToString("/").ifBlank { "无共同特征" }
                    }
                    fun sec(value: Double) = kotlin.math.round(value * 10) / 10
                    val line = (coreKey?.let { it.substringBefore("/")+ " · 风格" + it.substringAfter("/").substringBefore("/") + " · " } ?: "") + "$mode · ${sec(p.length)}→${sec(t.length)}秒 · ${decision.reason} · " +
                        "提前${sec(end-t.out)}秒 · 前奏跳过${sec(t.into)}秒 · " +
                        "BPM ${ga.bpm?.toInt() ?: "?"}/${gb.bpm?.toInt() ?: "?"} · " +
                        "响度${listOf(ga.db,gb.db).count { it.isNotEmpty() }}/2 · 歌词${listOfNotNull(v.first,v.second).size}/2 · 缓存$cache"
                    val suffix = when {
                        lookup == null -> ""
                        lookup.prior != null -> " · 配对复用"
                        lookup.ticket == null -> " · 未识别配对"
                        else -> " · 单曲命中 ${lookup.hits}/2 · 新计划"
                    }
                    val entry = HostMixHistory.Entry(decision,line+suffix,lookup?.ticket)
                    log.update(entry,"计划")
                    synchronized(pending) {
                        if (pending.size >= 16) pending.removeFirst()
                        pending.addLast(WeakReference(key) to entry)
                    }
                    recent = Record(decision, RecordState.PLANNED)
                    if (key !== base) param.result = key
                    applied = true
                }
            }, scope)
            scope.onClose {
                active = null
                recent = null
                installed = false
                applied = false
                synchronized(voices) { voices.clear() }
            }
            scope.activate()
            installed = true
        } catch (e: Exception) {
            scope.close()
            MediaRuntime.log("AM++ 智能混音增强不可用，保留宿主计划", e)
        }
    }
}
