package com.tcrrry.lyrics.engine.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import com.tcrrry.lyrics.engine.config.TargetConfigClient
import com.tcrrry.lyrics.engine.lyrics.LyricsPreference
import com.tcrrry.lyrics.listentogether.ListenTogetherManager
import com.tcrrry.lyrics.lyrickt.LyricInkTheme
import com.tcrrry.lyrics.lyrickt.LyricLineSlot
import com.tcrrry.lyrics.lyrickt.LyricSong
import com.tcrrry.lyrics.lyrickt.LyricTypography
import com.tcrrry.lyrics.lyrickt.NativeLyricsView
import com.tcrrry.lyrics.lyrickt.TtmlLyricsParser
import com.tcrrry.lyrics.plugin.PluginLifetime
import com.tcrrry.lyrics.plugin.PluginStorage.pluginPreferences
import dev.amenhancer.plugin.api.AmppPlugin
import dev.amenhancer.plugin.api.PluginContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Mounts Tcrrry's own [NativeLyricsView] inside AM++ 1.7.6's standalone Compose player
 * ([dev.amenhancer.player.LyricHost] slot), keeping AM++'s player shell, fluid background,
 * liquid glass, and seek bar while restoring 100% of Tcrrry's lyrics rendering, static
 * pronunciation (no karaoke sweep), kanji kana, layout order, brightness, blur, and sources.
 */
