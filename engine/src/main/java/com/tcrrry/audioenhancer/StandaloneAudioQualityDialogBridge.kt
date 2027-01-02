package com.tcrrry.audioenhancer

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.shapes.RoundedRectangle
import com.tcrrry.lyrics.sing.SingCoordinator
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Method
import java.util.Locale
import java.util.function.Consumer
import kotlin.math.roundToInt

/**
 * Enhances AM++ 1.7.6's native Compose [dev.amenhancer.player.AudioQualityDetailsDialog]
 * when enabled in "USB 独占增强":
 *
 * - Preserves AM++'s exact liquid glass card (`transitionGlass`), radius (`34.dp`), spring/fade
 *   animation (`scale`, `opacity`, `dimming`), Apple Music vector icon, typography, and pill actions.
 * - Adds a cohesive translucent grouped metadata card showing detailed live song audio specs
 *   (codec, sample rate, bit depth, channels, bitrate, output route / Sing status).
 * - Adds USB Exclusive live signal-path details (DAC name, negotiated UAC spec, volume/processing
 *   path, Smart USB status) plus a native iOS-style quick toggle switch for USB Exclusive.
 */
internal class StandaloneAudioQualityDialogBridge : AutoCloseable {
    private val registrations = ArrayList<PluginRegistration>()
    @Volatile private var closed = false
    @Volatile private var installed = false

    private class HostApis(loader: ClassLoader) {
        val dialogKt: Class<*> = loader.loadClass("dev.amenhancer.player.AudioQualityDetailsDialogKt")
        val dialogMethod: Method = dialogKt.declaredMethods.first {
            it.name == "AudioQualityDetailsDialog" && it.parameterTypes.any { t -> t == Composer::class.java }
        }
        val composerParamIndex: Int = dialogMethod.parameterTypes.indexOfFirst { it == Composer::class.java }

        // PlayerAudioQualityState getters
        val qualityClass: Class<*> = dialogMethod.parameterTypes[0]
        val getVariant: Method = qualityClass.getMethod("getVariant")
        val getBitDepth: Method = qualityClass.getMethod("getBitDepth")
        val getSampleRateHz: Method = qualityClass.getMethod("getSampleRateHz")
        val getCodecMimeType: Method = qualityClass.getMethod("getCodecMimeType")
        val getHiResAvailable: Method = qualityClass.getMethod("getHiResAvailable")

        // Chrome geometry getters
        val chromeClass: Class<*> = dialogMethod.parameterTypes[2]
        val getSystemBars: Method = chromeClass.getMethod("getSystemBars")
        val getCutout: Method = chromeClass.getMethod("getCutout")
        val getDiffusion: Method = chromeClass.getMethod("getDiffusion")
        val insetsClass: Class<*> = getSystemBars.returnType
        val insetLeft: Method = insetsClass.getMethod("getLeft")
        val insetTop: Method = insetsClass.getMethod("getTop")
        val insetRight: Method = insetsClass.getMethod("getRight")
        val insetBottom: Method = insetsClass.getMethod("getBottom")

        // Native vector emblem helpers (optional, graceful fallback if signature changes)
        val vectorKt: Class<*>? = runCatching { loader.loadClass("dev.amenhancer.player.AudioQualityVectorKt") }.getOrNull()
        val disclosureVectorFn: Method? = runCatching {
            vectorKt?.declaredMethods?.firstOrNull {
                it.name == "disclosureAudioQualityVector" && it.parameterTypes.size == 1
            }?.apply { isAccessible = true }
        }.getOrNull()
        val vectorIconFn: Method? = runCatching {
            vectorKt?.declaredMethods?.firstOrNull {
                it.name.startsWith("AudioQualityVectorIcon") && it.parameterTypes.any { t -> t == Composer::class.java }
            }?.apply { isAccessible = true }
        }.getOrNull()
        val vectorGetWidth: Method? = runCatching {
            disclosureVectorFn?.returnType?.declaredMethods?.firstOrNull { it.name.startsWith("getWidth") }
                ?.apply { isAccessible = true }
        }.getOrNull()
        val vectorGetHeight: Method? = runCatching {
            disclosureVectorFn?.returnType?.declaredMethods?.firstOrNull { it.name.startsWith("getHeight") }
                ?.apply { isAccessible = true }
        }.getOrNull()

