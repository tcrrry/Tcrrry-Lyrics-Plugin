package com.tcrrry.audioenhancer

import android.media.AudioFormat
import com.tcrrry.audioenhancer.usb.model.UsbFrameAccounting
import moe.ouom.neriplayer.core.player.policy.usb.usbExclusiveRunningQueueTargetMs
import moe.ouom.neriplayer.data.model.settings.usb.DEFAULT_USB_EXCLUSIVE_BACKGROUND_BUFFER_MS
import moe.ouom.neriplayer.data.model.settings.usb.DEFAULT_USB_EXCLUSIVE_FOREGROUND_BUFFER_MS
import moe.ouom.neriplayer.core.player.policy.usb.UsbExclusiveRecoveryActionPolicy
import moe.ouom.neriplayer.core.player.policy.usb.UsbExclusiveSameHandleRecoveryPolicy
import moe.ouom.neriplayer.core.player.policy.usb.usbExclusiveTransferWindowDurationMs
import moe.ouom.neriplayer.core.player.usb.sink.shouldStartUsbExclusiveNativeTransport
import moe.ouom.neriplayer.core.player.usb.transport.UsbExclusiveNativeBridge
import moe.ouom.neriplayer.data.model.playback.usb.UsbExclusiveRecoveryActionAckStatus
import moe.ouom.neriplayer.data.model.playback.usb.UsbExclusiveRuntimeMetrics
import moe.ouom.neriplayer.core.player.usb.sink.ResolvedUsbOutputFormat
import moe.ouom.neriplayer.core.player.usb.sink.UsbExclusiveOutputFormatResolver
import moe.ouom.neriplayer.core.player.usb.transport.allowsAlternativeOutputRetry
import moe.ouom.neriplayer.core.player.usb.transport.canReuseNativePlayerSession
import moe.ouom.neriplayer.core.player.usb.transport.usbExclusiveErrorCode
import moe.ouom.neriplayer.core.player.usb.transport.usbRuntimeMetrics
import moe.ouom.neriplayer.core.player.usb.transport.valueAfter
import moe.ouom.neriplayer.data.model.playback.usb.UsbExclusiveRecoveryAction
import moe.ouom.neriplayer.data.model.playback.usb.UsbExclusiveRecoveryActionOwner

/** Host policy only. Native binds and verifies the USB alternate, rate and clock. */
internal object NeriPolicy {
    data class Candidate(
        val sampleRate: Int,
        val channelCount: Int,
        val bitDepth: Int,
        val subslotBytes: Int,
        val nativeEncoding: Int,
        val inputFrameBytes: Int
    )

    /**
     * Android PCM encodings equal the NeriPlayer codec IDs (2/4/21/22).
     * A lower significant width within PCM32 is allowed only with positive
     * evidence that its unused bits are padding and its samples left-aligned.
     * Float input is never called bit-perfect: 24-bit is a compatible fallback
     * for a DAC which doesn't expose 32-bit, with no sample-rate conversion.
     */
    @JvmStatic
    fun candidates(rate: Int, channels: Int, androidEncoding: Int, provenSourceBits: Int): List<Candidate> {
        if (rate <= 0 || channels !in 1..8) return emptyList()
        val (width, inputBytes) = when (androidEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 16 to 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24 to 3
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 32 to 4
            else -> return emptyList()
        }
        val isFloat = androidEncoding == AudioFormat.ENCODING_PCM_FLOAT
        val minimum = when {
            provenSourceBits in 1..width -> provenSourceBits
            isFloat -> 24
            else -> width
        }
        val preferred = listOf(16, 24, 32).first { it >= minimum }
            .let { if (isFloat && provenSourceBits !in 1..32) 32 else it }
        val exactFormat = ResolvedUsbOutputFormat(
            sampleRate = rate,
            channelCount = channels,
            bitDepth = preferred,
            subslotBytes = preferred / 8,
            bufferDurationMs = 0,
            description = "rateMode=follow_source bitMode=auto",
            allowBitDepthFallback = true
        )
        return UsbExclusiveOutputFormatResolver.openCandidates(exactFormat)
            .filter { it.sampleRate == rate && it.channelCount == channels && it.bitDepth >= minimum }
            .map { Candidate(rate, channels, it.bitDepth, it.subslotBytes, androidEncoding, inputBytes * channels) }
    }