internal class StandaloneLyricsViewBridge(
    private val currentSong: CurrentSongIdentityCache,
    private val config: TargetConfigClient,
) : AutoCloseable {
    private data class Document(val id: Long, val xml: String, val direct: Boolean)
    private data class ParseKey(val xml: String, val simplified: Boolean, val locale: String)

    private val main = Handler(Looper.getMainLooper())
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val scope = HookRegistrationScope()
    private val sessions = WeakHashMap<View, Session>()
    private val receivers = WeakHashMap<Any, Long>()
    private val typefaceTheme = HostLyricTypefaceTheme()
    private lateinit var hostTypography: HostLyricTypography
    private lateinit var appContext: Context
    private lateinit var hostClassLoader: ClassLoader
    private var lastActivity: WeakReference<Activity>? = null
    private var nextHostStyleRead = 0L
    private var hostStyle = HostLyricStyle()
    private var hostStyleJob: Job? = null

    @Volatile private var closed = false
    @Volatile private var installed = false
    @Volatile internal var shouldHoldNativeWhileLoading: ((Long) -> Boolean)? = null
    @Volatile internal var documentOverride: ((Long, String) -> String)? = null

    @Volatile internal var hostSelection: ((Long, HostLyricsDocument?) -> Unit)? = null
    internal val supportsHostSelection get() = receiverAccess?.sourceField != null
    private var acceptedHost: HostLyricsDocument? = null

    private var latestDirectDocument: Document? = null
    private var latestHostDocument: Document? = null
    private var waitingSongId: Long? = null
    private var releasedWaitingSongId: Long? = null
    private val releaseWaitingTimeout = Runnable {
        val expired = waitingSongId
        if (expired != null && !closed) {
            ModernXposedRuntime.log("Standalone LyricKt waiting gate expired song=$expired")
            onLookupExhausted(expired)
        }
    }
    private var warmKey: ParseKey? = null
    private var warmJob: Deferred<LyricSong>? = null

    private var hostAvailable = false
    private lateinit var lyricHostClass: Class<*>
    private lateinit var hostNativeLyricsClass: Class<*>
    private lateinit var hostOffsetField: Field
    private var hostThemeField: Field? = null
    private lateinit var hostTouchGetter: Method
    private lateinit var hostSwipeGetter: Method
    private lateinit var hostOnSeekGetter: Method
    private var hostOnLongPressGetter: Method? = null
    private lateinit var hostAcceptsInputGetter: Method
    private var hostSetMotionPaused: Method? = null
    private var hostTypographyAccess: HostTypographyAccess? = null
    private var receiverAccess: ReceiverAccess? = null

    private var nativeTranslationSelection: Boolean? = null
    private var nativePronunciationSelection: Boolean? = null

    val isActive: Boolean get() = installed && !closed

    private class HostTypographyAccess(type: Class<*>) {
        val mainTextSizeSp = type.getMethod("getMainTextSizeSp")
        val backgroundTextSizeSp = type.getMethod("getBackgroundTextSizeSp")
        val translationTextSizeSp = type.getMethod("getTranslationTextSizeSp")
        val pronunciationTextSizeSp = type.getMethod("getPronunciationTextSizeSp")
        val lineSpacingDp = type.getMethod("getLineSpacingDp")
        val leftContentInsetDp = type.getMethod("getLeftContentInsetDp")
        val rightContentInsetDp = type.getMethod("getRightContentInsetDp")
        val backgroundTranslationTextSizeSp = type.getMethod("getBackgroundTranslationTextSizeSp")
        val backgroundPronunciationTextSizeSp = type.getMethod("getBackgroundPronunciationTextSizeSp")
        val textSizeOffsetSp = type.getMethod("getTextSizeOffsetSp")
        val lineSpacingOffsetDp = type.getMethod("getLineSpacingOffsetDp")

        fun convert(source: Any): LyricTypography = LyricTypography(
            mainTextSizeSp = (mainTextSizeSp.invoke(source) as? Float)?.takeIf { it.isFinite() && it > 0f },
            backgroundTextSizeSp = (backgroundTextSizeSp.invoke(source) as? Float)?.takeIf { it.isFinite() && it > 0f },
            translationTextSizeSp = (translationTextSizeSp.invoke(source) as? Float)?.takeIf { it.isFinite() && it > 0f },
            pronunciationTextSizeSp = (pronunciationTextSizeSp.invoke(source) as? Float)?.takeIf { it.isFinite() && it > 0f },
            lineSpacingDp = (lineSpacingDp.invoke(source) as? Float)?.takeIf { it.isFinite() && it >= 0f },
            leftContentInsetDp = (leftContentInsetDp.invoke(source) as? Float)?.takeIf { it.isFinite() && it >= 0f },
            rightContentInsetDp = (rightContentInsetDp.invoke(source) as? Float)?.takeIf { it.isFinite() && it >= 0f },
            backgroundTranslationTextSizeSp = (backgroundTranslationTextSizeSp.invoke(source) as? Float)?.takeIf { it.isFinite() && it > 0f },
            backgroundPronunciationTextSizeSp = (backgroundPronunciationTextSizeSp.invoke(source) as? Float)?.takeIf { it.isFinite() && it > 0f },
            textSizeOffsetSp = (textSizeOffsetSp.invoke(source) as? Float)?.takeIf(Float::isFinite) ?: 0f,
            lineSpacingOffsetDp = (lineSpacingOffsetDp.invoke(source) as? Float)?.takeIf(Float::isFinite) ?: 0f,
        )
    }

    private class ReceiverAccess(loader: ClassLoader) {
        val receiverClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.StandaloneLyricsReceiver")
        val activityField: Field = receiverClass.getDeclaredField("activity").apply { isAccessible = true }
        val documentIdField = runCatching { receiverClass.getDeclaredField("documentId").apply { isAccessible = true } }.getOrNull()
        val sourceField = runCatching { receiverClass.getDeclaredField("source").apply { isAccessible = true } }.getOrNull()
        val xmlField: Field = receiverClass.getDeclaredField("xml").apply { isAccessible = true }
        val songField: Field = receiverClass.getDeclaredField("song").apply { isAccessible = true }
        val selectionField: Field = receiverClass.getDeclaredField("selection").apply { isAccessible = true }
        val changedField: Field = receiverClass.getDeclaredField("changed").apply { isAccessible = true }
        val selectionClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.LyricSelection")
        val selectionTranslationGetter: Method = selectionClass.getMethod("getTranslation")
        val selectionPronunciationGetter: Method = selectionClass.getMethod("getPronunciation")
        val selectionLayoutGetter: Method = selectionClass.getMethod("getLayout")
        val selectionCtor: Constructor<*> = selectionClass.getDeclaredConstructor(
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Enum::class.java,
        ).apply { isAccessible = true }
        val availableClass: Class<*> = loader.loadClass("dev.amenhancer.module.hook.PlaybackLyrics\$Available")
        val lyricSongClass: Class<*> = loader.loadClass("io.github.zennmn.lyrickt.LyricSong")
        val availableCtor: Constructor<*> = availableClass.getDeclaredConstructor(
            lyricSongClass,
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val stubTimedSong: Any = runCatching {
            val voiceClass = loader.loadClass("io.github.zennmn.lyrickt.LyricVoice")
            val lineClass = loader.loadClass("io.github.zennmn.lyrickt.LyricLine")
            val voice = voiceClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val lineCtor = lineClass.getDeclaredConstructor(
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                voiceClass,
                voiceClass,
                java.lang.Boolean::class.java,
                Boolean::class.javaPrimitiveType,
                java.lang.Long::class.java,
                java.lang.Long::class.java,
                String::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            val placeholderLine = lineCtor.newInstance(0L, 1_000L, voice, voice, null, false, null, null, "", "")
            val fullCtor = lyricSongClass.getDeclaredConstructor(
                String::class.java,
                Long::class.javaPrimitiveType,
                List::class.java,
                List::class.java,
                Map::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                Map::class.java,
            ).apply { isAccessible = true }
            fullCtor.newInstance(
                "Word",
                1_000L,
                listOf(placeholderLine),
                emptyList<Any>(),
                emptyMap<String, Long>(),
                false,
                false,
                "",
                emptyMap<String, Any>(),
            )
        }.getOrElse {
            lyricSongClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }
        val stubStaticSong: Any = lyricSongClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val acceptMethod: Method = receiverClass.declaredMethods.first { it.name == "accept" && it.parameterTypes.size == 5 }
        val snapshotMethod: Method? = runCatching {
            receiverClass.declaredMethods.firstOrNull { it.name == "snapshot" && it.parameterTypes.size == 4 }
        }.getOrNull()
        val hostTargetSongDetails: Method? = runCatching {
            loader.loadClass("dev.amenhancer.module.hook.TargetCurrentSong").getMethod("getDetails")
        }.getOrNull()
        val hostTargetSongItem: Method? = runCatching {
            loader.loadClass("dev.amenhancer.module.hook.TargetCurrentSong").getMethod("getItem")
        }.getOrNull()
        val hostDetailsId: Method? = runCatching {
            loader.loadClass("dev.amenhancer.module.CurrentSongDetails").getMethod("getAppleMusicId")
        }.getOrNull()
        val hostDetailsTitle: Method? = runCatching {
            loader.loadClass("dev.amenhancer.module.CurrentSongDetails").getMethod("getTitle")
        }.getOrNull()
        val hostDetailsArtist: Method? = runCatching {
            loader.loadClass("dev.amenhancer.module.CurrentSongDetails").getMethod("getArtist")
        }.getOrNull()
        val stateMethod: Method = receiverClass.getDeclaredMethod("state", Long::class.javaPrimitiveType, Bundle::class.java)
        val closeMethod: Method = receiverClass.getDeclaredMethod("close")
    }

    fun install(context: PluginContext): Boolean {
        val loader = context.javaClass.classLoader ?: return false
        val hostCls = runCatching { loader.loadClass("dev.amenhancer.player.LyricHost") }.getOrNull() ?: return false
        appContext = context.application
        hostClassLoader = context.hostClassLoader
        hostTypography = HostLyricTypography(AmppPlugin::class.java.classLoader)
        return runCatching {
            lyricHostClass = hostCls
            hostNativeLyricsClass = loader.loadClass("io.github.zennmn.lyrickt.NativeLyricsView")
            val hostTypographyClass = loader.loadClass("io.github.zennmn.lyrickt.LyricTypography")
            hostTypographyAccess = HostTypographyAccess(hostTypographyClass)
            hostOffsetField = hostNativeLyricsClass.getDeclaredField("lyricOffsetMs").apply { isAccessible = true }
            hostThemeField = runCatching {
                hostNativeLyricsClass.getDeclaredField("theme").apply { isAccessible = true }
            }.getOrNull()
            hostTouchGetter = lyricHostClass.getMethod("getTouch")
            hostSwipeGetter = lyricHostClass.getMethod("getSwipe")
            hostOnSeekGetter = hostNativeLyricsClass.getMethod("getOnSeek")
            hostOnLongPressGetter = runCatching { hostNativeLyricsClass.getMethod("getOnLyricLongPress") }.getOrNull()
            hostAcceptsInputGetter = lyricHostClass.getMethod("getAcceptsInput")
            hostSetMotionPaused = runCatching {
                hostNativeLyricsClass.getMethod("setMotionPaused", Boolean::class.javaPrimitiveType)
            }.getOrNull()
            receiverAccess = runCatching { ReceiverAccess(loader) }.onFailure {
                ModernXposedRuntime.log("AM++ 独立播放器 Receiver 桥不可用", it)
            }.getOrNull()

            val installMethod = lyricHostClass.declaredMethods.first {
                it.name == "install" && it.parameterTypes.size == 5
            }
            val updateInputMethod = lyricHostClass.getMethod("updateInput", Boolean::class.javaPrimitiveType, Any::class.java)
            val releaseMethod = lyricHostClass.getMethod("release")
            val setViewport3 = hostNativeLyricsClass.getMethod(
                "setViewport",
                java.lang.Float::class.java,
                hostTypographyClass,
                java.lang.Integer::class.java,
            )
            val setFontWeight = hostNativeLyricsClass.getMethod("setFontWeight", Int::class.javaPrimitiveType)
            val setLightweight = hostNativeLyricsClass.getMethod("setLightweightMode", Boolean::class.javaPrimitiveType)
            val setDistanceBlur = hostNativeLyricsClass.getMethod(
                "setDistanceBlur",
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val refreshTypeface = hostNativeLyricsClass.getMethod("refreshTypeface")
            val showAnnotations = hostNativeLyricsClass.getMethod(
                "showAnnotations",
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            val syncPlayback = hostNativeLyricsClass.getMethod(
                "syncPlayback",
                Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            val previewSeek2 = runCatching {
                hostNativeLyricsClass.getMethod(
                    "previewSeek",
                    Long::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
            }.getOrNull()
            val previewSeek1 = if (previewSeek2 == null) {
                runCatching {
                    hostNativeLyricsClass.getMethod("previewSeek", Long::class.javaPrimitiveType)
                }.getOrNull()
            } else null
            val cancelSeekPreview = runCatching {
                hostNativeLyricsClass.getMethod("cancelSeekPreview")
            }.getOrNull()
            val confirmSeek = hostNativeLyricsClass.getMethod(
                "confirmSeek",
                Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                java.lang.Long::class.java,
            )

            hook(installMethod, before = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val realActive = param.args[4] as? Boolean ?: true
                param.extras["realActive"] = realActive
                // Keep AM++'s invisible LyricHost paused while still recording installedPlaybackId.
                param.args[4] = false
            }, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val realActive = param.extras["realActive"] as? Boolean ?: true
                val playbackId = param.args[1]
                val positionProvider = param.args[2]
                val playing = param.args[3] as? Boolean ?: false
                sessionFor(host).onHostInstall(playbackId, positionProvider, playing, realActive)
            })

            hook(updateInputMethod, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val enabled = param.args[0] as? Boolean ?: false
                val playbackId = param.args[1]
                sessions[host]?.onHostUpdateInput(enabled, playbackId)
            })

            hook(releaseMethod, before = { param ->
                val host = param.thisObject as? View ?: return@hook
                sessions.remove(host)?.close()
            })

            hook(setViewport3, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val focusCenter = param.args[0] as? Float
                val hostTypo = param.args[1] ?: return@hook
                val converted = runCatching { hostTypographyAccess?.convert(hostTypo) }.getOrNull() ?: return@hook
                sessionFor(host).onHostViewport(focusCenter, converted)
            })

            hook(setFontWeight, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val weight = param.args[0] as? Int ?: return@hook
                sessionFor(host).onHostFontWeight(weight)
            })

            hook(setLightweight, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val enabled = param.args[0] as? Boolean ?: return@hook
                sessionFor(host).onHostLightweight(enabled)
            })

            hook(setDistanceBlur, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val enabled = param.args[0] as? Boolean ?: return@hook
                val offsetPx = param.args[1] as? Int ?: 0
                sessionFor(host).onHostDistanceBlur(enabled, offsetPx)
            })

            hook(refreshTypeface, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                refreshHostStyle(force = true)
                sessionFor(host).view.refreshTypeface()
            })

            hook(showAnnotations, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val hostTrans = param.args[0] as? Boolean ?: false
                val hostPron = param.args[1] as? Boolean ?: false
                if (nativeTranslationSelection == null) nativeTranslationSelection = hostTrans
                if (nativePronunciationSelection == null) nativePronunciationSelection = hostPron
                sessionFor(host).applyAnnotations()
            })

            hook(syncPlayback, before = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val session = sessions[host] ?: return@hook
                if (!session.owningDisplay) return@hook
                val pos = param.args[0] as? Long ?: return@hook
                val playing = param.args[1] as? Boolean ?: false
                val discontinuity = param.args[2] as? Boolean ?: false
                val allowBackward = param.args[3] as? Boolean ?: true
                session.onHostSyncPlayback(pos, playing, discontinuity, allowBackward)
                param.result = null
            })

            (previewSeek2 ?: previewSeek1)?.let { method ->
                hook(method, after = { param ->
                    val host = param.thisObject as? View ?: return@hook
                    if (!lyricHostClass.isInstance(host)) return@hook
                    val session = sessions[host] ?: return@hook
                    if (!session.owningDisplay) return@hook
                    val pos = param.args[0] as? Long ?: return@hook
                    session.onHostPreviewSeek(pos)
                })
            }

            cancelSeekPreview?.let { method ->
                hook(method, after = { param ->
                    val host = param.thisObject as? View ?: return@hook
                    if (!lyricHostClass.isInstance(host)) return@hook
                    val session = sessions[host] ?: return@hook
                    if (!session.owningDisplay) return@hook
                    session.onHostCancelSeekPreview()
                })
            }

            hook(confirmSeek, after = { param ->
                val host = param.thisObject as? View ?: return@hook
                if (!lyricHostClass.isInstance(host)) return@hook
                val session = sessions[host] ?: return@hook
                if (!session.owningDisplay) return@hook
                val pos = param.args[0] as? Long ?: return@hook
                val playing = param.args[1] as? Boolean ?: false
                val requested = param.args[2] as? Long
                session.onHostConfirmSeek(pos, playing, requested)
            })

            hook(View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType), before = { param ->
                val view = param.thisObject as? View ?: return@hook
                val session = sessions[view] ?: return@hook
                if (session.owningDisplay && (param.args[0] as? Int) == View.VISIBLE) {
                    param.args[0] = View.INVISIBLE
                }
            })

            receiverAccess?.let { rx ->
                rx.snapshotMethod?.let { snapMethod ->
                    hook(snapMethod, before = { param ->
                        val receiver = param.thisObject ?: return@hook
                        val hostCurrent = param.args.getOrNull(1) ?: return@hook
                        val details = runCatching { rx.hostTargetSongDetails?.invoke(hostCurrent) }.getOrNull() ?: return@hook
                        val songId = (runCatching { rx.hostDetailsId?.invoke(details) }.getOrNull() as? Number)?.toLong() ?: return@hook
                        if (songId <= 0L) return@hook
                        recordReceiver(rx, receiver, songId)
                        // On cold start, Apple Music's persisted first song may already be loaded in
                        // PlaybackService before Tcrrry's item hooks see a track change. Syncing from
                        // AM++'s snapshot immediately wakes plugin lookup/cache so song #1 never stalls
                        // on "查找歌词中".
                        val publishedId = currentSong.current()?.details?.appleMusicId
                        val queueId = com.tcrrry.lyrics.plugin.PlayerContinuity.queueSong
                        if (publishedId != null && publishedId == queueId && publishedId != songId) {
                            com.tcrrry.lyrics.sources.LyricsTraffic.stale.incrementAndGet()
                        } else if (publishedId != songId) {
                            val title = runCatching { rx.hostDetailsTitle?.invoke(details) as? String }.getOrNull()
                            val artist = runCatching { rx.hostDetailsArtist?.invoke(details) as? String }.getOrNull()
                            val item = runCatching { rx.hostTargetSongItem?.invoke(hostCurrent) }.getOrNull() ?: hostCurrent
                            currentSong.publish(
                                item,
                                com.tcrrry.lyrics.engine.CurrentSongDetails(
                                    appleMusicId = songId,
                                    title = title,
                                    artist = artist,
                                ),
                            )
                        }
                    })
                }
                hook(rx.acceptMethod, after = { param ->
                    val receiver = param.thisObject ?: return@hook
                    val songId = param.args[0] as? Long ?: return@hook
                    recordReceiver(rx, receiver, songId)
                    if (param.throwable != null) return@hook
                    // Core 27 updates these together after accepting the selected document.
                    // Never infer the source from a parse attempt or a previous UI label.
                    val xml = rx.xmlField.get(receiver) as? String
                    if (xml != null && rx.documentIdField != null && rx.documentIdField.get(receiver) != songId) return@hook
                    val source = rx.sourceField?.get(receiver) as? String
                    if (!xml.isNullOrBlank()) {
                        onHostXmlObserved(songId, xml, source)
                    } else if (rx.sourceField != null && source == null && acceptedHost?.id == songId) {
                        val selection = param.args[1]
                        val waiting = runCatching {
                            selection?.javaClass?.getMethod("getWaitingForSource")?.invoke(selection) as? Boolean
                        }.getOrNull()
                        if (waiting == false && currentSong.current()?.details?.appleMusicId == songId) {
                            acceptedHost = null
                            latestHostDocument = null
                            hostSelection?.invoke(songId, null)
                        }
                    }
                })
                hook(rx.stateMethod, after = { param ->
                    val receiver = param.thisObject ?: return@hook
                    val songId = param.args[0] as? Long ?: return@hook
                    recordReceiver(rx, receiver, songId)
                    readReceiverSelection(rx, receiver)
                    val result = param.result
                    if (result != null && !rx.availableClass.isInstance(result)) {
                        val readyXml = activeDocumentFor(songId)?.xml
                            ?: CurrentLyricsSourceStatus.activeDocument(songId)
                        if (readyXml != null) {
                            val isStaticDoc = readyXml.contains("timing=\"None\"", ignoreCase = true)
                            param.result = rx.availableCtor.newInstance(
                                if (isStaticDoc) rx.stubStaticSong else rx.stubTimedSong,
                                0L,
                                isTranslationEnabled(),
                                isPronunciationEnabled(),
                                false,
                            )
                        }
                    }
                })
                hook(rx.closeMethod, before = { param ->
                    param.thisObject?.let(receivers::remove)
                })
            }

            val appearanceObserver = LyricsPreference.observeAppearance(appContext) {
                onMain {
                    if (!closed) {
                        sessions.values.toList().forEach { it.applyPluginSettings() }
                    }
                }
            }
            scope.onClose(appearanceObserver::close)
            val glow = com.tcrrry.lyrics.engine.lyrics.LyricsPreference.observeGlow(appContext) {
                onMain {
                    if (!closed) {
                        val policy = config.glowPolicy()
                        sessions.values.toList().forEach { policy.applyTo(it.view) }
                        ModernXposedRuntime.log("LyricKt glow updated sensitivity=${policy.sensitivity} position=${policy.position}")
                    }
                }
            }
            scope.onClose(glow::close)

            val singClockSub = com.tcrrry.lyrics.sing.SingClockSync.addResyncListener {
                onMain {
                    if (!closed) {
                        sessions.values.toList().forEach { it.onSingClockResync() }
                    }
                }
            }
            scope.onClose(singClockSub::close)

            var displayedId: Long? = null
            val songSub = currentSong.addListener { published ->
                onMain {
                    val id = published?.details?.appleMusicId
                    if (id != currentSong.current()?.details?.appleMusicId) {
                        com.tcrrry.lyrics.sources.LyricsTraffic.stale.incrementAndGet()
                        return@onMain
                    }
                    if (id != null && id == displayedId) return@onMain
                    displayedId = id
                    if (id != releasedWaitingSongId) releasedWaitingSongId = null
                    if (latestDirectDocument?.id != id) latestDirectDocument = null
                    if (acceptedHost?.id != id) acceptedHost = null
                    if (latestHostDocument?.id != id) latestHostDocument = null
                    if (id != null && id > 0L) {
                        if (shouldHoldNativeWhileLoading?.invoke(id) == true) armWaitingGate(id)
                        else clearWaitingGate(unlessSongId = id)
                    } else {
                        clearWaitingGate(unlessSongId = null)
                    }
                    clearWarm()
                    sessions.values.toList().forEach { it.onSongChanged(id) }
                }
            }
            scope.onClose(songSub::close)

            val chatListener = ListenTogetherManager.ChatListener { message ->
                onMain {
                    if (!closed) {
                        sessions.values.toList().forEach { it.injectChatMessage(message) }
                    }
                }
            }
            ListenTogetherManager.addChatListener(chatListener)
            scope.onClose { ListenTogetherManager.removeChatListener(chatListener) }

            scope.activate()
            activeBridges += this
            scope.onClose { activeBridges.remove(this) }
            context.onClose(::close)
            hostAvailable = true
            installed = true
            refreshHostStyle(force = true)
            context.log("AM++ 独立播放器插件歌词引擎已接入", null)
            true
        }.onFailure {
            close()
            context.log("AM++ 独立播放器插件歌词引擎接入失败", it)
        }.getOrDefault(false)
    }

    private fun armWaitingGate(id: Long) {
        if (id <= 0L) return
        if (releasedWaitingSongId == id) releasedWaitingSongId = null
        waitingSongId = id
        main.removeCallbacks(releaseWaitingTimeout)
        main.postDelayed(releaseWaitingTimeout, WAITING_TIMEOUT_MS)
    }

    private fun clearWaitingGate(unlessSongId: Long? = null) {
        if (unlessSongId == null || waitingSongId != unlessSongId) {
            waitingSongId = null
            main.removeCallbacks(releaseWaitingTimeout)
        }
    }

    private fun isWaitingForSong(id: Long?): Boolean =
        id != null && id > 0L && id != releasedWaitingSongId &&
            latestDirectDocument?.id != id &&
            (waitingSongId == id || shouldHoldNativeWhileLoading?.invoke(id) == true)

    fun beginLoading(id: Long) = onMain {
        if (closed || !installed || id <= 0L || currentSong.current()?.details?.appleMusicId != id) return@onMain
        if (latestDirectDocument?.id == id) return@onMain
        armWaitingGate(id)
    }

    fun onLookupExhausted(id: Long) = onMain {
        if (closed || !installed || id <= 0L) return@onMain
        if (waitingSongId == id) clearWaitingGate()
        if (currentSong.current()?.details?.appleMusicId != id) return@onMain
        if (latestDirectDocument?.id == id) return@onMain
        releasedWaitingSongId = id
        latestHostDocument?.takeIf { it.id == id }?.let { hostDoc ->
            sessions.values.toList().forEach { it.submit(hostDoc) }
            wakeMissingReceivers(id)
        }
    }

    /** Direct delivery from Tcrrry's lyric replacement/enrichment pipeline. */
    fun onDocumentReady(id: Long, xml: String) = onMain {
        if (closed || !installed || id <= 0L || xml.isBlank()) return@onMain
        if (currentSong.current()?.details?.appleMusicId != id) return@onMain
        if (!com.tcrrry.lyrics.engine.lyrics.TtmlInputPolicy.isAcceptable(xml)) return@onMain
        if (waitingSongId == id) clearWaitingGate()
        if (releasedWaitingSongId == id) releasedWaitingSongId = null
        val resolved = xml // Already resolved by PluginLyricKtBridge.
        val doc = Document(id, resolved, direct = true)
        if (latestDirectDocument == doc) return@onMain
        latestDirectDocument = doc
        ModernXposedRuntime.log("Standalone LyricKt direct document ready song=$id sessions=${sessions.size}")
        sessions.values.toList().forEach { it.submit(doc) }
        wakeMissingReceivers(id)
    }

    private fun onHostXmlObserved(id: Long, xml: String, source: String?) = onMain {
        if (closed || !installed || id <= 0L || xml.isBlank()) return@onMain
        val currentId = currentSong.current()?.details?.appleMusicId
        if (currentId != null && currentId != id) return@onMain
        if (!com.tcrrry.lyrics.engine.lyrics.TtmlInputPolicy.isAcceptable(xml)) return@onMain
        if (currentId == id && !source.isNullOrBlank() && hostSelection != null) {
            val selected = HostLyricsDocument(id, xml, source, source == "manual", standalone = true)
            if (selected != acceptedHost) {
                acceptedHost = selected
                hostSelection?.invoke(id, selected)
            } else if (latestHostDocument?.id == id) return@onMain
        }
        // Hold AM native lyrics while cached/online Tcrrry lyrics are already active or still loading;
        // never invoke documentOverride on a losing host document, or it can overwrite applied_source.
        if (latestDirectDocument?.id == id || isWaitingForSong(id)) {
            val rawDoc = Document(id, xml, direct = false)
            if (latestHostDocument != rawDoc) latestHostDocument = rawDoc
            return@onMain
        }
        val resolved = documentOverride?.invoke(id, xml) ?: xml
        val doc = Document(id, resolved, direct = false)
        if (latestHostDocument == doc) return@onMain
        latestHostDocument = doc
        sessions.values.toList().forEach { it.submit(doc) }
        wakeMissingReceivers(id)
    }

    private fun activeDocumentFor(songId: Long): Document? =
        latestDirectDocument?.takeIf { it.id == songId }
            ?: latestHostDocument?.takeIf { it.id == songId && !isWaitingForSong(songId) }

    fun triggerMenuRefresh() {
        val rx = receiverAccess ?: return
        onMain {
            receivers.keys.toList().forEach { receiver ->
                runCatching { invokeKotlinUnit0(rx.changedField.get(receiver)) }
            }
        }
    }

    fun activeXmlFor(songId: Long): String? =
        activeDocumentFor(songId)?.xml
            ?: CurrentLyricsSourceStatus.activeDocument(songId)

    fun activeLookup(songId: Long): NativeSubtitleLookup {
        val xml = activeXmlFor(songId) ?: return NativeSubtitleLookup("<tt/>")
        return NativeLyricsAuxiliaryControls.pageLookupFor(xml)
    }

    fun activeActivity(): Activity? {
        lastActivity?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
        sessions.keys.asSequence()
            .filter { it.isAttachedToWindow }
            .mapNotNull { findActivity(it.context) }
            .firstOrNull { !it.isFinishing && !it.isDestroyed }
            ?.let { return it }
        val rx = receiverAccess ?: return null
        return receivers.keys.asSequence()
            .mapNotNull { runCatching { rx.activityField.get(it) as? Activity }.getOrNull() }
            .firstOrNull { !it.isFinishing && !it.isDestroyed }
    }

    private fun standalonePrefs() = appContext.pluginPreferences("tcrrry_standalone_annotations", Context.MODE_PRIVATE)

    fun isTranslationEnabled(): Boolean {
        val prefs = standalonePrefs()
        if (prefs.contains("translation_visible")) return prefs.getBoolean("translation_visible", true)
        return nativeTranslationSelection ?: true
    }

    fun isPronunciationEnabled(): Boolean {
        val native = nativePronunciationSelection ?: false
        return NativeLyricsEmphasisVisibility.effective(appContext, native)
    }

    fun isAnnotationActiveForButton(songId: Long): Boolean {
        val lookup = activeLookup(songId)
        return (lookup.hasTranslation && isTranslationEnabled()) ||
            (lookup.hasPronunciation && isPronunciationEnabled())
    }

    fun setTranslationEnabled(enabled: Boolean) {
        standalonePrefs().edit().putBoolean("translation_visible", enabled).apply()
        nativeTranslationSelection = enabled
        invokeHostAnnotationSetter(pronunciation = false, selected = enabled)
        syncReceiverSelections(translation = enabled, pronunciation = null)
        onMain { sessions.values.toList().forEach { it.applyAnnotations() } }
    }

    fun setPronunciationEnabled(songId: Long, enabled: Boolean) {
        nativePronunciationSelection = enabled
        val changedPrimary = NativeLyricsEmphasisVisibility.choose(appContext, enabled) {
            invokeHostAnnotationSetter(pronunciation = true, selected = enabled)
        }
        syncReceiverSelections(translation = null, pronunciation = enabled)
        onMain { sessions.values.toList().forEach { it.applyAnnotations() } }
        if (changedPrimary && songId > 0L) {
            CurrentLyricsSourceStatus.refreshSilently(songId)
        }
    }

    private fun invokeHostAnnotationSetter(pronunciation: Boolean, selected: Boolean) {
        runCatching {
            val setter = hostClassLoader.loadClass(NativeLyricsAuxiliaryControls.setterClassName())
                .getDeclaredMethod(if (pronunciation) "m" else "n", Boolean::class.javaPrimitiveType)
            setter.invoke(null, selected)
        }.onFailure { ModernXposedRuntime.log("standalone annotation setter failed", it) }
    }

    private fun syncReceiverSelections(translation: Boolean?, pronunciation: Boolean?) {
        val rx = receiverAccess ?: return
        onMain {
            receivers.keys.toList().forEach { receiver ->
                runCatching {
                    val current = rx.selectionField.get(receiver) ?: return@runCatching
                    val curTrans = rx.selectionTranslationGetter.invoke(current) as? Boolean ?: true
                    val curPron = rx.selectionPronunciationGetter.invoke(current) as? Boolean ?: false
                    val layout = rx.selectionLayoutGetter.invoke(current) as? Enum<*>
                    val nextTrans = translation ?: curTrans
                    val nextPron = pronunciation ?: curPron
                    if (nextTrans != curTrans || nextPron != curPron) {
                        val updated = rx.selectionCtor.newInstance(nextTrans, nextPron, layout)
                        rx.selectionField.set(receiver, updated)
                    }
                    invokeKotlinUnit0(rx.changedField.get(receiver))
                }
            }
        }
    }

    private fun wakeMissingReceivers(songId: Long) {
        val rx = receiverAccess ?: return
        receivers.entries.toList().forEach { (receiver, trackedId) ->
            if (trackedId == songId || trackedId <= 0L) {
                runCatching {
                    if (rx.songField.get(receiver) == null) {
                        invokeKotlinUnit0(rx.changedField.get(receiver))
                    }
                }
            }
        }
    }

    private fun recordReceiver(rx: ReceiverAccess, receiver: Any, songId: Long) {
        receivers[receiver] = songId
        runCatching {
            (rx.activityField.get(receiver) as? Activity)?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?.let { lastActivity = WeakReference(it) }
        }
    }

    private fun readReceiverSelection(rx: ReceiverAccess, receiver: Any) {
        runCatching {
            val sel = rx.selectionField.get(receiver) ?: return@runCatching
            val hostTrans = rx.selectionTranslationGetter.invoke(sel) as? Boolean ?: return@runCatching
            val hostPron = rx.selectionPronunciationGetter.invoke(sel) as? Boolean ?: return@runCatching
            val changed = nativeTranslationSelection != hostTrans || nativePronunciationSelection != hostPron
            nativeTranslationSelection = hostTrans
            nativePronunciationSelection = hostPron
            if (changed) {
                onMain { sessions.values.toList().forEach { it.applyAnnotations() } }
            }
        }
    }

    private fun clearWarm() {
        warmJob?.cancel()
        warmJob = null
        warmKey = null
    }

    private fun parsedDocument(xml: String): Deferred<LyricSong> {
        val key = ParseKey(xml, LyricsPreference.simplifiedChinese(appContext), Locale.getDefault().toLanguageTag())
        if (key == warmKey) warmJob?.takeUnless { it.isCancelled }?.let { return it }
        clearWarm()
        warmKey = key
        return worker.async {
            ensureActive()
            val clean = TtmlSubtitleTrack.cleanRedundantPronunciation(key.xml)
            ensureActive()
            val localized = ChineseLyricsDisplay.render(clean, key.simplified)
            ensureActive()
            val parsed = TtmlLyricsParser.parse(localized, key.locale)
            ensureActive()
            LyricKtPronunciation.align(parsed)
        }.also { warmJob = it }
    }

    private fun refreshHostStyle(force: Boolean = false) {
        if (!hostTypography.available) return
        val now = SystemClock.uptimeMillis()
        if (!force && (now < nextHostStyleRead || hostStyleJob?.isActive == true)) return
        nextHostStyleRead = now + 750L
        hostStyleJob = worker.launch {
            val next = hostTypography.read()
            withContext(Dispatchers.Main) {
                if (closed || next == hostStyle) return@withContext
                val fontChanged = next.typeface !== hostStyle.typeface
                typefaceTheme.base = next.typeface
                hostStyle = next
                if (fontChanged) {
                    sessions.values.toList().forEach { it.view.refreshTypeface() }
                }
            }
        }
    }

    private fun sessionFor(host: View): Session = sessions.getOrPut(host) { Session(host) }

    private fun hook(
        method: Method,
        before: ((ModernMethodHook.MethodHookParam) -> Unit)? = null,
        after: ((ModernMethodHook.MethodHookParam) -> Unit)? = null,
    ) {
        check(ModernXposedRuntime.hookMethod(method, object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!closed && Looper.myLooper() === main.looper) {
                    runCatching { before?.invoke(param) }
                        .onFailure { ModernXposedRuntime.log("Standalone LyricKt before hook failed", it) }
                }
            }
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!closed && param.throwable == null && Looper.myLooper() === main.looper) {
                    runCatching { after?.invoke(param) }
                        .onFailure { ModernXposedRuntime.log("Standalone LyricKt after hook failed", it) }
                }
            }
        }, scope))
    }

    /**
     * Subclass of Tcrrry's [NativeLyricsView] that lays itself out cleanly inside Compose's
     * single-child [AndroidViewHolder] and relays touch/swipe gestures to AM++'s [LyricHost].
     */
    internal class StandalonePluginLyricsView(
        context: Context,
        theme: LyricInkTheme,
        private val onTouchState: (Boolean) -> Unit,
        private val onVerticalSwipe: (Boolean) -> Unit,
    ) : NativeLyricsView(context, theme = theme, applyViewportFade = false) {
        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (android.os.Build.VERSION.SDK_INT >= 35 && isVisible) {
                requestedFrameRate = android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
        }

        var acceptsInput: Boolean = false
        private var touching = false
        private var originX = 0f
        private var originY = 0f
        private var axis = 0 // 0=waiting, 1=horizontal, 2=vertical
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var layoutPosted = false
        private val relayout = Runnable {
            layoutPosted = false
            syncBoundsToParent()
        }

        fun syncBoundsToParent() {
            val p = parent as? View ?: return
            val w = p.width
            val h = p.height
            if (w > 0 && h > 0) {
                measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
                )
                layout(0, 0, w, h)
            }
        }

        override fun requestLayout() {
            super.requestLayout()
            if (!layoutPosted && isAttachedToWindow) {
                layoutPosted = true
                post(relayout)
            }
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val p = parent as? android.widget.FrameLayout
            if (p != null && com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isActiveIn(p)) {
                return com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.dispatchTouch(p, event)
            }
            if (!acceptsInput) return false
            val action = event.actionMasked
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    originX = event.x
                    originY = event.y
                    axis = 0
                    touching = true
                    onTouchState(true)
                }
                MotionEvent.ACTION_MOVE -> if (touching) {
                    val dx = event.x - originX
                    val dy = event.y - originY
                    if (axis == 0) {
                        axis = when {
                            abs(dx) > slop && abs(dx) >= abs(dy) -> 1
                            abs(dy) > slop -> 2
                            else -> 0
                        }
                    }
                    if (axis == 2 && abs(dy) > slop) {
                        originX = event.x
                        originY = event.y
                        onVerticalSwipe(dy > 0f)
                    }
                }
            }
            var handled = false
            try {
                handled = super.dispatchTouchEvent(event)
                return handled
            } finally {
                if (!handled || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    endTouch()
                }
            }
        }

        private fun endTouch() {
            axis = 0
            if (!touching) return
            touching = false
            onTouchState(false)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(relayout)
            layoutPosted = false
            endTouch()
            super.onDetachedFromWindow()
        }
    }

    private class HostThemeAdapter(
        private val hostTheme: Any?,
        private val fallback: LyricInkTheme,
    ) : LyricInkTheme {
        private val typefaceMethod: Method? = runCatching {
            hostTheme?.javaClass?.getMethod(
                "typeface",
                Context::class.java,
                Float::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
        private val badgeMethod: Method? = runCatching {
            hostTheme?.javaClass?.getMethod("attributionBadge", Context::class.java)
        }.getOrNull()
        private val pressMethod: Method? = runCatching {
            hostTheme?.javaClass?.getMethod("rowPressBackground", Context::class.java)
        }.getOrNull()

        override fun typeface(context: Context, sizeSp: Float, weight: Int, exactWeight: Boolean): android.graphics.Typeface? {
            val m = typefaceMethod
            if (hostTheme != null && m != null) {
                runCatching { m.invoke(hostTheme, context, sizeSp, weight, exactWeight) as? android.graphics.Typeface }
                    .getOrNull()?.let { return it }
            }
            return fallback.typeface(context, sizeSp, weight, exactWeight)
        }

        override fun attributionBadge(context: Context): android.graphics.drawable.Drawable? {
            val m = badgeMethod
            if (hostTheme != null && m != null) {
                runCatching { m.invoke(hostTheme, context) as? android.graphics.drawable.Drawable }
                    .getOrNull()?.let { return it }
            }
            return fallback.attributionBadge(context)
        }

        override fun rowPressBackground(context: Context): android.graphics.drawable.Drawable? {
            val m = pressMethod
            if (hostTheme != null && m != null) {
                runCatching { m.invoke(hostTheme, context) as? android.graphics.drawable.Drawable }
                    .getOrNull()?.let { return it }
            }
            return fallback.rowPressBackground(context)
        }
    }

    private inner class Session(private val host: View) : AutoCloseable {
        private val hostThemeObj = runCatching { hostThemeField?.get(host) }.getOrNull()
        val view = StandalonePluginLyricsView(
            context = host.context,
            theme = HostThemeAdapter(hostThemeObj, typefaceTheme),
            onTouchState = { touching -> invokeKotlinUnit1(runCatching { hostTouchGetter.invoke(host) }.getOrNull(), touching) },
            onVerticalSwipe = { showControls -> invokeKotlinUnit1(runCatching { hostSwipeGetter.invoke(host) }.getOrNull(), showControls) },
        ).apply {
            isNestedScrollingEnabled = false
            config.glowPolicy().applyTo(this)
            onSeek = { target ->
                invokeKotlinUnit1(runCatching { hostOnSeekGetter.invoke(host) }.getOrNull(), target)
            }
            onLyricLongPress = { beginMs ->
                invokeKotlinBoolean1(runCatching { hostOnLongPressGetter?.invoke(host) }.getOrNull(), beginMs)
            }
        }

        private var disposed = false
        private var mounted = false
        private var playbackActive = true
        private var currentPlaybackId: Any? = null
        private var hostPositionProvider: Any? = null
        private var lastPlaying = false
        private var lastPositionMs: Long? = null
        private var lastSyncUptimeMs: Long = 0L
        private var pendingSingDiscontinuityUntilMs: Long = 0L
        private val singResyncFollowUp = Runnable {
            if (!disposed && !closed) sampleAndResyncForSing()
        }
        private var document: Document? = null
        private var baseSong: LyricSong? = null
        private var prepared: NativeLyricsView.PreparedSong? = null
        private var revision = 0L
        private var parseJob: Job? = null
        private val subLyricChats = ArrayList<com.tcrrry.lyrics.engine.hook.ListenTogetherSubLyricInjector.SubLyricChat>()

        private var lastBrightnessKey: Triple<Int, Int, Int>? = null
        private var lastSpatial: Boolean? = null
        private var lastKanaBelow: Boolean? = null
        private var lastOrder: List<LyricLineSlot>? = null
        private var lastBlur: Pair<Boolean, Int>? = null
        private var hostBlur: Pair<Boolean, Int>? = null
        private var lastAnnotations: Pair<Boolean, Boolean>? = null
        private var lastHostViewport: Pair<Float?, LyricTypography>? = null
        private var lastHorizontalMarginDp: Float? = null

        val owningDisplay: Boolean get() = mounted && !disposed

        private val hostLayoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (!disposed && mounted && v.width > 0 && v.height > 0) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(v.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(v.height, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, v.width, v.height)
            }
        }

        private val hostAttachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                findActivity(v.context)?.takeIf { !it.isFinishing && !it.isDestroyed }
                    ?.let { lastActivity = WeakReference(it) }
                ensureMounted()
                currentSong.current()?.details?.appleMusicId?.let { id ->
                    activeDocumentFor(id)?.let(::submit)
                }
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        }

        init {
            findActivity(host.context)?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?.let { lastActivity = WeakReference(it) }
            host.addOnLayoutChangeListener(hostLayoutListener)
            host.addOnAttachStateChangeListener(hostAttachListener)
            ensureMounted()
            applyPluginSettings()
            applyAnnotations()
            currentSong.current()?.details?.appleMusicId?.let { id ->
                activeDocumentFor(id)?.let(::submit)
            }
        }

        private fun ensureMounted(): Boolean {
            if (disposed) return false
            if (mounted && view.parent != null) return true
            val parent = host.parent as? ViewGroup ?: return false
            (view.parent as? ViewGroup)?.removeView(view)
            parent.addView(
                view,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            mounted = true
            host.visibility = View.INVISIBLE
            runCatching { hostSetMotionPaused?.invoke(host, true) }
            (parent as? android.widget.FrameLayout)?.let {
                com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.registerHost(it, host, view)
            }
            if (host.width > 0 && host.height > 0) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(host.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(host.height, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, host.width, host.height)
            } else {
                view.post { view.syncBoundsToParent() }
            }
            ModernXposedRuntime.log("Standalone LyricKt view mounted in LyricHost slot")
            return true
        }

        private fun hostOffsetMs(): Long = runCatching { hostOffsetField.getLong(host) }.getOrDefault(0L)

        fun onHostInstall(playbackId: Any?, positionProvider: Any?, playing: Boolean, active: Boolean) {
            if (disposed) return
            ensureMounted()
            val becameActive = !playbackActive && active
            val trackChanged = currentPlaybackId != playbackId
            currentPlaybackId = playbackId
            hostPositionProvider = positionProvider
            playbackActive = active
            lastPlaying = playing
            val samplePos = readLong0(positionProvider)
            if (samplePos != null) {
                lastPositionMs = samplePos
                lastSyncUptimeMs = SystemClock.uptimeMillis()
            }
            val id = currentSong.current()?.details?.appleMusicId
            if (id != null && (document == null || document?.id != id)) {
                activeDocumentFor(id)?.let(::submit)
            }
            val ready = prepared
            if (ready != null && (trackChanged || becameActive)) {
                val effectivePos = samplePos?.let { (it + hostOffsetMs()).coerceAtLeast(0L) }
                if (trackChanged) {
                    view.setPreparedSong(ready, effectivePos, playing)
                } else if (becameActive && effectivePos != null) {
                    view.syncPlayback(effectivePos, playing, discontinuity = true)
                }
            } else if (becameActive && samplePos != null && baseSong != null) {
                view.syncPlayback((samplePos + hostOffsetMs()).coerceAtLeast(0L), playing, discontinuity = true)
            }
            syncAcceptsInput()
        }

        fun onHostUpdateInput(enabled: Boolean, playbackId: Any?) {
            if (disposed) return
            val hostAccepts = runCatching { hostAcceptsInputGetter.invoke(host) as? Boolean }.getOrNull()
            view.acceptsInput = (hostAccepts ?: (enabled && playbackId != null)) && baseSong != null
            view.importantForAccessibility = if (view.acceptsInput) {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }

        private fun syncAcceptsInput() {
            val hostAccepts = runCatching { hostAcceptsInputGetter.invoke(host) as? Boolean }.getOrNull() == true
            view.acceptsInput = hostAccepts && baseSong != null
        }

        private fun applyHorizontalMargin(typography: LyricTypography): LyricTypography {
            val customDp = LyricsPreference.effectiveHorizontalMarginDp(appContext) ?: return typography
            return typography.copy(leftContentInsetDp = customDp, rightContentInsetDp = customDp)
        }

        fun onHostViewport(focusCenter: Float?, typography: LyricTypography) {
            if (disposed) return
            lastHostViewport = focusCenter to typography
            lastHorizontalMarginDp = LyricsPreference.effectiveHorizontalMarginDp(appContext)
            view.setViewport(focusCenter, applyHorizontalMargin(typography))
        }

        fun onHostFontWeight(weight: Int) {
            if (disposed) return
            view.setFontWeight(weight)
        }

        fun onHostLightweight(enabled: Boolean) {
            if (disposed) return
            view.setLightweightMode(enabled)
        }

        fun onHostDistanceBlur(enabled: Boolean, offsetPx: Int) {
            if (disposed) return
            hostBlur = enabled to offsetPx
            applyPluginSettings()
        }

        fun onSingClockResync() {
            if (disposed || closed) return
            pendingSingDiscontinuityUntilMs = SystemClock.uptimeMillis() + SING_RESYNC_WINDOW_MS
            sampleAndResyncForSing()
            main.removeCallbacks(singResyncFollowUp)
            main.postDelayed(singResyncFollowUp, 180L)
        }

        private fun sampleAndResyncForSing() {
            if (disposed || closed || !mounted || !playbackActive || baseSong == null) return
            val samplePos = readLong0(hostPositionProvider) ?: lastPositionMs ?: return
            lastPositionMs = samplePos
            lastSyncUptimeMs = SystemClock.uptimeMillis()
            val adjusted = (samplePos + hostOffsetMs()).coerceAtLeast(0L)
            view.syncPlayback(adjusted, lastPlaying, discontinuity = true, allowBackwardCorrection = true)
            view.recoverPlaybackFollow()
        }

        fun onHostSyncPlayback(positionMs: Long, playing: Boolean, discontinuity: Boolean, allowBackward: Boolean) {
            if (disposed || !mounted) return
            val now = SystemClock.uptimeMillis()
            val prevPos = lastPositionMs
            val prevAt = lastSyncUptimeMs
            val activeAudioPipeline = com.tcrrry.lyrics.sing.SingCoordinator.isSeparationActive() ||
                com.tcrrry.audioenhancer.UsbExclusiveCoordinator.isExclusiveStreamingActive()
            val inSingResyncWindow = now < pendingSingDiscontinuityUntilMs
            val singLagDrift = activeAudioPipeline && playing && lastPlaying && prevPos != null && prevAt > 0L &&
                abs((prevPos + (now - prevAt).coerceAtLeast(0L)) - positionMs) >= SING_CLOCK_DRIFT_SNAP_MS
            val effectiveDiscontinuity = discontinuity || inSingResyncWindow || singLagDrift
            val effectiveAllowBackward = allowBackward || effectiveDiscontinuity
            lastPositionMs = positionMs
            lastSyncUptimeMs = now
            lastPlaying = playing
            refreshHostStyle(force = false)
            if (!playbackActive || baseSong == null) return
            val adjusted = (positionMs + hostOffsetMs()).coerceAtLeast(0L)
            view.syncPlayback(adjusted, playing, effectiveDiscontinuity, effectiveAllowBackward)
            view.recoverPlaybackFollow()
        }

        fun onHostPreviewSeek(positionMs: Long) {
            if (disposed || !mounted) return
            lastPositionMs = positionMs
            lastSyncUptimeMs = SystemClock.uptimeMillis()
            if (baseSong == null) return
            view.previewSeek((positionMs + hostOffsetMs()).coerceAtLeast(0L))
        }

        fun onHostCancelSeekPreview() {
            if (disposed || !mounted) return
            if (baseSong == null) return
            view.cancelSeekPreview()
        }

        fun onHostConfirmSeek(positionMs: Long, playing: Boolean, requestedPositionMs: Long?) {
            if (disposed || !mounted) return
            lastPositionMs = positionMs
            lastSyncUptimeMs = SystemClock.uptimeMillis()
            lastPlaying = playing
            if (baseSong == null) return
            val offset = hostOffsetMs()
            val adjusted = (positionMs + offset).coerceAtLeast(0L)
            val adjustedReq = requestedPositionMs?.let { (it + offset).coerceAtLeast(0L) }
            // Keep stale-receipt rejection when a newer seek preview is active, but never silently
            // drop a real host seek confirmation just because our view did not hold a matching preview.
            val effectiveReq = if (view.isPreviewingSeek) adjustedReq else null
            view.confirmSeek(adjusted, playing, effectiveReq)
            view.recoverPlaybackFollow()
        }

        fun applyPluginSettings() {
            if (disposed) return
            val brightnessKey = Triple(
                LyricsPreference.highlightBrightness(appContext),
                LyricsPreference.baseBrightness(appContext),
                LyricsPreference.auxiliaryBrightness(appContext),
            )
            if (brightnessKey != lastBrightnessKey) {
                lastBrightnessKey = brightnessKey
                view.setTextBrightness(brightnessKey.first, brightnessKey.second, brightnessKey.third)
            }
            val spatial = LyricsPreference.rubyPronunciation(appContext)
            if (spatial != lastSpatial) {
                lastSpatial = spatial
                view.setSpatialPronunciation(spatial)
            }
            val below = LyricsPreference.kanjiKanaBelowMain(appContext)
            if (below != lastKanaBelow) {
                lastKanaBelow = below
                view.setKanjiKanaBelowMain(below)
            }
            val order = LyricsPreference.lyricLayoutOrder(appContext)
            if (order != lastOrder) {
                lastOrder = order
                view.setLineLayoutOrder(order)
            }
            val blur = hostBlur ?: run {
                val settings = config.settings()
                settings.futureBlurEnabled to settings.lyricBlurRadiusOffsetPx
            }
            if (blur != lastBlur) {
                lastBlur = blur
                view.setDistanceBlur(blur.first, blur.second)
            }
            val marginDp = LyricsPreference.effectiveHorizontalMarginDp(appContext)
            if (marginDp != lastHorizontalMarginDp) {
                lastHorizontalMarginDp = marginDp
                val vp = lastHostViewport
                if (vp != null) {
                    view.setViewport(vp.first, applyHorizontalMargin(vp.second))
                } else {
                    view.setViewport(null, applyHorizontalMargin(LyricTypography()))
                }
            }
        }

        fun applyAnnotations() {
            if (disposed) return
            val next = isTranslationEnabled() to isPronunciationEnabled()
            if (next != lastAnnotations) {
                lastAnnotations = next
                view.showAnnotations(next.first, next.second)
            }
        }

        fun onSongChanged(songId: Long?) {
            if (disposed) return
            if (document?.id == songId) return
            parseJob?.cancel()
            parseJob = null
            document = null
            baseSong = null
            prepared = null
            synchronized(subLyricChats) { subLyricChats.clear() }
            view.setSong(null)
            syncAcceptsInput()
            if (songId != null) {
                activeDocumentFor(songId)?.let(::submit)
            }
        }

        fun submit(next: Document) {
            if (disposed) return
            if (document?.id == next.id && document?.xml == next.xml &&
                (baseSong != null || parseJob?.isActive == true)) {
                document = next
                return
            }
            val sameSong = document?.id == next.id
            document = next
            val stamp = ++revision
            parseJob?.cancel()
            if (!sameSong) {
                baseSong = null
                prepared = null
                synchronized(subLyricChats) { subLyricChats.clear() }
            }
            val shared = parsedDocument(next.xml)
            parseJob = worker.launch {
                try {
                    val parsed = shared.await()
                    dev.kifranei.ampp.media.HostMixTuner.lyrics(next.id, parsed)
                    ensureActive()
                    check(parsed.lines.isNotEmpty()) { "Empty standalone lyric document" }
                    val chats = synchronized(subLyricChats) { subLyricChats.toList() }
                    val augmented = ListenTogetherSubLyricInjector.inject(parsed, chats)
                    ensureActive()
                    val ready = NativeLyricsView.prepareSong(augmented)
                    withContext(Dispatchers.Main) {
                        if (disposed || closed || revision != stamp) return@withContext
                        if (currentSong.current()?.details?.appleMusicId != next.id) return@withContext
                        ensureMounted()
                        applyPluginSettings()
                        applyAnnotations()
                        val hadSong = sameSong && baseSong != null
                        baseSong = parsed
                        prepared = ready
                        if (hadSong) {
                            view.replacePreparedSong(ready)
                        } else {
                            val effectivePos = lastPositionMs?.let { (it + hostOffsetMs()).coerceAtLeast(0L) }
                            view.setPreparedSong(ready, effectivePos, lastPlaying)
                        }
                        syncAcceptsInput()
                        view.syncBoundsToParent()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    ModernXposedRuntime.log("Standalone LyricKt parse failed song=${next.id}", error)
                }
            }
        }

        fun injectChatMessage(message: ListenTogetherManager.ChatMessage): Boolean {
            if (disposed || closed || !mounted) return false
            val parent = host.parent as? android.widget.FrameLayout
            if (parent != null && com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.isActiveIn(parent)) return false
            val base = baseSong ?: return false
            val docId = document?.id ?: return false
            synchronized(subLyricChats) {
                if (subLyricChats.any { it.chatId == message.id }) return true
            }
            val posMs = ((lastPositionMs ?: 0L) + hostOffsetMs()).coerceAtLeast(0L)
            val lineIndex = ListenTogetherSubLyricInjector.pickTargetLineIndex(base, posMs)
            if (lineIndex < 0) return false
            val formatted = ListenTogetherSubLyricInjector.formatChatLine(message.senderName, message.text)
            val snapshot = synchronized(subLyricChats) {
                subLyricChats += ListenTogetherSubLyricInjector.SubLyricChat(
                    chatId = message.id,
                    lineIndex = lineIndex,
                    text = formatted,
                    receivedPosMs = posMs,
                    arrivedAtUptimeMs = SystemClock.uptimeMillis(),
                )
                while (subLyricChats.size > 20) subLyricChats.removeAt(0)
                subLyricChats.toList()
            }
            worker.launch {
                val nextPrepared = runCatching {
                    NativeLyricsView.prepareSong(ListenTogetherSubLyricInjector.inject(base, snapshot))
                }.getOrNull() ?: return@launch
                withContext(Dispatchers.Main) {
                    if (!disposed && !closed && mounted && document?.id == docId && baseSong === base) {
                        prepared = nextPrepared
                        view.replacePreparedSong(nextPrepared)
                    }
                }
            }
            return true
        }

        override fun close() {
            if (disposed) return
            disposed = true
            main.removeCallbacks(singResyncFollowUp)
            hostPositionProvider = null
            parseJob?.cancel()
            parseJob = null
            host.removeOnLayoutChangeListener(hostLayoutListener)
            host.removeOnAttachStateChangeListener(hostAttachListener)
            (host.parent as? android.widget.FrameLayout)?.let {
                com.tcrrry.lyrics.engine.ui.ListenTogetherLyricsChatPane.unregisterHost(it)
            }
            if (mounted) {
                mounted = false
                view.onSeek = null
                view.onLyricLongPress = null
                view.setSong(null)
                (view.parent as? ViewGroup)?.removeView(view)
                host.visibility = View.VISIBLE
                runCatching { hostSetMotionPaused?.invoke(host, false) }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        installed = false
        hostSelection = null
        acceptedHost = null
        worker.cancel()
        scope.close()
        onMain {
            clearWaitingGate(unlessSongId = null)
            clearWarm()
            sessions.values.toList().forEach(Session::close)
            sessions.clear()
            receivers.clear()
            latestDirectDocument = null
            latestHostDocument = null
        }
    }

    private inline fun onMain(crossinline action: () -> Unit) {
        if (Looper.myLooper() === main.looper) action() else main.post { action() }
    }

    companion object {
        private const val WAITING_TIMEOUT_MS = 2_200L
        private const val SING_RESYNC_WINDOW_MS = 1_800L
        private const val SING_CLOCK_DRIFT_SNAP_MS = 280L
        private val activeBridges = Collections.newSetFromMap(WeakHashMap<StandaloneLyricsViewBridge, Boolean>())

        fun isDisplayingLyrics(): Boolean = activeBridges.any { bridge ->
            !bridge.closed && bridge.sessions.values.any { it.owningDisplay && it.view.isShown }
        }

        private fun findActivity(context: Context): Activity? {
            var current: Context? = context
            repeat(16) {
                if (current is Activity) return current
                val next = (current as? ContextWrapper)?.baseContext ?: return null
                if (next === current) return null
                current = next
            }
            return null
        }

        private fun invokeKotlinUnit0(fn: Any?) {
            if (fn == null) return
            runCatching {
                val invoke = fn.javaClass.getMethod("invoke")
                invoke.isAccessible = true
                invoke.invoke(fn)
            }
        }

        private fun invokeKotlinUnit1(fn: Any?, arg: Any?) {
            if (fn == null) return
            runCatching {
                val invoke = fn.javaClass.getMethod("invoke", Any::class.java)
                invoke.isAccessible = true
                invoke.invoke(fn, arg)
            }
        }

        private fun invokeKotlinBoolean1(fn: Any?, arg: Any?): Boolean {
            if (fn == null) return false
            return runCatching {
                val invoke = fn.javaClass.getMethod("invoke", Any::class.java)
                invoke.isAccessible = true
                invoke.invoke(fn, arg) == true
            }.getOrDefault(false)
        }

        private fun readLong0(fn: Any?): Long? {
            if (fn == null) return null
            return runCatching {
                val invoke = fn.javaClass.getMethod("invoke")
                invoke.isAccessible = true
                (invoke.invoke(fn) as? Number)?.toLong()
            }.getOrNull()
        }
    }
}