        // Native transitionGlass modifier (optional, graceful fallback to frosted gradient surface)
        val transitionGlassMethod: Method? = runCatching {
            val cls = loader.loadClass("com.kyant.backdrop.regular.TransitionGlassKt")
            cls.declaredMethods.firstOrNull {
                it.name.startsWith("transitionGlass") &&
                    !it.name.contains("default") &&
                    it.parameterTypes.size == 11 &&
                    it.parameterTypes[0] == Modifier::class.java
            }?.apply { isAccessible = true }
        }.getOrNull()
    }

    fun install(context: PluginContext): Boolean {
        val loader = context.javaClass.classLoader ?: return false
        val app = context.application
        return runCatching {
            val apis = HostApis(loader)
            registrations += context.hooks.hook(apis.dialogMethod, false, object : PluginHook {
                @Suppress("UNCHECKED_CAST")
                override fun before(call: PluginCall) {
                    if (closed || !UsbExclusiveCoordinator.isQualityDetailsEnhanced(app)) return
                    val args = call.arguments ?: return
                    if (apis.composerParamIndex < 11 || args.size <= apis.composerParamIndex) return
                    val qualityObj = args[0] ?: return
                    val variantObj = runCatching { apis.getVariant.invoke(qualityObj) }.getOrNull() ?: return
                    val locale = (args[1] as? Locale) ?: Locale.getDefault()
                    val chromeObj = args[2] ?: return
                    val backdrop = args[3] as? Backdrop
                    val scaleFn = args[4] as? (() -> Float) ?: return
                    val opacityFn = args[5] as? (() -> Float) ?: return
                    val dimmingFn = args[6] as? (() -> Float) ?: return
                    val closing = args[7] as? Boolean ?: false
                    val canOpenSettings = args[8] as? Boolean ?: false
                    val onDismiss = args[9] as? (() -> Unit) ?: return
                    val onSettings = args[10] as? (() -> Unit) ?: return
                    val composer = args[apis.composerParamIndex] as? Composer ?: return

                    val parsedQuality = parseQualityState(apis, qualityObj, variantObj)
                    val parsedChrome = parseChrome(apis, chromeObj)
                    val render: @Composable () -> Unit = {
                        EnhancedAudioQualityDetailsCard(
                            app = app,
                            apis = apis,
                            variantObj = variantObj,
                            quality = parsedQuality,
                            locale = locale,
                            chrome = parsedChrome,
                            backdrop = backdrop,
                            scale = scaleFn,
                            opacity = opacityFn,
                            dimming = dimmingFn,
                            closing = closing,
                            canOpenAudioQualitySettings = canOpenSettings,
                            onDismissRequest = onDismiss,
                            onSettingsRequest = onSettings,
                        )
                    }
                    (render as Function2<Composer, Int, Unit>).invoke(composer, 0)
                    call.returnResult(null)
                }
            })
            context.onClose(::close)
            installed = true
            context.log("AM++ 独立播放器音质详情增强弹窗已接入", null)
            true
        }.onFailure {
            close()
            context.log("AM++ 独立播放器音质详情增强弹窗接入失败", it)
        }.getOrDefault(false)
    }

    override fun close() {
        if (closed) return
        closed = true
        installed = false
        registrations.forEach { runCatching { it.close() } }
        registrations.clear()
    }

    internal data class ParsedQuality(
        val variantName: String,
        val bitDepth: Int?,
        val sampleRateHz: Int?,
        val codecMimeType: String?,
        val hiResAvailable: Boolean,
    )

    private data class InsetsPx(val left: Int, val top: Int, val right: Int, val bottom: Int)
    private data class ParsedChrome(val bars: InsetsPx, val cutout: InsetsPx, val diffusion: Float)