    data class Report(
        val valid: Boolean,
        val deviceOnline: Boolean,
        val running: Boolean,
        val transportFailed: Boolean,
        val canAcceptPcm: Boolean,
        val playbackReady: Boolean,
        val actionLatched: Boolean,
        val actionGeneration: Long,
        val actionId: Long,
        val actionOwner: UsbExclusiveRecoveryActionOwner,
        val action: UsbExclusiveRecoveryAction,
        val sampleRate: Int,
        val negotiatedRate: Int,
        val channelCount: Int,
        val bitDepth: Int,
        val subslotBytes: Int,
        val underrunBytes: Long,
        val droppedBytes: Long,
        val lostMusicFrames: Long,
        val error: String,
        val reusable: Boolean,
        val rateControl: String,
        val uacVersion: Int,
        val pcmCapacityBytes: Long,
        internal val timing: String?,
        internal val metrics: UsbExclusiveRuntimeMetrics
    ) {
        val isoPacketErrors: Long get() = metrics.isoPacketErrors ?: 0L

        fun droppedFrames(outputFrameBytes: Int): Long = UsbFrameAccounting.verifiedDroppedFrames(
            valid, droppedBytes, outputFrameBytes, channelCount, subslotBytes
        )
    }

    @JvmStatic
    fun parseReport(raw: String): Report {
        val metrics = raw.usbRuntimeMetrics()
        // The packaged library always writes report v2 for live sessions.
        // Legacy/sparse error strings from the bridge cannot authorize writes.
        val valid = metrics.reportValid && metrics.reportVersion == 2
        val firstError = if (metrics.lastError != "none" && metrics.lastError.isNotEmpty()) metrics.lastError else metrics.errorCode.name
        return Report(
            valid = valid,
            deviceOnline = valid && metrics.deviceOnline != false,
            running = metrics.running == true,
            transportFailed = !valid || metrics.transportFailed == true || metrics.terminalFailure == true,
            canAcceptPcm = valid && metrics.canAcceptPcm == true && metrics.deviceOnline != false,
            playbackReady = valid && metrics.playbackReady == true,
            actionLatched = valid && metrics.actionLatched == true,
            actionGeneration = metrics.actionGeneration ?: -1L,
            actionId = metrics.actionId ?: -1L,
            actionOwner = metrics.actionOwner,
            action = metrics.recommendedAction,
            sampleRate = metrics.sampleRate ?: 0,
            negotiatedRate = raw.valueAfter("negotiatedRate")?.toIntOrNull() ?: 0,
            channelCount = metrics.channelCount ?: 0,
            bitDepth = raw.valueAfter("bits")?.toIntOrNull() ?: 0,
            subslotBytes = metrics.subslotBytes ?: 0,
            underrunBytes = metrics.playerUnderrunBytes ?: 0L,
            droppedBytes = metrics.playerDroppedBytes ?: -1L,
            lostMusicFrames = if (valid) raw.valueAfter("aeLostFrames")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L else 0L,
            error = metrics.reportInvalidReason ?: firstError,
            reusable = valid && metrics.canReuseNativePlayerSession,
            rateControl = raw.valueAfter("rateControl").orEmpty(),
            uacVersion = when (metrics.uacVersion) {
                "1.0" -> 1
                "2.0" -> 2
                else -> 0
            },
            pcmCapacityBytes = metrics.pcmCapacityBytes ?: 0L,
            timing = raw.valueAfter("aeUsb")?.take(3000),
            metrics = metrics
        )
    }

