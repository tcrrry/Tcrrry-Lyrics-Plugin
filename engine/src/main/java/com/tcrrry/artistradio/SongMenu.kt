package com.tcrrry.artistradio

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Pure slot coordination logic for multi-plugin coexistence on AM 1635's `gh` ActionSheet adapter.
 *
 * When another plugin (e.g. `Tcrrry-Lyrics-Plugin`'s `PlaylistActionSheetMenu`) also injects extra
 * rows into `gh.getItemCount()` / `gh.getItemAtIndex(int)`, that plugin calls `adapter.getItemCount()`
 * from inside `getItemAtIndex` (`readNativeItemCount`) expecting the native count `N`.
 *
 * By skipping our `+1` during nested foreign count probes while always serving the final slot
 * (`totalCount - 1`), both plugins occupy disjoint indices `[N .. N+L-1]` and `[N+L]` in ANY load order.
 */
internal object ActionSheetSlotPolicy {
    fun createIndex(command:Int, contentType:Int):Int =
        if(command<0) -1 else command + if(contentType in 55..58) 0 else 1

    fun shouldAddRowToCount(
        isEligibleTarget: Boolean,
        readingOwnTotal: Boolean,
        insideForeignItemProbe: Boolean,
    ): Boolean {
        if (!isEligibleTarget) return false
        if (readingOwnTotal) return true
        return !insideForeignItemProbe
    }

    fun isOurRowIndex(index: Int, nativeCommandsSize: Int, totalCountWithOurs: Int): Boolean {
        if (index < nativeCommandsSize) return false
        return totalCountWithOurs > 0 && index == totalCountWithOurs - 1
    }
}

/**
 * Crisp SF-Symbol-weight vector-drawn menu icon (music sliders) with full tint & ConstantState support,
 * matching native AM 1635 ActionSheet rows and `Tcrrry-Lyrics-Plugin`'s iOS glass floating menu.
 */
private class QuickActionsMenuIconDrawable(private var tintColor: Int = Color.WHITE) : Drawable() {
    private var tintList: ColorStateList? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.STROKE
        strokeWidth = 1.85f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tintColor
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat().coerceAtLeast(1f)
        val h = bounds.height().toFloat().coerceAtLeast(1f)
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(w / 24f, h / 24f)

        // Radio waves around a three-bar waveform, using the native menu tint.
        for (r in listOf(7f,10.3f)) {
            val oval=android.graphics.RectF(12f-r,12f-r,12f+r,12f+r)
            canvas.drawArc(oval,-42f,84f,false,paint)
            canvas.drawArc(oval,138f,84f,false,paint)
        }
        canvas.drawLine(9f,10f,9f,14f,paint)
        canvas.drawLine(12f,7.6f,12f,16.4f,paint)
        canvas.drawLine(15f,10f,15f,14f,paint)

        canvas.restoreToCount(save)
    }

    private fun updateColor(color: Int) {
        tintColor = color
        paint.color = color
        fillPaint.color = color
        invalidateSelf()
    }

    override fun setTint(tintColor: Int) {
        tintList = null
        updateColor(tintColor)
    }

    override fun setTintList(tint: ColorStateList?) {
        tintList = tint
        if (tint != null) {
            updateColor(tint.getColorForState(state, tint.defaultColor))
        }
    }

    override fun isStateful(): Boolean = tintList?.isStateful == true

    override fun onStateChange(state: IntArray): Boolean {
        val list = tintList ?: return false
        val next = list.getColorForState(state, list.defaultColor)
        if (next != tintColor) {
            updateColor(next)
            return true
        }
        return false
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        fillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = 24
    override fun getIntrinsicHeight(): Int = 24
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getConstantState(): ConstantState = object : ConstantState() {
        override fun newDrawable(): Drawable = QuickActionsMenuIconDrawable(tintColor).also {
            if (tintList != null) it.setTintList(tintList)
        }
        override fun getChangingConfigurations(): Int = 0
    }
}

/**
 * Injects 「高级电台」 directly as a native menu row inside Apple Music 7.1.0 (1635)'s
 * ActionSheet (`gh` / `qg`), so it works uniformly inside BOTH:
 * 1. Native Apple Music three-dot ActionSheet (Now Playing, Library, Playlists, Albums, Search, Radio)
 * 2. `Tcrrry-Lyrics-Plugin`'s floating iOS liquid glass three-dot menu (which reads `gh` directly)
 */
internal class SongMenu(val app: ArtistRadio) {
    companion object {
        internal const val QUICK_ROW_ID = "tcrrry_artist_radio_quick_menu_row"
        internal const val QUICK_ROW_LABEL = "高级电台"
    }

    private val movedRows=mutableListOf<Pair<java.lang.ref.WeakReference<Any>,Int>>()
    private val dispatching=ThreadLocal<Boolean>()
    private val readingOwnTotal = ThreadLocal<Boolean>()

    private class ActionSheetContract(loader: ClassLoader) {
        val baseContentItemClass: Class<*> = loader.loadClass("com.apple.android.music.model.BaseContentItem")
        val basePlaybackItemClass: Class<*>? = runCatching { loader.loadClass("com.apple.android.music.model.BasePlaybackItem") }.getOrNull()
        val playbackItemClass: Class<*>? = runCatching { loader.loadClass("com.apple.android.music.model.PlaybackItem") }.getOrNull()
        val playlistItemClass: Class<*>? = runCatching { loader.loadClass("com.apple.android.music.model.PlaylistCollectionItem") }.getOrNull()
        val albumItemClass: Class<*>? = runCatching { loader.loadClass("com.apple.android.music.model.AlbumCollectionItem") }.getOrNull()
        val delegatingClass: Class<*>? = runCatching { loader.loadClass("com.apple.android.music.model.extensions.DelegatingCollectionItemView") }.getOrNull()
        val delegatingItemField: Field? = runCatching {
            delegatingClass?.getDeclaredField("item")?.apply { isAccessible = true }
        }.getOrNull()

        val collectionItemViewClass: Class<*> = loader.loadClass("com.apple.android.music.model.CollectionItemView")
        val adapterClass: Class<*> = loader.loadClass("gh")
        val adapterContextField: Field = adapterClass.getDeclaredField("a").apply { isAccessible = true }
        val adapterTargetField: Field = adapterClass.getDeclaredField("b").apply { isAccessible = true }
        val adapterCommandsField: Field? = runCatching { adapterClass.getDeclaredField("c").apply { isAccessible = true } }.getOrNull()
        val makeNative=runCatching {
            adapterClass.getDeclaredMethod("a",Context::class.java,loader.loadClass("rh"),collectionItemViewClass)
                .apply { isAccessible=true }
        }.getOrNull()
        val commandsAtClick=runCatching { loader.loadClass("qg").getDeclaredField("O").apply { isAccessible=true } }.getOrNull()
        val getItemCountMethod: Method = adapterClass.getDeclaredMethod("getItemCount").apply { isAccessible = true }
        val getItemAtIndexMethod: Method = adapterClass.getDeclaredMethod("getItemAtIndex", Integer.TYPE).apply { isAccessible = true }

        val clickHandlerClass: Class<*> = loader.loadClass("qg")
        val fragmentClass: Class<*> = loader.loadClass("com.apple.android.music.common.actionsheet.ActionSheetDialogFragment")
        val clickFragmentField: Field = clickHandlerClass.getDeclaredField("N").apply { isAccessible = true }
        val clickTargetField: Field = clickHandlerClass.getDeclaredField("Q").apply { isAccessible = true }
        val clickMethod: Method = clickHandlerClass.getDeclaredMethod(
            "w",
            Integer.TYPE,
            View::class.java,
            collectionItemViewClass,
        ).apply { isAccessible = true }
        val dismissMethod: Method = fragmentClass.getDeclaredMethod("dismiss").apply { isAccessible = true }
        val getDialogMethod: Method? = runCatching { fragmentClass.getMethod("getDialog") }.getOrNull()
        val getActivityMethod: Method? = runCatching { fragmentClass.getMethod("getActivity") }.getOrNull()

        val commonHeaderClass: Class<*> = loader.loadClass("com.apple.android.music.model.CommonHeaderCollectionItem")
        val commonHeaderCtor: Constructor<*> = commonHeaderClass.getDeclaredConstructor(String::class.java, Drawable::class.java).apply {
            isAccessible = true
        }
        val setEnabledMethod: Method = commonHeaderClass.getDeclaredMethod("setEnabled", java.lang.Boolean.TYPE).apply {
            isAccessible = true
        }
        val setIdMethod: Method = baseContentItemClass.getDeclaredMethod("setId", String::class.java).apply {
            isAccessible = true
        }
        val getIdMethod: Method = baseContentItemClass.getDeclaredMethod("getId").apply {
            isAccessible = true
        }
    }

    private fun callTargetType(contract: ActionSheetContract, target: Any?): Int? =
        (call(target, "getContentType") as? Number)?.toInt()
            ?: (call(unwrapTarget(contract, target), "getContentType") as? Number)?.toInt()

    fun attach(out: MutableList<PluginRegistration>) {
        val contract = ActionSheetContract(app.host.hostClassLoader)

        out += app.host.hooks.hook(contract.getItemCountMethod, false, object : PluginHook {
            override fun after(call: PluginCall) {
                if (app.stopped || call.throwable != null || com.tcrrry.lyrics.engine.hook.StandaloneActionSheetGuard.isActive()) return
                val adapter = call.receiver ?: return
                val count = call.result as? Int ?: return
                val target = runCatching { contract.adapterTargetField.get(adapter) }.getOrNull()
                val eligible = isSongQuickActionTarget(contract, target)
                val ownRead = readingOwnTotal.get() == true
                val foreignProbe = if (ownRead) false else isNestedForeignCountProbe()
                if (ActionSheetSlotPolicy.shouldAddRowToCount(eligible, ownRead, foreignProbe)) {
                    call.returnResult(count + 1)
                }
            }
        })

        out += app.host.hooks.hook(contract.getItemAtIndexMethod, false, object : PluginHook {
            override fun before(call: PluginCall) {
                if (app.stopped || com.tcrrry.lyrics.engine.hook.StandaloneActionSheetGuard.isActive()) return
                val adapter = call.receiver ?: return
                val index = call.arguments?.firstOrNull() as? Int ?: return
                val commands=runCatching { contract.adapterCommandsField?.get(adapter) as? List<*> }.getOrNull() ?: return
                val nativeCommands = commands.size
                val target = runCatching { contract.adapterTargetField.get(adapter) }.getOrNull()
                if (!isSongQuickActionTarget(contract, target)) return
                val command=commands.indexOfFirst { (it as? Enum<*>)?.name=="CREATE_STATION" }
                val content = callTargetType(contract, target)
                val swap=if(contract.makeNative!=null && contract.commandsAtClick!=null && content!=null)
                    ActionSheetSlotPolicy.createIndex(command,content) else -1
                if(index!=swap && (index<nativeCommands ||
                    !ActionSheetSlotPolicy.isOurRowIndex(index,nativeCommands,readTotalCount(contract,adapter)))) return
                val ctx = (runCatching { contract.adapterContextField.get(adapter) as? Context }.getOrNull())
                    ?: app.host.application
                runCatching {
                    if(swap>=0 && index!=swap) {
                        val original=contract.makeNative!!.invoke(adapter,ctx,commands[command],target) ?: return
                        synchronized(movedRows) {
                            movedRows.removeAll { it.first.get()==null }
                            movedRows.add(java.lang.ref.WeakReference(original) to swap)
                        }
                        call.returnResult(original)
                    } else call.returnResult(createQuickMenuItem(contract, ctx))
                }.onFailure { err ->
                    app.host.log("ArtistRadio ActionSheet item creation failed", err)
                }
            }
        })

        out += app.host.hooks.hook(contract.clickMethod, false, object : PluginHook {
            override fun before(call: PluginCall) {
                val handler = call.receiver ?: return
                val args = call.arguments ?: return
                if (args.size < 3) return
                val clickedItem = args[2] ?: return
                if(dispatching.get()==true) return
                val original=synchronized(movedRows) {
                    movedRows.lastOrNull { it.first.get()===clickedItem }?.second
                }
                if(original!=null) {
                    call.returnResult(null)
                    val commands=contract.commandsAtClick?.get(handler) as? List<*> ?: return
                    val command=commands.indexOfFirst { (it as? Enum<*>)?.name=="CREATE_STATION" }
                    val type = callTargetType(contract, contract.clickTargetField.get(handler)) ?: return
                    if(ActionSheetSlotPolicy.createIndex(command,type)!=original) return
                    dispatching.set(true)
                    try { contract.clickMethod.invoke(handler,original,args[1],clickedItem) }
                    catch(e:Exception) { app.host.log("Station dispatch failed",e) }
                    finally { dispatching.remove() }
                    return
                }
                if (!contract.baseContentItemClass.isInstance(clickedItem)) return
                val itemId = runCatching { contract.getIdMethod.invoke(clickedItem) as? String }.getOrNull()
                if (itemId != QUICK_ROW_ID) return

                // Always consume our injected item click before native dispatch.
                call.returnResult(null)

                val clickedView = args[1] as? View
                val originRect = clickedView?.let { captureOriginRect(it) }
                val rawTarget = runCatching { contract.clickTargetField.get(handler) }.getOrNull()
                val fragment = runCatching { contract.clickFragmentField.get(handler) }.getOrNull()
                val actionSheetDialog = fragment?.let { runCatching { contract.getDialogMethod?.invoke(it) as? Dialog }.getOrNull() }
                val activity = resolveHostActivity(clickedView, fragment, contract)

                // Dismiss the native/glass three-dot menu first so PixelCopy blurs the clean page behind it.
                if (fragment != null) {
                    runCatching { contract.dismissMethod.invoke(fragment) }
                }
                if (activity == null || activity.isFinishing || activity.isDestroyed) {
                    app.toast("请从 Apple Music 主界面打开快捷操作")
                    return
                }

                val resolvedPair = extractSongAndArtist(contract, rawTarget)
                waitForActionSheetDismissed(activity, actionSheetDialog) {
                    if (app.stopped || activity.isFinishing || activity.isDestroyed) return@waitForActionSheetDismissed
                    if (resolvedPair != null) {
                        val (artist, track) = resolvedPair
                        app.register(artist)
                        openQuickSheet(activity, originRect, artist, track)
                    } else {
                        openCurrent(activity, originRect)
                    }
                }
            }
        })
    }

    /** Fallback entry from Artist Radio home card ("正在播放 · 快捷操作"). */
    fun openCurrent(anchor: View) {
        val activity = RadioTheme.unwrapActivity(anchor.context) ?: app.currentHostActivity()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            app.toast("请先打开 Apple Music 主界面")
            return
        }
        val origin = captureOriginRect(anchor)
        openCurrent(activity, origin)
    }

    /** Direct entry from standalone player's "..." action sheet ("高级电台"). */
    fun openCurrent(activity: Activity, anchor: View?) {
        if (activity.isFinishing || activity.isDestroyed) {
            app.toast("请先打开 Apple Music 主界面")
            return
        }
        val origin = anchor?.let(::captureOriginRect)
        openCurrent(activity, origin)
    }

    private fun openCurrent(activity: Activity, originRect: Rect?) {
        app.player.playbackTrack { t ->
            if (t == null) {
                app.toast("请先播放一首 Apple Music 歌曲")
                return@playbackTrack
            }
            if (app.stopped || activity.isFinishing || activity.isDestroyed) return@playbackTrack
            val artist = app.findArtistByIdOrName(t.aid, t.name) ?: Artist(t.aid, t.name, t.art, example = t.id)
            app.register(artist)
            openQuickSheet(activity, originRect, artist, t)
        }
    }

    private fun openQuickSheet(activity: Activity, originRect: Rect?, artist: Artist, track: Track) {
        val decor = activity.window?.decorView ?: return
        runCatching {
            RadioDialogMotion.withOrigin(originRect) {
                QuickSheet(app, activity, decor, artist, track) { show(activity, decor, artist) }.open()
            }
        }.onFailure { err ->
            app.host.log("ArtistRadio QuickSheet open failed", err)
            app.toast("无法打开快捷面板")
        }
    }

    private fun waitForActionSheetDismissed(
        activity: Activity,
        sheetDialog: Dialog?,
        attempt: Int = 0,
        onReady: () -> Unit,
    ) {
        if (app.stopped || activity.isFinishing || activity.isDestroyed) return
        val stillShowing = sheetDialog?.isShowing == true
        if (attempt == 0 && stillShowing) {
            app.main.postDelayed({ waitForActionSheetDismissed(activity, sheetDialog, 1, onReady) }, 140L)
        } else if (stillShowing && attempt < 7) {
            app.main.postDelayed({ waitForActionSheetDismissed(activity, sheetDialog, attempt + 1, onReady) }, 35L)
        } else {
            // One animation frame after dismissal ensures the host window surface is clean for PixelCopy.
            app.main.postDelayed({ onReady() }, if (attempt == 0) 80L else 32L)
        }
    }

    private fun isNestedForeignCountProbe(): Boolean =
        Thread.currentThread().stackTrace.any { frame ->
            frame.methodName == "readNativeItemCount" || frame.methodName == "getItemAtIndex"
        }

    private fun readTotalCount(contract: ActionSheetContract, adapter: Any): Int {
        readingOwnTotal.set(true)
        return try {
            (contract.getItemCountMethod.invoke(adapter) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        } finally {
            readingOwnTotal.remove()
        }
    }

    private fun createQuickMenuItem(contract: ActionSheetContract, ctx: Context): Any {
        val dark = RadioTheme.isDark(ctx)
        val icon = QuickActionsMenuIconDrawable(if (dark) Color.WHITE else 0xFF1C1C1E.toInt())
        val item = contract.commonHeaderCtor.newInstance(QUICK_ROW_LABEL, icon)
        contract.setEnabledMethod.invoke(item, true)
        contract.setIdMethod.invoke(item, QUICK_ROW_ID)
        return item
    }

    private fun unwrapTarget(contract: ActionSheetContract, rawTarget: Any?): Any? {
        var cur = rawTarget ?: return null
        val delClass = contract.delegatingClass ?: return cur
        val delField = contract.delegatingItemField ?: return cur
        repeat(4) {
            if (!delClass.isInstance(cur)) return cur
            val inner = runCatching { delField.get(cur) }.getOrNull() ?: return cur
            if (inner === cur) return cur
            cur = inner
        }
        return cur
    }

    private fun isSongQuickActionTarget(contract: ActionSheetContract, rawTarget: Any?): Boolean {
        val unwrapped = unwrapTarget(contract, rawTarget) ?: return false
        if (contract.playlistItemClass?.isInstance(unwrapped) == true) return false
        if (contract.albumItemClass?.isInstance(unwrapped) == true) return false
        if (call(unwrapped, "isFolder") == true ||
            call(unwrapped, "isLiveRadio") == true ||
            call(unwrapped, "hasVideo") == true
        ) return false
        val simple = unwrapped.javaClass.simpleName
        if (simple in setOf("BaseShow", "MusicVideo", "Trailer", "ArtistCollectionItem", "StationCollectionItem")) {
            return false
        }
        if (contract.basePlaybackItemClass?.isInstance(unwrapped) == true ||
            contract.playbackItemClass?.isInstance(unwrapped) == true
        ) return true
        val hasSongId = sequenceOf("getSubscriptionStoreId", "getPlaybackStoreId", "getReportingAdamId", "getId")
            .map { value(unwrapped, it) }.any(::valid)
        val hasArtist = value(unwrapped, "getArtistName").isNotBlank() || value(unwrapped, "getSubTitle").isNotBlank()
        return hasSongId && hasArtist
    }

    private fun extractSongAndArtist(contract: ActionSheetContract, rawTarget: Any?): Pair<Artist, Track>? {
        val song = unwrapTarget(contract, rawTarget) ?: return null
        val tid = sequenceOf("getSubscriptionStoreId", "getPlaybackStoreId", "getId", "getReportingAdamId")
            .map { value(song, it) }.firstOrNull(::valid) ?: return null
        val artist = resolveArtistFromHostSong(song, tid) ?: return null
        val hostAlbum = value(song, "getAlbumTitle").ifBlank { value(song, "getCollectionName") }
        val hostAlbumId = sequenceOf("getAlbumSubscriptionStoreId", "getCollectionStoreId", "getStoreAlbumId", "getCollectionId")
            .map { value(song, it) }.firstOrNull(::valid).orEmpty()
        val hostArt = value(song, "getArtworkUrl")
        val existing = app.player.current?.takeIf { it.id == tid }
            ?: app.songs[artist.id]?.find { it.id == tid }
            ?: app.remote[artist.id]?.find { it.id == tid }
        val track = if (existing != null) {
            existing.copy(
                album = existing.album.ifBlank { hostAlbum },
                albumId = existing.albumId.ifBlank { hostAlbumId },
                art = existing.art.ifBlank { hostArt },
            )
        } else {
            Track(
                id = tid,
                title = value(song, "getTitle"),
                aid = artist.id,
                name = artist.name,
                album = hostAlbum,
                art = hostArt,
                albumId = hostAlbumId,
            )
        }
        return artist to track
    }

    private fun resolveHostActivity(clickedView: View?, fragment: Any?, contract: ActionSheetContract): Activity? {
        clickedView?.context?.let(RadioTheme::unwrapActivity)?.takeUnless { it.isFinishing || it.isDestroyed }?.let { return it }
        fragment?.let { runCatching { contract.getActivityMethod?.invoke(it) as? Activity }.getOrNull() }
            ?.takeUnless { it.isFinishing || it.isDestroyed }?.let { return it }
        return app.currentHostActivity()
    }

    private fun captureOriginRect(view: View): Rect? {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height).takeUnless { it.isEmpty }
    }

    /**
     * Checks BOTH `getArtistId` and `getArtistSubscriptionStoreId` and matches existing
     * registered artists by ID / alias / normalized name so block/weight actions always hit
     * the exact group member without splitting into duplicate `"n:..."` entries.
     */
    private fun resolveArtistFromHostSong(song: Any, tid: String): Artist? {
        val row = app.player.current?.takeIf { it.id == tid }
            ?: app.songs.values.asSequence().flatten().find { it.id == tid }
        if (row != null) {
            app.findArtistByIdOrName(row.aid, row.name)?.let { return it }
        }
        val rawName = value(song, "getArtistName").ifBlank { value(song, "getSubTitle") }
        if (rawName.isBlank()) return null
        val numericAid = sequenceOf("getArtistId", "getArtistSubscriptionStoreId", "getStoreArtistId", "getArtistStoreId")
            .map { value(song, it) }.firstOrNull(::valid).orEmpty()
        app.findArtistByIdOrName(numericAid, rawName)?.let { return it }
        val finalId = numericAid.ifBlank { "n:" + norm(rawName) }
        return Artist(finalId, rawName, example = tid)
    }

    private fun show(activity: Activity, anchor: View, a: Artist) {
        app.register(a)
            val gs = app.groups.filter { a.id !in it.members() }
            val choices = gs.map { station ->
                RadioDialogs.ChoiceItem(
                    title = station.name,
                    subtitle = "${station.active(app.global).size} 位歌手",
                )
            }
            RadioDialogs.showChoiceBubble(
                context = activity,
                title = "加入电台",
                subtitle = "将「${a.name}」添加到以下电台",
                choices = choices,
                extraAction = "＋ 新建「${a.name}」电台" to {
                    val created = Group().also {
                        it.name = a.name
                        it.select(a.id, true)
                        app.groups.add(0, it)
                    }
                    app.save()
                    app.refresh?.invoke()
                    app.toast("已创建并加入 ${created.name}")
                },
                backdropWindow = activity.window,
            ) { idx ->
                val dst = gs.getOrNull(idx) ?: return@showChoiceBubble
                dst.select(a.id, true)
                app.save()
                app.refresh?.invoke()
                app.toast("已加入 ${dst.name}")
            }
        }

}
