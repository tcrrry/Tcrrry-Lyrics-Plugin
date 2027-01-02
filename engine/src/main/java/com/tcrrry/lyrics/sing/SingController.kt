package com.tcrrry.lyrics.sing

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.Toast
import dev.amenhancer.plugin.api.PluginContext
import org.francasio.sing.audio.backend.InferenceBackend
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/**
 * Snapshot of Sing runtime state rendered by [com.tcrrry.lyrics.engine.ui.SingSettingsUi].
 */
data class SingUiState @JvmOverloads constructor(
    val moduleEnabled: Boolean,
    val separationActive: Boolean,
    val engineReady: Boolean,
    val engineLoading: Boolean,
    val dolbyOverrideActive: Boolean,
    val currentTrackIsDolby: Boolean,
    val backendSummary: String,
    val deviceSummary: String,
    val config: SingConfig,
    val catalog: SingCatalogSnapshot,
    val downloadProgress: SingDownloadProgress?,
    val isDownloading: Boolean,
    val isCheckingCatalog: Boolean,
    val lastMessage: String,
    val lastError: String,
    val activeChainSummary: String = "",
    val runtimeDiagnostics: String = "",
    val isBenchmarking: Boolean = false,
    val benchmarkSummary: String = "",
    val autoDisabledByConflict: Boolean = false,
    val conflictReason: String = "",
    val monitor: SingMonitorSnapshot = SingMonitorSnapshot()
)

/**
 * Central Sing vocal separation controller owned by [SingCoordinator].
 *
 * Manages config persistence (`sing-v1.properties`), sibling model/runtime reuse,
 * lazy backend initialization, and automatic yield when `com.excent.audioenhancer`
 * has vocal separation enabled.
 */