    private fun parseQualityState(apis: HostApis, qualityObj: Any, variantObj: Any): ParsedQuality {
        val name = (variantObj as? Enum<*>)?.name ?: variantObj.toString()
        val bitDepth = runCatching { apis.getBitDepth.invoke(qualityObj) as? Int }.getOrNull()
        val sampleRate = runCatching { apis.getSampleRateHz.invoke(qualityObj) as? Int }.getOrNull()
        val mime = runCatching { apis.getCodecMimeType.invoke(qualityObj) as? String }.getOrNull()
        val hiRes = runCatching { apis.getHiResAvailable.invoke(qualityObj) as? Boolean }.getOrNull() == true
        return ParsedQuality(name, bitDepth, sampleRate, mime, hiRes)
    }

    private fun parseChrome(apis: HostApis, chromeObj: Any): ParsedChrome {
        fun readInsets(getter: Method): InsetsPx {
            val obj = runCatching { getter.invoke(chromeObj) }.getOrNull() ?: return InsetsPx(0, 0, 0, 0)
            return InsetsPx(
                left = (runCatching { apis.insetLeft.invoke(obj) as? Int }.getOrNull() ?: 0).coerceAtLeast(0),
                top = (runCatching { apis.insetTop.invoke(obj) as? Int }.getOrNull() ?: 0).coerceAtLeast(0),
                right = (runCatching { apis.insetRight.invoke(obj) as? Int }.getOrNull() ?: 0).coerceAtLeast(0),
                bottom = (runCatching { apis.insetBottom.invoke(obj) as? Int }.getOrNull() ?: 0).coerceAtLeast(0),
            )
        }
        val diffusion = runCatching { (apis.getDiffusion.invoke(chromeObj) as? Float) ?: 0.5f }.getOrDefault(0.5f)
        return ParsedChrome(readInsets(apis.getSystemBars), readInsets(apis.getCutout), diffusion)
    }