    @JvmStatic
    fun recoverySummary(action: String, report: Report, queued: Long, accepted: Long, head: Long): String {
        val m = report.metrics
        return buildString(256) {
            append("USB 恢复触发: action=").append(action)
            append(" nativeAction=").append(report.action.name)
            append(" valid=").append(report.valid)
            append(" gen=").append(m.nativeStreamGeneration ?: -1L)
            append(" err=").append(m.errorCode.name).append('/').append(report.error)
            append(" fb=").append(m.feedbackState.name).append('/').append(m.feedbackClockFailure.name)
            append("(to=").append(m.feedbackTimeouts ?: -1L)
            append(" ho=").append(m.feedbackHoldoverCount ?: -1L).append('/').append(m.feedbackHoldoverTotalMs ?: -1L).append("ms")
            append(" age=").append(m.feedbackLastAgeMs ?: -1L).append("ms")
            append(" txErr=").append(m.feedbackTransferErrors ?: -1L)
            append(" pktErr=").append(m.feedbackPacketErrors ?: -1L)
            append(" inF=").append(m.feedbackInFlight ?: -1).append(')')
            append(" xfer=run:").append(m.running).append("/tRun:").append(m.transportRunning)
            append("/fail:").append(m.transportFailed).append("/on:").append(m.deviceOnline)
            append("(done=").append(m.completedTransfers ?: -1L)
            append(" inF=").append(m.inFlightTransfers ?: -1)
            append(" isoErr=").append(m.isoPacketErrors ?: -1L)
            append(" score=").append(m.isoPacketErrorScore ?: -1).append(')')
            report.timing?.let { append(" aeUsb=").append(it) }
            append(" frames=q:").append(queued).append("/acc:").append(accepted)
            append("/head:").append(head).append("/dropB:").append(report.droppedBytes)
            append("/urB:").append(report.underrunBytes)
        }
    }

    /** Per-playback recovery budgets, evaluated on the session worker (not a PCM callback). */
    class Recovery {
        private val actionPolicy = UsbExclusiveRecoveryActionPolicy()
        private val sameHandlePolicy = UsbExclusiveSameHandleRecoveryPolicy()

        @Synchronized
        fun evaluate(handle: Long, report: Report, nowMs: Long): String {
            if (handle == 0L || !report.valid) return "None"
            val metrics = report.metrics
            if (sameHandlePolicy.evaluate(handle, metrics, nowMs).shouldAttempt) return "SameHandleRearm"
            val decision = actionPolicy.evaluate(metrics, metrics.nativeStreamGeneration, nowMs)
            if (!decision.shouldExecute) return "None"
            val key = decision.actionKey
            val ack = if (decision.shouldAcknowledge && key != null) {
                UsbExclusiveNativeBridge.acknowledgeRecoveryAction(handle, key.actionGeneration, key.actionId)
            } else {
                UsbExclusiveRecoveryActionAckStatus.NoPending
            }
            return if (actionPolicy.completeAcknowledgement(decision, ack)) decision.routeAction.name else "None"
        }
    }

    const val FOREGROUND_MS = DEFAULT_USB_EXCLUSIVE_FOREGROUND_BUFFER_MS
    /** Foreground queue watermark inside the native ring so transient UI/app-switch spikes
     *  never starve the stream before onActivityPaused background expansion takes effect. */
    const val DEFAULT_FOREGROUND_QUEUE_MS = 550
    const val BACKGROUND_MS = DEFAULT_USB_EXCLUSIVE_BACKGROUND_BUFFER_MS
    /** Native C++ PCM ring allocation (within native kMaximumPcmRingDurationMs = 3000 ms). */
    const val RING_ALLOC_MS = 2800
    /** Background queue watermark inside the 2800 ms native C++ ring, large enough to absorb
     *  OriginOS app-launch memory reclaim & 1.3-1.6 s ART CollectorTransition GC pauses cleanly. */
    const val BACKGROUND_QUEUE_TARGET_MS = 2100