internal class SingController(
    private val runtime: PluginContext,
    private val onOpenMixer: (View) -> Unit,
    private val onForceDisablePersist: () -> Unit
) : AutoCloseable {

    companion object {
        const val CONFLICT_MESSAGE =
            "检测到 AudioEnhancer 已开启人声分离，已自动关闭本插件人声分离以避免冲突"
    }

    private val configStore = SingConfigStore(runtime.dataDirectory)
    private val nativeInitLockFile = File(runtime.dataDirectory, "sing-native-init.lock")
    val deviceProfile: SingDeviceProfile = SingDeviceProfile.detect(runtime.application)
    private val siblingCacheDir: File? =
        runtime.cacheDirectory?.parentFile?.let { File(it, ExternalSingConflictGuard.AUDIO_ENHANCER_PLUGIN_ID) }
    val runtimeManager: SingRuntimeManager = SingRuntimeManager(
        cacheBaseDir = runtime.cacheDirectory,
        profile = deviceProfile,
        siblingCacheBaseDir = siblingCacheDir
    )
    private val siblingModelsDir: File? =
        ExternalSingConflictGuard.audioEnhancerDataDir(runtime.dataDirectory)?.let { File(it, "sing-models") }
    val modelManager: SingModelManager = SingModelManager(
        dataDirectory = runtime.dataDirectory,
        externalModelsDir = try { runtime.application?.getExternalFilesDir("sing-models") } catch (_: Throwable) { null },
        siblingModelsDir = siblingModelsDir
    )
    private val backendFactory = SingBackendFactory(runtimeManager, deviceProfile)
    private val audioProcessor = SingAudioProcessor()

    private val mainHandler = Handler(Looper.getMainLooper())
    init {
        audioProcessor.onStalled = {
            mainHandler.post {
                if (!closed && separationActive) {
                    separationActive = false
                    SingBadgeState.onSingModeChanged(false)
                    lastError = "分离推理超时，已回退原声"
                    publishState()
                }
            }
        }
    }
    private val initExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Tcrrry_SingInit").apply { isDaemon = true }
    }
    private val downloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Tcrrry_SingDownload").apply { isDaemon = true }
    }
    private val persistExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Tcrrry_SingPersist").apply { isDaemon = true }
    }
    private val observers = CopyOnWriteArrayList<Consumer<SingUiState>>()
    private val initGeneration = AtomicLong(0L)
    private val downloadCancel = AtomicBoolean(false)
    private val pendingPersistConfig = AtomicReference<SingConfig?>(null)
    private val persistDebounceRunnable = Runnable {
        val pending = pendingPersistConfig.getAndSet(null) ?: return@Runnable
        if (closed) {
            persistQuietly(pending)
        } else {
            persistExecutor.execute { persistQuietly(pending) }
        }
    }

    private var pipelineHooks: SingPipelineHooks? = null
    private var conflictWatcher: AutoCloseable? = null
    private var currentBackend: InferenceBackend? = null

    @Volatile private var closed = false
    @Volatile private var moduleEnabled = false
    @Volatile private var config: SingConfig = loadInitialConfig()
    @Volatile private var separationActive = false
    @Volatile private var pendingStart = false
    @Volatile private var engineLoading = false
    @Volatile private var downloadProgress: SingDownloadProgress? = null
    @Volatile private var isDownloading = false
    @Volatile private var isCheckingCatalog = false
    @Volatile private var lastMessage = ""
    @Volatile private var lastError = ""
    @Volatile private var isBenchmarking = false
    @Volatile private var benchmarkSummary = ""
    @Volatile private var autoDisabledByConflict = false
    @Volatile private var conflictReason = ""

    init {
        applyConfigToProcessor(config)
    }

    private fun loadInitialConfig(): SingConfig {
        return try {
            configStore.read()
        } catch (t: Throwable) {
            runtime.log("读取 Sing 配置文件失败，使用默认值", t)
            SingConfig.defaults()
        }
    }

    @Synchronized
    fun start(): Boolean {
        if (closed) return false
        if (ExternalSingConflictGuard.isAudioEnhancerSingEnabled(runtime.dataDirectory)) {
            markAutoDisabledByConflict(showToastNotice = true)
            return false
        }
        if (moduleEnabled) return true

        autoDisabledByConflict = false
        conflictReason = ""
        lastError = ""

        val hooks = SingPipelineHooks(
            runtime = runtime,
            processor = audioProcessor,
            onUserToggleSeparation = { enable -> handleSeparationToggle(enable, fromHost = true) },
            onNativeSliderLevel = { raw -> handleNativeSliderChange(raw) },
            onLongPressVocalControl = onOpenMixer,
            isSingReadyForUi = { moduleEnabled && !autoDisabledByConflict && (audioProcessor.isEngineReady || hasAnyReadyModel()) },
            allowZeroFloor = { config.allowZeroFloor },
            currentVocalVolume = { config.vocalVolume },
            isTwoWaySlider = { config.twoWaySlider },
            onExternalConflictDetected = { autoDisableDueToConflict() },
            currentAccompanimentVolume = { config.accompanimentVolume },
            onNativeSliderDragFinished = { flushPendingConfigPersist(sync = false) }
        )
        hooks.install()
        pipelineHooks = hooks
        moduleEnabled = true

        conflictWatcher?.let { runCatching { it.close() } }
        conflictWatcher = ExternalSingConflictGuard.watchAudioEnhancer(runtime.dataDirectory) {
            autoDisableDueToConflict()
        }

        // Warm up backend asynchronously ONLY if a verified model is already present locally
        // and the previous process did not crash natively while loading Sing.
        if (nativeInitLockFile.isFile) {
            val crashedModel = runCatching { nativeInitLockFile.readText().trim() }.getOrDefault("")
            runCatching { nativeInitLockFile.delete() }
            lastError = "上次加载人声分离引擎${if (crashedModel.isNotBlank()) "（$crashedModel）" else ""}发生底层异常退出，已暂停启动自动加载以防止闪退；请在设置中重新下载或手动重试"
            runtime.log("Sing 检测到上次原生加载崩溃锁，已跳过本次启动自动预加载: $crashedModel", null)
        } else if (resolveConfiguredVersion(config)?.let { modelManager.isReady(it.second) } == true) {
            scheduleBackendInit()
        }
        publishState()
        return true
    }

    @Synchronized
    fun stop() {
        pendingStart = false
        flushPendingConfigPersist(sync = true)
        if (!moduleEnabled && pipelineHooks == null && !separationActive) return
        moduleEnabled = false
        initGeneration.incrementAndGet()
        engineLoading = false
        conflictWatcher?.let { runCatching { it.close() } }
        conflictWatcher = null
        deactivateSeparationInternal(
            reason = "已停用人声分离模块",
            immediateBadgeRestore = true
        )
        pipelineHooks?.let { runCatching { it.close() } }
        pipelineHooks = null
        releaseBackendQuietly()
        publishState()
    }

    @Synchronized
    fun markAutoDisabledByConflict(showToastNotice: Boolean = false) {
        autoDisabledByConflict = true
        conflictReason = CONFLICT_MESSAGE
        lastError = CONFLICT_MESSAGE
        if (showToastNotice) {
            showToast(CONFLICT_MESSAGE)
        }
        publishState()
    }

    fun autoDisableDueToConflict() {
        synchronized(this) {
            if (closed) return
            val wasEnabled = moduleEnabled || pipelineHooks != null || separationActive
            moduleEnabled = false
            initGeneration.incrementAndGet()
            engineLoading = false
            conflictWatcher?.let { runCatching { it.close() } }
            conflictWatcher = null
            deactivateSeparationInternal(
                reason = CONFLICT_MESSAGE,
                immediateBadgeRestore = true
            )
            pipelineHooks?.let { runCatching { it.close() } }
            pipelineHooks = null
            releaseBackendQuietly()
            runCatching { onForceDisablePersist() }
            autoDisabledByConflict = true
            conflictReason = CONFLICT_MESSAGE
            lastError = CONFLICT_MESSAGE
            if (wasEnabled) {
                runtime.log(CONFLICT_MESSAGE, null)
                showToast(CONFLICT_MESSAGE)
            }
            publishState()
        }
    }

    fun hasConflictWithAudioEnhancer(): Boolean =
        ExternalSingConflictGuard.isAudioEnhancerSingEnabled(runtime.dataDirectory)

    @Synchronized
    fun clearConflictIfResolved() {
        if (autoDisabledByConflict && !hasConflictWithAudioEnhancer()) {
            autoDisabledByConflict = false
            conflictReason = ""
            if (lastError == CONFLICT_MESSAGE) {
                lastError = ""
            }
            publishState()
        }
    }

    fun state(): SingUiState = SingUiState(
        moduleEnabled = moduleEnabled,
        separationActive = separationActive,
        engineReady = audioProcessor.isEngineReady,
        engineLoading = engineLoading,
        dolbyOverrideActive = false,
        currentTrackIsDolby = false,
        backendSummary = when {
            engineLoading -> "正在初始化推理引擎..."
            audioProcessor.isEngineReady && separationActive ->
                "${audioProcessor.activeProviderShort} · 通道：${audioProcessor.activePathLabel}"
            audioProcessor.isEngineReady -> audioProcessor.activeProviderShort
            else -> "未加载模型"
        },
        deviceSummary = deviceProfile.summaryText,
        config = config,
        catalog = modelManager.catalog(),
        downloadProgress = downloadProgress,
        isDownloading = isDownloading,
        isCheckingCatalog = isCheckingCatalog,
        lastMessage = lastMessage,
        lastError = lastError,
        activeChainSummary = buildActiveChainSummary(),
        runtimeDiagnostics = if (separationActive) audioProcessor.runtimeDiagnosticsSummary() else "",
        isBenchmarking = isBenchmarking,
        benchmarkSummary = benchmarkSummary,
        autoDisabledByConflict = autoDisabledByConflict,
        conflictReason = conflictReason,
        monitor = audioProcessor.monitorSnapshot()
    )

    private fun buildActiveChainSummary(): String {
        val chain = audioProcessor.activeChainLabel
        val fmt = audioProcessor.activeInputFormatLabel
        return when {
            chain.isNotBlank() && fmt.isNotBlank() -> "$chain · $fmt"
            chain.isNotBlank() -> chain
            fmt.isNotBlank() -> fmt
            else -> ""
        }
    }

    fun observe(observer: Consumer<SingUiState>): AutoCloseable {
        observers.add(observer)
        observer.accept(state())
        return AutoCloseable { observers.remove(observer) }
    }

    private fun publishState() {
        val snap = state()
        for (obs in observers) {
            try {
                obs.accept(snap)
            } catch (_: Throwable) {}
        }
    }

    fun updateConfig(transform: (SingConfig) -> SingConfig, reloadBackend: Boolean = false): String {
        val next = transform(config).sanitized()
        return try {
            configStore.write(next)
            val prev = config
            config = next
            applyConfigToProcessor(next)
            val backendDirty = reloadBackend ||
                prev.selectedModelId != next.selectedModelId ||
                prev.selectedVersionFile != next.selectedVersionFile ||
                prev.hardwareTarget != next.hardwareTarget ||
                prev.cpuThreads != next.cpuThreads ||
                prev.mnnLowPrecision != next.mnnLowPrecision
            if (moduleEnabled && backendDirty) {
                scheduleBackendInit()
            }
            publishState()
            "已保存 Sing 设置"
        } catch (t: Throwable) {
            runtime.log("保存 Sing 配置失败", t)
            "保存设置失败：${t.message ?: "请重试"}"
        }
    }

    fun setVocalVolume(volume: Float) {
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.vocalVolume = clamped
        val next = config.copy(vocalVolume = clamped)
        config = next
        persistDebounced(next)
        pipelineHooks?.syncNativeSliderLevel(next.vocalVolume, next.accompanimentVolume, next.twoWaySlider)
        StandaloneSingBridge.notifyStateChanged()
        publishState()
    }

    fun setAccompanimentVolume(volume: Float) {
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.accompanimentVolume = clamped
        val next = config.copy(accompanimentVolume = clamped)
        config = next
        persistDebounced(next)
        pipelineHooks?.syncNativeSliderLevel(next.vocalVolume, next.accompanimentVolume, next.twoWaySlider)
        StandaloneSingBridge.notifyStateChanged()
        publishState()
    }

    fun setStemVolumes(vocal: Float, accompaniment: Float) {
        val v = SingConfig.clampGain(vocal)
        val a = SingConfig.clampGain(accompaniment)
        audioProcessor.vocalVolume = v
        audioProcessor.accompanimentVolume = a
        val next = config.copy(vocalVolume = v, accompanimentVolume = a)
        config = next
        persistDebounced(next)
        pipelineHooks?.syncNativeSliderLevel(next.vocalVolume, next.accompanimentVolume, next.twoWaySlider)
        StandaloneSingBridge.notifyStateChanged()
        publishState()
    }

    fun isModuleEnabledNow(): Boolean = moduleEnabled && !closed && !autoDisabledByConflict

    fun isAllowZeroFloorNow(): Boolean = config.allowZeroFloor

    fun standaloneSliderFraction(minLevel: Float): Float {
        val normalized = SingStemMixer.unmapNativeSlider(
            config.vocalVolume,
            config.accompanimentVolume,
            config.twoWaySlider,
        )
        return StandaloneSingBridge.mapNormalizedToStandaloneLevel(normalized, config.allowZeroFloor)
            .coerceIn(minLevel, 1f)
    }

    fun applyStandaloneToggle(enable: Boolean): Boolean =
        handleSeparationToggle(enable, fromHost = true)

    fun applyStandaloneSliderLevel(normalized01: Float) {
        handleNativeSliderChange(normalized01)
    }

    fun flushStandalonePersist() {
        flushPendingConfigPersist(sync = false)
    }

    fun toggleSeparationFromUi(enable: Boolean): String {
        val ok = handleSeparationToggle(enable, fromHost = false)
        if (ok) {
            pipelineHooks?.notifyHostSeparationState(enable)
            StandaloneSingBridge.notifyStateChanged()
        }
        return if (ok) lastMessage else lastError.ifBlank { "无法切换人声分离状态" }
    }

    @Synchronized
    private fun handleSeparationToggle(enable: Boolean, fromHost: Boolean): Boolean {
        if (enable && ExternalSingConflictGuard.isAudioEnhancerSingEnabled(runtime.dataDirectory)) {
            autoDisableDueToConflict()
            return false
        }
        if (!moduleEnabled || closed) {
            lastError = "请先开启「启用人声分离」总开关"
            publishState()
            return false
        }
        if (!enable) {
            pendingStart = false
            if (!separationActive && !audioProcessor.isEnabled) {
                return true
            }
            deactivateSeparationInternal(reason = "已关闭人声分离，恢复原生播放链路", drain = true)
            return true
        }
        if (separationActive && audioProcessor.isEnabled) {
            return true
        }

        val resolved = resolveConfiguredVersion(config)
        if (resolved == null) {
            lastError = "尚未选择分离模型，请在模型管理中下载并选择模型"
            showToast(lastError)
            publishState()
            return false
        }
        val (model, version) = resolved
        if (!audioProcessor.isEngineReady) {
            if (!engineLoading) scheduleBackendInit()
            if (!engineLoading && !audioProcessor.isEngineReady) {
                showToast(lastError)
                return false
            }
            // More taps must not invalidate the in-flight backend generation.
            if (!audioProcessor.isEngineReady) {
                pendingStart = true
                lastMessage = "模型加载完毕后将开启人声分离"
                publishState()
                return true
            }
        }
        pendingStart = false
        lastError = ""
        lastMessage = "实时人声分离已开启 (${audioProcessor.activeProviderShort})"
        audioProcessor.vocalVolume = config.vocalVolume
        audioProcessor.accompanimentVolume = config.accompanimentVolume
        separationActive = true
        audioProcessor.isEnabled = true
        SingBadgeState.onSingModeChanged(true)
        SingClockSync.notifyClockResync()
        runtime.log(
            "Tcrrry Sing 实时人声分离已启动 (provider=${audioProcessor.activeProviderShort}, vocal=${config.vocalVolume}, inst=${config.accompanimentVolume})",
            null
        )
        publishState()
        return true
    }

    @Synchronized
    private fun deactivateSeparationInternal(
        reason: String,
        immediateBadgeRestore: Boolean = false,
        drain: Boolean = false
    ) {
        val wasActive = separationActive || audioProcessor.isEnabled
        separationActive = false
        if (drain) audioProcessor.stopAfterDrain() else audioProcessor.isEnabled = false
        if (immediateBadgeRestore) {
            SingBadgeState.resetImmediate()
        } else {
            SingBadgeState.onSingModeChanged(false)
        }
        SingClockSync.reset()
        if (wasActive) {
            SingClockSync.notifyClockResync()
        }
        lastMessage = reason
        if (wasActive) {
            runtime.log("Tcrrry Sing 实时人声分离已关闭 ($reason)", null)
        }
        publishState()
    }

    private fun handleNativeSliderChange(rawLevel: Float) {
        val mapped = SingStemMixer.mapNativeSlider(rawLevel, config.twoWaySlider, config.accompanimentVolume)
        audioProcessor.vocalVolume = mapped.vocalGain
        audioProcessor.accompanimentVolume = mapped.accompanimentGain
        val next = config.copy(
            vocalVolume = mapped.vocalGain,
            accompanimentVolume = mapped.accompanimentGain
        )
        config = next
        persistDebounced(next)
        publishState()
    }

    fun selectModel(modelId: String, versionFile: String = ""): String {
        val cat = modelManager.catalog()
        val entry = cat.findModel(modelId) ?: return "未找到模型：$modelId"
        val version = if (versionFile.isNotBlank()) {
            entry.versions.firstOrNull { it.fileName == versionFile }
        } else {
            SingModelCatalog.selectRecommendedVersion(entry, deviceProfile, config.hardwareTarget)
        } ?: return "未找到可用模型版本"

        return updateConfig(
            transform = { it.copy(selectedModelId = entry.id, selectedVersionFile = version.fileName) },
            reloadBackend = true
        )
    }

    fun downloadModelAsync(model: SingModelEntry, version: SingModelVersion, autoSelect: Boolean = true) {
        if (isDownloading) return
        downloadCancel.set(false)
        isDownloading = true
        lastError = ""
        lastMessage = "准备下载 ${version.fileName}..."
        downloadProgress = SingDownloadProgress(version.fileName, 0L, version.sizeBytes, 0f, "准备下载...")
        publishState()

        downloadExecutor.execute {
            try {
                if (version.isOnnx) {
                    val wantQnn = deviceProfile.supportsQnnHtp &&
                        (config.hardwareTarget == SingConfig.HardwareTarget.AUTO ||
                            config.hardwareTarget == SingConfig.HardwareTarget.NPU)
                    runtimeManager.ensureOnnxReady(requireQnn = wantQnn, cancelFlag = downloadCancel) { stage, frac ->
                        downloadProgress = SingDownloadProgress(version.fileName, 0L, version.sizeBytes, frac * 0.25f, stage)
                        publishState()
                    }
                } else {
                    runtimeManager.ensureDspReady(cancelFlag = downloadCancel) { stage, frac ->
                        downloadProgress = SingDownloadProgress(version.fileName, 0L, version.sizeBytes, frac * 0.20f, stage)
                        publishState()
                    }
                }

                modelManager.downloadModel(version, downloadCancel) { prog ->
                    downloadProgress = prog.copy(fraction = 0.25f + prog.fraction * 0.75f)
                    publishState()
                }

                isDownloading = false
                downloadProgress = null
                lastError = ""
                lastMessage = "${model.name} (${version.precision.uppercase()}) 下载并校验完成"
                if (autoSelect) {
                    val next = config.copy(selectedModelId = model.id, selectedVersionFile = version.fileName).sanitized()
                    config = next
                    persistQuietly(next)
                    if (moduleEnabled) scheduleBackendInit()
                }
                publishState()
            } catch (t: Throwable) {
                isDownloading = false
                downloadProgress = null
                val cancelled = downloadCancel.get() || (t.message?.contains("取消") == true)
                if (cancelled) {
                    lastMessage = "已取消下载（不影响正常音乐播放）"
                    lastError = ""
                } else {
                    lastError = "下载失败：${t.message ?: t.javaClass.simpleName}（不影响正常音乐播放）"
                    runtime.log("Sing 模型/运行库下载失败", t)
                }
                publishState()
            }
        }
    }

    fun cancelDownload() {
        downloadCancel.set(true)
        lastMessage = "正在取消下载..."
        publishState()
    }

    fun deleteModel(version: SingModelVersion): String {
        val currentSelected = resolveConfiguredVersion(config)?.second?.fileName == version.fileName
        if (currentSelected && separationActive) {
            deactivateSeparationInternal("模型已删除，已停止人声分离")
        }
        val ok = modelManager.deleteModel(version)
        if (currentSelected) {
            releaseBackendQuietly()
        }
        lastMessage = if (ok) "已删除模型文件 ${version.fileName}" else "删除模型文件失败"
        publishState()
        return lastMessage
    }

    fun checkCatalogUpdatesAsync() {
        if (isCheckingCatalog) return
        isCheckingCatalog = true
        lastError = ""
        publishState()
        downloadExecutor.execute {
            try {
                val res = modelManager.refreshCatalog()
                isCheckingCatalog = false
                lastMessage = res.message
                if (res.remoteVersion != config.catalogVersion) {
                    val next = config.copy(catalogVersion = res.remoteVersion)
                    config = next
                    persistQuietly(next)
                }
                publishState()
            } catch (t: Throwable) {
                isCheckingCatalog = false
                lastError = "检查模型目录更新失败：${t.message ?: t.javaClass.simpleName}"
                runtime.log("检查 Sing 模型目录更新失败", t)
                publishState()
            }
        }
    }

    fun verifySelectedModelIntegrity(): String {
        val resolved = resolveConfiguredVersion(config) ?: return "尚未选择模型"
        val (model, version) = resolved
        val status = modelManager.checkIntegrity(version)
        val msg = when (status) {
            SingModelIntegrity.READY -> "${model.name} (${version.fileName}) SHA-256 校验通过"
            SingModelIntegrity.MISSING -> "模型文件缺失：${version.fileName}"
            SingModelIntegrity.SIZE_MISMATCH -> "模型文件大小异常：${version.fileName}，建议重新下载"
            SingModelIntegrity.CORRUPTED -> "模型文件已损坏（SHA-256 不匹配）：${version.fileName}，请删除后重新下载"
        }
        if (status == SingModelIntegrity.READY) {
            lastMessage = msg
            lastError = ""
        } else {
            lastError = msg
        }
        publishState()
        return msg
    }

    fun runBackendBenchmarkAsync(): String {
        if (!moduleEnabled || closed) return "请先启用「人声分离」模块"
        if (isBenchmarking) return "正在测速中，请稍候..."
        if (separationActive) return "请先停止当前人声分离后再测速"
        if (isDownloading || engineLoading) return "引擎或下载任务进行中，请稍后再试"

        val resolved = resolveConfiguredVersion(config) ?: return "请先下载并选择一个模型后再测速"
        val (entry, version) = resolved
        if (modelManager.checkIntegrity(version) != SingModelIntegrity.READY) {
            return "所选模型尚未下载完整，请先下载模型"
        }

        isBenchmarking = true
        lastError = ""
        lastMessage = "正在实测 ${entry.name} (${version.precisionBadge}) 各后端速度..."
        publishState()

        val snapCfg = config
        val modelFile = modelManager.modelFile(version)
        downloadExecutor.execute {
            try {
                val results = backendFactory.benchmarkBackends(entry, version, modelFile, snapCfg)
                val formatted = results.joinToString("\n") { r ->
                    if (r.error.isNotBlank()) {
                        "${r.providerLabel}: 不可用 (${r.error.take(64)})"
                    } else {
                        String.format(
                            Locale.US,
                            "%s: %d ms (%.1f× 实时) · 推荐 %s",
                            r.providerLabel,
                            r.avgMs,
                            r.realtimeFactor,
                            r.recommendedQualityMode
                        )
                    }
                }
                Log.i("Tcrrry_Sing_Bench", "Benchmark [${entry.id}/${version.fileName}]:\n$formatted")
                runtime.log("Sing 后端实测 [${entry.id}/${version.fileName}]:\n$formatted", null)
                benchmarkSummary = formatted
                lastMessage = "后端实测完成 (${entry.name})"
            } catch (t: Throwable) {
                lastError = "后端测速失败：${t.message ?: t.javaClass.simpleName}"
                runtime.log("Sing 后端测速失败", t)
            } finally {
                isBenchmarking = false
                publishState()
            }
        }
        return "开始实测后端推理速度，请稍候数秒..."
    }

    private fun scheduleBackendInit() {
        pendingStart = false
        val gen = initGeneration.incrementAndGet()
        val snapConfig = config
        val resolved = resolveConfiguredVersion(snapConfig)
        if (resolved == null) {
            releaseBackendQuietly()
            engineLoading = false
            publishState()
            return
        }
        val (entry, version) = resolved
        val integrity = modelManager.checkIntegrity(version)
        if (integrity != SingModelIntegrity.READY) {
            releaseBackendQuietly()
            engineLoading = false
            lastError = modelManager.statusDescription(version)
            publishState()
            return
        }

        engineLoading = true
        lastError = ""
        lastMessage = "正在加载 ${entry.name} (${version.precision.uppercase()})..."
        publishState()

        initExecutor.execute {
            if (closed || !moduleEnabled || gen != initGeneration.get()) return@execute
            runCatching {
                nativeInitLockFile.parentFile?.mkdirs()
                nativeInitLockFile.writeText("${entry.id}:${version.fileName}:${deviceProfile.primaryAbi}")
            }
            try {
                val file = modelManager.modelFile(version)
                val backend = backendFactory.createBackend(entry, version, file, snapConfig)
                if (closed || !moduleEnabled || gen != initGeneration.get()) {
                    try { backend.close() } catch (_: Throwable) {}
                    return@execute
                }
                val previous: InferenceBackend?
                synchronized(this) {
                    previous = currentBackend
                    currentBackend = backend
                    audioProcessor.attachBackend(backend)
                }
                if (previous != null && previous !== backend) {
                    try { previous.close() } catch (_: Throwable) {}
                }
                engineLoading = false
                lastError = ""
                lastMessage = "引擎就绪：${backend.shortProviderName}"
                runtime.log("Sing 推理引擎就绪: ${backend.providerName}", null)
                mainHandler.post {
                    if (gen == initGeneration.get() && pendingStart && isModuleEnabledNow()) {
                        pendingStart = false
                        toggleSeparationFromUi(true)
                    }
                }
                publishState()
            } catch (t: Throwable) {
                if (gen != initGeneration.get()) return@execute
                pendingStart = false
                mainHandler.post { StandaloneSingBridge.notifyStateChanged() }
                engineLoading = false
                lastError = "推理引擎初始化失败：${t.message ?: t.javaClass.simpleName}（不影响正常播放）"
                runtime.log("Sing 推理后端初始化失败", t)
                publishState()
            } finally {
                runCatching { nativeInitLockFile.delete() }
            }
        }
    }

    fun resolveConfiguredVersion(cfg: SingConfig): Pair<SingModelEntry, SingModelVersion>? {
        val cat = modelManager.catalog()
        if (cfg.selectedModelId.isBlank()) return null
        val entry = cat.findModel(cfg.selectedModelId) ?: return null
        val ver = if (cfg.selectedVersionFile.isNotBlank()) {
            entry.versions.firstOrNull { it.fileName == cfg.selectedVersionFile }
        } else {
            null
        } ?: SingModelCatalog.selectRecommendedVersion(entry, deviceProfile, cfg.hardwareTarget)
        return entry to ver
    }

    private fun hasAnyReadyModel(): Boolean {
        val resolved = resolveConfiguredVersion(config)
        return resolved != null && modelManager.isReady(resolved.second)
    }

    private fun applyConfigToProcessor(cfg: SingConfig) {
        audioProcessor.vocalVolume = cfg.vocalVolume
        audioProcessor.accompanimentVolume = cfg.accompanimentVolume
        audioProcessor.smoothRamp = cfg.smoothVocalRamp
        audioProcessor.preserveSide = cfg.preserveSide
        audioProcessor.ecoMode = cfg.ecoMode
        audioProcessor.qualityMode = cfg.qualityMode
        audioProcessor.purityMode = cfg.purityMode
    }

    private fun persistDebounced(cfg: SingConfig) {
        pendingPersistConfig.set(cfg)
        mainHandler.removeCallbacks(persistDebounceRunnable)
        mainHandler.postDelayed(persistDebounceRunnable, 300L)
    }

    fun flushPendingConfigPersist(sync: Boolean = false) {
        mainHandler.removeCallbacks(persistDebounceRunnable)
        val pending = pendingPersistConfig.getAndSet(null) ?: return
        if (sync || closed) {
            persistQuietly(pending)
        } else {
            persistExecutor.execute { persistQuietly(pending) }
        }
    }

    private fun persistQuietly(cfg: SingConfig) {
        try {
            configStore.write(cfg)
        } catch (t: Throwable) {
            runtime.log("后台持久化 Sing 配置失败", t)
        }
    }

    private fun releaseBackendQuietly() {
        val old: InferenceBackend?
        synchronized(this) {
            audioProcessor.detachBackend()
            old = currentBackend
            currentBackend = null
        }
        if (old != null) {
            try { old.close() } catch (_: Throwable) {}
        }
    }

    private fun showToast(text: String) {
        if (text.isBlank()) return
        val ctx: Context = runtime.application ?: return
        mainHandler.post {
            try {
                Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {}
        }
    }

    fun isSeparationActiveNow(): Boolean = separationActive || pendingStart // processor may still drain after OFF

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        flushPendingConfigPersist(sync = true)
        downloadCancel.set(true)
        stop()
        audioProcessor.release()
        initExecutor.shutdownNow()
        downloadExecutor.shutdownNow()
        persistExecutor.shutdown()
        observers.clear()
    }
}