    @OptIn(InternalComposeApi::class)
    @Composable
    private fun EnhancedAudioQualityDetailsCard(
        app: Context,
        apis: HostApis,
        variantObj: Any,
        quality: ParsedQuality,
        locale: Locale,
        chrome: ParsedChrome,
        backdrop: Backdrop?,
        scale: () -> Float,
        opacity: () -> Float,
        dimming: () -> Float,
        closing: Boolean,
        canOpenAudioQualitySettings: Boolean,
        onDismissRequest: () -> Unit,
        onSettingsRequest: () -> Unit,
    ) {
        val isZh = locale.language.equals("zh", ignoreCase = true)
        val heading = variantTitle(quality.variantName, isZh)
        val density = LocalDensity.current
        val requestDismiss by rememberUpdatedState { if (!closing) onDismissRequest() }

        // Observe live USB Exclusive status while the dialog is open
        var usbChecked by remember { mutableStateOf(UsbExclusiveCoordinator.isExclusiveEffectivelyChecked(app)) }
        var usbStatus by remember { mutableStateOf(UsbExclusiveCoordinator.exclusiveStatus()) }
        var usbConfig by remember { mutableStateOf(UsbExclusiveCoordinator.exclusiveConfig()) }
        var quickFeedback by remember { mutableStateOf<String?>(null) }

        DisposableEffect(app, usbChecked) {
            val main = Handler(Looper.getMainLooper())
            val sub = runCatching {
                UsbExclusiveCoordinator.observeExclusiveStatus(Consumer { next ->
                    if (next != null) {
                        main.post {
                            usbStatus = next
                            usbConfig = UsbExclusiveCoordinator.exclusiveConfig()
                            usbChecked = UsbExclusiveCoordinator.isExclusiveEffectivelyChecked(app)
                        }
                    }
                })
            }.getOrNull()
            onDispose { runCatching { sub?.close() } }
        }

        val telemetry = remember(quality, usbStatus) { AudioStreamTelemetry.snapshot() }
        val outputDevice = remember(usbStatus) { AudioStreamTelemetry.activeOutputDeviceSummary(app) }
        val singActive = SingCoordinator.isSeparationActive()
        val usbConflict = UsbExclusiveCoordinator.isConflictActive()
        val usbSupported = UsbExclusiveCoordinator.isSupported()
        val sp = usbStatus.signalPath
        val usbLive = usbChecked && (usbStatus.active || sp?.liveTransfer() == true)

        val effectiveSampleRate = quality.sampleRateHz?.takeIf { it > 0 } ?: telemetry.sampleRateHz
        val effectiveBitDepth = quality.bitDepth?.takeIf { it > 0 } ?: telemetry.bitDepth
        val effectiveCodec = formatCodecLabel(quality.variantName, quality.codecMimeType, telemetry.mimeType, telemetry.codecs, isZh)
        val specSummary = buildNativeSubtitle(quality, effectiveSampleRate, effectiveBitDepth, isZh)
        val rateBitLine = formatRateAndDepth(effectiveSampleRate, effectiveBitDepth, telemetry.outputSampleRateHz, usbLive)
        val channelBitrateLine = formatChannelAndBitrate(quality.variantName, telemetry.channelCount, telemetry.bitrateBps, isZh)
        val outputRouteLine = buildOutputRouteLine(outputDevice, singActive, usbLive, sp?.deviceLine(), isZh)

        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Native scrim + tap outside to dismiss
            Box(
                Modifier.matchParentSize()
                    .drawBehind { drawRect(Color.Black.copy(alpha = 0.20f * dimming())) }
                    .pointerInput(Unit) { detectTapGestures { requestDismiss() } },
            )

            val viewport = computeViewport(
                IntSize(constraints.maxWidth, constraints.maxHeight),
                chrome.bars,
                chrome.cutout,
                density.density,
            )
            val area = computeCardArea(viewport, density.density) ?: return@BoxWithConstraints
            val alignment = Alignment { card, _, _ -> computeCardOrigin(area, card) }
            val heightLimit = with(density) { area.height.toDp() }
            var cardSize by remember { mutableStateOf(IntSize.Zero) }

            val glassModifier = if (backdrop != null && Build.VERSION.SDK_INT >= 33 && apis.transitionGlassMethod != null) {
                val referencePx = with(density) { 64.dp.toPx() }
                val radiusPx = with(density) { QualityCardRadius.toPx() }
                runCatching {
                    val m = apis.transitionGlassMethod
                    val base = Modifier.matchParentSize().graphicsLayer { alpha = opacity() }
                    val sizePacked = Size(referencePx, referencePx)
                    val bgAlpha: () -> Float = { if (opacity() > 0f) 0f else 1f }
                    val boundsFn: () -> Rect = { computeGlassBounds(area, cardSize, scale()) }
                    val radiusFn: () -> Float = { radiusPx * scale() }
                    val arg1: Any = if (m.parameterTypes[2] == java.lang.Long.TYPE) {
                        sizePacked.packedValue
                    } else {
                        sizePacked
                    }
                    m.invoke(
                        null,
                        base,
                        backdrop,
                        arg1,
                        chrome.diffusion,
                        false,
                        true,
                        null,
                        bgAlpha,
                        boundsFn,
                        radiusFn,
                        false,
                    ) as? Modifier
                }.getOrNull()
            } else null

            if (glassModifier != null) {
                Box(glassModifier)
            }
            val surface = if (glassModifier != null) {
                Modifier
            } else {
                Modifier
                    .background(QualityCardFallback)
                    .border(1.dp, Color.White.copy(alpha = 0.10f), QualityCardShape)
            }

            Column(
                Modifier.align(alignment)
                    .width(with(density) { area.width.toDp() })
                    .heightIn(max = heightLimit)
                    .onSizeChanged { cardSize = it }
                    .graphicsLayer {
                        val currentScale = scale()
                        alpha = opacity()
                        scaleX = currentScale
                        scaleY = currentScale
                        transformOrigin = TransformOrigin.Center
                        shape = QualityCardShape
                        clip = true
                    }
                    .then(surface)
                    .semantics {
                        dialog()
                        paneTitle = heading
                        dismiss {
                            requestDismiss()
                            true
                        }
                    }
                    .pointerInput(Unit) { detectTapGestures {} }
                    .verticalScroll(rememberScrollState(), enabled = !closing)
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            ) {
                // 1. Native Apple Music header: vector glyph + title + concise spec subtitle
                Column(
                    Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 28.dp, bottom = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HostQualityVectorEmblem(apis, variantObj)
                    BasicText(
                        heading,
                        style = TextStyle(
                            color = Color.White,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                        ),
                    )
                    if (specSummary.isNotBlank()) {
                        BasicText(
                            specSummary,
                            style = TextStyle(
                                color = Color.White.copy(alpha = 0.78f),
                                fontSize = 13.5.sp,
                                textAlign = TextAlign.Center,
                            ),
                        )
                    }
                    if (quality.hiResAvailable && quality.variantName == "Lossless") {
                        BasicText(
                            if (isZh) "此曲目提供更高解析度无损版本" else "Hi-Res Lossless available",
                            style = TextStyle(
                                color = Color.White.copy(alpha = 0.62f),
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                            ),
                        )
                    }
                }

                // 2. Detailed Song Audio Specs Card (cohesive translucent Apple inset group)
                GroupedGlassSection {
                    DetailSpecRow(if (isZh) "编码格式" else "Codec", effectiveCodec)
                    if (rateBitLine.isNotBlank()) {
                        SectionHairline()
                        DetailSpecRow(if (isZh) "采样与位深" else "Sample / Bit", rateBitLine)
                    }
                    if (channelBitrateLine.isNotBlank()) {
                        SectionHairline()
                        DetailSpecRow(if (isZh) "声道与码率" else "Channels", channelBitrateLine)
                    }
                    SectionHairline()
                    DetailSpecRow(if (isZh) "输出路径" else "Output", outputRouteLine)
                }

                Spacer(Modifier.height(10.dp))

                // 3. USB Exclusive Info & Quick Toggle Card
                GroupedGlassSection {
                    val statusSubtitle = quickFeedback ?: when {
                        usbConflict -> if (isZh) "已避让独立版 AudioEnhancer" else "Yielded to standalone AudioEnhancer"
                        !usbSupported -> if (isZh) "当前宿主版本暂不支持" else "Unsupported host version"
                        usbLive -> sp?.headerBadge()?.takeIf { it.isNotBlank() }
                            ?: (if (isZh) "UAC 独占直出中" else "USB Exclusive active")
                        usbChecked -> usbStatus.message.orEmpty().ifBlank {
                            if (isZh) "等待外接 USB DAC" else "Waiting for USB DAC"
                        }
                        else -> if (isZh) "开启以绕过系统 SRC 重采样" else "Bypass Android SRC"
                    }
                    val dotColor = when {
                        usbLive -> Color(0xFF30D158)
                        usbChecked && !usbConflict -> Color(0xFFFF9F0A)
                        else -> Color.White.copy(alpha = 0.35f)
                    }

                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(
                                enabled = !closing && usbSupported && !usbConflict,
                                role = Role.Switch,
                            ) {
                                val next = !usbChecked
                                val (ok, msg) = UsbExclusiveCoordinator.quickToggleExclusive(app, next)
                                usbChecked = UsbExclusiveCoordinator.isExclusiveEffectivelyChecked(app)
                                usbStatus = UsbExclusiveCoordinator.exclusiveStatus()
                                usbConfig = UsbExclusiveCoordinator.exclusiveConfig()
                                quickFeedback = if (!ok) msg else null
                            }
                            .padding(horizontal = 13.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(6.5.dp).background(dotColor, CircleShape),
                                )
                                Spacer(Modifier.width(6.dp))
                                BasicText(
                                    if (isZh) "USB 独占直出" else "USB Exclusive",
                                    style = TextStyle(
                                        color = Color.White,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (usbChecked && usbConfig.smartUsb) {
                                    Spacer(Modifier.width(6.dp))
                                    Box(
                                        Modifier.background(Color(0x3330D158), CircleShape)
                                            .padding(horizontal = 6.dp, vertical = 1.5.dp),
                                    ) {
                                        BasicText(
                                            if (isZh) "智能" else "Smart",
                                            style = TextStyle(
                                                color = Color(0xFF63E686),
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            BasicText(
                                statusSubtitle,
                                style = TextStyle(
                                    color = if (quickFeedback != null) Color(0xFFFF9F0A) else Color.White.copy(alpha = 0.64f),
                                    fontSize = 11.5.sp,
                                    lineHeight = 14.sp,
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        IosQuickToggle(
                            checked = usbChecked,
                            enabled = !closing && usbSupported && !usbConflict,
                        )
                    }

                    // Show detailed USB Exclusive link info whenever USB Exclusive is enabled or DAC is active
                    if (usbChecked && sp != null) {
                        val dacLine = sp.deviceLine().orEmpty().trim()
                        val negLine = sp.dacNegotiationLine().orEmpty().trim()
                        val procLine = sp.processingLine().orEmpty().trim()
                        val volLine = sp.volumePathLine().orEmpty().trim()
                        val validDac = dacLine.isNotBlank() && dacLine != "未确认"
                        val validNeg = negLine.isNotBlank() && negLine != "未确认"
                        val validProc = procLine.isNotBlank() && procLine != "未确认"
                        val validVol = volLine.isNotBlank() && volLine != "未确认"
                        if (validDac) {
                            SectionHairline()
                            DetailSpecRow(if (isZh) "USB 设备" else "USB DAC", dacLine)
                        }
                        if (validNeg) {
                            SectionHairline()
                            DetailSpecRow(if (isZh) "DAC 协商" else "Negotiated", negLine)
                        }
                        if (validProc || validVol) {
                            val combined = listOfNotNull(
                                procLine.takeIf { validProc },
                                volLine.takeIf { validVol },
                            ).joinToString(" · ")
                            SectionHairline()
                            DetailSpecRow(if (isZh) "独占链路" else "Signal Path", combined)
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                // 4. Native Apple Music bottom action pills
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (canOpenAudioQualitySettings) {
                        NativePillButton(
                            label = if (isZh) "音频质量设置" else "Audio Quality Settings",
                            primary = false,
                            enabled = !closing,
                            onClick = onSettingsRequest,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    NativePillButton(
                        label = if (isZh) "好" else "OK",
                        primary = true,
                        enabled = !closing,
                        onClick = requestDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    @OptIn(InternalComposeApi::class)
    @Composable
    private fun HostQualityVectorEmblem(apis: HostApis, variantObj: Any) {
        val vectorObj = remember(variantObj) {
            runCatching { apis.disclosureVectorFn?.invoke(null, variantObj) }.getOrNull()
        }
        val iconFn = apis.vectorIconFn
        if (vectorObj != null && iconFn != null) {
            val wDp = remember(vectorObj) {
                runCatching { (apis.vectorGetWidth?.invoke(vectorObj) as? Float)?.dp }.getOrNull() ?: 40.dp
            }
            val hDp = remember(vectorObj) {
                runCatching { (apis.vectorGetHeight?.invoke(vectorObj) as? Float)?.dp }.getOrNull() ?: 24.dp
            }
            val mod = Modifier.padding(bottom = 10.dp).size(wDp, hDp)
            val composer = currentComposer
            val invoked = runCatching {
                val pTypes = iconFn.parameterTypes
                val colorArg: Any = if (pTypes.getOrNull(2) == java.lang.Long.TYPE) {
                    Color.White.value.toLong()
                } else {
                    Color.White
                }
                when (pTypes.size) {
                    5 -> iconFn.invoke(null, vectorObj, mod, colorArg, composer, 0)
                    6 -> iconFn.invoke(null, vectorObj, mod, colorArg, composer, 0, 0)
                    else -> error("unexpected vectorIconFn arity ${pTypes.size}")
                }
                true
            }.getOrDefault(false)
            if (invoked) return
        }
    }

    @Composable
    private fun GroupedGlassSection(content: @Composable ColumnScope.() -> Unit) {
        Column(
            Modifier.fillMaxWidth()
                .background(Color.White.copy(alpha = 0.08f), SectionShape)
                .border(0.5.dp, Color.White.copy(alpha = 0.09f), SectionShape)
                .clip(SectionShape),
            content = content,
        )
    }

    @Composable
    private fun SectionHairline() {
        Box(
            Modifier.fillMaxWidth()
                .padding(horizontal = 13.dp)
                .height(0.5.dp)
                .background(Color.White.copy(alpha = 0.09f)),
        )
    }

    @Composable
    private fun DetailSpecRow(label: String, value: String) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 8.5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                label,
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.60f),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
            Spacer(Modifier.width(12.dp))
            BasicText(
                value,
                modifier = Modifier.weight(1f),
                style = TextStyle(
                    color = Color.White.copy(alpha = 0.94f),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    lineHeight = 16.sp,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    private fun IosQuickToggle(checked: Boolean, enabled: Boolean) {
        val progress by animateFloatAsState(
            targetValue = if (checked) 1f else 0f,
            animationSpec = tween(durationMillis = 180),
            label = "usbQuickToggle",
        )
        val trackColor = if (checked) {
            Color(0xFF34C759).copy(alpha = if (enabled) 1f else 0.45f)
        } else {
            Color.White.copy(alpha = if (enabled) 0.22f else 0.12f)
        }
        val density = LocalDensity.current
        val travelPx = with(density) { 20.dp.toPx() }
        Box(
            Modifier.size(width = 46.dp, height = 26.dp)
                .background(trackColor, CircleShape)
                .padding(2.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                Modifier.size(22.dp)
                    .graphicsLayer { translationX = travelPx * progress }
                    .background(Color.White.copy(alpha = if (enabled) 1f else 0.65f), CircleShape),
            )
        }
    }

    @Composable
    private fun NativePillButton(
        label: String,
        primary: Boolean,
        enabled: Boolean,
        onClick: () -> Unit,
        modifier: Modifier,
    ) {
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        val fill = if (primary) {
            if (pressed) Color(0xFFC8C8CE) else Color.White
        } else {
            Color.White.copy(alpha = if (pressed) 0.26f else 0.16f)
        }
        Box(
            modifier.fillMaxHeight()
                .heightIn(min = 46.dp)
                .background(fill, CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 8.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                label,
                style = TextStyle(
                    color = if (primary) Color(0xFF222227) else Color.White,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    lineBreak = LineBreak.Heading,
                ),
            )
        }
    }

    private fun computeViewport(size: IntSize, bars: InsetsPx, cutout: InsetsPx, density: Float): IntRect {
        val margin = (16f * density).roundToInt()
        val left = (maxOf(bars.left, cutout.left, 0) + margin).coerceAtMost(size.width)
        val top = maxOf(bars.top, cutout.top, 0).coerceAtMost(size.height)
        val right = (size.width - maxOf(bars.right, cutout.right, 0) - margin).coerceAtLeast(left)
        val bottom = (size.height - maxOf(bars.bottom, cutout.bottom, 0)).coerceAtLeast(top)
        return IntRect(left, top, right, bottom)
    }

    private fun computeCardArea(viewport: IntRect, density: Float): IntRect? {
        val width = minOf((322f * density).roundToInt(), viewport.width)
        if (width <= 0 || viewport.height <= 0) return null
        val left = viewport.left + ((viewport.width - width) / 2f).roundToInt()
        return IntRect(left, viewport.top, left + width, viewport.bottom)
    }

    private fun computeCardOrigin(area: IntRect, card: IntSize) = IntOffset(
        area.left,
        area.top + ((area.height - card.height) / 2f).roundToInt(),
    )

    private fun computeGlassBounds(area: IntRect, card: IntSize, scale: Float): Rect {
        if (card == IntSize.Zero) return Rect.Zero
        val origin = computeCardOrigin(area, card)
        val width = card.width * scale
        val height = card.height * scale
        return Rect(
            Offset(origin.x + (card.width - width) / 2f, origin.y + (card.height - height) / 2f),
            Size(width, height),
        )
    }

    companion object {
        private val QualityCardRadius = 34.dp
        private val QualityCardShape = RoundedRectangle(QualityCardRadius)
        private val SectionShape = RoundedRectangle(18.dp)
        private val QualityCardFallback = Brush.verticalGradient(listOf(Color(0xD934353D), Color(0xE822232A)))

        internal fun variantTitle(variant: String, isZh: Boolean): String = when (variant) {
            "HiResLossless" -> if (isZh) "高解析度无损" else "Hi-Res Lossless"
            "Lossless" -> if (isZh) "无损" else "Lossless"
            "DolbyAtmos" -> if (isZh) "杜比全景声" else "Dolby Atmos"
            "DolbyAudio" -> if (isZh) "杜比音频" else "Dolby Audio"
            else -> variant
        }

        internal fun formatKhz(hz: Int): String {
            if (hz <= 0) return ""
            val khz = hz / 1000.0
            return if (hz % 1000 == 0) "${hz / 1000} kHz" else String.format(Locale.US, "%.1f kHz", khz)
        }

        internal fun formatCodecLabel(
            variant: String,
            hostMime: String?,
            telemetryMime: String?,
            telemetryCodecs: String?,
            isZh: Boolean,
        ): String {
            val mime = hostMime?.takeIf { it.isNotBlank() } ?: telemetryMime
            val base = AudioFormatUtil.displayCodec(mime, telemetryCodecs)
            return when (variant) {
                "HiResLossless" -> if (base == "ALAC" || base == "PCM") {
                    if (isZh) "ALAC · 高解析度无损" else "ALAC · Hi-Res Lossless"
                } else base
                "Lossless" -> if (base == "ALAC" || base == "PCM") {
                    if (isZh) "ALAC · Apple 无损" else "ALAC · Apple Lossless"
                } else base
                "DolbyAtmos" -> "Dolby Atmos (E-AC-3 JOC)"
                "DolbyAudio" -> "Dolby Audio (AC-3 / E-AC-3)"
                else -> base
            }
        }

        internal fun buildNativeSubtitle(
            quality: ParsedQuality,
            sampleRateHz: Int,
            bitDepth: Int,
            isZh: Boolean,
        ): String {
            val parts = ArrayList<String>(3)
            if (bitDepth > 0) parts += if (isZh) "$bitDepth 位" else "$bitDepth-bit"
            if (sampleRateHz > 0) parts += formatKhz(sampleRateHz)
            val codecShort = when (quality.variantName) {
                "Lossless", "HiResLossless" -> "ALAC"
                "DolbyAtmos" -> "Dolby Atmos"
                "DolbyAudio" -> "Dolby Audio"
                else -> AudioFormatUtil.displayCodec(quality.codecMimeType, null)
            }
            if (parts.isEmpty()) return codecShort
            return "${parts.joinToString("/")} $codecShort"
        }

        internal fun formatRateAndDepth(
            sourceSr: Int,
            bitDepth: Int,
            outputSr: Int,
            usbLive: Boolean,
        ): String {
            val mainParts = ArrayList<String>(2)
            if (sourceSr > 0) mainParts += formatKhz(sourceSr)
            if (bitDepth > 0) mainParts += "$bitDepth-bit"
            val base = mainParts.joinToString(" / ")
            if (base.isBlank()) return ""
            return if (!usbLive && outputSr > 0 && sourceSr > 0 && outputSr != sourceSr) {
                "$base (系统输出 ${formatKhz(outputSr)})"
            } else {
                base
            }
        }

        internal fun formatChannelAndBitrate(
            variant: String,
            channelCount: Int,
            bitrateBps: Int,
            isZh: Boolean,
        ): String {
            val parts = ArrayList<String>(2)
            when {
                variant == "DolbyAtmos" -> parts += if (isZh) "多声道空间音频" else "Spatial Audio"
                channelCount == 1 -> parts += if (isZh) "单声道 (1 ch)" else "Mono (1 ch)"
                channelCount == 2 -> parts += if (isZh) "立体声 (2 ch)" else "Stereo (2 ch)"
                channelCount > 2 -> parts += if (isZh) "$channelCount 声道" else "$channelCount ch"
            }
            if (bitrateBps > 0) {
                parts += "${bitrateBps / 1000} kbps"
            }
            return parts.joinToString(" · ")
        }

        internal fun buildOutputRouteLine(
            deviceSummary: String,
            singActive: Boolean,
            usbLive: Boolean,
            usbDeviceName: String?,
            isZh: Boolean,
        ): String {
            val base = if (usbLive && !usbDeviceName.isNullOrBlank() && usbDeviceName != "未确认") {
                if (isZh) "$usbDeviceName · USB 独占" else "$usbDeviceName · USB Exclusive"
            } else {
                deviceSummary
            }
            return if (singActive) {
                if (isZh) "$base · 人声分离中" else "$base · Sing Active"
            } else {
                base
            }
        }
    }
}
