package com.tcrrry.lyrics.sing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

private class FakeSingProxyAudioProcessor : InvocationHandler {
    override fun invoke(proxy: Any?, method: Method?, args: Array<out Any>?): Any? = null
}

private class UnrelatedHandler : InvocationHandler {
    override fun invoke(proxy: Any?, method: Method?, args: Array<out Any>?): Any? = null
}

class SingPortTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun conflictGuardReadsSiblingAudioEnhancerState() {
        val pluginsRoot = tempFolder.newFolder("plugins")
        val dataRoot = File(pluginsRoot, "data").apply { mkdirs() }
        val ourDataDir = File(dataRoot, "com.tcrrry.lyrics").apply { mkdirs() }
        val aeDataDir = File(dataRoot, ExternalSingConflictGuard.AUDIO_ENHANCER_PLUGIN_ID).apply { mkdirs() }
        val installedFile = File(pluginsRoot, "installed.json")
        val modulesFile = File(aeDataDir, ExternalSingConflictGuard.AUDIO_ENHANCER_SETTINGS_FILE)

        // Missing installed.json -> false even if modules-v2 says SING=true
        modulesFile.writeText("version=2\nSING=true\n")
        assertFalse(ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourDataDir))

        // Disabled AudioEnhancer plugin in installed.json -> false even when modules-v2 still has SING=true
        installedFile.writeText("""{"com.excent.audioenhancer":{"enabled":false,"deleted":false}}""")
        assertFalse(ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourDataDir))

        // Deleted AudioEnhancer plugin -> false
        installedFile.writeText("""{"com.excent.audioenhancer":{"enabled":true,"deleted":true}}""")
        assertFalse(ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourDataDir))

        // Enabled AudioEnhancer plugin with SING=false -> false
        installedFile.writeText("""{"com.excent.audioenhancer":{"enabled":true,"deleted":false}}""")
        modulesFile.writeText("version=2\nSING=false\n")
        assertFalse(ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourDataDir))

        // Enabled AudioEnhancer plugin with SING=true -> true
        modulesFile.writeText("version=2\nSING=true\n")
        assertTrue(ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourDataDir))

        // AtomicFile backup fallback while primary is mid-swap
        modulesFile.delete()
        val backupFile = File(aeDataDir, "modules-v2.bak")
        backupFile.writeText("version=2\nSING=true\n")
        assertTrue(ExternalSingConflictGuard.isAudioEnhancerSingEnabled(ourDataDir))
    }

    @Test
    fun conflictGuardDistinguishesForeignSingProxy() {
        val foreignProxy = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Runnable::class.java),
            FakeSingProxyAudioProcessor(),
        )
        assertTrue(ExternalSingConflictGuard.isExternalSingProxy(foreignProxy))

        val unrelatedProxy = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Runnable::class.java),
            UnrelatedHandler(),
        )
        assertFalse(ExternalSingConflictGuard.isExternalSingProxy(unrelatedProxy))
        assertFalse(ExternalSingConflictGuard.isExternalSingProxy(null))
    }

    @Test
    fun singConfigPersistenceRoundTripAndMathHelpers() {
        val dir = tempFolder.newFolder("sing-cfg")
        val store = SingConfigStore(dir)
        val initial = store.read()
        assertEquals("", initial.selectedModelId)

        val edited = initial.copy(
            selectedModelId = "uvr_mdxnet_1",
            vocalVolume = 0.25f,
            accompanimentVolume = 0.85f,
            purityMode = SingConfig.PurityMode.DEEP,
            qualityMode = SingConfig.QualityMode.HIGH,
            twoWaySlider = true,
            allowZeroFloor = false,
            cpuThreads = 4,
        )
        store.write(edited)
        val reloaded = store.read()
        assertEquals(0.25f, reloaded.vocalVolume, 0.001f)
        assertEquals(0.85f, reloaded.accompanimentVolume, 0.001f)
        assertEquals(SingConfig.PurityMode.DEEP, reloaded.purityMode)
        assertEquals(SingConfig.QualityMode.HIGH, reloaded.qualityMode)
        assertTrue(reloaded.twoWaySlider)
        assertFalse(reloaded.allowZeroFloor)
        assertEquals(4, reloaded.cpuThreads)

        // Two-way slider & purity math
        val mappedMid = SingStemMixer.mapNativeSlider(0.5f, twoWay = true, currentAccompanimentGain = 1.0f)
        assertEquals(1.0f, mappedMid.vocalGain, 0.001f)
        assertEquals(1.0f, mappedMid.accompanimentGain, 0.001f)
        val mappedTop = SingStemMixer.mapNativeSlider(1.0f, twoWay = true, currentAccompanimentGain = 1.0f)
        assertEquals(1.0f, mappedTop.vocalGain, 0.001f)
        assertEquals(0.0f, mappedTop.accompanimentGain, 0.001f)
        assertTrue(SingVocalPurityFilter.purityAmount(1.0f, 0.0f) > 0.9f)

        // Built-in catalog has expected entries and SHA-256 metadata
        val catalog = SingModelCatalog.builtInCatalog()
        assertTrue(catalog.models.isNotEmpty())
        assertTrue(catalog.findModel("uvr_mdxnet_1") != null)
    }

    @Test
    fun quickIntegrityCheckAvoidsSha256AndVerifiesFileSize() {
        val dataDir = tempFolder.newFolder("data-quick")
        val manager = SingModelManager(dataDir)
        val version = SingModelVersion(
            precision = "fp16",
            fileName = "test_model.mnn",
            format = "mnn",
            sizeBytes = 10L,
            sha256 = "0000000000000000000000000000000000000000000000000000000000000000",
            description = "test",
        )
        assertEquals(SingModelIntegrity.MISSING, manager.quickIntegrityCheck(version))

        manager.modelsDir.mkdirs()
        val f = File(manager.modelsDir, version.fileName)
        f.writeBytes(ByteArray(5))
        assertEquals(SingModelIntegrity.SIZE_MISMATCH, manager.quickIntegrityCheck(version))

        f.writeBytes(ByteArray(10))
        assertEquals(SingModelIntegrity.READY, manager.quickIntegrityCheck(version))
        assertEquals(SingModelIntegrity.CORRUPTED, manager.checkIntegrity(version))
    }

    @Test
    fun modelDeletionDeletesOnlyLocalCopyAndPreservesSibling() {
        val dataDir = tempFolder.newFolder("data-del")
        val siblingDir = tempFolder.newFolder("sibling-del")
        val manager = SingModelManager(dataDirectory = dataDir, externalModelsDir = null, siblingModelsDir = siblingDir)
        val version = SingModelVersion(
            precision = "fp16",
            fileName = "shared_model.mnn",
            format = "mnn",
            sizeBytes = 6L,
            sha256 = "",
            description = "shared",
        )
        val siblingFile = File(siblingDir, version.fileName).apply { writeBytes(ByteArray(6)) }
        assertFalse(manager.isDeletableLocally(version))
        assertTrue(manager.isReusedFromSiblingOnly(version))

        manager.modelsDir.mkdirs()
        val localFile = File(manager.modelsDir, version.fileName).apply { writeBytes(ByteArray(6)) }
        assertTrue(manager.isDeletableLocally(version))
        assertFalse(manager.isReusedFromSiblingOnly(version))

        assertTrue(manager.deleteModel(version))
        assertFalse(localFile.exists())
        assertTrue(siblingFile.exists())
        assertTrue(manager.isReusedFromSiblingOnly(version))
    }

    @Test
    fun processorMonitorSnapshotReflectsIdleStateSafely() {
        val proc = SingAudioProcessor()
        val snap = proc.monitorSnapshot()
        assertFalse(snap.active)
        assertFalse(snap.hasAudioStream)
        assertEquals(0.0, snap.cushionSec, 0.0001)
        assertEquals(0.0, snap.vocalSec, 0.0001)
        assertEquals(0L, snap.inferMs)
    }

    @Test
    fun unmapNativeSliderRoundTripsStandardAndTwoWayModes() {
        // Standard mode preserves vocal gain regardless of accompaniment gain
        assertEquals(0.35f, SingStemMixer.unmapNativeSlider(0.35f, 0.90f, twoWay = false), 0.0001f)
        assertEquals(0.0f, SingStemMixer.unmapNativeSlider(0.0f, 1.0f, twoWay = false), 0.0001f)

        // Two-way mode: bottom -> 0.0, mid (1.0, 1.0) -> 0.5, top (1.0, 0.0) -> 1.0
        for (raw in listOf(0.0f, 0.15f, 0.5f, 0.72f, 1.0f)) {
            val mapped = SingStemMixer.mapNativeSlider(raw, twoWay = true, currentAccompanimentGain = 1.0f)
            val roundTripped = SingStemMixer.unmapNativeSlider(mapped.vocalGain, mapped.accompanimentGain, twoWay = true)
            assertEquals("twoWay raw=$raw", raw, roundTripped, 0.001f)
        }
    }

    @Test
    fun denormalizeToNativeSliderFractionRescalesFloorAndCapsBelowOne() {
        val withFloorZero = SingPipelineHooks.denormalizeToNativeSliderFraction(
            level = 0.0f,
            floor = 0.10f,
            allowZeroFloor = true,
            capBelowOne = true
        )
        assertEquals(0.10f, withFloorZero, 0.0001f)

        val withFloorTop = SingPipelineHooks.denormalizeToNativeSliderFraction(
            level = 1.0f,
            floor = 0.10f,
            allowZeroFloor = true,
            capBelowOne = true
        )
        assertEquals(0.9999f, withFloorTop, 0.00001f)

        val noRescale = SingPipelineHooks.denormalizeToNativeSliderFraction(
            level = 0.5f,
            floor = 0.10f,
            allowZeroFloor = false,
            capBelowOne = true
        )
        assertEquals(0.5f, noRescale, 0.0001f)
    }

    @Test
    fun detentZoneAndGestureGuardsMatchPolicy() {
        assertEquals(SingPipelineHooks.Companion.SliderDetentZone.BOTTOM, SingPipelineHooks.resolveSliderDetentZone(0.01f, twoWay = false))
        assertEquals(SingPipelineHooks.Companion.SliderDetentZone.TOP, SingPipelineHooks.resolveSliderDetentZone(0.99f, twoWay = false))
        assertEquals(SingPipelineHooks.Companion.SliderDetentZone.NONE, SingPipelineHooks.resolveSliderDetentZone(0.5f, twoWay = false))
        assertEquals(SingPipelineHooks.Companion.SliderDetentZone.MID, SingPipelineHooks.resolveSliderDetentZone(0.5f, twoWay = true))

        assertTrue(SingPipelineHooks.shouldTriggerVocalLongPress(exceededTouchSlop = false, draggedOrScrolled = false, alreadyTriggered = false))
        assertFalse(SingPipelineHooks.shouldTriggerVocalLongPress(exceededTouchSlop = true, draggedOrScrolled = false, alreadyTriggered = false))
        assertFalse(SingPipelineHooks.shouldTriggerVocalLongPress(exceededTouchSlop = false, draggedOrScrolled = true, alreadyTriggered = false))
        assertFalse(SingPipelineHooks.shouldTriggerVocalLongPress(exceededTouchSlop = false, draggedOrScrolled = false, alreadyTriggered = true))

        assertTrue(SingPipelineHooks.shouldThrottleRapidToggle(0L))
        assertTrue(SingPipelineHooks.shouldThrottleRapidToggle(279L))
        assertFalse(SingPipelineHooks.shouldThrottleRapidToggle(280L))
        assertFalse(SingPipelineHooks.shouldThrottleRapidToggle(-1L))
    }

    @Test
    fun perceptualGainAndSampleRateInvariantSmoothingFollowPowerAndTauLaws() {
        // Endpoints exact
        assertEquals(0.0f, SingStemMixer.perceptualGain(0.0f), 0.0f)
        assertEquals(1.0f, SingStemMixer.perceptualGain(1.0f), 0.0f)
        assertEquals(0.0f, SingStemMixer.perceptualGain(-0.2f), 0.0f)
        assertEquals(1.0f, SingStemMixer.perceptualGain(1.5f), 0.0f)

        // Strictly monotonic & audio-taper attenuation (0.5^2.2 ~= 0.2176, 0.8^2.2 ~= 0.612)
        val g20 = SingStemMixer.perceptualGain(0.2f)
        val g50 = SingStemMixer.perceptualGain(0.5f)
        val g80 = SingStemMixer.perceptualGain(0.8f)
        assertTrue(g20 > 0.0f && g20 < g50 && g50 < g80 && g80 < 1.0f)
        assertEquals(0.2176f, g50, 0.01f)
        assertEquals(0.612f, g80, 0.01f)

        // Two-way 60%/70%/80%/90% accompaniment attenuation vs old linear gain
        // UI slider 70% in two-way -> linear accompaniment level 0.6 -> tapered ~= 0.325 (-9.8 dB)
        val twoWay70 = SingStemMixer.mapNativeSlider(0.70f, twoWay = true, currentAccompanimentGain = 1.0f)
        assertEquals(0.325f, SingStemMixer.perceptualGain(twoWay70.accompanimentGain), 0.01f)

        // Sample-rate-invariant alpha over identical 25ms duration (tau = 25ms -> 1 - 1/e ~= 0.6321)
        val alpha48k = SingStemMixer.smoothingAlpha(frameCount = 1200, sampleRate = 48000, timeConstantSec = 0.025f)
        val alpha96k = SingStemMixer.smoothingAlpha(frameCount = 2400, sampleRate = 96000, timeConstantSec = 0.025f)
        assertEquals(0.6321f, alpha48k, 0.002f)
        assertEquals(alpha48k, alpha96k, 0.0005f)
    }

    @Test
    fun fullRangeSliderFractionReachesZeroWithNoDeadZoneAndCapsBelowOne() {
        // Drag down smoothly all the way to 0.0f
        var frac = 0.30f
        frac = SingPipelineHooks.stepFullRangeSliderFraction(frac, distanceY = -120f, trackHeightPx = 600f, capBelowOne = true)
        assertEquals(0.10f, frac, 0.001f)
        frac = SingPipelineHooks.stepFullRangeSliderFraction(frac, distanceY = -120f, trackHeightPx = 600f, capBelowOne = true)
        assertEquals(0.0f, frac, 0.0001f)

        // Drag immediately up from 0.0f with zero dead zone
        frac = SingPipelineHooks.stepFullRangeSliderFraction(frac, distanceY = 60f, trackHeightPx = 600f, capBelowOne = true)
        assertEquals(0.10f, frac, 0.001f)

        // Drag up past top caps safely at 0.9999f; extreme distanceY is bounded
        frac = SingPipelineHooks.stepFullRangeSliderFraction(0.80f, distanceY = 9999f, trackHeightPx = 600f, capBelowOne = true)
        assertEquals(0.9999f, frac, 0.00001f)
    }

    @Test
    fun twoWayDefaultAndCenterDeadbandAndDoubleTapWindowWorkAsExpected() {
        assertTrue(SingConfig.defaults().twoWaySlider)

        for (raw in listOf(0.486f, 0.50f, 0.514f)) {
            val mapped = SingStemMixer.mapNativeSlider(raw, twoWay = true, currentAccompanimentGain = 0.25f)
            assertEquals("center raw=$raw vocal", 1.0f, mapped.vocalGain, 0.0001f)
            assertEquals("center raw=$raw inst", 1.0f, mapped.accompanimentGain, 0.0001f)
        }

        assertTrue(SingPipelineHooks.shouldTriggerDoubleTapMixer(0L))
        assertTrue(SingPipelineHooks.shouldTriggerDoubleTapMixer(250L))
        assertFalse(SingPipelineHooks.shouldTriggerDoubleTapMixer(251L))
        assertFalse(SingPipelineHooks.shouldTriggerDoubleTapMixer(-1L))
    }

    private open class FakeCoordinator : android.view.View(null)

    private open class FakeBaseBehavior {
        @Suppress("UNUSED_PARAMETER")
        open fun l(parent: FakeCoordinator, child: android.view.View, ev: android.view.MotionEvent): Boolean = false

        @Suppress("UNUSED_PARAMETER")
        open fun w(parent: FakeCoordinator, child: android.view.View, ev: android.view.MotionEvent): Boolean = false

        @Suppress("UNUSED_PARAMETER")
        open fun u(
            parent: FakeCoordinator,
            child: android.view.View,
            directTargetChild: android.view.View,
            target: android.view.View,
            axes: Int,
            type: Int
        ): Boolean = false
    }

    private class FakePlayerBehavior : FakeBaseBehavior() {
        @Suppress("UNUSED_PARAMETER")
        override fun l(parent: FakeCoordinator, child: android.view.View, ev: android.view.MotionEvent): Boolean = false
    }

    @Test
    fun expandedBoundsHitTestHandlesInsidePaddingOutsideAndInvalid() {
        // Box [100, 200] .. [180, 420] with 24px slop -> [76, 176] .. [204, 444]
        assertTrue(SingPipelineHooks.isPointInExpandedBounds(140f, 300f, 100f, 200f, 80f, 220f, 24f))
        assertTrue(SingPipelineHooks.isPointInExpandedBounds(76f, 176f, 100f, 200f, 80f, 220f, 24f))
        assertTrue(SingPipelineHooks.isPointInExpandedBounds(204f, 444f, 100f, 200f, 80f, 220f, 24f))
        assertFalse(SingPipelineHooks.isPointInExpandedBounds(75f, 300f, 100f, 200f, 80f, 220f, 24f))
        assertFalse(SingPipelineHooks.isPointInExpandedBounds(140f, 445f, 100f, 200f, 80f, 220f, 24f))
        assertFalse(SingPipelineHooks.isPointInExpandedBounds(140f, 300f, 100f, 200f, 0f, 220f, 24f))
        assertFalse(SingPipelineHooks.isPointInExpandedBounds(Float.NaN, 300f, 100f, 200f, 80f, 220f, 24f))
    }

    @Test
    fun vocalSheetInterceptLatchBlocksFullGestureAndReleasesOnUpOrCancel() {
        val latch = SingPipelineHooks.Companion.VocalSheetInterceptLatch()
        // Gesture starting on slider latches and blocks through MOVE until UP
        assertTrue(latch.onDown(true))
        assertTrue(latch.isLatched)
        assertTrue(latch.onEvent(android.view.MotionEvent.ACTION_MOVE, activeVocalDrag = false))
        assertTrue(latch.onEvent(android.view.MotionEvent.ACTION_UP, activeVocalDrag = false))
        assertFalse(latch.isLatched)

        // Subsequent normal swipe outside slider does not block
        assertFalse(latch.onDown(false))
        assertFalse(latch.isLatched)
        assertFalse(latch.onEvent(android.view.MotionEvent.ACTION_MOVE, activeVocalDrag = false))

        // Mid-stream activeVocalDrag still blocks MOVE and clears on CANCEL
        assertTrue(latch.onEvent(android.view.MotionEvent.ACTION_MOVE, activeVocalDrag = true))
        assertTrue(latch.onEvent(android.view.MotionEvent.ACTION_CANCEL, activeVocalDrag = true))
        assertFalse(latch.isLatched)
    }

    @Test
    fun resolvePlayerSheetBehaviorMethodsFindsObfuscatedHooksStructurally() {
        val resolved = SingPipelineHooks.resolvePlayerSheetBehaviorMethods(
            playerBsbCls = FakePlayerBehavior::class.java,
            bsbCls = FakeBaseBehavior::class.java,
            coordinatorCls = FakeCoordinator::class.java
        )
        assertTrue(resolved != null)
        assertEquals("l", resolved!!.onInterceptTouchEvent.name)
        assertEquals("w", resolved.onTouchEvent?.name)
        assertEquals("u", resolved.onStartNestedScroll?.name)
    }

    @Test
    fun smartPreserveSideOnlyAppliesWhenAttenuatingVocalsAndIsContinuousAtMidpoint() {
        assertTrue(SingStemMixer.shouldApplyPreserveSide(preserveSide = true, vocalGain = 0.2f, accompanimentGain = 1.0f))
        assertFalse(SingStemMixer.shouldApplyPreserveSide(preserveSide = true, vocalGain = 1.0f, accompanimentGain = 1.0f))
        assertFalse(SingStemMixer.shouldApplyPreserveSide(preserveSide = true, vocalGain = 1.0f, accompanimentGain = 0.2f))
        assertFalse(SingStemMixer.shouldApplyPreserveSide(preserveSide = false, vocalGain = 0.2f, accompanimentGain = 1.0f))

        // At midpoint curV == curA, both center-cut and stem branches evaluate identically.
        val sampleIn = 0.42f
        val stemSample = 0.18f
        val centerSample = 0.11f
        val midWithCenter = SingStemMixer.blendSample(sampleIn, stemSample, false, true, centerSample, 0.75f, 0.75f)
        val midWithoutCenter = SingStemMixer.blendSample(sampleIn, stemSample, false, false, centerSample, 0.75f, 0.75f)
        assertEquals(midWithoutCenter, midWithCenter, 1e-6f)
        assertEquals(0.75f * sampleIn, midWithCenter, 1e-6f)
    }

    @Test
    fun processorMonitorSnapshotReportsNonStereoChannelCount() {
        val proc = SingAudioProcessor()
        proc.reportConfiguredChannelCount(6)
        assertEquals(6, proc.monitorSnapshot().rawChannelCount)
    }

    @Test
    fun vocalTapSuppressionAllowsNormalStationaryTapsUpTo500Ms() {
        assertFalse(SingPipelineHooks.shouldSuppressVocalTapToggle(expandedOrDragged = false, exceededTouchSlop = false, holdDurationMs = 150L))
        assertFalse(SingPipelineHooks.shouldSuppressVocalTapToggle(expandedOrDragged = false, exceededTouchSlop = false, holdDurationMs = 499L))
        assertTrue(SingPipelineHooks.shouldSuppressVocalTapToggle(expandedOrDragged = false, exceededTouchSlop = false, holdDurationMs = 500L))
        assertTrue(SingPipelineHooks.shouldSuppressVocalTapToggle(expandedOrDragged = true, exceededTouchSlop = false, holdDurationMs = 50L))
        assertTrue(SingPipelineHooks.shouldSuppressVocalTapToggle(expandedOrDragged = false, exceededTouchSlop = true, holdDurationMs = 50L))
    }

    @Test
    fun qualityBadgeSuppressionTracksKaraokeVisibilitySymmetrically() {
        assertFalse(SingPipelineHooks.shouldSuppressQualityBadge(karaokeViewPresent = true, karaokeVisible = false, fallbackAvoidanceActive = true))
        assertTrue(SingPipelineHooks.shouldSuppressQualityBadge(karaokeViewPresent = true, karaokeVisible = true, fallbackAvoidanceActive = false))
        assertTrue(SingPipelineHooks.shouldSuppressQualityBadge(karaokeViewPresent = false, karaokeVisible = false, fallbackAvoidanceActive = true))
        assertFalse(SingPipelineHooks.shouldSuppressQualityBadge(karaokeViewPresent = false, karaokeVisible = false, fallbackAvoidanceActive = false))
        assertTrue(SingPipelineHooks.VOCAL_LONG_PRESS_EXTRA_DELAY_MS in 120L..300L)
    }

    @Test
    fun curatedModelCatalogPins9703FirstAndFiltersLegacyAndDeadUrlVersions() {
        val catalog = SingModelCatalog.builtInCatalog()
        assertEquals(
            listOf("uvr_mdxnet_1", "uvr_mdxnet_kara_2", "apple_sing"),
            catalog.models.take(3).map { it.id }
        )

        val defaultVisible = SingModelCatalog.visibleModelsForUi(
            models = catalog.models,
            selectedModelId = "uvr_mdxnet_1"
        )
        assertEquals(listOf("uvr_mdxnet_1", "uvr_mdxnet_kara_2", "apple_sing","uvr_mdxnet_voc_ft","kim_vocal_2"), defaultVisible.map { it.id })

        val withLegacyLocal = SingModelCatalog.visibleModelsForUi(
            models = catalog.models,
            selectedModelId = "uvr_mdxnet_1",
            hasLocalFiles = { it.id == "uvr_mdxnet_voc_ft" }
        )
        assertEquals(
            listOf("uvr_mdxnet_1", "uvr_mdxnet_kara_2", "apple_sing", "uvr_mdxnet_voc_ft", "kim_vocal_2"),
            withLegacyLocal.map { it.id }
        )

        val vocFt = catalog.models.first { it.id == "uvr_mdxnet_voc_ft" }
        val profile = SingDeviceProfile(
            socName = "Dimensity 9400",
            primaryAbi = "arm64-v8a",
            supportedAbis = listOf("arm64-v8a"),
            isArm64 = true,
            isQualcomm = false,
            hexagonArch = null,
            supportsQnnHtp = false,
            supportsHtpFp16 = false,
            cpuCores = 8,
            recommendedThreads = 4,
            isMediaTek = true
        )
        val primary = SingModelCatalog.primaryDisplayVersion(
            model = vocFt,
            profile = profile,
            target = SingConfig.HardwareTarget.AUTO,
            selectedModelId = "uvr_mdxnet_1",
            selectedVersionFile = ""
        )
        assertEquals("UVR-MDX-NET-Voc_FT.onnx", primary?.fileName)

        val advDefault = SingModelCatalog.advancedDisplayVersions(
            model = vocFt,
            selectedModelId = "uvr_mdxnet_1",
            selectedVersionFile = ""
        )
        assertEquals(listOf("UVR-MDX-NET-Voc_FT.onnx"), advDefault.map { it.fileName })

        val advWithLocal = SingModelCatalog.advancedDisplayVersions(
            model = vocFt,
            selectedModelId = "uvr_mdxnet_1",
            selectedVersionFile = "",
            isLocalVersion = { it.fileName == "UVR-MDX-NET-Voc_FT_fp16.mnn" }
        )
        assertEquals(
            listOf("UVR-MDX-NET-Voc_FT_fp16.mnn", "UVR-MDX-NET-Voc_FT.onnx"),
            advWithLocal.map { it.fileName }
        )
    }

    @Test
    fun wsaHoudiniProcessPinsArm64AndForcesCpuOnlyBackendChain() {
        val abiFromPrimary = SingDeviceProfile.detectProcessAbi(
            primaryCpuAbi = "arm64-v8a",
            nativeLibraryDir = "/data/app/~~abc/com.apple.android.music/lib/arm64",
            osArch = "x86_64",
            supportedAbis = listOf("x86_64", "arm64-v8a", "x86", "armeabi-v7a"),
        )
        assertEquals("arm64-v8a", abiFromPrimary)

        val abiFromNativeDir = SingDeviceProfile.detectProcessAbi(
            primaryCpuAbi = null,
            nativeLibraryDir = "/data/app/~~abc/com.apple.android.music/lib/arm64",
            osArch = "x86_64",
            supportedAbis = listOf("x86_64", "arm64-v8a"),
        )
        assertEquals("arm64-v8a", abiFromNativeDir)

        val wsaProfile = SingDeviceProfile.classify(
            socModel = "",
            board = "windows",
            hardware = "windows_x86_64 Subsystem for Android(TM)",
            supportedAbis = listOf(abiFromPrimary),
            cpuCores = 8,
            nativeBridgeActive = true,
        )
        assertEquals("arm64-v8a", wsaProfile.primaryAbi)
        assertEquals(listOf("arm64-v8a"), wsaProfile.supportedAbis)
        assertTrue(wsaProfile.isEmulatedOrTranslated)
        assertFalse(wsaProfile.supportsQnnHtp)
        assertFalse(wsaProfile.supportsMediaTekApu)
        assertEquals("arm64-v8a", SingRuntimeManager.resolveSupportedAbi(wsaProfile))

        val mnnVersion = SingModelVersion(
            precision = "fp16",
            fileName = "UVR-MDX-NET-Inst_HQ_3_fp16.mnn",
            format = "mnn",
            sizeBytes = 100L,
            sha256 = "",
            description = "mnn",
        )
        assertEquals(
            listOf(SingBackendPlanner.ProviderAttempt.MNN_CPU),
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, mnnVersion, wsaProfile)
        )
        assertEquals(
            listOf(SingBackendPlanner.ProviderAttempt.MNN_CPU),
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.GPU, mnnVersion, wsaProfile)
        )

        val onnxFp32 = SingModelVersion(
            precision = "fp32",
            fileName = "UVR-MDX-NET-Voc_FT.onnx",
            format = "onnx",
            sizeBytes = 100L,
            sha256 = "",
            description = "onnx",
        )
        assertEquals(
            listOf(SingBackendPlanner.ProviderAttempt.ORT_XNNPACK, SingBackendPlanner.ProviderAttempt.ORT_CPU),
            SingBackendPlanner.planFallbackChain(SingConfig.HardwareTarget.AUTO, onnxFp32, wsaProfile)
        )
    }

    @Test
    fun standaloneSingBridgeMapsLevelsAndFiltersMicroJitterDrags() {
        assertEquals(0f, StandaloneSingBridge.mapStandaloneLevelToNormalized(0.05f, allowZeroFloor = true), 0.001f)
        assertEquals(1f, StandaloneSingBridge.mapStandaloneLevelToNormalized(1.0f, allowZeroFloor = true), 0.001f)
        assertEquals(0.05f, StandaloneSingBridge.mapNormalizedToStandaloneLevel(0f, allowZeroFloor = true), 0.001f)
        assertEquals(1.0f, StandaloneSingBridge.mapNormalizedToStandaloneLevel(1f, allowZeroFloor = true), 0.001f)
        val mid = StandaloneSingBridge.mapNormalizedToStandaloneLevel(0.5f, allowZeroFloor = true)
        assertEquals(0.5f, StandaloneSingBridge.mapStandaloneLevelToNormalized(mid, allowZeroFloor = true), 0.01f)

        // Sub-slop thumb roll during a tap (< 450ms) must NOT be treated as a slider drag
        val travel = 468f // ~156dp at 3x density
        assertFalse(StandaloneSingBridge.isRealStandaloneDrag(absDisplacementY = 1.5f, travel = travel, elapsedMs = 140L))
        assertFalse(StandaloneSingBridge.isRealStandaloneDrag(absDisplacementY = 12f, travel = travel, elapsedMs = 260L))
        // Deliberate vertical movement past deadzone IS treated as a real drag immediately
        assertTrue(StandaloneSingBridge.isRealStandaloneDrag(absDisplacementY = 30f, travel = travel, elapsedMs = 120L))
        // Deliberate press-and-hold (>= 450ms) allows even fine 1px adjustments
        assertTrue(StandaloneSingBridge.isRealStandaloneDrag(absDisplacementY = 1f, travel = travel, elapsedMs = 450L))
    }
}