    @JvmStatic
    fun backgroundQueueMs(): Int =
        maxOf(usbExclusiveRunningQueueTargetMs(BACKGROUND_MS).toInt(), BACKGROUND_QUEUE_TARGET_MS)

    @JvmStatic
    @JvmOverloads
    fun transferWindowMs(bufferDurationMs: Int, appInForeground: Boolean = true): Int =
        usbExclusiveTransferWindowDurationMs(bufferDurationMs, appInForeground)

    @JvmStatic
    fun shouldStart(queuedFrames: Long, rate: Int, capacityFrames: Long, allowShort: Boolean): Boolean =
        rate > 0 && shouldStartUsbExclusiveNativeTransport(
            hasQueuedPcm = queuedFrames > 0L,
            queuedFrames = queuedFrames,
            requiredPrerollFrames = rate * 300L / 1000L, // upstream NATIVE_START_PREROLL_MS
            pcmCapacityFrames = capacityFrames,
            allowShortPreroll = allowShort,
            resumingPausedTransport = false
        )

    /**
     * Evidence from one native-open candidate loop, not a device-level capability cache.
     * A valid GET_RANGE describes the candidate clock only; another USB mode may differ.
     * GET_CUR mismatch, stalled writes, missing or malformed GET_RANGE and other failures
     * do not establish an unsupported rate. Keep the existing fallback decision separate.
     */
    class OpenRateEvidence(private val rate: Int) {
        private var rangeExcluded = false
        private var descriptorExcluded = false
        private var unverified = false

        fun observe(reason: String) {
            when {
                reason == RANGE_EXCLUDED -> rangeExcluded = true
                uac1DescriptorExcludes(reason) -> descriptorExcluded = true
                else -> unverified = true
            }
        }

        private fun uac1DescriptorExcludes(reason: String): Boolean {
            if (!reason.startsWith(UAC1_SELECTION_ERROR)) return false
            val descriptorFailures = reason.removePrefix(UAC1_SELECTION_ERROR)
                .substringBefore("} uac2={", missingDelimiterValue = "")
            return UAC1_RATE_MISMATCH.findAll(descriptorFailures).any { match ->
                val rates = match.groupValues[1]
                val limits = rates.split("..", limit = 2)
                if (limits.size == 2) {
                    val min = limits[0].toIntOrNull()
                    val max = limits[1].toIntOrNull()
                    min != null && max != null && min > 0 && max >= min && rate !in min..max
                } else {
                    val values = rates.split(',').map { it.toIntOrNull() }
                    values.all { it != null && it > 0 } && rate !in values
                }
            }
        }

        fun status(waitingForSystemUsb: Boolean): String {
            val evidence = when {
                rangeExcluded -> "DAC 候选时钟不支持 $rate Hz（上报范围不含此档）"
                descriptorExcluded -> "DAC 候选 UAC1 格式未声明支持 $rate Hz"
                else -> "USB 独占未能确认 DAC 的 $rate Hz 格式"
            }
            val other = if (unverified && (rangeExcluded || descriptorExcluded))
                "；其他尝试未能确认" else ""
            val fallback = if (waitingForSystemUsb) "，等待确认系统 USB 路由" else ""
            return evidence + other + fallback
        }
    }

    private const val RANGE_EXCLUDED = "sample_rate_negotiation_failed:uac2_sample_rate_unsupported_by_range"
    private const val UAC1_SELECTION_ERROR = "no_compatible_usb_audio_format:uac1={"
    private val UAC1_RATE_MISMATCH = Regex(
        """(?:^|;)iface=[0-9]+/alt=[0-9]+:sample_rate_mismatch_([0-9]+(?:,[0-9]+)*|[0-9]+\.\.[0-9]+)(?=;|$)"""
    )

    @JvmStatic
    fun allowsAlternativeOutputRetry(reason: String): Boolean = reason.usbExclusiveErrorCode().allowsAlternativeOutputRetry
}
