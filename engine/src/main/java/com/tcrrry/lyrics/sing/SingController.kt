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
    val separationPending: Boolean = false,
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
    /** User asked to enable separation while the engine was still loading. */
    @Volatile private var pendingSeparationEnable = false
    @Volatile private var engineLoading = false
    /** Identity of the in-flight backend init, for deduping repeat schedule calls. */
    @Volatile private var initInFlightKey: String? = null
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
            onNativeSliderDragFinished = { flushPendingConfigPersist(sync = false) },
            currentSeparationActive = { separationActive || pendingSeparationEnable }
        )
        hooks.install()
        pipelineHooks = hooks
        moduleEnabled = true

        conflictWatcher?.let { runCatching { it.close() } }
        conflictWatcher = ExternalSingConflictGuard.watchAudioEnhancer(runtime.dataDirectory) {
            autoDisableDueToConflict()
        }

        // Warm up backend asynchronously ONLY if a model file is already present
        // locally and the previous process did not crash natively while loading
        // Sing. Quick size check only: full SHA-256 runs on the init executor,
        // never on the caller's (often main) thread.
        if (nativeInitLockFile.isFile) {
            val crashedModel = runCatching { nativeInitLockFile.readText().trim() }.getOrDefault("")
            runCatching { nativeInitLockFile.delete() }
            lastError = "上次加载人声分离引擎${if (crashedModel.isNotBlank()) "（$crashedModel）" else ""}发生底层异常退出，已暂停启动自动加载以防止闪退；请在设置中重新下载或手动重试"
            runtime.log("Sing 检测到上次原生加载崩溃锁，已跳过本次启动自动预加载: $crashedModel", null)
        } else if (resolveConfiguredVersion(config)?.let {
                modelManager.quickIntegrityCheck(it.second) == SingModelIntegrity.READY
            } == true) {
            scheduleBackendInit()
        }
        publishState()
        return true
    }

    @Synchronized
    fun stop() {
        flushPendingConfigPersist(sync = true)
        pendingSeparationEnable = false
        if (!moduleEnabled && pipelineHooks == null && !separationActive) return
        moduleEnabled = false
        initGeneration.incrementAndGet()
        initInFlightKey = null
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
            pendingSeparationEnable = false
            initGeneration.incrementAndGet()
            initInFlightKey = null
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
        separationPending = pendingSeparationEnable,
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
        publishState()
    }

    fun setAccompanimentVolume(volume: Float) {
        val clamped = SingConfig.clampGain(volume)
        audioProcessor.accompanimentVolume = clamped
        val next = config.copy(accompanimentVolume = clamped)
        config = next
        persistDebounced(next)
        pipelineHooks?.syncNativeSliderLevel(next.vocalVolume, next.accompanimentVolume, next.twoWaySlider)
        publishState()
    }

    fun setStemVolumes(vocal: Float, accompaniment: Float) {
        val v = SingConfig.clampGain(vocal)
        val a = SingConfig.clampGain(accompaniment)
        runtime.log(
            "Sing preset/volume press vocal=$v accompaniment=$a active=$separationActive " +
                "engineReady=${audioProcessor.isEngineReady} t=${System.currentTimeMillis()}",
            null
        )
        audioProcessor.setVolumes(v, a)
        val next = config.copy(vocalVolume = v, accompanimentVolume = a)
        config = next
        persistDebounced(next)
        pipelineHooks?.syncNativeSliderLevel(next.vocalVolume, next.accompanimentVolume, next.twoWaySlider)
        publishState()
    }

    fun toggleSeparationFromUi(enable: Boolean): String {
        runtime.log(
            "Sing separation button press enable=$enable active=$separationActive " +
                "pending=$pendingSeparationEnable engineReady=${audioProcessor.isEngineReady} " +
                "engineLoading=$engineLoading t=${System.currentTimeMillis()}",
            null
        )
        val ok = handleSeparationToggle(enable, fromHost = false)
        // Pending enable: host mode/seek sync happens when the engine actually
        // activates (see scheduleBackendInit), not while it is still loading.
        if (ok && (!enable || separationActive)) {
            pipelineHooks?.notifyHostSeparationState(enable)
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
            val wasPending = pendingSeparationEnable
            pendingSeparationEnable = false
            if (!separationActive && !audioProcessor.isEnabled) {
                lastError = ""
                lastMessage = if (wasPending) {
                    "已取消自动开启人声分离"
                } else {
                    "人声分离已关闭"
                }
                publishState()
                return true
            }
            deactivateSeparationInternal(reason = "已关闭人声分离，恢复原生播放链路", immediateBadgeRestore = false)
            return true
        }
        if (separationActive && audioProcessor.isEnabled) {
            lastError = ""
            publishState()
            return true
        }
        if (pendingSeparationEnable && engineLoading) {
            // Already queued: keep the original request, do not re-hash/re-init.
            lastError = ""
            publishState()
            return true
        }
        // 1.5.1.19: no fresh enable while the smart audio transition
        // is running (mic tap, settings switch and mixer pill all
        // funnel through here). Returning false keeps every visual
        // state unlit: the mic optimistic toggle only applies on
        // accept, the host setMode/setVocalAttenuationMode hooks
        // swallow the mode change, and the settings/mixer UI settles
        // back from publishState. Already-active / drain-exit /
        // pending separation is handled above and never reaches here,
        // so separation that entered the transition already on keeps
        // suppressing it as before. Tap again after the transition
        // ends to enable normally.
        if (AutoTransitionGate.shouldBlockSeparationEnable(
                enable = true,
                alreadyActive = separationActive || pendingSeparationEnable ||
                    audioProcessor.isEnabled,
                transitionActive = AutoTransitionGate.isTransitionActive(),
            )
        ) {
            return blockEnableDuringTransition(fromHost)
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
            // Quick existence/size check only; SHA-256 runs on the init executor.
            val integrity = modelManager.quickIntegrityCheck(version)
            if (integrity != SingModelIntegrity.READY) {
                lastError = when (integrity) {
                    SingModelIntegrity.MISSING -> "模型 ${model.name} 尚未下载，请先在模型管理中下载"
                    SingModelIntegrity.SIZE_MISMATCH -> "模型 ${version.fileName} 文件不完整，请重新下载"
                    SingModelIntegrity.CORRUPTED -> "模型 ${version.fileName} SHA-256 校验失败，请重新下载"
                    SingModelIntegrity.READY -> ""
                }
                showToast(lastError)
                publishState()
                return false
            }
            // Model present but engine not ready: accept the tap now and activate
            // automatically once init succeeds instead of failing with "retry later".
            pendingSeparationEnable = true
            lastError = ""
            scheduleBackendInit()
            if (audioProcessor.isEngineReady) {
                // Init finished synchronously-fast / was already ready after all.
                pendingSeparationEnable = false
                activateSeparationInternal()
                return true
            }
            lastMessage = "正在加载模型 ${model.name}，加载完成后将自动开启人声分离"
            if (fromHost) showToast(lastMessage)
            publishState()
            return true
        }

        pendingSeparationEnable = false
        activateSeparationInternal()
        return true
    }

    /**
     * 1.5.1.19: reject a fresh enable during a smart transition.
     * Feedback: toast (host mic path; settings/mixer toast the
     * returned message themselves), a brief 智能混音 pill flash via
     * the gate listener, and a diagnostic log line. No pending flag
     * is left behind, so nothing auto-enables when the transition
     * ends; the user taps again. Caller must hold the monitor.
     */
    private fun blockEnableDuringTransition(fromHost: Boolean): Boolean {
        pendingSeparationEnable = false
        lastError = AutoTransitionGate.BLOCKED_MESSAGE
        val pillFlashed = AutoTransitionGate.notifyEnableBlocked()
        runtime.log(
            "Sing enable blocked: auto-transition in progress fromHost=$fromHost " +
                "pillFlash=$pillFlashed t=${System.currentTimeMillis()}",
            null
        )
        runCatching {
            com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing(
                "Sing enable blocked during auto-transition fromHost=$fromHost pillFlash=$pillFlashed t=${System.currentTimeMillis()}"
            )
        }
        if (fromHost) showToast(AutoTransitionGate.BLOCKED_MESSAGE)
        publishState()
        return false
    }

    /** Caller must hold this controller's monitor. */
    private fun activateSeparationInternal() {
        lastError = ""
        lastMessage = "实时人声分离已开启 (${audioProcessor.activeProviderShort})"
        audioProcessor.setVolumes(config.vocalVolume, config.accompanimentVolume)
        separationActive = true
        audioProcessor.isEnabled = true
        SingBadgeState.onSingModeChanged(true)
        runtime.log(
            "Tcrrry Sing 实时人声分离已启动 (provider=${audioProcessor.activeProviderShort}, vocal=${config.vocalVolume}, inst=${config.accompanimentVolume})",
            null
        )
        publishState()
    }

    @Synchronized
    private fun deactivateSeparationInternal(
        reason: String,
        immediateBadgeRestore: Boolean = false
    ) {
        pendingSeparationEnable = false
        separationActive = false
        audioProcessor.isEnabled = false
        if (immediateBadgeRestore) {
            SingBadgeState.resetImmediate()
        } else {
            SingBadgeState.onSingModeChanged(false)
        }
        SingClockSync.reset()
        lastMessage = reason
        publishState()
    }

    private fun handleNativeSliderChange(rawLevel: Float) {
        val mapped = SingStemMixer.mapNativeSlider(rawLevel, config.twoWaySlider, config.accompanimentVolume)
        audioProcessor.setVolumes(mapped.vocalGain, mapped.accompanimentGain)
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
        if (currentSelected) {
            pendingSeparationEnable = false
        }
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

    /**
     * Queues backend init on [initExecutor]. Returns immediately after publishing
     * the loading state: the SHA-256 integrity check and backend construction both
     * run on the executor, never on the caller's thread. Repeat calls for the same
     * model/config while an init is in flight are deduped; a changed config
     * supersedes the in-flight init via [initGeneration].
     */
    @Synchronized
    private fun scheduleBackendInit() {
        val snapConfig = config
        val resolved = resolveConfiguredVersion(snapConfig)
        if (resolved == null) {
            initGeneration.incrementAndGet()
            initInFlightKey = null
            pendingSeparationEnable = false
            engineLoading = false
            releaseBackendQuietly()
            if (separationActive) {
                deactivateSeparationInternal(reason = "尚未选择分离模型，已停止人声分离")
            }
            publishState()
            return
        }
        val (entry, version) = resolved
        val key = listOf(
            entry.id,
            version.fileName,
            snapConfig.hardwareTarget.name,
            snapConfig.cpuThreads.toString(),
            snapConfig.mnnLowPrecision.toString()
        ).joinToString("|")
        if (engineLoading && initInFlightKey == key) {
            return
        }
        val gen = initGeneration.incrementAndGet()
        initInFlightKey = key
        engineLoading = true
        runtime.log(
            "Sing engine load start model=${entry.id}/${version.fileName} pendingEnable=$pendingSeparationEnable t=${System.currentTimeMillis()}",
            null
        )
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
                val integrity = modelManager.checkIntegrity(version)
                if (closed || !moduleEnabled || gen != initGeneration.get()) return@execute
                if (integrity != SingModelIntegrity.READY) {
                    val message = when (integrity) {
                        SingModelIntegrity.MISSING ->
                            "模型 ${entry.name} 尚未下载，请先在模型管理中下载"
                        SingModelIntegrity.SIZE_MISMATCH ->
                            "模型 ${version.fileName} 文件不完整，请重新下载"
                        SingModelIntegrity.CORRUPTED ->
                            "模型 ${version.fileName} SHA-256 校验失败，请重新下载"
                        SingModelIntegrity.READY -> ""
                    }
                    synchronized(this) {
                        if (closed || gen != initGeneration.get()) return@execute
                        val wasPending = pendingSeparationEnable
                        pendingSeparationEnable = false
                        initInFlightKey = null
                        engineLoading = false
                        releaseBackendQuietly()
                        if (separationActive) {
                            deactivateSeparationInternal(reason = message)
                        }
                        lastError = message
                        if (wasPending) showToast(message)
                        publishState()
                    }
                    return@execute
                }
                val file = modelManager.modelFile(version)
                val backend = backendFactory.createBackend(entry, version, file, snapConfig)
                var activatePending = false
                var blockedPending = false
                synchronized(this) {
                    if (closed || !moduleEnabled || gen != initGeneration.get()) {
                        try { backend.close() } catch (_: Throwable) {}
                        return@execute
                    }
                    val previous = currentBackend
                    currentBackend = backend
                    audioProcessor.attachBackend(backend)
                    if (previous != null && previous !== backend) {
                        try { previous.close() } catch (_: Throwable) {}
                    }
                    initInFlightKey = null
                    engineLoading = false
                    lastError = ""
                    lastMessage = "引擎就绪：${backend.shortProviderName}"
                    runtime.log("Sing 推理引擎就绪: ${backend.providerName}", null)
                    if (pendingSeparationEnable && !separationActive &&
                        AutoTransitionGate.isTransitionActive()
                    ) {
                        // 1.5.1.19: engine finished loading into a
                        // running transition. Drop the pending enable
                        // instead of activating mid-crossfade; the
                        // user taps again after the transition ends.
                        blockedPending = true
                        blockEnableDuringTransition(fromHost = true)
                    } else if (pendingSeparationEnable && !separationActive) {
                        pendingSeparationEnable = false
                        activatePending = true
                        activateSeparationInternal()
                    } else {
                        publishState()
                    }
                }
                if (activatePending) {
                    // Host mode + seek sync now that separation is really on.
                    pipelineHooks?.notifyHostSeparationState(true)
                } else if (blockedPending) {
                    // Pending tap may have lit the mic optimistically;
                    // make sure it does not stay lit.
                    pipelineHooks?.notifyHostSeparationState(false)
                }
            } catch (t: Throwable) {
                synchronized(this) {
                    if (gen != initGeneration.get()) return@execute
                    val wasPending = pendingSeparationEnable
                    pendingSeparationEnable = false
                    initInFlightKey = null
                    engineLoading = false
                    lastError = "推理引擎初始化失败：${t.message ?: t.javaClass.simpleName}（不影响正常播放）"
                    runtime.log("Sing 推理后端初始化失败", t)
                    if (wasPending) showToast(lastError)
                    publishState()
                }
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

    /** UI-thread safe: existence/size only, no SHA-256. */
    private fun hasAnyReadyModel(): Boolean {
        val resolved = resolveConfiguredVersion(config)
        return resolved != null &&
            modelManager.quickIntegrityCheck(resolved.second) == SingModelIntegrity.READY
    }

    private fun applyConfigToProcessor(cfg: SingConfig) {
        audioProcessor.smoothRamp = cfg.smoothVocalRamp
        audioProcessor.setVolumes(cfg.vocalVolume, cfg.accompanimentVolume)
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

    fun isSeparationActiveNow(): Boolean =
        // Pending enable and drain-exit (audioProcessor still enabled)
        // count as separating: the audio transition must stay skipped
        // until separation has fully stopped for the current track.
        separationActive || pendingSeparationEnable || audioProcessor.isEnabled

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
