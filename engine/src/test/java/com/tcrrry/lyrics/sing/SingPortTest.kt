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
    fun perceptualGainAndSmootherstepRampFollowPowerAndDurationLaws() {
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

        // Smootherstep endpoints/midpoint exact and symmetric
        assertEquals(0.0f, SingStemMixer.smootherstep(0.0f), 0.0f)
        assertEquals(0.5f, SingStemMixer.smootherstep(0.5f), 1e-6f)
        assertEquals(1.0f, SingStemMixer.smootherstep(1.0f), 0.0f)
        assertEquals(
            1.0f,
            SingStemMixer.smootherstep(0.25f) + SingStemMixer.smootherstep(0.75f),
            1e-6f
        )
        // 1.4.9.3: ~200ms full-scale (was 500ms, felt like a pause), scaled by
        // delta, clamped 60..240ms; ease-out is front-loaded.
        assertEquals(350f, SingStemMixer.gainRampDurationMs(1.0f), 0.001f)
        assertEquals(175f, SingStemMixer.gainRampDurationMs(0.5f), 0.001f)
        assertEquals(120f, SingStemMixer.gainRampDurationMs(0.05f), 0.001f)
        assertEquals(400f, SingStemMixer.gainRampDurationMs(2.0f), 0.001f)
        assertEquals(0.0f, SingStemMixer.easeOutCubic(0.0f), 0.0f)
        assertEquals(1.0f, SingStemMixer.easeOutCubic(1.0f), 0.0f)
        assertTrue(SingStemMixer.easeOutCubic(0.25f) > 0.5f)
        // 1.4.9.18 crossfade curve: half linear, half smootherstep --
        // moves from the start (no hold-then-drop), symmetric, exact ends.
        assertEquals(0.0f, SingStemMixer.crossfadeRamp(0.0f), 0.0f)
        assertEquals(0.5f, SingStemMixer.crossfadeRamp(0.5f), 1e-6f)
        assertEquals(1.0f, SingStemMixer.crossfadeRamp(1.0f), 0.0f)
        assertTrue(SingStemMixer.crossfadeRamp(0.25f) > SingStemMixer.smootherstep(0.25f))
        assertEquals(
            1.0f,
            SingStemMixer.crossfadeRamp(0.25f) + SingStemMixer.crossfadeRamp(0.75f),
            1e-6f
        )
        assertEquals(600L, SingStemMixer.INITIAL_CROSSFADE_MS)
        assertEquals(600L, SingStemMixer.EXIT_CROSSFADE_MS)
        assertEquals(0L, SingSeparationEngine.INITIAL_PREROLL_HOLD_MS)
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
    fun micStaysVisibleOnNoLyricsTracksButImmersiveInvisibleIsPreserved() {
        // Host GONE (no lyrics) is blocked when separating or Sing-ready.
        assertEquals(android.view.View.VISIBLE, SingPipelineHooks.resolveMicVisibility(android.view.View.GONE, separationActive = true, singReady = false))
        assertEquals(android.view.View.VISIBLE, SingPipelineHooks.resolveMicVisibility(android.view.View.GONE, separationActive = false, singReady = true))
        assertEquals(android.view.View.GONE, SingPipelineHooks.resolveMicVisibility(android.view.View.GONE, separationActive = false, singReady = false))
        // INVISIBLE (immersive auto-hide) and VISIBLE pass through untouched.
        assertEquals(android.view.View.INVISIBLE, SingPipelineHooks.resolveMicVisibility(android.view.View.INVISIBLE, separationActive = true, singReady = true))
        assertEquals(android.view.View.VISIBLE, SingPipelineHooks.resolveMicVisibility(android.view.View.VISIBLE, separationActive = false, singReady = false))
        // Guard restores only while separating with sibling controls shown.
        assertTrue(SingPipelineHooks.shouldRestoreMic(true, android.view.View.INVISIBLE, 1f, siblingControlsShown = true))
        assertTrue(SingPipelineHooks.shouldRestoreMic(true, android.view.View.VISIBLE, 0f, siblingControlsShown = true))
        assertFalse(SingPipelineHooks.shouldRestoreMic(true, android.view.View.INVISIBLE, 1f, siblingControlsShown = false))
        assertFalse(SingPipelineHooks.shouldRestoreMic(false, android.view.View.GONE, 0f, siblingControlsShown = true))
        assertFalse(SingPipelineHooks.shouldRestoreMic(true, android.view.View.VISIBLE, 1f, siblingControlsShown = true))
    }

    @Test
    fun alphaRestoreNeverInterruptsAutoHideFade() {
        // Descending alpha = immersive auto-hide in progress.
        assertTrue(SingPipelineHooks.isAlphaFading(0.86f, 0.5f))
        assertFalse(SingPipelineHooks.isAlphaFading(0.35f, 0.35f))
        assertFalse(SingPipelineHooks.isAlphaFading(-1f, 0.35f))
        // Translations disabled alone (no translation) must not make a
        // plain fade look host-shielded: mic enabled, alpha descending.
        assertFalse(
            SingPipelineHooks.shouldAlphaRestore(
                micAlpha = 0.5f, transAlpha = 0.5f,
                micShielded = false, transShielded = true,
                micFading = true, transFading = true
            )
        )
        // Even a shielded mic is left alone while alpha is descending.
        assertFalse(
            SingPipelineHooks.shouldAlphaRestore(
                micAlpha = 0.5f, transAlpha = 0.5f,
                micShielded = true, transShielded = true,
                micFading = true, transFading = true
            )
        )
        // No-lyrics shield (stable ~0.35) and blank page (stable 0) restore.
        assertTrue(
            SingPipelineHooks.shouldAlphaRestore(
                micAlpha = 0.35f, transAlpha = 0.35f,
                micShielded = true, transShielded = true,
                micFading = false, transFading = false
            )
        )
        assertTrue(
            SingPipelineHooks.shouldAlphaRestore(
                micAlpha = 0f, transAlpha = 0f,
                micShielded = true, transShielded = true,
                micFading = false, transFading = false
            )
        )
        // Fully shown controls never restore.
        assertFalse(
            SingPipelineHooks.shouldAlphaRestore(
                micAlpha = 1f, transAlpha = 1f,
                micShielded = true, transShielded = true,
                micFading = false, transFading = false
            )
        )
        // 1.5.1.3: fade finished between guard ticks, alpha stable 0 and
        // host disabled hidden controls: episode latch blocks restore.
        assertFalse(
            SingPipelineHooks.shouldAlphaRestore(
                micAlpha = 0f, transAlpha = 0f,
                micShielded = true, transShielded = true,
                micFading = false, transFading = false,
                autoHideEpisode = true
            )
        )
        // Episode starts only after controls were shown then faded to ~0.
        assertTrue(SingPipelineHooks.nextAutoHideEpisode(false, true, 0f, 0f))
        assertFalse(SingPipelineHooks.nextAutoHideEpisode(false, false, 0f, 0f))
        // No-lyrics shield alpha ~0.35 never latches.
        assertFalse(SingPipelineHooks.nextAutoHideEpisode(false, true, 0.35f, 0.35f))
        // Latched episode persists at stable 0, clears when host re-shows.
        assertTrue(SingPipelineHooks.nextAutoHideEpisode(true, true, 0f, 0f))
        assertTrue(SingPipelineHooks.nextAutoHideEpisode(true, true, 0.5f, 0.5f))
        assertFalse(SingPipelineHooks.nextAutoHideEpisode(true, true, 1f, 1f))
        // 1.5.1.10 rapid taps: mic alone transparent, translations shown.
        assertTrue(SingPipelineHooks.shouldRestoreMicAlphaOnly(0f, 1f, transShown = true, micFading = false))
        assertFalse(SingPipelineHooks.shouldRestoreMicAlphaOnly(0f, 0f, transShown = true, micFading = false))
        assertFalse(SingPipelineHooks.shouldRestoreMicAlphaOnly(0f, 1f, transShown = false, micFading = false))
        assertFalse(SingPipelineHooks.shouldRestoreMicAlphaOnly(0.5f, 1f, transShown = true, micFading = true))
        assertFalse(SingPipelineHooks.shouldRestoreMicAlphaOnly(0f, 1f, transShown = true, micFading = false, autoHideEpisode = true))
        assertFalse(SingPipelineHooks.shouldRestoreMicAlphaOnly(1f, 1f, transShown = true, micFading = false))
        // 1.5.1.11 mic invisible with alpha=1: stuck scale.
        assertTrue(SingPipelineHooks.isMicContentStuck(0f, 1f, 0f, 0f, 120, 120))
        assertTrue(SingPipelineHooks.isMicContentStuck(1f, 0.1f, 0f, 0f, 120, 120))
        assertFalse(SingPipelineHooks.isMicContentStuck(0.92f, 0.92f, 0f, 0f, 120, 120))
        assertFalse(SingPipelineHooks.isMicContentStuck(1f, 1f, 10f, 0f, 120, 120))
        // 1.5.1.12: host positioning translation is legitimate
        // (09:19 log: translationY=-982 collapsed / -835 expanded);
        // it must never count as stuck or the guard fights the host
        // and the highlight layer restore left the mic always lit.
        assertFalse(SingPipelineHooks.isMicContentStuck(1f, 1f, -28f, -982f, 273, 256))
        assertFalse(SingPipelineHooks.isMicContentStuck(1f, 1f, -28f, -835f, 273, 403))
        assertTrue(SingPipelineHooks.shouldRestoreMicContent(1f, transShown = true))
        assertFalse(SingPipelineHooks.shouldRestoreMicContent(0f, transShown = true))
        assertFalse(SingPipelineHooks.shouldRestoreMicContent(1f, transShown = true, autoHideEpisode = true))
        // 1.5.1.14 register unhide: not while separation off and
        // lyrics controls down (cover<->lyrics transition).
        assertTrue(SingPipelineHooks.shouldUnhideMicOnRegister(separationActive = true, translationsShown = false))
        assertTrue(SingPipelineHooks.shouldUnhideMicOnRegister(separationActive = false, translationsShown = true))
        assertFalse(SingPipelineHooks.shouldUnhideMicOnRegister(separationActive = false, translationsShown = false))
        // 1.5.1.22 blank expanded pill: 273x403 shown alpha=1, all
        // content children hidden by interrupted host animation.
        assertTrue(SingPipelineHooks.isMicBlankExpanded(true, 1f, 403, 3, 0))
        assertFalse(SingPipelineHooks.isMicBlankExpanded(true, 1f, 403, 3, 1))
        assertFalse(SingPipelineHooks.isMicBlankExpanded(true, 1f, 256, 3, 0))
        assertFalse(SingPipelineHooks.isMicBlankExpanded(false, 1f, 403, 3, 0))
        assertFalse(SingPipelineHooks.isMicBlankExpanded(true, 0f, 403, 3, 0))
        assertFalse(SingPipelineHooks.isMicBlankExpanded(true, 1f, 403, 0, 0))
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
        assertEquals(listOf("uvr_mdxnet_1", "uvr_mdxnet_kara_2", "apple_sing"), defaultVisible.map { it.id })

        val withLegacyLocal = SingModelCatalog.visibleModelsForUi(
            models = catalog.models,
            selectedModelId = "uvr_mdxnet_1",
            hasLocalFiles = { it.id == "uvr_mdxnet_voc_ft" }
        )
        assertEquals(
            listOf("uvr_mdxnet_1", "uvr_mdxnet_kara_2", "apple_sing", "uvr_mdxnet_voc_ft"),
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
    fun gainRampCrossfadesOver350MsAndDoesNotAdvanceOnStarvedBuffer() {
        val ramp = SingGainRamp(1.0f, 1.0f)
        ramp.retarget(0.0f, 1.0f, sampleRate = 48000, smooth = true)
        assertTrue(ramp.isActive)

        // Starved buffer: endpoints prepared but nothing emitted -> no advance.
        ramp.prepare(2400)
        assertEquals(1.0f, ramp.bufferStartVocal, 1e-6f)
        ramp.commit(0)
        assertEquals(1.0f, ramp.currentVocal, 1e-6f)
        assertTrue(ramp.isActive)

        // 87.5ms in (of 350ms): smootherstep(0.25) ~= 0.104 -- gradual,
        // not front-loaded ease-out (87.5% by halfway felt abrupt).
        ramp.prepare(4200)
        ramp.commit(4200)
        assertEquals(1.0f - SingStemMixer.smootherstep(0.25f), ramp.currentVocal, 0.002f)
        assertTrue(ramp.currentVocal > 0.8f)
        // Halfway: exactly half.
        ramp.prepare(4200)
        ramp.commit(4200)
        assertEquals(0.5f, ramp.currentVocal, 0.002f)
        assertEquals(1.0f, ramp.currentAccompaniment, 1e-6f)

        // Done by 350ms total.
        ramp.prepare(8400)
        ramp.commit(8400)
        assertEquals(0.0f, ramp.currentVocal, 1e-6f)
        assertFalse(ramp.isActive)

        // Switch back to normal is equally fast; no jump at retarget.
        ramp.retarget(1.0f, 0.0f, sampleRate = 48000, smooth = true)
        assertEquals(0.0f, ramp.currentVocal, 1e-6f)
        ramp.prepare(16800)
        ramp.commit(16800)
        assertEquals(1.0f, ramp.currentVocal, 1e-6f)
        assertEquals(0.0f, ramp.currentAccompaniment, 1e-6f)
        assertFalse(ramp.isActive)
    }

    @Test
    fun gainRampSmallStepClampsTo120MsAndSmoothOffIsInstant() {
        val ramp = SingGainRamp(1.0f, 1.0f)
        ramp.retarget(0.95f, 1.0f, sampleRate = 48000, smooth = true)
        // 120ms at 48kHz = 5760 frames despite the tiny 0.05 delta.
        ramp.prepare(5760)
        ramp.commit(5760)
        assertEquals(0.95f, ramp.currentVocal, 1e-6f)
        assertFalse(ramp.isActive)

        ramp.retarget(0.0f, 0.0f, sampleRate = 48000, smooth = false)
        assertEquals(0.0f, ramp.currentVocal, 0.0f)
        assertEquals(0.0f, ramp.currentAccompaniment, 0.0f)
        assertFalse(ramp.isActive)
    }

    @Test
    fun gainRampDragRetargetKeepsMovingWithoutJump() {
        val ramp = SingGainRamp(1.0f, 1.0f)
        ramp.retarget(0.5f, 1.0f, sampleRate = 48000, smooth = true)
        ramp.prepare(2400)
        ramp.commit(2400)
        val before = ramp.currentVocal
        assertTrue(before < 1.0f && before > 0.5f)
        // Drag continues in the same direction: value must not jump or stall.
        ramp.retarget(0.0f, 1.0f, sampleRate = 48000, smooth = true)
        assertEquals(before, ramp.currentVocal, 1e-6f)
        ramp.prepare(2400)
        ramp.commit(2400)
        assertTrue(ramp.currentVocal < before)
        ramp.prepare(48000)
        ramp.commit(48000)
        assertEquals(0.0f, ramp.currentVocal, 1e-6f)
        assertFalse(ramp.isActive)
    }

    @Test
    fun processorDualVolumesUpdateAtomically() {
        val proc = SingAudioProcessor()
        proc.setVolumes(0.25f, 0.75f)
        assertEquals(0.25f, proc.vocalVolume, 0.0f)
        assertEquals(0.75f, proc.accompanimentVolume, 0.0f)
        proc.vocalVolume = 0.5f
        assertEquals(0.5f, proc.vocalVolume, 0.0f)
        assertEquals(0.75f, proc.accompanimentVolume, 0.0f)
    }

    private class FakeTimeDomainBackend : org.francasio.sing.audio.backend.InferenceBackend {
        override val providerName: String = "Fake"
        override val shortProviderName: String = "Fake"
        override val modelSpec = org.francasio.sing.audio.backend.SingModelSpec(
            id = "fake",
            name = "Fake",
            fileName = "fake.bin",
            precision = "fp32",
            fftSize = 0,
            numBins = 0,
            compensation = 1.0f,
            isInstrumental = false,
            isTimeDomain = true,
            isVrModel = false,
            isNativeEngine = false,
            isMnnEngine = false,
            blockSize = 4096,
            sampleRate = 8000
        )

        override fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
            // Extracted vocal stem = silence, so blended (vocal=1, accomp=0) is 0
            // and any non-zero output is the dry original showing through.
            java.util.Arrays.fill(outPcm, 0.0f)
        }

        override fun close() {}
    }

    private class FakeDspBridge : SingDspBridge {
        override val vrChunkSamples: Int = 0
        override val vrValidRoiSamples: Int = 0
        override val vrWindowFrames: Int = 0
        override fun configureStft(fftSize: Int, compensation: Float, isInstrumental: Boolean) {}
        override fun stftForward(stereoPcm: FloatArray, outTensor: FloatArray, numBins: Int) {}
        override fun stftInverse(inTensor: FloatArray, outStereoPcm: FloatArray, numBins: Int) {}
        override fun stftCenterCutTensor(tensor: FloatArray, numBins: Int) {}
        override fun stftCenterCutPcm(pcm: FloatArray, out: FloatArray, frames: Int) {}
        override fun vrForward(stereoPcm: FloatArray, outTensor: FloatArray) {}
        override fun vrInverse(inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean) {}
        override fun vrReset() {}
        override fun close() {}
    }

    @Test
    fun initialCrossfadeBlendsDryToSeparatedOverFirst600Ms() {
        var now = 500000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(),
            FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            fun pushAndPop(): FloatArray {
                val input = FloatArray(32768 * 2) { 0.8f }
                engine.pushInput(input, 32768)
                val deadline = System.currentTimeMillis() + 5000L
                while (engine.availableVocalFrames < 8000L &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(5L)
                }
                assertTrue(
                    "vocal frames ready",
                    engine.availableVocalFrames >= 8000L
                )
                // 1.4.9.13: onset emission is paced (240 ms prefill,
                // then realtime whole chunks), so one burst pop no
                // longer consumes the whole 350 ms crossfade.
                val out = FloatArray(8000 * 2)
                val chunk = FloatArray(8000 * 2)
                var total = 0
                var guard = 0
                while (total < 8000 && guard < 50) {
                    val popped = engine.popAndBlend(chunk, 8000 - total, 1.0f, 0.0f)
                    if (popped > 0) {
                        System.arraycopy(chunk, 0, out, total * 2, popped * 2)
                        total += popped
                    }
                    now += 100L
                    guard++
                }
                assertEquals(8000, total)
                return out
            }

            engine.activate()
            val first = pushAndPop()
            // 600ms at 8kHz = 4800 frames: 30 ms splice ramp first
            // (withheld prime), then dry -> separated, half at 2400.
            assertEquals(0.0f, first[0], 0.01f)
            assertTrue("splice ramp done, still dry", first[300 * 2] > 0.7f)
            assertEquals(0.4f, first[2400 * 2], 0.05f)
            assertEquals(0.0f, first[4799 * 2], 0.01f)
            assertEquals(0.0f, first[5000 * 2], 0.001f)

            // Reset while active re-arms the onset crossfade and the
            // 1.4.9.9 30 ms transition fade-in (240 frames at 8 kHz):
            // first frame ~silent instead of stepping from the previous
            // track's tail, full dry level shortly after.
            engine.reset()
            val afterReset = pushAndPop()
            assertEquals(0.0f, afterReset[0], 0.01f)
            assertTrue("transition fade done", afterReset[300 * 2] > 0.7f)
            assertEquals(0.0f, afterReset[5000 * 2], 0.001f)
        } finally {
            engine.release()
        }
    }

    @Test
    fun tapToggleStateMachineOptimisticAndDoubleTapRevert() {
        // Single tap: optimistic desired flips immediately on UP.
        assertTrue(SingPipelineHooks.shouldTriggerDoubleTapMixer(200L))
        assertFalse(SingPipelineHooks.shouldTriggerDoubleTapMixer(300L))
        // Gain truth: accompaniment preset must survive drain re-enable snap.
        val proc = SingAudioProcessor()
        proc.setVolumes(0.0f, 1.0f)
        assertEquals(0.0f, proc.vocalVolume, 0.0f)
        assertEquals(1.0f, proc.accompanimentVolume, 0.0f)
        proc.reset()
        assertEquals(0.0f, proc.vocalVolume, 0.0f)
        assertEquals(1.0f, proc.accompanimentVolume, 0.0f)
    }

    @Test
    fun primingWithholdDecision() {
        val need = SingSeparationEngine.CHUNK_SAMPLES.toLong()
        // Grace window: burst gets a chance regardless of accumulation.
        assertTrue(SingSeparationEngine.shouldWithholdPrimingOutput(100L, 1000L, need, 44100))
        // Realtime accumulation at 200ms: not bursting, fall back to dry.
        assertFalse(SingSeparationEngine.shouldWithholdPrimingOutput(200L, 8820L, need, 44100))
        // First chunk accumulated: worker inferring. Withhold only
        // while priming can beat the sink queue cover; at 170ms the
        // paced dry release refills the queue (1.5.1.19/20 field
        // logs: primed ~550ms, first-enable vocal stutter).
        assertTrue(SingSeparationEngine.shouldWithholdPrimingOutput(169L, need, need, 44100))
        assertFalse(SingSeparationEngine.shouldWithholdPrimingOutput(170L, need, need, 44100))
        assertFalse(SingSeparationEngine.shouldWithholdPrimingOutput(365L, 487424L, need, 44100))
        // Strong burst keeps withholding: falling back to dry would
        // backpressure the decoder to realtime (1.4.9.13 field log:
        // 105289 frames in 122ms projected 642ms, fell back, priming
        // took ~2s with an original-vocal flash).
        assertTrue(SingSeparationEngine.shouldWithholdPrimingOutput(122L, 105289L, need, 44100))
        assertTrue(SingSeparationEngine.shouldWithholdPrimingOutput(200L, 200000L, need, 44100))
        assertTrue(SingSeparationEngine.shouldWithholdPrimingOutput(200L, 240000L, need, 44100))
        // 1.5.1.10 field log: medium burst 28145 frames/170ms (~3.75x)
        // must keep withholding, not fall back to dry at 170ms.
        assertTrue(SingSeparationEngine.shouldWithholdPrimingOutput(170L, 28145L, need, 44100))
        // Absolute cap even while inferring.
        assertFalse(SingSeparationEngine.shouldWithholdPrimingOutput(800L, need, need, 44100))
        assertFalse(SingSeparationEngine.shouldWithholdPrimingOutput(500L, 400000L, need, 44100))
    }

    @Test
    fun primingDryPacingPrefillsAndEmitsWholeChunksOnly() {
        // 1.4.9.12 field log: fallback dry trickled as 1748/529/176-frame
        // fragments vs a 3763-frame buffer and the sink underran. Prefill
        // must exceed the 120 ms withhold drain, and allowance below one
        // 80 ms chunk must be held instead of emitted as a fragment.
        assertTrue(SingSeparationEngine.PRIMING_DRY_PREFILL_MS > 120L)
        val rate = 44100
        val quantum = SingSeparationEngine.dryEmitQuantumFrames(rate)
        // 1.4.9.19: dry paths share the crossfades' 20 ms quantum.
        assertEquals(882L, quantum)
        // Prefill allowance at dry start, then realtime accrual.
        assertEquals(
            rate * SingSeparationEngine.PRIMING_DRY_PREFILL_MS / 1000L,
            SingSeparationEngine.primingDryAllowanceFrames(0L, 0L, rate)
        )
        // After emitting the prefill, 100 ms of realtime pace accrues
        // exactly 100 ms of allowance again.
        assertEquals(
            4410L,
            SingSeparationEngine.primingDryAllowanceFrames(
                100L, rate * SingSeparationEngine.PRIMING_DRY_PREFILL_MS / 1000L, rate
            )
        )
        // 1.4.9.16 drain-exit seed leaves 160ms allowance at once so
        // the first dry chunk is not held a quantum (exit zi pause).
        assertEquals(
            rate * 160L / 1000L,
            SingSeparationEngine.primingDryAllowanceFrames(
                0L, SingSeparationEngine.exitDrainSeedEmittedFrames(rate), rate
            )
        )
        // Sub-quantum allowance is withheld; emission is always a
        // whole number of 20 ms quanta, never the allowance fragment
        // itself (1.4.9.18 withheld onset: pops=25 withheldPops=25 of
        // irregular fragments vs pops=7 on the smooth paths).
        assertEquals(0, SingSeparationEngine.dryEmitFrames(3763, 100000L, 529L, rate))
        assertEquals(882, SingSeparationEngine.dryEmitFrames(3763, 100000L, 1748L, rate))
        assertEquals(3528, SingSeparationEngine.dryEmitFrames(3763, 100000L, 3528L, rate))
        assertEquals(3528, SingSeparationEngine.dryEmitFrames(3763, 100000L, 99999L, rate))
        // Input-bound realtime priming (seek/reset, empty sink queue)
        // still passes through what has arrived instead of stalling.
        assertEquals(529, SingSeparationEngine.dryEmitFrames(3763, 529L, 99999L, rate))
        // Priming/exit output requests are raised to one whole quantum;
        // steady playback keeps the exact input cadence.
        assertEquals(882, SingSeparationEngine.outputRequestFrames(512, true, rate))
        assertEquals(3763, SingSeparationEngine.outputRequestFrames(3763, true, rate))
        assertEquals(1024, SingSeparationEngine.outputRequestFrames(1024, false, rate))
    }

    @Test
    fun resetCoalescingAndInitialCrossfadePacing() {
        // Field log: 8 resets in ~0.8 s at track change, no input
        // between them -> merge; any new input forces a real reset.
        assertTrue(SingSeparationEngine.shouldMergeReset(1000L, 1100L, 0L, 0L, true))
        assertTrue(SingSeparationEngine.shouldMergeReset(1000L, 1800L, 0L, 0L, true))
        assertFalse(SingSeparationEngine.shouldMergeReset(1000L, 1801L, 0L, 0L, true))
        assertFalse(SingSeparationEngine.shouldMergeReset(1000L, 1100L, 3763L, 0L, true))
        assertFalse(SingSeparationEngine.shouldMergeReset(1000L, 1100L, 0L, 261120L, true))
        assertFalse(SingSeparationEngine.shouldMergeReset(1000L, 1100L, 0L, 0L, false))
        assertFalse(SingSeparationEngine.shouldMergeReset(0L, 1100L, 0L, 0L, true))
        // Unified crossfade pacing (initial + exit, 1.4.9.19):
        // 240 ms prefill, then realtime accrual, whole 20 ms quanta.
        val rate = 44100
        val total = rate * 600L / 1000L
        assertEquals(14112L, SingSeparationEngine.crossfadePacingAllowanceFrames(0L, 0L, rate))
        assertEquals(4410L, SingSeparationEngine.crossfadePacingAllowanceFrames(100L, 14112L, rate))
        // Burst pops emit whole quanta bounded by allowance (a full
        // host buffer is 4 quanta), sub-quantum allowance withholds,
        // tail released whole once allowance covers the remainder.
        assertEquals(3528, SingSeparationEngine.pacedCrossfadeFrames(3763, total, 10584L, rate))
        assertEquals(0, SingSeparationEngine.pacedCrossfadeFrames(3763, total, 529L, rate))
        assertEquals(3528, SingSeparationEngine.pacedCrossfadeFrames(3763, total, 3528L, rate))
        assertEquals(1000, SingSeparationEngine.pacedCrossfadeFrames(3763, 1000L, 2000L, rate))
        // 1.5.1.21 exit tail (field log 1053/3765 x3): merged with
        // the dry drain, the tail pop fills the whole host request
        // instead of starving the sink with a short buffer.
        assertEquals(3765, SingSeparationEngine.pacedCrossfadeFrames(3765, 1053L, 13401L, rate, mergeTailBeyondCrossfade = true))
        assertEquals(1053, SingSeparationEngine.pacedCrossfadeFrames(3765, 1053L, 13401L, rate))
        assertEquals(3763, SingSeparationEngine.pacedCrossfadeFrames(3763, 0L, 0L, rate))
        // Allowance fragments round down to whole quanta, never emit
        // the fragment size itself.
        assertEquals(882, SingSeparationEngine.pacedCrossfadeFrames(3763, total, 1000L, rate))
        assertEquals(1764, SingSeparationEngine.pacedCrossfadeFrames(3763, total, 2000L, rate))
        assertEquals(0, SingSeparationEngine.pacedCrossfadeFrames(3763, total, 800L, rate))
    }

    @Test
    fun primingDryFallbackNeverEmitsShortFragments() {
        var now = 200000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            engine.activate()
            // 8 kHz fake: quantum = 160 frames, prefill = 1920 frames.
            // 12000 input frames stay inside the fake backend's
            // lookahead, so the worker cannot prime and every pop is
            // paced dry with available ahead of emitted.
            engine.pushInput(FloatArray(12000 * 2) { 0.8f }, 12000)
            val out = FloatArray(8000 * 2)
            assertEquals(0, engine.popAndBlend(out, 680, 1.0f, 0.0f)) // withhold grace
            now += 500L // burst never materialised: dry fallback
            val pops = mutableListOf<Int>()
            repeat(30) {
                pops += engine.popAndBlend(out, 680, 1.0f, 0.0f)
                now += 10L // burst calls finding a few ms of allowance
            }
            // No fragment pops: every non-zero pop is a whole number
            // of 20 ms quanta (160 frames @8kHz), the rest withheld.
            assertTrue("pops=$pops", pops.all { it == 0 || it % 160 == 0 })
            assertTrue("prefill emitted, pops=$pops", pops.count { it > 0 } >= 3)
            assertEquals(0.8f, out[0], 0.01f)
        } finally { engine.release() }
    }

    @Test
    fun resetPrimingWithholdsFromFirstInputNotFromReset() {
        // 1.4.9.18 field log: track-change reset, first input ~800 ms
        // later, priming fell back to dry (537 ms original vocal,
        // 1173 ms to prime) because reset priming never withheld and
        // the age clock started at the reset. Now reset arms the
        // withhold and its clock starts at the first input frame;
        // the 460 ms cap still bounds it before dry fallback.
        var now = 300000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            engine.activate()
            engine.pushInput(FloatArray(12000 * 2) { 0.8f }, 12000)
            val out = FloatArray(8000 * 2)
            assertEquals(0, engine.popAndBlend(out, 680, 1.0f, 0.0f))
            now += 500L
            assertTrue(engine.popAndBlend(out, 680, 1.0f, 0.0f) > 0) // dry fallback
            engine.reset()
            now += 5000L // track-change gap before any new input
            engine.pushInput(FloatArray(12000 * 2) { 0.8f }, 12000)
            assertEquals(0, engine.popAndBlend(out, 680, 1.0f, 0.0f))
            assertTrue(engine.isWithholdingPrimingOutput)
            now += 500L // cap expired: dry fallback, never silent forever
            assertTrue(engine.popAndBlend(out, 680, 1.0f, 0.0f) > 0)
            assertFalse(engine.isWithholdingPrimingOutput)
        } finally { engine.release() }
    }

    @Test
    fun primingEosDrainsTailAndEnds() {
        var now = 300000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            engine.activate()
            // Tail: input inside fake lookahead, worker cannot prime.
            engine.pushInput(FloatArray(12000 * 2) { 0.8f }, 12000)
            val out = FloatArray(8000 * 2)
            assertEquals(0, engine.popAndBlend(out, 8000, 1.0f, 0.0f)) // withhold
            engine.onEndOfStream()
            assertFalse(engine.isWithholdingPrimingOutput)
            // EOS drain is unpaced: whole tail comes out, then ended.
            var total = 0
            var guard = 0
            while (!engine.isEnded() && guard < 50) {
                val n = engine.popAndBlend(out, 8000, 1.0f, 0.0f)
                if (n <= 0) Thread.sleep(5L)
                total += n; guard++
            }
            assertTrue("tail drained total=$total", total >= 12000)
            assertTrue(engine.isEnded())
            // Pure decisions: short remaining + watchdog.
            assertTrue(SingSeparationEngine.primingEosShouldDrainDry(true, 438272L, 261120L, 478140L))
            assertFalse(SingSeparationEngine.primingEosShouldDrainDry(false, 438272L, 261120L, 478140L))
            assertTrue(SingSeparationEngine.primingWatchdogExpired(1000L, 250L, 1000L))
            assertFalse(SingSeparationEngine.primingWatchdogExpired(999L, 250L, 1000L))
            assertFalse(SingSeparationEngine.primingWatchdogExpired(2000L, 100L, 1000L))
            // Withhold cap tightened inside ~0.5s sink queue cover.
            assertFalse(SingSeparationEngine.shouldWithholdPrimingOutput(350L, 261120L, 261120L, 44100))
            // 1.5.1.20 priming-EOS stuck finalize pure decision:
            // short tail + EOS + buffering + no pull for 2.5s.
            assertTrue(SingSeparationEngine.primingEosStuckFinalize(
                true, true, 51460L, 0L, 261120L, 2500L))
            assertFalse(SingSeparationEngine.primingEosStuckFinalize(
                true, true, 51460L, 0L, 261120L, 2499L))
            assertFalse(SingSeparationEngine.primingEosStuckFinalize(
                false, true, 51460L, 0L, 261120L, 9000L))
            assertFalse(SingSeparationEngine.primingEosStuckFinalize(
                true, false, 51460L, 0L, 261120L, 9000L))
            // Long tail still drains normally, never force-finalized.
            assertFalse(SingSeparationEngine.primingEosStuckFinalize(
                true, true, 300000L, 0L, 261120L, 9000L))
        } finally { engine.release() }
    }

    @Test
    fun primingEosShortTailStuckFinalizesWithoutPulls() {
        // 1.5.1.20 field log: EOS during priming, host never pulls
        // again, next track silent until separation toggled off.
        var now = 400000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            engine.activate()
            engine.pushInput(FloatArray(12000 * 2) { 0.8f }, 12000)
            engine.onEndOfStream()
            assertFalse(engine.isEnded())
            now += 2499L
            assertFalse(engine.isEnded())
            now += 1L
            assertTrue(engine.isEnded())
        } finally { engine.release() }
    }

    @Test
    fun transitionGateBlocksFreshEnableOnlyDuringTransition() {
        // 1.5.1.19: fresh enable mid-transition is blocked at the
        // start, middle and tail (gate active the whole window);
        // disabling, already-active separation and post-transition
        // enables are allowed.
        assertTrue(AutoTransitionGate.shouldBlockSeparationEnable(
            enable = true, alreadyActive = false, transitionActive = true))
        assertFalse(AutoTransitionGate.shouldBlockSeparationEnable(
            enable = true, alreadyActive = false, transitionActive = false))
        assertFalse(AutoTransitionGate.shouldBlockSeparationEnable(
            enable = false, alreadyActive = false, transitionActive = true))
        assertFalse(AutoTransitionGate.shouldBlockSeparationEnable(
            enable = true, alreadyActive = true, transitionActive = true))

        // Window lifecycle: false->true starts the clock, repeated
        // true writes do not extend it, false clears it, and a stuck
        // flag expires instead of blocking forever.
        AutoTransitionGate.setTransitionActive(false, nowMs = 1_000L)
        assertFalse(AutoTransitionGate.isTransitionActive(nowMs = 1_000L))
        AutoTransitionGate.setTransitionActive(true, nowMs = 1_000L)
        assertTrue(AutoTransitionGate.isTransitionActive(nowMs = 1_000L))
        assertTrue(AutoTransitionGate.isTransitionActive(nowMs = 10_999L))
        AutoTransitionGate.setTransitionActive(true, nowMs = 11_000L)
        assertTrue(AutoTransitionGate.isTransitionActive(
            nowMs = 1_000L + AutoTransitionGate.MAX_ACTIVE_MS))
        assertFalse(AutoTransitionGate.isTransitionActive(
            nowMs = 1_001L + AutoTransitionGate.MAX_ACTIVE_MS))
        AutoTransitionGate.setTransitionActive(false, nowMs = 20_000L)
        assertFalse(AutoTransitionGate.isTransitionActive(nowMs = 20_000L))
        // Next transition re-arms cleanly after the end.
        AutoTransitionGate.setTransitionActive(true, nowMs = 30_000L)
        assertTrue(AutoTransitionGate.isTransitionActive(nowMs = 30_500L))
        AutoTransitionGate.setTransitionActive(false, nowMs = 31_000L)
    }

    @Test
    fun underrunSelfHealDecisions() {
        fun action(
            active: Boolean = true,
            buffering: Boolean = false,
            modeActive: Boolean = true,
            eos: Boolean = true,
            inWrite: Long = 8192L,
            vocalWrite: Long = 261120L,
            vocalRead: Long = 8192L,
            processed: Long = 8192L,
            stuckMs: Long = 1500L,
            zeroPops: Int = 8,
            popGapMs: Long = 200L,
        ) = SingSeparationEngine.underrunSelfHealAction(
            active, buffering, modeActive, eos, inWrite, vocalWrite,
            vocalRead, processed, stuckMs, zeroPops, popGapMs,
        )
        // Field signature 2026-12-23 17:33:57: stale vocalWrite far
        // beyond inWrite=vocalRead after EOS -> finalize EOS.
        assertEquals(
            SingSeparationEngine.Companion.UnderrunSelfHealAction.FINALIZE_EOS, action())
        // Same stuck shape without EOS -> reset/reprime.
        assertEquals(
            SingSeparationEngine.Companion.UnderrunSelfHealAction.RESET_REPRIME,
            action(eos = false))
        // Not yet proven stuck: short window / few pops / sparse pops
        // (pause) never heal.
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(stuckMs = 999L))
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(zeroPops = 4))
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(popGapMs = 601L))
        // Legit EOS tail drain and already-ended EOS never heal.
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(vocalRead = 4000L))
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(vocalWrite = 8192L))
        // Buffering/exiting/inactive never heal here (priming
        // watchdog and drain-exit own those states).
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(buffering = true))
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(modeActive = false))
        assertEquals(SingSeparationEngine.Companion.UnderrunSelfHealAction.NONE,
            action(active = false))
    }

    @Test
    fun dryPassthroughDuringPrimingAndDrainExit() {
        var now = 100000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            engine.activate()
            // 1.4.9.7: output withheld while priming so the decoder can
            // burst; sink-queued dry audio covers the gap on device.
            val small = FloatArray(4096 * 2) { 0.8f }
            engine.pushInput(small, 4096)
            val out = FloatArray(8000 * 2)
            assertEquals(0, engine.popAndBlend(out, 8000, 1.0f, 0.0f))
            assertTrue(engine.isWithholdingPrimingOutput)
            // Burst never materialised (realtime accumulation): after the
            // grace window the engine falls back to paced dry passthrough
            // (240ms prefill at 8kHz = 1920 frames) instead of going silent.
            now += 500L
            val first = engine.popAndBlend(out, 8000, 1.0f, 0.0f)
            assertTrue("dry fallback onset, got $first", first in 1..4096)
            assertEquals(0.8f, out[0], 0.01f)
            assertFalse(engine.isWithholdingPrimingOutput)
            val input = FloatArray(32768 * 2) { 0.8f }
            engine.pushInput(input, 32768)
            // Advance clock: more dry allowance / crossfade onset
            now += 500L
            val second = engine.popAndBlend(out, 8000, 1.0f, 0.0f)
            assertTrue(second > 0)
            // Wait vocal ready, pop separated (silence stem, vocal=1 accomp=0)
            val deadline = System.currentTimeMillis() + 5000L
            while (engine.availableVocalFrames < 4000L && System.currentTimeMillis() < deadline) Thread.sleep(5L)
            now += 2000L
            var poppedTotal = 0
            repeat(10) { poppedTotal += engine.popAndBlend(out, 4000, 1.0f, 0.0f) }
            assertTrue(poppedTotal > 0)
            // Drain exit: crossfade to dry then dry ring, no input accepted
            engine.beginExit()
            assertTrue(engine.exiting)
            assertFalse(engine.canAcceptInput(1024))
            var guard = 0
            while (!engine.isExitDrained && guard < 100) {
                now += 500L; engine.popAndBlend(out, 4000, 1.0f, 0.0f); guard++
            }
            assertTrue("exit drained", engine.isExitDrained)
            assertEquals(0.8f, out[0], 0.05f)
        } finally { engine.release() }
    }

    @Test
    fun reprimeDecisionMatchesFieldLogAlternation() {
        // STFT stable cushion = one chunk (hop + inference margin).
        val stable = SingSeparationEngine.stableCushionFrames(
            isTimeDomain = false, isVr3Band = false, targetCushionFrames = 478140L
        )
        assertEquals(SingSeparationEngine.CHUNK_SAMPLES.toLong(), stable)
        // Field log 2026-12-20: re-enabled 7.4 s into drain, cushion ~3.5 s,
        // vocalRead already past vocalWrite -> must reprime, not resume.
        assertTrue(SingSeparationEngine.shouldReprimeOnCancel(154000L, -63000L, stable))
        // Quick toggle: cushion and vocal lead intact -> resume immediately.
        assertFalse(SingSeparationEngine.shouldReprimeOnCancel(478140L, 305220L, stable))
        assertFalse(SingSeparationEngine.shouldReprimeOnCancel(280000L, 106000L, stable))
        // Resume only once both cushion and vocal lead are stable again.
        assertTrue(SingSeparationEngine.reprimeResumeReady(478140L, 154000L, stable))
        assertFalse(SingSeparationEngine.reprimeResumeReady(200000L, 200000L, stable))
        assertFalse(SingSeparationEngine.reprimeResumeReady(300000L, 100000L, stable))
    }

    @Test
    fun rapidToggleCancelExitReprimesAndResumesSeparated() {
        var now = 1000000L
        val engine = SingSeparationEngine(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        try {
            engine.ecoMode = false
            engine.activate()
            val out = FloatArray(8192 * 2)
            fun push(frames: Int) {
                engine.pushInput(FloatArray(frames * 2) { 0.8f }, frames)
            }
            fun awaitLead(minLead: Long) {
                val deadline = System.currentTimeMillis() + 10000L
                while (engine.availableVocalFrames < minLead &&
                    System.currentTimeMillis() < deadline
                ) Thread.sleep(5L)
                assertTrue(
                    "vocal lead >= $minLead, got ${engine.availableVocalFrames}",
                    engine.availableVocalFrames >= minLead
                )
            }
            // Prime with a large cushion, play some separated audio
            // (vocal=1, accompaniment=0, fake stem is silence -> 0.0).
            push(200000)
            awaitLead(100000L)
            // 1.4.9.13 onset pacing: advance the fake clock so the
            // paced crossfade releases whole chunks.
            var played = 0
            var playGuard = 0
            while (played < 32768 && playGuard < 50) {
                played += engine.popAndBlend(out, 8192, 1.0f, 0.0f)
                now += 500L
                playGuard++
            }
            assertTrue("played separated, got $played", played >= 32768)
            assertEquals(0.0f, out[8000 * 2], 0.001f)

            repeat(5) { cycle ->
                // Toggle off: drain-exit emits dry, input not accepted,
                // cushion shrinks and vocalRead overtakes vocalWrite.
                engine.beginExit()
                assertTrue(engine.exiting)
                assertFalse(engine.canAcceptInput(4096))
                var drainGuard = 0
                while (engine.cushionFrames > 40000L && drainGuard < 100) {
                    engine.popAndBlend(out, 8192, 1.0f, 0.0f)
                    now += 500L // paced drain releases at realtime pace
                    drainGuard++
                }
                // Toggle back on mid-drain with a consumed cushion: must
                // reprime (withhold) instead of alternating dry/separated.
                engine.cancelExit()
                assertFalse(engine.exiting)
                assertTrue("cycle $cycle repriming", engine.isRepriming)
                assertEquals(0, engine.popAndBlend(out, 8192, 1.0f, 0.0f))
                assertTrue(engine.isWithholdingOutput)
                // Burst-rebuild: input accepted again, output withheld
                // until cushion + vocal lead are stable, then separated
                // playback resumes (tail is silence stem, never dry 0.8).
                push(200000)
                awaitLead(50000L)
                var resumed = 0
                var guard = 0
                while (resumed == 0 && guard < 50) {
                    now += 100L
                    resumed = engine.popAndBlend(out, 8192, 1.0f, 0.0f)
                    guard++
                }
                assertTrue("cycle $cycle resumed", resumed > 0)
                assertFalse(engine.isRepriming)
                // Drain the onset crossfade; steady output stays separated.
                repeat(4) { now += 500L; engine.popAndBlend(out, 8192, 1.0f, 0.0f) }
                assertEquals(
                    "cycle $cycle steady separated",
                    0.0f, out[8000 * 2], 0.001f
                )
            }
        } finally { engine.release() }
    }

    @Test
    fun processorRapidToggleStateMachine() {
        val proc = SingAudioProcessor()
        proc.ecoMode = false
        proc.setVolumes(1.0f, 0.0f)
        var now = 900000L
        proc.attachBackendForTest(
            FakeTimeDomainBackend(), FakeDspBridge(),
            java.util.function.LongSupplier { now }
        )
        var lastOutput = java.nio.ByteBuffer.allocate(0)
        val allocator = SingAudioProcessor.OutputBufferAllocator { bytes ->
            java.nio.ByteBuffer.allocate(bytes).also { lastOutput = it }
        }
        fun feed(frames: Int = 4096): Int {
            val input = java.nio.ByteBuffer.allocate(frames * 2 * 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(frames * 2) { input.putFloat(0.8f) }
            input.flip()
            proc.processDirect(input, 8000, 2, 4, allocator)
            now += 600L // 4096 frames @8kHz ~= 512 ms of realtime pace
            return lastOutput.remaining() / (2 * 4)
        }
        try {
            assertEquals(SingAudioProcessor.ToggleState.OFF, proc.toggleState)
            proc.isEnabled = true
            proc.isEnabled = true // repeated enable: no-op
            assertEquals(SingAudioProcessor.ToggleState.ON, proc.toggleState)
            repeat(40) { feed() }
            assertTrue("cushion built", proc.bufferedCushionMs > 240L)

            repeat(5) { cycle ->
                proc.isEnabled = false
                assertEquals(
                    "cycle $cycle exiting",
                    SingAudioProcessor.ToggleState.EXITING, proc.toggleState
                )
                assertTrue(proc.isEnabled) // pipeline still draining
                proc.isEnabled = false // repeated disable must not force off
                assertEquals(SingAudioProcessor.ToggleState.EXITING, proc.toggleState)
                repeat(6) { feed() } // drain emits dry, cushion shrinks
                proc.isEnabled = true // cancel exit mid-drain
                assertEquals(SingAudioProcessor.ToggleState.ON, proc.toggleState)
                assertFalse(proc.isExitingDrain)
                // Feed burst input until separated output resumes; the
                // steady tail must be the silence stem, not dry original.
                var tail = Float.NaN
                var guard = 0
                while (guard < 300) {
                    val produced = feed()
                    guard++
                    if (produced > 0 && !proc.isRepriming) {
                        val buf = lastOutput.duplicate()
                            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        tail = buf.getFloat((produced - 1) * 2 * 4)
                        if (kotlin.math.abs(tail) < 0.01f) break
                    }
                }
                assertTrue(
                    "cycle $cycle separated tail, got $tail",
                    tail.isFinite() && kotlin.math.abs(tail) < 0.01f
                )
            }

            // Final disable drains fully to OFF, then passthrough resumes.
            proc.isEnabled = false
            var guard = 0
            while (proc.isEnabled && guard < 500) { feed(); guard++ }
            assertEquals(SingAudioProcessor.ToggleState.OFF, proc.toggleState)
            assertTrue(feed() > 0)
            val buf = lastOutput.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(0.8f, buf.getFloat(0), 0.001f)
        } finally {
            proc.detachBackend()
        }
    }

    @Test
    fun trackTransitionSecondStreamTakesOverAndRetiredPassesThrough() {
        // 1.4.9.9 field bug: separation ON, song ends, AutoMix crossfade
        // overlaps two sinks feeding the singleton engine; interleaved
        // PCM from both tracks separated into harsh noise. The incoming
        // stream must take over cleanly and the retired outgoing stream
        // must pass through dry without feeding/resetting the engine.
        val proc = SingAudioProcessor()
        proc.ecoMode = false
        proc.setVolumes(1.0f, 0.0f) // pure vocal; fake stem is silence
        proc.attachBackendForTest(FakeTimeDomainBackend(), FakeDspBridge())
        var lastOutput = java.nio.ByteBuffer.allocate(0)
        val allocator = SingAudioProcessor.OutputBufferAllocator { bytes ->
            java.nio.ByteBuffer.allocate(bytes).also { lastOutput = it }
        }
        fun feed(owner: Any, value: Float, frames: Int = 4096): Pair<Int, Float> {
            val input = java.nio.ByteBuffer.allocate(frames * 2 * 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(frames * 2) { input.putFloat(value) }
            input.flip()
            proc.processDirect(input, 8000, 2, 4, allocator, owner)
            val produced = lastOutput.remaining() / (2 * 4)
            val tail = if (produced > 0) {
                lastOutput.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .getFloat((produced - 1) * 2 * 4)
            } else Float.NaN
            return produced to tail
        }
        try {
            proc.isEnabled = true
            val outgoing = Any()
            val incoming = Any()
            repeat(40) { feed(outgoing, 0.8f) }
            assertTrue("outgoing cushion built", proc.bufferedCushionMs > 240L)
            assertFalse(proc.wouldRejectStream(outgoing))

            // Incoming track starts while outgoing still feeds (crossfade
            // overlap): takeover resets the pipeline for the new stream.
            feed(incoming, -0.8f)
            assertTrue("outgoing retired", proc.wouldRejectStream(outgoing))
            assertFalse(proc.wouldRejectStream(incoming))

            // Retired outgoing PCM passes through dry verbatim and in
            // full, instead of interleaving into the engine ring.
            val (retiredFrames, retiredTail) = feed(outgoing, 0.8f)
            assertEquals(4096, retiredFrames)
            assertEquals(0.8f, retiredTail, 0.001f)

            // Retired flush/EOS must not reset the incoming pipeline.
            proc.reset(outgoing)
            proc.onEndOfStream(outgoing)
            assertTrue("incoming still owns engine", proc.isStreamOwner(incoming))

            // Incoming reaches steady separated output (silence stem),
            // never the outgoing track's 0.8 dry slices.
            var tail = Float.NaN
            var guard = 0
            while (guard < 300) {
                val (produced, t) = feed(incoming, -0.8f)
                guard++
                if (produced > 0) {
                    tail = t
                    if (kotlin.math.abs(tail) < 0.01f) break
                }
            }
            assertTrue("incoming separated tail, got $tail",
                tail.isFinite() && kotlin.math.abs(tail) < 0.01f)

            // Owner flush releases ownership; the other sink may claim
            // again for a later track.
            proc.reset(incoming)
            assertFalse(proc.wouldRejectStream(outgoing))
            feed(outgoing, 0.8f)
            assertTrue(proc.isStreamOwner(outgoing))
        } finally {
            proc.detachBackend()
        }
    }
}
