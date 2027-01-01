/*
 * Streaming Neural Stem Separation Engine ported from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for AM++ AudioEnhancer with independent vocal & accompaniment volume mixing
 * and clean pure-JVM testable stem blending math (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import android.os.Process
import android.util.Log
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.audio.VrChunking
import org.francasio.sing.audio.VrDspEngine
import org.francasio.sing.audio.backend.InferenceBackend
import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.function.LongSupplier
import kotlin.concurrent.withLock

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp

/**
 * Lightweight stereo DSP post-filter dedicated to pure-vocal listening (`vocalGain > accompanimentGain`):
 * 1) 2nd-order Butterworth high-pass filter removes kick/sub-bass bleed below vocal fundamentals.
 * 2) Smooth quadratic soft-floor expander attenuates residual accompaniment noise during vocal pauses
 *    without clipping breaths or reverb tails.
 */
class SingVocalPurityFilter {
    companion object {
        private const val HPF_Q = 0.7071067811865476

        @JvmStatic
        fun purityAmount(vocalGain: Float, accompanimentGain: Float): Float {
            val v = SingConfig.clampGain(vocalGain)
            val a = SingConfig.clampGain(accompanimentGain)
            return if (v > a && v > 1e-4f) ((v - a) / v).coerceIn(0f, 1f) else 0f
        }
    }

    private var configuredRate = 0
    private var configuredMode = SingConfig.PurityMode.OFF
    private var openThresh = 0.014f
    private var floorThresh = 0.003f
    private var floorGain = 0.04f
    private var b0 = 1.0f
    private var b1 = 0.0f
    private var b2 = 0.0f
    private var a1 = 0.0f
    private var a2 = 0.0f
    private var attackCoeff = 0.99f
    private var releaseCoeff = 0.9998f
    private var gateSmoothCoeff = 0.997f

    private var z1L = 0.0f
    private var z2L = 0.0f
    private var z1R = 0.0f
    private var z2R = 0.0f
    private var envelope = 0.0f
    private var vocalPeakEnv = 0.08f
    private var peakAttackCoeff = 0.998f
    private var peakReleaseCoeff = 0.99999f
    private var currentGateGain = 1.0f

    private fun configure(sampleRate: Int, mode: SingConfig.PurityMode) {
        val safeRate = sampleRate.coerceIn(8000, 384000)
        val effMode = if (mode == SingConfig.PurityMode.DEEP) SingConfig.PurityMode.DEEP else SingConfig.PurityMode.STANDARD
        if (safeRate == configuredRate && effMode == configuredMode) return
        configuredRate = safeRate
        configuredMode = effMode

        val hpfCutoffHz: Double
        val attackSec: Double
        val releaseSec: Double
        if (effMode == SingConfig.PurityMode.DEEP) {
            hpfCutoffHz = 68.0
            openThresh = 0.036f
            floorThresh = 0.008f
            floorGain = 0.015f
            attackSec = 0.0015
            releaseSec = 0.055
        } else {
            hpfCutoffHz = 64.0
            openThresh = 0.014f
            floorThresh = 0.003f
            floorGain = 0.04f
            attackSec = 0.0015
            releaseSec = 0.085
        }

        val w0 = 2.0 * PI * hpfCutoffHz / safeRate.toDouble()
        val cosW0 = cos(w0)
        val sinW0 = kotlin.math.sin(w0)
        val alpha = sinW0 / (2.0 * HPF_Q)
        val a0 = 1.0 + alpha
        b0 = (((1.0 + cosW0) * 0.5) / a0).toFloat()
        b1 = (-(1.0 + cosW0) / a0).toFloat()
        b2 = b0
        a1 = ((-2.0 * cosW0) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()

        attackCoeff = exp(-1.0 / (attackSec * safeRate)).toFloat()
        releaseCoeff = exp(-1.0 / (releaseSec * safeRate)).toFloat()
        gateSmoothCoeff = exp(-1.0 / (0.003 * safeRate)).toFloat()
        peakAttackCoeff = exp(-1.0 / (0.015 * safeRate)).toFloat()
        peakReleaseCoeff = exp(-1.0 / (2.500 * safeRate)).toFloat()
    }

    fun reset() {
        z1L = 0.0f
        z2L = 0.0f
        z1R = 0.0f
        z2R = 0.0f
        envelope = 0.0f
        vocalPeakEnv = 0.08f
        currentGateGain = 1.0f
    }

    @JvmOverloads
    fun processStereoSample(
        rawVocalL: Float,
        rawVocalR: Float,
        sampleRate: Int,
        amount: Float,
        outPair: FloatArray,
        mode: SingConfig.PurityMode = SingConfig.PurityMode.STANDARD,
        spectralVocal: Boolean = false
    ) {
        val safeAmt = amount.coerceIn(0f, 1f)
        if (safeAmt <= 0f || mode == SingConfig.PurityMode.OFF) {
            outPair[0] = rawVocalL
            outPair[1] = rawVocalR
            return
        }
        configure(sampleRate, mode)

        val xL = if (rawVocalL.isFinite()) rawVocalL else 0.0f
        val xR = if (rawVocalR.isFinite()) rawVocalR else 0.0f

        val hL = b0 * xL + z1L
        z1L = b1 * xL - a1 * hL + z2L
        z2L = b2 * xL - a2 * hL

        val hR = b0 * xR + z1R
        z1R = b1 * xR - a1 * hR + z2R
        z2R = b2 * xR - a2 * hR

        val level = maxOf(abs(hL), abs(hR))
        val coeff = if (level > envelope) attackCoeff else releaseCoeff
        envelope = coeff * envelope + (1.0f - coeff) * level

        val isDeep = configuredMode == SingConfig.PurityMode.DEEP
        val effOpenThresh: Float
        val effFloorThresh: Float
        if (isDeep) {
            val peakCoeff = if (level > vocalPeakEnv) peakAttackCoeff else peakReleaseCoeff
            vocalPeakEnv = (peakCoeff * vocalPeakEnv + (1.0f - peakCoeff) * level).coerceIn(0.04f, 0.60f)
            effOpenThresh = maxOf(openThresh, vocalPeakEnv * 0.18f)
            effFloorThresh = maxOf(floorThresh, effOpenThresh * 0.22f)
        } else {
            effOpenThresh = openThresh
            effFloorThresh = floorThresh
        }

        val targetGate = when {
            envelope >= effOpenThresh -> 1.0f
            envelope <= effFloorThresh -> floorGain
            else -> {
                val t = ((envelope - effFloorThresh) / (effOpenThresh - effFloorThresh)).coerceIn(0f, 1f)
                val curve = if (isDeep) t * t * kotlin.math.sqrt(t) else t * t
                floorGain + (1.0f - floorGain) * curve
            }
        }
        currentGateGain = gateSmoothCoeff * currentGateGain + (1.0f - gateSmoothCoeff) * targetGate

        // The STFT mask has already removed sub-bass. Do not rotate the phase of
        // a voiced fundamental a second time. Open earlier on soft, sustained notes.
        if (spectralVocal) {
            val open = ((envelope - 0.002f) / (if (isDeep) 0.019f else 0.011f)).coerceIn(0f, 1f)
            val gate = currentGateGain + (1f - currentGateGain) * open * open * (3f - 2f * open)
            val gain = 1f + safeAmt * (gate - 1f)
            outPair[0] = xL * gain
            outPair[1] = xR * gain
            return
        }
        val gL = hL * currentGateGain
        val gR = hR * currentGateGain
        // Stereo rejection already takes place in the spectral mask.
        outPair[0] = xL + safeAmt * (gL - xL)
        outPair[1] = xR + safeAmt * (gR - xR)
    }
}

/**
 * In-STFT spectral Mid/Side phase-coherence + vocal-ratio + noise-floor + HF-hiss suppressor
 * with 2D time-frequency smoothing. Attenuates uncorrelated stereo haze/reverb, instrument bleed,
 * and low-level noise floor while preserving centered lead vocal harmonics and crisp consonants.
 */
class SingSpectralPurityFilter {
    private var protectBuf = ByteArray(0)
    private var maskBuf = FloatArray(0)
    private var smoothBuf = FloatArray(0)
    private val bandLevels = FloatArray(16)
    private val framePower = FloatArray(StftEngine.N_FRAMES)
    private val sortedPower = FloatArray(StftEngine.N_FRAMES)
    private val presence = FloatArray(StftEngine.N_FRAMES)

    @JvmOverloads
    fun applyInPlace(
        mixTensor: FloatArray,
        vocalTensor: FloatArray,
        bins: Int,
        fftSize: Int,
        sampleRate: Int,
        strength: Float,
        mode: SingConfig.PurityMode = SingConfig.PurityMode.STANDARD
    ) {
        val safeStrength = strength.coerceIn(0f, 1f)
        if (mode == SingConfig.PurityMode.OFF || safeStrength <= 0f || bins <= 0 || fftSize <= 0 || sampleRate <= 0) return

        val nFrames = StftEngine.N_FRAMES
        val stride = bins * nFrames
        if (vocalTensor.size < stride * 4 || mixTensor.size < stride * 4) return
        if (maskBuf.size < stride) {
            protectBuf = ByteArray(stride)
            maskBuf = FloatArray(stride)
            smoothBuf = FloatArray(stride)
        }
        val mask = maskBuf
        val smooth = smoothBuf
        val hz = sampleRate.toFloat() / fftSize
        val deep = mode == SingConfig.PurityMode.DEEP
        Arrays.fill(framePower, 0f)
        var peak = 1e-12f
        // Reuse smooth as a power scratchpad. Include consonants in speech presence.
        for (b in 0 until bins) {
            val inBand = b * hz in 75f..11000f
            for (t in 0 until nFrames) {
                val i = b * nFrames + t
                var power = 0f
                for (c in 0..3) {
                    val x = vocalTensor[i + c * stride]
                    power += x * x
                }
                if (!power.isFinite()) power = 0f
                smooth[i] = power
                if (inBand) framePower[t] += power
                peak = maxOf(peak, power)
            }
        }
        framePower.copyInto(sortedPower)
        Arrays.sort(sortedPower)
        // P85 follows the phrase, with a peak-relative lower bound for sparse clips.
        val reference = maxOf(sortedPower[nFrames * 85 / 100], sortedPower.last() * 0.50f, 1e-12f)
        var env = 0f
        for (t in 0 until nFrames) {
            val level = kotlin.math.sqrt(framePower[t] / reference)
            val target = ((level - 0.025f) / (if (deep) 0.20f else 0.15f)).coerceIn(0f, 1f)
            env = maxOf(target, env * 0.84f)
            presence[t] = env
        }
        for (t in nFrames - 2 downTo 0) presence[t] = maxOf(presence[t], presence[t + 1] * 0.77f)

        val block = nFrames / bandLevels.size
        for (b in 0 until bins) {
            val row = b * nFrames
            // Lower quartile of 16 short-window powers tracks persistent narrowband
            // leakage. Bound it relative to the chunk peak to protect sustained notes.
            for (k in bandLevels.indices) {
                var sum = 0f
                val start = row + k * block
                for (i in start until start + block) sum += smooth[i]
                bandLevels[k] = sum / block
            }
            Arrays.sort(bandLevels)
            val noise = minOf(bandLevels[3], peak * (if (deep) 0.0005f else 0.00012f))
            val lowCut = ((b * hz - 25f) / 45f).coerceIn(0f, 1f)
            for (t in 0 until nFrames) {
                val i = row + t
                val v = smooth[i]
                val coherence = 2f * (vocalTensor[i] * vocalTensor[i + 2 * stride] +
                    vocalTensor[i + stride] * vocalTensor[i + 3 * stride]) / (v + 1e-12f)
                var mix = 0f
                for (c in 0..3) {
                    val x = mixTensor[i + c * stride]
                    mix += x * x
                }
                val ratio = kotlin.math.sqrt(v / (mix + 1e-12f))
                val confidence = ((ratio - 0.10f) / (if (deep) 0.42f else 0.31f)).coerceIn(0f, 1f)
                val pan = ((coherence + 0.60f) / 0.90f).coerceIn(0f, 1f)
                val voice = ((ratio - 0.50f) / 0.30f).coerceIn(0f, 1f) * pan
                val snrGain = ((v - noise) / (v + 2f * noise + peak * 0.000003f)).coerceIn(0f, 1f)
                val pause = if (deep) presence[t] * presence[t] else 0.25f + 0.75f * presence[t]
                val detail = maxOf(voice, snrGain * pause)
                val base = confidence * (0.035f + 0.965f * detail)
                // Blend back reliable vocal detail only. A full-band dry mix would
                // also bring back the hiss and accompaniment between harmonics.
                val persistent = (noise / (v + 1e-12f)).coerceIn(0f, 1f)
                val dominance = ((ratio - 0.10f) / (if (deep) 0.39f else 0.23f)).coerceIn(0f, 1f)
                val weak = 1f - (v / (peak * (if (deep) 0.00025f else 0.000075f))).coerceIn(0f, 1f)
                val diffuse = ((0.65f - coherence) / 1.25f).coerceIn(0f, 1f)
                val risk = maxOf(persistent, weak * diffuse) * (1f - voice)
                val active = if (deep) presence[t] * presence[t] else presence[t]
                val protect = lowCut * pan * active * dominance * (1f - risk) * (if (deep) 0.72f else 0.90f)
                protectBuf[i] = (protect * 127f).toInt().toByte()
                val rejection = 1f - risk * (if (deep) 0.88f else 0.55f)
                val gain = lowCut * pan * base * rejection
                mask[i] = if (gain.isFinite()) gain else 0f
            }
        }

        for (b in 0 until bins) {
            val rowOff = b * nFrames
            smooth[rowOff] = if (nFrames > 1) 0.8f * mask[rowOff] + 0.2f * mask[rowOff + 1] else mask[rowOff]
            for (t in 1 until nFrames - 1) {
                smooth[rowOff + t] = 0.2f * mask[rowOff + t - 1] + 0.6f * mask[rowOff + t] + 0.2f * mask[rowOff + t + 1]
            }
            if (nFrames > 1) {
                val last = rowOff + nFrames - 1
                smooth[last] = 0.2f * mask[last - 1] + 0.8f * mask[last]
            }
        }

        for (b in 0 until bins) {
            val rowOff = b * nFrames
            val prevOff = (b - 1).coerceAtLeast(0) * nFrames
            val nextOff = (b + 1).coerceAtMost(bins - 1) * nFrames
            for (t in 0 until nFrames) {
                val idx = rowOff + t
                val g = if (b == 0) {
                    if (bins > 1) 0.8f * smooth[idx] + 0.2f * smooth[nextOff + t] else smooth[idx]
                } else if (b == bins - 1) {
                    0.2f * smooth[prevOff + t] + 0.8f * smooth[idx]
                } else {
                    0.2f * smooth[prevOff + t] + 0.6f * smooth[idx] + 0.2f * smooth[nextOff + t]
                }
                val vLr = vocalTensor[idx]
                val vLi = vocalTensor[stride + idx]
                val vRr = vocalTensor[stride * 2 + idx]
                val vRi = vocalTensor[stride * 3 + idx]
                // Restore narrow harmonics after smoothing, so empty neighbouring
                // bins cannot pull a high-confidence vocal peak down.
                val gain = 1f + safeStrength * (g - 1f) * (1f - protectBuf[idx] / 127f)
                vocalTensor[idx] = gain * vLr
                vocalTensor[stride + idx] = gain * vLi
                vocalTensor[stride * 2 + idx] = gain * vRr
                vocalTensor[stride * 3 + idx] = gain * vRi
            }
        }
    }
}

/**
 * Pure-JVM deterministic stem mixing math supporting independent Vocal Volume (0..1)
 * and Accompaniment Volume (0..1), Preserve-Side lead-only attenuation, and two-way
 * native slider mapping.
 */
object SingStemMixer {
    data class DualGains(val vocalGain: Float, val accompanimentGain: Float)

    const val PERCEPTUAL_TAPER_EXPONENT = 2.2
    const val DEFAULT_GAIN_RAMP_TAU_SEC = 0.025f
    const val TWO_WAY_CENTER_DEADBAND = 0.015f

    /**
     * Converts a perceptual UI slider value `[0, 1]` into linear PCM amplitude using
     * an audio-taper power law (`x^2.2`), keeping `0 -> 0` and `1 -> 1` exact while
     * making dB loudness changes uniform across the entire slider travel.
     */
    @JvmStatic
    fun perceptualGain(sliderValue: Float): Float {
        val c = SingConfig.clampGain(sliderValue)
        if (c <= 0.0f) return 0.0f
        if (c >= 1.0f) return 1.0f
        return Math.pow(c.toDouble(), PERCEPTUAL_TAPER_EXPONENT).toFloat().coerceIn(0.0f, 1.0f)
    }

    /**
     * Computes sample-rate-invariant exponential smoothing coefficient `alpha = 1 - exp(-dt / tau)`
     * for [frameCount] audio frames at [sampleRate].
     */
    @JvmStatic
    fun smoothingAlpha(
        frameCount: Int,
        sampleRate: Int,
        timeConstantSec: Float = DEFAULT_GAIN_RAMP_TAU_SEC
    ): Float {
        if (frameCount <= 0 || sampleRate <= 0 || !timeConstantSec.isFinite() || timeConstantSec <= 0f) {
            return 1.0f
        }
        val dt = frameCount.toDouble() / sampleRate.toDouble()
        return (1.0 - kotlin.math.exp(-dt / timeConstantSec.toDouble())).toFloat().coerceIn(0.0f, 1.0f)
    }

    @JvmStatic
    fun clampSample(sample: Float, fallback: Float): Float {
        if (!sample.isFinite()) return fallback.takeIf { it.isFinite() }?.coerceIn(-1.0f, 1.0f) ?: 0.0f
        return sample.coerceIn(-1.0f, 1.0f)
    }

    /**
     * Maps Apple Music's single lyrics-page slider value (`0..1`) to independent
     * `(vocalGain, accompanimentGain)`.
     * - Standard mode: slider directly sets vocal volume while preserving user's accompaniment volume.
     * - Two-way mode: strictly pure linear across `[0, 1]` with no deadband or comfort zone:
     *   - `[0..0.5]` scales vocal `0..1` while keeping accompaniment `1.0` (`0.0` = pure inst, `0.5` = original);
     *   - `(0.5..1.0]` keeps vocal `1.0` and fades accompaniment `1..0` (`1.0` = 100% pure vocal).
     */
    @JvmStatic
    fun mapNativeSlider(sliderLevel: Float, twoWay: Boolean, currentAccompanimentGain: Float): DualGains {
        val level = if (sliderLevel.isFinite()) sliderLevel.coerceIn(0.0f, 1.0f) else 1.0f
        if (!twoWay) {
            return DualGains(
                vocalGain = level,
                accompanimentGain = SingConfig.clampGain(currentAccompanimentGain)
            )
        }
        if (kotlin.math.abs(level - 0.5f) <= TWO_WAY_CENTER_DEADBAND) {
            return DualGains(
                vocalGain = 1.0f,
                accompanimentGain = 1.0f
            )
        }
        return if (level < 0.5f) {
            DualGains(
                vocalGain = (level * 2.0f).coerceIn(0.0f, 1.0f),
                accompanimentGain = 1.0f
            )
        } else {
            DualGains(
                vocalGain = 1.0f,
                accompanimentGain = ((1.0f - level) * 2.0f).coerceIn(0.0f, 1.0f)
            )
        }
    }

    /**
     * Inverse of [mapNativeSlider]: maps independent `(vocalGain, accompanimentGain)`
     * back to the single lyrics-page slider value (`0..1`).
     */
    @JvmStatic
    fun unmapNativeSlider(vocalGain: Float, accompanimentGain: Float, twoWay: Boolean): Float {
        val v = SingConfig.clampGain(vocalGain)
        val a = SingConfig.clampGain(accompanimentGain)
        if (!twoWay) return v
        return if (a < 0.999f && v >= a) {
            (0.5f + (1.0f - a) * 0.5f).coerceIn(0.5f, 1.0f)
        } else {
            (v * 0.5f).coerceIn(0.0f, 0.5f)
        }
    }

    /**
     * Blends one mono sample given the original mix sample, the model's extracted stem,
     * optional center-cut lead vocal (when Preserve Side is active), and independent
     * `vocalGain` and `accompanimentGain` in `[0, 1]`.
     *
     * Identities guaranteed:
     * - `vocalGain == 1, accompanimentGain == 1` -> exact original `inSample`
     * - `vocalGain == 0, accompanimentGain == 1` -> pure accompaniment (`inst`)
     * - `vocalGain == 1, accompanimentGain == 0` -> pure vocal (`vocal`)
     * - `vocalGain == 0, accompanimentGain == 0` -> silence (`0f`)
     */
    @JvmStatic
    fun blendSample(
        inSample: Float,
        stemSample: Float,
        isInstrumentalModel: Boolean,
        hasCenterVocal: Boolean,
        centerVocalSample: Float,
        vocalGain: Float,
        accompanimentGain: Float
    ): Float {
        val vGain = SingConfig.clampGain(vocalGain)
        val aGain = SingConfig.clampGain(accompanimentGain)
        val vocal: Float
        val inst: Float
        if (hasCenterVocal) {
            vocal = centerVocalSample
            inst = inSample - vocal
        } else if (isInstrumentalModel) {
            inst = stemSample
            vocal = inSample - stemSample
        } else {
            vocal = stemSample
            inst = inSample - stemSample
        }
        val mixed = aGain * inst + vGain * vocal
        return clampSample(mixed, inSample)
    }

    /**
     * Applies center-cut side preservation only when attenuating vocals (`vocalGain < accompanimentGain`)
     * so karaoke accompaniment keeps stereo backing vocals, while pure-vocal isolation (`vocalGain >= accompanimentGain`)
     * preserves full stereo vocals. At `vocalGain == accompanimentGain`, both paths equal `vocalGain * inSample`.
     */
    @JvmStatic
    fun shouldApplyPreserveSide(
        preserveSide: Boolean,
        vocalGain: Float,
        accompanimentGain: Float
    ): Boolean = preserveSide && vocalGain < accompanimentGain
}

/**
 * DSP bridge decoupling [SingSeparationEngine] from direct JNI construction so pure-JVM unit tests
 * can verify buffering, pre-roll, underrun fallback, and non-blocking seek resets deterministically.
 */
internal interface SingDspBridge : AutoCloseable {
    val vrChunkSamples: Int
    val vrValidRoiSamples: Int
    val vrWindowFrames: Int
    fun configureStft(fftSize: Int, compensation: Float, isInstrumental: Boolean)
    fun stftForward(stereoPcm: FloatArray, outTensor: FloatArray, numBins: Int)
    fun stftInverse(inTensor: FloatArray, outStereoPcm: FloatArray, numBins: Int)
    fun stftCenterCutTensor(tensor: FloatArray, numBins: Int)
    fun stftCenterCutPcm(pcm: FloatArray, out: FloatArray, frames: Int)
    fun vrForward(stereoPcm: FloatArray, outTensor: FloatArray)
    fun vrInverse(inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean)
    fun vrReset()
}

private class NativeSingDspBridge : SingDspBridge {
    private val stftEngine = StftEngine()
    private val vrDspEngine = VrDspEngine()

    override val vrChunkSamples: Int get() = vrDspEngine.chunkSamples
    override val vrValidRoiSamples: Int get() = vrDspEngine.validRoiSamples
    override val vrWindowFrames: Int get() = vrDspEngine.windowFrames

    override fun configureStft(fftSize: Int, compensation: Float, isInstrumental: Boolean) =
        stftEngine.configure(fftSize, compensation, isInstrumental)

    override fun stftForward(stereoPcm: FloatArray, outTensor: FloatArray, numBins: Int) =
        stftEngine.forward(stereoPcm, outTensor, numBins)

    override fun stftInverse(inTensor: FloatArray, outStereoPcm: FloatArray, numBins: Int) =
        stftEngine.inverse(inTensor, outStereoPcm, numBins)

    override fun stftCenterCutTensor(tensor: FloatArray, numBins: Int) =
        stftEngine.centerCutTensor(tensor, numBins)

    override fun stftCenterCutPcm(pcm: FloatArray, out: FloatArray, frames: Int) =
        stftEngine.centerCutPcm(pcm, out, frames)

    override fun vrForward(stereoPcm: FloatArray, outTensor: FloatArray) =
        vrDspEngine.forward(stereoPcm, outTensor)

    override fun vrInverse(inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean) =
        vrDspEngine.inverse(inMaskTensor, outStereoPcm, isInstrumental)

    override fun vrReset() = vrDspEngine.reset()

    override fun close() {
        stftEngine.close()
        vrDspEngine.close()
    }
}

/**
 * Real-time streaming stem separation engine running STFT (MDX-Net/Kim), VR 3-band,
 * or Time-Domain (Vi-NNet) inference on a dedicated background worker thread.
 */
class SingSeparationEngine internal constructor(
    initialBackend: InferenceBackend,
    private val dspBridge: SingDspBridge,
    private val clockMs: LongSupplier
) {
    constructor(initialBackend: InferenceBackend) : this(
        initialBackend,
        NativeSingDspBridge(),
        LongSupplier { System.currentTimeMillis() }
    )

    private fun logInfo(msg: String) {
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {}
    }

    private fun logError(msg: String, t: Throwable) {
        try {
            Log.e(TAG, msg, t)
        } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "AM++_Sing_Engine"
        const val CHUNK_SAMPLES = StftEngine.TOTAL_SAMPLES            // 261,120 (~5.92s @ 44.1kHz)
        const val CROSSFADE_SAMPLES = 44100                           // ~1.0s smootherstep crossfade
        const val HOP_SAMPLES = CHUNK_SAMPLES - CROSSFADE_SAMPLES     // 217,020 (~4.92s step)
        const val STFT_EDGE_TRIM = 22050                              // ~0.50s discarded from interior boundaries
        const val STFT_VALID_INTERIOR = CHUNK_SAMPLES - 2 * STFT_EDGE_TRIM // 217,020 (~4.92s valid interior)
        const val HIGH_HOP_SAMPLES = STFT_VALID_INTERIOR / 2          // 108,510 (2x overlap ensemble)
        const val ULTRA_HOP_SAMPLES = STFT_VALID_INTERIOR / 4         // 54,255 (4x overlap ensemble)
        const val VR_CROSSFADE_SAMPLES = VrChunking.CROSSFADE_SAMPLES // 4,096 (~93 ms)
        const val PRE_ROLL_FRAMES = CHUNK_SAMPLES + HOP_SAMPLES       // 478,140 (~10.84s)
        const val MAX_CUSHION_FRAMES = CHUNK_SAMPLES + 2 * HOP_SAMPLES
        const val ECO_TARGET_CUSHION_FRAMES = CHUNK_SAMPLES
        const val INITIAL_PREROLL_HOLD_MS = 500L
        const val STARVE_FALLBACK_MS = 120L
        private const val FALLBACK_CROSSFADE_FRAMES = 256
        private const val RING_SIZE = 1 shl 20                        // 1,048,576 frames (~23.7s)
        private const val RING_MASK = RING_SIZE - 1
        private const val VINET_LOOKAHEAD = 16384
    }

    private val stftEngine: SingDspBridge get() = dspBridge
    private val vrDspEngine: SingDspBridge get() = dspBridge

    private val inRing = FloatArray(RING_SIZE * 2)
    @Volatile private var inWriteFrames = 0L
    @Volatile private var inProcessedFrames = 0L

    private val vocalRing = FloatArray(RING_SIZE * 2)
    private val centerRing = FloatArray(RING_SIZE * 2)
    @Volatile private var centerStartFrame = 0L
    @Volatile private var centerEndFrame = 0L
    @Volatile private var vocalWriteFrames = 0L
    @Volatile private var vocalReadFrames = 0L

    // STFT worker buffers
    private val chunkInPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkStftTensor = FloatArray(StftEngine.MAX_TENSOR_SIZE)
    private val hybrid = SingHybrid()
    @Volatile private var passStartNs = 0L
    @Volatile private var passGeneration = -1L
    private var exitStart = -1L
    private var exitEnd = -1L
    private val chunkVocalTensor = FloatArray(StftEngine.MAX_TENSOR_SIZE)
    private val chunkVocalPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkCenterPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkRawVocalPcm = FloatArray(CHUNK_SAMPLES * 2)

    // High-overlap (2x / 4x) STFT weighted overlap-add accumulators (lazy-allocated)
    private var stftAccumRing: FloatArray? = null
    private var stftWeightRing: FloatArray? = null
    private var centerAccumRing: FloatArray? = null
    private var centerWeightRing: FloatArray? = null
    private var stftAccumEndFrame = 0L
    private var centerAccumEndFrame = 0L
    private val stftHannWeights: FloatArray by lazy {
        FloatArray(CHUNK_SAMPLES) { idx ->
            val rel = idx - STFT_EDGE_TRIM
            if (rel in 0 until STFT_VALID_INTERIOR) {
                val w = 0.5 - 0.5 * cos(2.0 * PI * rel.toDouble() / STFT_VALID_INTERIOR.toDouble())
                maxOf(1e-4f, w.toFloat())
            } else {
                1.0f
            }
        }
    }
    private val vocalPurityDsp = SingVocalPurityFilter()
    private val spectralPurityDsp = SingSpectralPurityFilter()
    private val purityOutPair = FloatArray(2)
    @Volatile var vocalGainHint: Float = SingConfig.DEFAULT_VOCAL_VOLUME
    @Volatile var accompanimentGainHint: Float = SingConfig.DEFAULT_ACCOMPANIMENT_VOLUME

    // VR 3-band worker buffers
    private val vrChunkInPcm = FloatArray(512 * 512 * 2)
    private val vrInputTensor = FloatArray(2 * VrDspEngine.VR_TOTAL_BINS * 512)
    private val vrOutputTensor = FloatArray(2 * VrDspEngine.VR_TOTAL_BINS * 256)
    private val vrVocalPcm = FloatArray(256 * 512 * 2)
    private val vrCenterPcm = FloatArray(256 * 512 * 2)

    // Time-domain worker buffers (Vi-NNet)
    private val timeDomainInPcm = FloatArray(4096 * 2)
    private val timeDomainOutPcm = FloatArray(4096 * 2)
    private val timeDomainVocalPcm = FloatArray(4096 * 2)
    private val previousVocalPcm = FloatArray(4096 * 2)
    private val pendingVocalPcm = FloatArray(4096 * 2)
    private val centerContextPcm = FloatArray((4096 + 2048) * 2)
    private val centerContextOutPcm = FloatArray((4096 + 2048) * 2)
    private var pendingStartFrame = Long.MIN_VALUE
    private var pendingGeneration = -1L
    private var hasPreviousVocal = false

    private val lock = ReentrantLock()
    private val processingLock = ReentrantLock(true)
    private val workCond = lock.newCondition()
    private val pacingCond = lock.newCondition()
    @Volatile private var running = true
    private val seekGeneration = AtomicLong(0L)

    @Volatile var active: Boolean = false
    private var isBufferingInitialChunk = false
    private var primingFirstVocalAtMs: Long = 0L
    private var lastPrimingClockSyncMs: Long = 0L
    private var starveSinceMs: Long = 0L
    private var inRawFallback: Boolean = false
    @Volatile var onClockResyncNeeded: ((Boolean) -> Unit)? = null
    private var lastEmittedL: Float = 0.0f
    private var lastEmittedR: Float = 0.0f
    @Volatile private var pendingPipelineReset = false
    @Volatile private var endOfStreamSignaled = false

    @Volatile var lastInferenceMs: Long = 0L
        private set
    @Volatile var avgInferenceMs: Long = 0L
        private set
    @Volatile var underrunFallbackCount: Long = 0L
        private set
    @Volatile var resetCount: Long = 0L
        private set
    @Volatile var lastWorkerError: String = ""
        private set

    private fun recordInferenceMs(ms: Long) {
        lastInferenceMs = ms
        val prev = avgInferenceMs
        avgInferenceMs = if (prev <= 0L) ms else ((prev * 3L + ms) / 4L)
    }

    @Volatile var preserveSide: Boolean = false
        set(value) {
            if (field != value) {
                centerStartFrame = 0L
                centerEndFrame = 0L
            }
            field = value
        }

    @Volatile var ecoMode: Boolean = true
        set(value) {
            val changed = field != value
            field = value
            if (changed && !value) {
                lock.withLock { pacingCond.signalAll() }
            }
        }

    @Volatile var qualityMode: SingConfig.QualityMode = SingConfig.QualityMode.STANDARD
        set(value) {
            val changed = field != value
            if (!changed) return
            lock.withLock {
                field = value
                // Do not invalidate PCM already accepted by the current playback session.
                if (!active || inWriteFrames == 0L) effectiveQualityMode = initialEffectiveQualityMode()
            }
        }

    @Volatile var effectiveQualityMode: SingConfig.QualityMode = SingConfig.QualityMode.STANDARD
        private set

    @Volatile private var adaptiveInferMsOverrideForTest: Long = -1L
    @Volatile private var loggedFirstStftChunk = false
    private var currentWorkerNice: Int = Int.MIN_VALUE

    private fun updateWorkerPriority(primingOrLowCushion: Boolean) {
        val targetNice = if (primingOrLowCushion) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_DEFAULT + 4
        if (targetNice != currentWorkerNice) {
            currentWorkerNice = targetNice
            try {
                Process.setThreadPriority(targetNice)
            } catch (_: Throwable) {}
        }
    }

    @Volatile private var sessionQuality = SingConfig.QualityMode.STANDARD
    val qualityStatus: String get() = when {
        active && sessionQuality != qualityMode -> "${effectiveQualityMode.label} · 待切换"
        effectiveQualityMode != qualityMode -> "${effectiveQualityMode.label} · 已降档"
        else -> effectiveQualityMode.label
    }
    private fun initialEffectiveQualityMode(): SingConfig.QualityMode {
        sessionQuality = qualityMode
        if (qualityMode == SingConfig.QualityMode.HYBRID) {
            return if (isTimeDomain || isVr3Band) SingConfig.QualityMode.STANDARD else qualityMode
        }
        return if (!isTimeDomain &&
            !isVr3Band &&
            currentBackend.numBins >= 3072 &&
            adaptiveInferMsOverrideForTest < 0L
        ) {
            SingConfig.QualityMode.STANDARD
        } else {
            qualityMode
        }
    }

    @JvmName("setAdaptiveInferMsOverrideForTest")
    internal fun setAdaptiveInferMsOverrideForTest(ms: Long) {
        adaptiveInferMsOverrideForTest = ms
    }

    @Volatile var purityMode: SingConfig.PurityMode = SingConfig.PurityMode.OFF
        set(value) {
            if (field != value) {
                field = value
                vocalPurityDsp.reset()
            }
        }

    @Volatile private var currentBackend: InferenceBackend = initialBackend

    private val workerThread = Thread({
        updateWorkerPriority(true)
        workerLoop()
    }, "AM++_SingWorker").apply { isDaemon = true }

    init {
        dspBridge.configureStft(
            initialBackend.modelSpec.fftSize.takeIf { it > 0 } ?: StftEngine.N_FFT,
            initialBackend.modelSpec.compensation,
            initialBackend.modelSpec.isInstrumental
        )
        workerThread.start()
    }

    val isTimeDomain: Boolean get() = currentBackend.modelSpec.isTimeDomain
    val isVr3Band: Boolean get() = currentBackend.modelSpec.isVrModel
    val isInstrumental: Boolean get() = currentBackend.modelSpec.isInstrumental
    val modelSampleRate: Int get() = currentBackend.modelSpec.sampleRate.takeIf { it > 0 } ?: 44100
    val providerName: String get() = currentBackend.providerName
    val shortProviderName: String get() = currentBackend.shortProviderName

    fun usesBackend(backend: InferenceBackend): Boolean = currentBackend === backend

    val isReady: Boolean get() = active && vocalWriteFrames > 0L
    val isPrimed: Boolean get() = active && !isBufferingInitialChunk && vocalWriteFrames > 0L
    val isEndOfStream: Boolean get() = active && endOfStreamSignaled
    val availableVocalFrames: Long get() = if (active) maxOf(0L, vocalWriteFrames - vocalReadFrames) else 0L
    val cushionFrames: Long get() = if (active) maxOf(0L, inWriteFrames - vocalReadFrames) else 0L
    val totalInputFrames: Long get() = inWriteFrames

    private fun hopFor(mode: SingConfig.QualityMode): Int = when (mode) {
        SingConfig.QualityMode.STANDARD -> HOP_SAMPLES
        SingConfig.QualityMode.HYBRID, SingConfig.QualityMode.HIGH -> HIGH_HOP_SAMPLES
        SingConfig.QualityMode.ULTRA -> ULTRA_HOP_SAMPLES
    }

    val targetCushionFrames: Long
        get() = when {
            isTimeDomain -> 88200L
            isVr3Band -> dspBridge.vrChunkSamples.toLong() + 2L * VrChunking.hopSamples(dspBridge.vrWindowFrames)
            else -> CHUNK_SAMPLES.toLong() + hopFor(effectiveQualityMode).toLong()
        }

    val needsBurst: Boolean
        get() = active && !endOfStreamSignaled && cushionFrames < targetCushionFrames

    private fun <T> withPipelineState(action: () -> T): T =
        processingLock.withLock { lock.withLock(action) }

    private fun flushBuffersLocked() {
        Arrays.fill(inRing, 0.0f)
        Arrays.fill(vocalRing, 0.0f)
        Arrays.fill(centerRing, 0.0f)
        Arrays.fill(chunkInPcm, 0.0f)
        Arrays.fill(chunkStftTensor, 0.0f)
        Arrays.fill(chunkVocalTensor, 0.0f)
        Arrays.fill(chunkVocalPcm, 0.0f)
        Arrays.fill(chunkCenterPcm, 0.0f)
        Arrays.fill(chunkRawVocalPcm, 0.0f)
        stftAccumRing?.let { Arrays.fill(it, 0.0f) }
        stftWeightRing?.let { Arrays.fill(it, 0.0f) }
        centerAccumRing?.let { Arrays.fill(it, 0.0f) }
        centerWeightRing?.let { Arrays.fill(it, 0.0f) }
        stftAccumEndFrame = 0L
        centerAccumEndFrame = 0L
        vocalPurityDsp.reset()
        Arrays.fill(vrChunkInPcm, 0.0f)
        Arrays.fill(vrInputTensor, 0.0f)
        Arrays.fill(vrOutputTensor, 0.0f)
        Arrays.fill(vrVocalPcm, 0.0f)
        Arrays.fill(vrCenterPcm, 0.0f)
        Arrays.fill(timeDomainInPcm, 0.0f)
        Arrays.fill(timeDomainOutPcm, 0.0f)
        Arrays.fill(timeDomainVocalPcm, 0.0f)
        Arrays.fill(previousVocalPcm, 0.0f)
        Arrays.fill(pendingVocalPcm, 0.0f)
        Arrays.fill(centerContextPcm, 0.0f)
        Arrays.fill(centerContextOutPcm, 0.0f)
        pendingStartFrame = Long.MIN_VALUE
        pendingGeneration = -1L
        hasPreviousVocal = false
    }

    fun updateBackend(newBackend: InferenceBackend) {
        if (currentBackend === newBackend) return
        withPipelineState {
            if (!running || currentBackend === newBackend) return@withPipelineState
            currentBackend = newBackend
            dspBridge.configureStft(
                newBackend.modelSpec.fftSize.takeIf { it > 0 } ?: StftEngine.N_FFT,
                newBackend.modelSpec.compensation,
                newBackend.modelSpec.isInstrumental
            )
            seekGeneration.incrementAndGet()
            inWriteFrames = 0L
            inProcessedFrames = 0L
            vocalWriteFrames = 0L
            vocalReadFrames = 0L
            centerStartFrame = 0L
            centerEndFrame = 0L
            stftAccumEndFrame = 0L
            centerAccumEndFrame = 0L
            effectiveQualityMode = initialEffectiveQualityMode()
            loggedFirstStftChunk = false
            vocalPurityDsp.reset()
            endOfStreamSignaled = false
            isBufferingInitialChunk = active
            primingFirstVocalAtMs = 0L
            lastPrimingClockSyncMs = 0L
            starveSinceMs = 0L
            inRawFallback = false
            lastEmittedL = 0.0f
            lastEmittedR = 0.0f
            pendingPipelineReset = false
            lastWorkerError = ""
            newBackend.resetStates()
            dspBridge.vrReset()
            flushBuffersLocked()
            workCond.signalAll()
            pacingCond.signalAll()
        }
    }

    fun activate() {
        lock.withLock {
            if (running && !active) {
                active = true
                exitStart = -1L
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = true
                primingFirstVocalAtMs = 0L
                lastPrimingClockSyncMs = 0L
                starveSinceMs = 0L
                inRawFallback = false
                lastEmittedL = 0.0f
                lastEmittedR = 0.0f
                endOfStreamSignaled = false
                lastWorkerError = ""
                inWriteFrames = 0L
                inProcessedFrames = 0L
                vocalWriteFrames = 0L
                vocalReadFrames = 0L
                centerStartFrame = 0L
                centerEndFrame = 0L
                stftAccumEndFrame = 0L
                centerAccumEndFrame = 0L
                effectiveQualityMode = initialEffectiveQualityMode()
                loggedFirstStftChunk = false
                vocalPurityDsp.reset()
                pendingPipelineReset = true
                workCond.signalAll()
                pacingCond.signalAll()
            }
        }
    }

    fun inferenceExpired():Boolean {
        val started = passStartNs
        return started != 0L && passGeneration == seekGeneration.get() &&
            System.nanoTime() - started > 4_000_000_000L
    }

    // Cancel unpublished work. Preserve the unread input ring until it reaches the sink.
    fun startExit() = lock.withLock {
        if (!active || exitStart >= 0) return@withLock
        seekGeneration.incrementAndGet()
        exitStart = vocalReadFrames
        exitEnd = minOf(vocalWriteFrames, inWriteFrames, exitStart + modelSampleRate * 12L / 100)
        inProcessedFrames = inWriteFrames
        vocalWriteFrames = inWriteFrames
        endOfStreamSignaled = true
        isBufferingInitialChunk = false
        workCond.signalAll()
        pacingCond.signalAll()
    }

    fun deactivate() {
        lock.withLock {
            if (active) {
                active = false
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = false
                primingFirstVocalAtMs = 0L
                lastPrimingClockSyncMs = 0L
                starveSinceMs = 0L
                inRawFallback = false
                lastEmittedL = 0.0f
                lastEmittedR = 0.0f
                endOfStreamSignaled = false
                vocalPurityDsp.reset()
                workCond.signalAll()
                pacingCond.signalAll()
            }
        }
        SingClockSync.reset()
    }

    fun pushInput(samples: FloatArray, frameCount: Int) = lock.withLock {
        if (!active || !running) return@withLock
        require(frameCount >= 0 && frameCount <= samples.size / 2)
        check(inWriteFrames + frameCount - minOf(vocalReadFrames, inProcessedFrames) < RING_SIZE) {
            "Input ring capacity exceeded"
        }
        val totalFloats = frameCount * 2
        val wp = inWriteFrames
        for (i in 0 until totalFloats) {
            val idx = ((wp * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
            inRing[idx] = samples[i]
        }
        inWriteFrames = wp + frameCount
        workCond.signal()
    }

    fun canAcceptInput(frameCount: Int): Boolean {
        if (!active) return true
        if (vocalWriteFrames == 0L) {
            return (inWriteFrames + frameCount) <= (targetCushionFrames + 8192)
        }
        val cushion = inWriteFrames - minOf(vocalReadFrames, inProcessedFrames)
        return (cushion + frameCount) < MAX_CUSHION_FRAMES
    }

    fun awaitProgress(timeoutMs: Long) {
        lock.withLock {
            try {
                workCond.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {}
        }
    }

    fun onEndOfStream() {
        lock.withLock {
            endOfStreamSignaled = true
            if (!isTimeDomain &&
                !isVr3Band &&
                effectiveQualityMode != SingConfig.QualityMode.STANDARD &&
                inProcessedFrames >= inWriteFrames &&
                vocalWriteFrames < inWriteFrames
            ) {
                finalizePendingWeightedToRing(preserveSide)
            }
            if (vocalWriteFrames > inWriteFrames) {
                vocalWriteFrames = inWriteFrames
            }
            workCond.signalAll()
            pacingCond.signalAll()
        }
    }

    fun isEnded(): Boolean = lock.withLock {
        !active || (endOfStreamSignaled &&
            inProcessedFrames >= inWriteFrames &&
            vocalReadFrames >= inWriteFrames &&
            vocalReadFrames >= vocalWriteFrames)
    }

    /**
     * Pops and blends separated stems with independent [vocalGain] (0..1) and
     * [accompanimentGain] (0..1) directly into [outSamples].
     */
    fun popAndBlend(
        outSamples: FloatArray,
        frameCount: Int,
        vocalGain: Float,
        accompanimentGain: Float
    ): Int = popAndBlend(
        outSamples = outSamples,
        framesToOutput = frameCount,
        startVocalGain = vocalGain,
        endVocalGain = vocalGain,
        startAccompanimentGain = accompanimentGain,
        endAccompanimentGain = accompanimentGain
    )

    /**
     * Pops and blends separated stems with per-frame linear gain interpolation from
     * `(startVocalGain, startAccompanimentGain)` to `(endVocalGain, endAccompanimentGain)`.
     */
    fun popAndBlend(
        outSamples: FloatArray,
        framesToOutput: Int,
        startVocalGain: Float,
        endVocalGain: Float,
        startAccompanimentGain: Float,
        endAccompanimentGain: Float
    ): Int {
        var firePrimingPin = false
        var fireClockResync = false
        val framesOut = lock.withLock {
            if (!active) return@withLock 0
            if (vocalWriteFrames == 0L) {
                if (isBufferingInitialChunk) {
                    val now = clockMs.asLong
                    if (now - lastPrimingClockSyncMs >= 350L) {
                        lastPrimingClockSyncMs = now
                        firePrimingPin = true
                    }
                }
                return@withLock 0
            }

            if (isBufferingInitialChunk) {
                if (!isTimeDomain && !endOfStreamSignaled && inWriteFrames < targetCushionFrames) {
                    val now = clockMs.asLong
                    if (primingFirstVocalAtMs == 0L) primingFirstVocalAtMs = now
                    if ((now - primingFirstVocalAtMs) < INITIAL_PREROLL_HOLD_MS) {
                        if (now - lastPrimingClockSyncMs >= 350L) {
                            lastPrimingClockSyncMs = now
                            firePrimingPin = true
                        }
                        return@withLock 0
                    }
                }
                isBufferingInitialChunk = false
                primingFirstVocalAtMs = 0L
                lastPrimingClockSyncMs = 0L
                SingClockSync.reset()
                fireClockResync = true
                logInfo("Sing pipeline primed and synchronized (inWrite=$inWriteFrames, vocalWrite=$vocalWriteFrames)")
            }

            val availableVocal = (vocalWriteFrames - vocalReadFrames).toInt()
            val clampedFrames = minOf(framesToOutput, maxOf(0L, inWriteFrames - vocalReadFrames).toInt())
            if (clampedFrames <= 0) return@withLock 0
            val toBlend = minOf(clampedFrames, maxOf(0, availableVocal))
            val isEosDrain = endOfStreamSignaled &&
                vocalWriteFrames >= inWriteFrames &&
                (vocalReadFrames + clampedFrames) >= inWriteFrames
            val missing = clampedFrames - toBlend

            if (missing > 0 && !isEosDrain) {
                val now = clockMs.asLong
                if (starveSinceMs == 0L) starveSinceMs = now
                if (!inRawFallback && (now - starveSinceMs) < STARVE_FALLBACK_MS) {
                    return@withLock 0
                }
            } else if (missing == 0) {
                starveSinceMs = 0L
            }

            var rp = vocalReadFrames
            val isInst = isInstrumental
            val useCenter = preserveSide
            val wasInFallback = inRawFallback
            if (wasInFallback && toBlend > 0) {
                fireClockResync = true
            }
            val vStart = SingConfig.clampGain(startVocalGain)
            val vEnd = SingConfig.clampGain(endVocalGain)
            val aStart = SingConfig.clampGain(startAccompanimentGain)
            val aEnd = SingConfig.clampGain(endAccompanimentGain)
            val rampGains = toBlend > 1 &&
                (kotlin.math.abs(vEnd - vStart) > 1e-6f || kotlin.math.abs(aEnd - aStart) > 1e-6f)
            val invSpan = if (rampGains) 1.0f / (toBlend - 1).toFloat() else 0.0f
            val purityModeSnap = purityMode.let { if (it == SingConfig.PurityMode.GENTLE) SingConfig.PurityMode.OFF else it }
            val staticPurityAmt = if (purityModeSnap != SingConfig.PurityMode.OFF && !rampGains) {
                SingVocalPurityFilter.purityAmount(vEnd, aEnd)
            } else {
                0f
            }
            val sampleRate = modelSampleRate
            val spectralVocal = !isInst && !isTimeDomain && !isVr3Band

            if (toBlend > 0) {
                val recoverLen = if (wasInFallback) minOf(toBlend, FALLBACK_CROSSFADE_FRAMES) else 0
                for (i in 0 until toBlend) {
                    val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                    val inL = inRing[idx]
                    val inR = inRing[idx + 1]
                    if (exitStart >= 0 && rp >= exitEnd) {
                        outSamples[i*2] = inL
                        outSamples[i*2+1] = inR
                        rp++
                        continue
                    }
                    val stemL = vocalRing[idx]
                    val stemR = vocalRing[idx + 1]
                    val curV = if (rampGains) vStart + (vEnd - vStart) * (i * invSpan) else vEnd
                    val curA = if (rampGains) aStart + (aEnd - aStart) * (i * invSpan) else aEnd
                    val hasCenter = SingStemMixer.shouldApplyPreserveSide(useCenter, curV, curA) &&
                        rp >= centerStartFrame && rp < centerEndFrame
                    val centerL = if (hasCenter) centerRing[idx] else 0.0f
                    val centerR = if (hasCenter) centerRing[idx + 1] else 0.0f
                    val purityAmt = if (purityModeSnap == SingConfig.PurityMode.OFF) {
                        0f
                    } else if (rampGains) {
                        SingVocalPurityFilter.purityAmount(curV, curA)
                    } else {
                        staticPurityAmt
                    }

                    val blendedL: Float
                    val blendedR: Float
                    if (purityAmt > 0f) {
                        val rawVocalL: Float
                        val rawVocalR: Float
                        val rawInstL: Float
                        val rawInstR: Float
                        if (hasCenter) {
                            rawVocalL = centerL
                            rawInstL = inL - rawVocalL
                            rawVocalR = centerR
                            rawInstR = inR - rawVocalR
                        } else if (isInst) {
                            rawInstL = stemL
                            rawVocalL = inL - stemL
                            rawInstR = stemR
                            rawVocalR = inR - stemR
                        } else {
                            rawVocalL = stemL
                            rawInstL = inL - stemL
                            rawVocalR = stemR
                            rawInstR = inR - stemR
                        }
                        vocalPurityDsp.processStereoSample(rawVocalL, rawVocalR, sampleRate, purityAmt, purityOutPair, purityModeSnap, spectralVocal)
                        blendedL = SingStemMixer.clampSample(curA * rawInstL + curV * purityOutPair[0], inL)
                        blendedR = SingStemMixer.clampSample(curA * rawInstR + curV * purityOutPair[1], inR)
                    } else {
                        blendedL = SingStemMixer.blendSample(
                            inL, stemL, isInst, hasCenter, centerL, curV, curA
                        )
                        blendedR = SingStemMixer.blendSample(
                            inR, stemR, isInst, hasCenter, centerR, curV, curA
                        )
                    }
                    if (exitStart >= 0) {
                        val mix = (rp-exitStart+1).toFloat() / (exitEnd-exitStart).coerceAtLeast(1L)
                        outSamples[i*2] = blendedL + (inL-blendedL)*mix
                        outSamples[i*2+1] = blendedR + (inR-blendedR)*mix
                    } else if (i < recoverLen) {
                        val ramp = (i + 1).toFloat() / recoverLen.toFloat()
                        outSamples[i * 2] = (1.0f - ramp) * inL + ramp * blendedL
                        outSamples[i * 2 + 1] = (1.0f - ramp) * inR + ramp * blendedR
                    } else {
                        outSamples[i * 2] = blendedL
                        outSamples[i * 2 + 1] = blendedR
                    }
                    rp++
                }
                inRawFallback = false
            }

            // Smooth underrun protection: crossfade smoothly into raw passthrough once past STARVE_FALLBACK_MS,
            // and pass raw audio verbatim on consecutive underrun buffers (no per-buffer DC sawtooth ramp).
            if (toBlend < clampedFrames) {
                if (toBlend == 0 && inRawFallback) {
                    for (i in 0 until clampedFrames) {
                        val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                        outSamples[i * 2] = inRing[idx]
                        outSamples[i * 2 + 1] = inRing[idx + 1]
                        rp++
                    }
                } else {
                    val startL = if (toBlend > 0) outSamples[(toBlend - 1) * 2] else lastEmittedL
                    val startR = if (toBlend > 0) outSamples[(toBlend - 1) * 2 + 1] else lastEmittedR
                    val rampLen = minOf(missing, FALLBACK_CROSSFADE_FRAMES)
                    for (i in toBlend until clampedFrames) {
                        val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                        val offset = i - toBlend
                        if (offset < rampLen) {
                            val ramp = (offset + 1).toFloat() / rampLen.toFloat()
                            outSamples[i * 2] = (1.0f - ramp) * startL + ramp * inRing[idx]
                            outSamples[i * 2 + 1] = (1.0f - ramp) * startR + ramp * inRing[idx + 1]
                        } else {
                            outSamples[i * 2] = inRing[idx]
                            outSamples[i * 2 + 1] = inRing[idx + 1]
                        }
                        rp++
                    }
                    if (!inRawFallback) {
                        underrunFallbackCount++
                    }
                    inRawFallback = true
                }
            }

            lastEmittedL = outSamples[(clampedFrames - 1) * 2]
            lastEmittedR = outSamples[(clampedFrames - 1) * 2 + 1]
            vocalReadFrames = rp
            pacingCond.signalAll()
            clampedFrames
        }
        if (fireClockResync) {
            onClockResyncNeeded?.invoke(true)
        } else if (firePrimingPin) {
            onClockResyncNeeded?.invoke(false)
        }
        return framesOut
    }

    fun reset() {
        lock.withLock {
            exitStart = -1L
            seekGeneration.incrementAndGet()
            inWriteFrames = 0L
            inProcessedFrames = 0L
            vocalWriteFrames = 0L
            vocalReadFrames = 0L
            centerStartFrame = 0L
            centerEndFrame = 0L
            stftAccumEndFrame = 0L
            centerAccumEndFrame = 0L
            effectiveQualityMode = initialEffectiveQualityMode()
            loggedFirstStftChunk = false
            vocalPurityDsp.reset()
            endOfStreamSignaled = false
            isBufferingInitialChunk = active
            primingFirstVocalAtMs = 0L
            lastPrimingClockSyncMs = 0L
            starveSinceMs = 0L
            inRawFallback = false
            lastEmittedL = 0.0f
            lastEmittedR = 0.0f
            pendingPipelineReset = true
            resetCount++
            workCond.signalAll()
            pacingCond.signalAll()
        }
        SingClockSync.reset()
    }

    private fun applyPendingResetIfNeeded() {
        val backendToReset: InferenceBackend? = lock.withLock {
            if (!pendingPipelineReset) return@withLock null
            pendingPipelineReset = false
            currentBackend
        }
        if (backendToReset != null) {
            processingLock.withLock {
                backendToReset.resetStates()
                dspBridge.vrReset()
                pendingStartFrame = Long.MIN_VALUE
                pendingGeneration = -1L
                hasPreviousVocal = false
            }
        }
    }

    private fun workerLoop() {
        while (running) {
            applyPendingResetIfNeeded()
            when {
                isTimeDomain -> runTimeDomainIteration()
                isVr3Band -> runVrIteration()
                else -> runStftIteration()
            }
        }
    }

    private fun runTimeDomainIteration() {
        var blockSize = 4096
        var localBackend: InferenceBackend? = null
        var myGen = 0L
        var startFrame = 0L
        var isFlushingDelay = false

        lock.withLock {
            while (running && !pendingPipelineReset && (!active || (
                if (endOfStreamSignaled) vocalWriteFrames >= inWriteFrames
                else (inWriteFrames - inProcessedFrames) < currentBackend.modelSpec.blockSize.coerceAtLeast(1)
            ))) {
                val genBefore = seekGeneration.get()
                try {
                    workCond.await()
                } catch (_: InterruptedException) {
                    return
                }
                if (seekGeneration.get() != genBefore || pendingPipelineReset || !isTimeDomain) return@withLock
            }
            if (!running || pendingPipelineReset || !active || !isTimeDomain) return@withLock
            localBackend = currentBackend
            blockSize = currentBackend.modelSpec.blockSize.coerceAtLeast(1)
            myGen = seekGeneration.get()
            startFrame = inProcessedFrames
            val available = inWriteFrames - startFrame

            if (available >= blockSize) {
                for (i in 0 until blockSize * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    timeDomainInPcm[i] = inRing[idx]
                }
                inProcessedFrames = startFrame + blockSize
            } else if (endOfStreamSignaled && available > 0) {
                val availCount = available.toInt()
                for (i in 0 until availCount * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    timeDomainInPcm[i] = inRing[idx]
                }
                Arrays.fill(timeDomainInPcm, availCount * 2, blockSize * 2, 0.0f)
                inProcessedFrames = startFrame + blockSize
            } else if (endOfStreamSignaled && vocalWriteFrames < inWriteFrames) {
                Arrays.fill(timeDomainInPcm, 0, blockSize * 2, 0.0f)
                isFlushingDelay = true
            } else {
                return@withLock
            }
        }

        val backend = localBackend ?: return
        if (!running || !active || myGen != seekGeneration.get()) return
        updateWorkerPriority(vocalWriteFrames == 0L || availableVocalFrames < 132_300L)

        processingLock.lock()
        try {
            if (!running || !active || myGen != seekGeneration.get()) return
            val inferStartNs = System.nanoTime()
            backend.runTimeDomain(timeDomainInPcm, timeDomainOutPcm, blockSize)
            recordInferenceMs((System.nanoTime() - inferStartNs) / 1_000_000L)
            val makeCenter = preserveSide
            if (makeCenter) {
                for (i in 0 until blockSize) {
                    val framePos = startFrame - VINET_LOOKAHEAD + i
                    val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                    timeDomainVocalPcm[2 * i] = if (isInstrumental && framePos >= 0) inRing[idx] - timeDomainOutPcm[2 * i] else timeDomainOutPcm[2 * i]
                    timeDomainVocalPcm[2 * i + 1] = if (isInstrumental && framePos >= 0) inRing[idx + 1] - timeDomainOutPcm[2 * i + 1] else timeDomainOutPcm[2 * i + 1]
                }
                if (pendingGeneration != myGen || pendingStartFrame + blockSize != startFrame - VINET_LOOKAHEAD) {
                    pendingStartFrame = Long.MIN_VALUE
                    hasPreviousVocal = false
                }
                if (pendingStartFrame != Long.MIN_VALUE) {
                    for (i in 0 until 1024) {
                        val src = if (hasPreviousVocal) blockSize - 1024 + i else 1024 - i
                        centerContextPcm[2 * i] = if (hasPreviousVocal) previousVocalPcm[2 * src] else pendingVocalPcm[2 * src]
                        centerContextPcm[2 * i + 1] = if (hasPreviousVocal) previousVocalPcm[2 * src + 1] else pendingVocalPcm[2 * src + 1]
                    }
                    System.arraycopy(pendingVocalPcm, 0, centerContextPcm, 2048, blockSize * 2)
                    System.arraycopy(timeDomainVocalPcm, 0, centerContextPcm, (blockSize + 1024) * 2, 2048)
                    dspBridge.stftCenterCutPcm(centerContextPcm, centerContextOutPcm, blockSize + 2048)
                }
            }

            lock.withLock {
                if (!running || !active || myGen != seekGeneration.get()) return@withLock
                val destFrame = startFrame - VINET_LOOKAHEAD
                val targetEnd = destFrame + blockSize
                for (i in 0 until blockSize) {
                    val framePos = destFrame + i
                    if (framePos in 0 until inWriteFrames) {
                        val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                        val sL = timeDomainOutPcm[i * 2]
                        val sR = timeDomainOutPcm[i * 2 + 1]
                        vocalRing[idx] = if (sL.isFinite()) sL else 0.0f
                        vocalRing[idx + 1] = if (sR.isFinite()) sR else 0.0f
                    }
                }
                if (makeCenter && preserveSide && pendingStartFrame != Long.MIN_VALUE && pendingStartFrame + blockSize > 0) {
                    val cStart = maxOf(0L, pendingStartFrame)
                    val cEnd = minOf(inWriteFrames, pendingStartFrame + blockSize)
                    for (frame in cStart until cEnd) {
                        val idx = ((frame * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                        val src = (frame - pendingStartFrame).toInt() + 1024
                        centerRing[idx] = centerContextOutPcm[2 * src]
                        centerRing[idx + 1] = centerContextOutPcm[2 * src + 1]
                    }
                    if (centerEndFrame != cStart) centerStartFrame = cStart
                    centerEndFrame = cEnd
                }
                if (makeCenter && preserveSide) {
                    if (pendingStartFrame != Long.MIN_VALUE) {
                        System.arraycopy(pendingVocalPcm, 0, previousVocalPcm, 0, blockSize * 2)
                        hasPreviousVocal = true
                    }
                    System.arraycopy(timeDomainVocalPcm, 0, pendingVocalPcm, 0, blockSize * 2)
                    pendingStartFrame = destFrame
                    pendingGeneration = myGen
                }
                if (targetEnd > 0) {
                    val readyEnd = if (makeCenter && preserveSide) centerEndFrame else targetEnd
                    vocalWriteFrames = maxOf(vocalWriteFrames, minOf(inWriteFrames, readyEnd))
                }
                if (isFlushingDelay) inProcessedFrames += blockSize
                workCond.signalAll()
            }
        } catch (t: Throwable) {
            lastWorkerError = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            logError("Time-domain separation error: ${t.message}", t)
        } finally {
            processingLock.unlock()
        }
        paceWorker(myGen, 88200L)
    }

    private fun runVrIteration() {
        var localBackend: InferenceBackend? = null
        var myGen = 0L
        var destFrame = 0L
        val chunkSamples = dspBridge.vrChunkSamples
        val validSamples = dspBridge.vrValidRoiSamples
        val hopSamples = VrChunking.hopSamples(dspBridge.vrWindowFrames)
        val offsetSamples = VrDspEngine.OFFSET_FRAMES * 512L
        val minInputNeeded = chunkSamples - offsetSamples

        lock.withLock {
            while (running && !pendingPipelineReset && (!active || (
                if (endOfStreamSignaled) inProcessedFrames >= inWriteFrames
                else (inWriteFrames - inProcessedFrames) < minInputNeeded
            ))) {
                val genBefore = seekGeneration.get()
                try {
                    workCond.await()
                } catch (_: InterruptedException) {
                    return
                }
                if (seekGeneration.get() != genBefore || pendingPipelineReset || !isVr3Band) return@withLock
            }
            if (!running || pendingPipelineReset || !active || !isVr3Band) return@withLock
            if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) return@withLock

            localBackend = currentBackend
            myGen = seekGeneration.get()
            destFrame = inProcessedFrames
            val chunkStartFrame = destFrame - offsetSamples

            for (i in 0 until chunkSamples * 2) {
                val sampleOffset = (i / 2).toLong()
                val ch = i and 1
                val framePos = chunkStartFrame + sampleOffset
                vrChunkInPcm[i] = when {
                    framePos < 0 -> {
                        val mirror = -framePos
                        if (mirror < inWriteFrames) {
                            inRing[((mirror * 2 + ch) and (RING_MASK * 2 + 1).toLong()).toInt()]
                        } else 0.0f
                    }
                    framePos >= inWriteFrames -> 0.0f
                    else -> inRing[((framePos * 2 + ch) and (RING_MASK * 2 + 1).toLong()).toInt()]
                }
            }
            inProcessedFrames = if (endOfStreamSignaled && (inWriteFrames - destFrame) <= validSamples) {
                inWriteFrames
            } else {
                destFrame + hopSamples
            }
        }

        val backend = localBackend ?: return
        if (!running || !active || myGen != seekGeneration.get()) return
        updateWorkerPriority(vocalWriteFrames == 0L || availableVocalFrames < 132_300L)

        processingLock.lock()
        try {
            if (!running || !active || myGen != seekGeneration.get()) return
            val inferStartNs = System.nanoTime()
            dspBridge.vrForward(vrChunkInPcm, vrInputTensor)
            if (myGen != seekGeneration.get()) return
            backend.run(vrInputTensor, vrOutputTensor)
            dspBridge.vrInverse(vrOutputTensor, vrVocalPcm, isInstrumental = false)
            recordInferenceMs((System.nanoTime() - inferStartNs) / 1_000_000L)
            val makeCenter = preserveSide
            if (makeCenter) {
                dspBridge.stftCenterCutPcm(vrVocalPcm, vrCenterPcm, validSamples)
            }
            lock.withLock {
                if (!running || !active || myGen != seekGeneration.get()) return@withLock
                writeVrVocalWithOverlapAdd(vrVocalPcm, destFrame, validSamples, VR_CROSSFADE_SAMPLES)
                if (makeCenter && preserveSide) {
                    writeVrCenterWithOverlapAdd(vrCenterPcm, destFrame, validSamples, VR_CROSSFADE_SAMPLES)
                }
                workCond.signalAll()
            }
        } catch (t: Throwable) {
            lastWorkerError = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            logError("VR 3-band separation error: ${t.message}", t)
        } finally {
            processingLock.unlock()
        }
        paceWorker(myGen, 262144L)
    }

    private var lastSlowGeneration = Long.MIN_VALUE
    private var lastSlowHop = 0
    private fun runStftIteration() {
        var localBackend: InferenceBackend? = null
        var myGen = 0L
        var startFrame = 0L
        var runMode = SingConfig.QualityMode.STANDARD
        var isFinalEosChunk = false

        lock.withLock {
            while (running && !pendingPipelineReset && (!active || (
                if (endOfStreamSignaled) inProcessedFrames >= inWriteFrames
                else (inWriteFrames - inProcessedFrames) < CHUNK_SAMPLES
            ))) {
                val genBefore = seekGeneration.get()
                try {
                    workCond.await()
                } catch (_: InterruptedException) {
                    return
                }
                if (seekGeneration.get() != genBefore || pendingPipelineReset || isTimeDomain || isVr3Band) return@withLock
            }
            if (!running || pendingPipelineReset || !active || isTimeDomain || isVr3Band) return@withLock

            localBackend = currentBackend
            myGen = seekGeneration.get()
            runMode = effectiveQualityMode
            val hop = hopFor(runMode)
            startFrame = inProcessedFrames
            val available = inWriteFrames - startFrame

            if (endOfStreamSignaled && runMode == SingConfig.QualityMode.STANDARD &&
                vocalWriteFrames >= inWriteFrames) {
                // Exact block boundary: only the already emitted overlap remains.
                inProcessedFrames = inWriteFrames
                localBackend = null
                workCond.signalAll()
                return@withLock
            }
            if (available >= CHUNK_SAMPLES) {
                for (i in 0 until CHUNK_SAMPLES * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    chunkInPcm[i] = inRing[idx]
                }
                inProcessedFrames = startFrame + hop
            } else if (endOfStreamSignaled && available > 0) {
                val availCount = available.toInt()
                for (i in 0 until availCount * 2) {
                    val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                    chunkInPcm[i] = inRing[idx]
                }
                Arrays.fill(chunkInPcm, availCount * 2, CHUNK_SAMPLES * 2, 0.0f)
                inProcessedFrames = inWriteFrames
                isFinalEosChunk = true
            } else {
                return@withLock
            }
        }

        val backend = localBackend ?: return
        if (!running || !active || myGen != seekGeneration.get()) return
        updateWorkerPriority(vocalWriteFrames == 0L || availableVocalFrames < 132_300L)

        processingLock.lock()
        try {
            if (!running || !active || myGen != seekGeneration.get()) return
            val inferStartNs = System.nanoTime()
            val bins = backend.numBins.coerceIn(1, StftEngine.MAX_N_BINS)
            dspBridge.stftForward(chunkInPcm, chunkStftTensor, bins)
            if (myGen != seekGeneration.get()) return
            passGeneration = myGen
            passStartNs = inferStartNs
            backend.run(chunkStftTensor, chunkVocalTensor)
            var skipHybrid = false
            if (runMode == SingConfig.QualityMode.HYBRID && myGen == seekGeneration.get()) {
                val now = System.nanoTime()
                val hopMs = HIGH_HOP_SAMPLES * 1000L / modelSampleRate
                skipHybrid = !SingHybrid.withinBudget((now-inferStartNs)/1_000_000L, hopMs)
                if (!skipHybrid) {
                    passStartNs = now
                    try {
                        if (!hybrid.secondPass(backend,chunkStftTensor,chunkVocalTensor,
                                4*bins*StftEngine.N_FRAMES) { !running || !active || myGen != seekGeneration.get() }) return
                    } catch (e: Exception) {
                        skipHybrid = true
                        lastWorkerError = "双极性推理失败，保留首轮 · ${e.javaClass.simpleName}"
                    }
                }
            }
            passStartNs = 0L
            if (myGen != seekGeneration.get()) return
            val activePurityMode = purityMode
            if (!isInstrumental && activePurityMode != SingConfig.PurityMode.OFF) {
                val spectralStrength = SingVocalPurityFilter.purityAmount(vocalGainHint, accompanimentGainHint)
                if (spectralStrength > 0.05f) {
                    val fftSize = backend.modelSpec.fftSize.takeIf { it > 0 } ?: StftEngine.N_FFT
                    if (activePurityMode == SingConfig.PurityMode.GENTLE) {
                        SingHybrid.gentle(chunkStftTensor,chunkVocalTensor,bins * StftEngine.N_FRAMES,spectralStrength)
                    } else spectralPurityDsp.applyInPlace(
                        mixTensor = chunkStftTensor,
                        vocalTensor = chunkVocalTensor,
                        bins = bins,
                        fftSize = fftSize,
                        sampleRate = modelSampleRate,
                        strength = spectralStrength,
                        mode = activePurityMode
                    )
                }
            }
            val makeCenter = preserveSide
            if (makeCenter && !isInstrumental) {
                System.arraycopy(chunkVocalTensor, 0, chunkStftTensor, 0, 4 * bins * StftEngine.N_FRAMES)
                dspBridge.stftCenterCutTensor(chunkStftTensor, bins)
                dspBridge.stftInverse(chunkStftTensor, chunkCenterPcm, bins)
            }
            dspBridge.stftInverse(chunkVocalTensor, chunkVocalPcm, bins)
            val inferMs = (System.nanoTime() - inferStartNs) / 1_000_000L
            recordInferenceMs(inferMs)
            if (!loggedFirstStftChunk) {
                loggedFirstStftChunk = true
                logInfo("First STFT chunk done in ${inferMs}ms (mode=$runMode, provider=${backend.shortProviderName})")
            }
            if (makeCenter && isInstrumental) {
                for (i in 0 until CHUNK_SAMPLES * 2) {
                    chunkRawVocalPcm[i] = chunkInPcm[i] - chunkVocalPcm[i]
                }
                dspBridge.stftCenterCutPcm(chunkRawVocalPcm, chunkCenterPcm, CHUNK_SAMPLES)
            }
            lock.withLock {
                if (!running || !active || myGen != seekGeneration.get()) return@withLock
                val hop = hopFor(runMode)
                if (runMode == SingConfig.QualityMode.STANDARD) {
                    writeStftVocalWithOverlapAdd(chunkVocalPcm, startFrame)
                    if (makeCenter && preserveSide) {
                        writeStftCenterWithOverlapAdd(chunkCenterPcm, startFrame)
                    }
                } else {
                    writeStftWeightedEnsemble(chunkVocalPcm, startFrame, hop, isFinalEosChunk, isCenter = false)
                    if (makeCenter && preserveSide) {
                        writeStftWeightedEnsemble(chunkCenterPcm, startFrame, hop, isFinalEosChunk, isCenter = true)
                    }
                    if (!isFinalEosChunk) {
                        val hopMs = (hop.toLong() * 1000L) / modelSampleRate.coerceAtLeast(1).toLong()
                        val evalInferMs = adaptiveInferMsOverrideForTest.takeIf { it >= 0L } ?: inferMs
                        val budgetMs = (hopMs * 85L) / 100L
                        // One slow block still inside the hop can be scheduling jitter.
                        // Never wait a second block if the real-time deadline was missed.
                        val repeatedSlow = lastSlowGeneration == myGen && lastSlowHop == hop
                        lastSlowGeneration = if (evalInferMs > budgetMs) myGen else Long.MIN_VALUE
                        lastSlowHop = hop
                        if (skipHybrid || evalInferMs >= hopMs || (evalInferMs > budgetMs && repeatedSlow)) {
                            when (runMode) {
                                SingConfig.QualityMode.HYBRID -> {
                                    effectiveQualityMode = SingConfig.QualityMode.HIGH
                                    logInfo("Hybrid -> HIGH (infer=${evalInferMs}ms)")
                                }
                                SingConfig.QualityMode.ULTRA -> {
                                    effectiveQualityMode = SingConfig.QualityMode.HIGH
                                    logInfo("Auto-downgraded STFT quality ULTRA -> HIGH (infer=${evalInferMs}ms, budget=${budgetMs}ms)")
                                }
                                SingConfig.QualityMode.HIGH -> {
                                    effectiveQualityMode = SingConfig.QualityMode.STANDARD
                                    finalizePendingWeightedToRing(makeCenter && preserveSide)
                                    inProcessedFrames = maxOf(
                                        inProcessedFrames,
                                        vocalWriteFrames - CROSSFADE_SAMPLES.toLong()
                                    )
                                    logInfo("Auto-downgraded STFT quality HIGH -> STANDARD (infer=${evalInferMs}ms, budget=${budgetMs}ms)")
                                }
                                SingConfig.QualityMode.STANDARD -> Unit
                            }
                        }
                    }
                }
                workCond.signalAll()
            }
        } catch (t: Throwable) {
            lastWorkerError = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
            // An exception after reserving a chunk must not leave a hole or block EOS.
            lock.withLock {
                if (active && myGen == seekGeneration.get()) {
                    val end = minOf(inWriteFrames, startFrame + CHUNK_SAMPLES)
                    for (frame in vocalWriteFrames until end) {
                        val i = (frame.toInt() and RING_MASK) * 2
                        vocalRing[i] = if (isInstrumental) 0f else inRing[i]
                        vocalRing[i + 1] = if (isInstrumental) 0f else inRing[i + 1]
                    }
                    vocalWriteFrames = maxOf(vocalWriteFrames, end)
                    inProcessedFrames = end
                    effectiveQualityMode = SingConfig.QualityMode.STANDARD
                    underrunFallbackCount++
                    workCond.signalAll()
                }
            }
            logError("STFT separation error: ${t.message}", t)
        } finally {
            passStartNs = 0L
            processingLock.unlock()
        }
        paceWorker(myGen, (ECO_TARGET_CUSHION_FRAMES + CROSSFADE_SAMPLES).toLong())
    }

    private fun paceWorker(generation: Long, target: Long) {
        lock.withLock {
            while (running && active && ecoMode && !endOfStreamSignaled &&
                generation == seekGeneration.get() &&
                vocalWriteFrames - vocalReadFrames > target
            ) {
                try {
                    pacingCond.await(200L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun writeVrVocalWithOverlapAdd(
        vocalPcm: FloatArray,
        chunkDestFrame: Long,
        validSamples: Int,
        crossfadeSamples: Int
    ) {
        val targetEnd = chunkDestFrame + validSamples
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd

        val overlapEnd = if (vocalWriteFrames == 0L) 0 else minOf(crossfadeSamples, validSamples)
        for (i in 0 until validSamples) {
            val idx = (((chunkDestFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = vocalPcm[i * 2].let { if (it.isFinite()) it else 0.0f }
            val sR = vocalPcm[i * 2 + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlapEnd) {
                val ramp = VrChunking.crossfadeWeight(i, overlapEnd)
                vocalRing[idx] = (1.0f - ramp) * vocalRing[idx] + ramp * sL
                vocalRing[idx + 1] = (1.0f - ramp) * vocalRing[idx + 1] + ramp * sR
            } else {
                vocalRing[idx] = sL
                vocalRing[idx + 1] = sR
            }
        }
        vocalWriteFrames = maxOf(vocalWriteFrames, actualEnd)
    }

    private fun writeVrCenterWithOverlapAdd(
        centerPcm: FloatArray,
        chunkDestFrame: Long,
        validSamples: Int,
        crossfadeSamples: Int
    ) {
        val targetEnd = chunkDestFrame + validSamples
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val hasOverlap = centerEndFrame > chunkDestFrame
        val overlap = if (hasOverlap) minOf(crossfadeSamples.toLong(), centerEndFrame - chunkDestFrame).toInt() else 0
        for (i in 0 until validSamples) {
            val idx = (((chunkDestFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = centerPcm[2 * i].let { if (it.isFinite()) it else 0.0f }
            val sR = centerPcm[2 * i + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlap) {
                val ramp = VrChunking.crossfadeWeight(i, overlap)
                centerRing[idx] = (1.0f - ramp) * centerRing[idx] + ramp * sL
                centerRing[idx + 1] = (1.0f - ramp) * centerRing[idx + 1] + ramp * sR
            } else {
                centerRing[idx] = sL
                centerRing[idx + 1] = sR
            }
        }
        if (!hasOverlap) centerStartFrame = chunkDestFrame
        centerEndFrame = maxOf(centerEndFrame, actualEnd)
    }

    private fun finalizePendingWeightedToRing(includeCenter: Boolean) {
        val finalizeTo = minOf(inWriteFrames, stftAccumEndFrame)
        val accum = stftAccumRing
        val weight = stftWeightRing
        if (accum != null && weight != null && finalizeTo > vocalWriteFrames) {
            for (frame in vocalWriteFrames until finalizeTo) {
                val slot = (frame and RING_MASK.toLong()).toInt()
                val w = weight[slot]
                val invW = if (w > 1e-6f) 1.0f / w else 0.0f
                vocalRing[slot * 2] = accum[slot * 2] * invW
                vocalRing[slot * 2 + 1] = accum[slot * 2 + 1] * invW
            }
            vocalWriteFrames = finalizeTo
        }
        if (includeCenter) {
            val centerTo = minOf(inWriteFrames, centerAccumEndFrame)
            val cAccum = centerAccumRing
            val cWeight = centerWeightRing
            if (cAccum != null && cWeight != null && centerTo > centerEndFrame) {
                for (frame in centerEndFrame until centerTo) {
                    val slot = (frame and RING_MASK.toLong()).toInt()
                    val w = cWeight[slot]
                    val invW = if (w > 1e-6f) 1.0f / w else 0.0f
                    centerRing[slot * 2] = cAccum[slot * 2] * invW
                    centerRing[slot * 2 + 1] = cAccum[slot * 2 + 1] * invW
                }
                centerEndFrame = centerTo
            }
        }
    }

    private fun ensureStftVocalAccumRings() {
        if (stftAccumRing == null) stftAccumRing = FloatArray(RING_SIZE * 2)
        if (stftWeightRing == null) stftWeightRing = FloatArray(RING_SIZE)
    }

    private fun ensureStftCenterAccumRings() {
        if (centerAccumRing == null) centerAccumRing = FloatArray(RING_SIZE * 2)
        if (centerWeightRing == null) centerWeightRing = FloatArray(RING_SIZE)
    }

    private fun writeStftWeightedEnsemble(
        srcPcm: FloatArray,
        chunkStartFrame: Long,
        hopSamples: Int,
        isFinalEosChunk: Boolean,
        isCenter: Boolean
    ) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val globalEnd = if (isFinalEosChunk) minOf(inWriteFrames, targetEnd) else targetEnd
        val validLen = (globalEnd - chunkStartFrame).toInt().coerceIn(0, CHUNK_SAMPLES)
        if (validLen <= 0) return

        val accumStartLocal = if (chunkStartFrame == 0L) 0 else minOf(STFT_EDGE_TRIM, validLen)
        val accumEndLocal = if (isFinalEosChunk) validLen else minOf(CHUNK_SAMPLES - STFT_EDGE_TRIM, validLen)
        val writeEndFrame = chunkStartFrame + accumEndLocal.toLong()

        val accumRing: FloatArray
        val weightRing: FloatArray
        val prevAccumEnd: Long
        if (isCenter) {
            ensureStftCenterAccumRings()
            accumRing = centerAccumRing!!
            weightRing = centerWeightRing!!
            prevAccumEnd = centerAccumEndFrame
        } else {
            ensureStftVocalAccumRings()
            accumRing = stftAccumRing!!
            weightRing = stftWeightRing!!
            prevAccumEnd = stftAccumEndFrame
        }

        if (writeEndFrame > prevAccumEnd) {
            val clearFrom = maxOf(prevAccumEnd, chunkStartFrame + accumStartLocal.toLong())
            for (frame in clearFrom until writeEndFrame) {
                val slot = (frame and RING_MASK.toLong()).toInt()
                accumRing[slot * 2] = 0.0f
                accumRing[slot * 2 + 1] = 0.0f
                weightRing[slot] = 0.0f
            }
            if (isCenter) centerAccumEndFrame = writeEndFrame else stftAccumEndFrame = writeEndFrame
        }

        val hann = stftHannWeights
        for (local in accumStartLocal until accumEndLocal) {
            val globalFrame = chunkStartFrame + local.toLong()
            val slot = (globalFrame and RING_MASK.toLong()).toInt()
            val w = hann[local]
            val sL = srcPcm[local * 2].let { if (it.isFinite()) it else 0.0f }
            val sR = srcPcm[local * 2 + 1].let { if (it.isFinite()) it else 0.0f }
            accumRing[slot * 2] += sL * w
            accumRing[slot * 2 + 1] += sR * w
            weightRing[slot] += w
        }

        val commitEnd = if (isFinalEosChunk) {
            globalEnd
        } else {
            minOf(writeEndFrame, chunkStartFrame + hopSamples.toLong() + STFT_EDGE_TRIM.toLong())
        }
        val outRing = if (isCenter) centerRing else vocalRing
        val alreadyCommitted = if (isCenter) centerEndFrame else vocalWriteFrames
        val flushStart = maxOf(alreadyCommitted, chunkStartFrame + accumStartLocal.toLong())

        for (frame in flushStart until commitEnd) {
            val slot = (frame and RING_MASK.toLong()).toInt()
            val w = weightRing[slot]
            val invW = if (w > 1e-6f) 1.0f / w else 0.0f
            outRing[slot * 2] = accumRing[slot * 2] * invW
            outRing[slot * 2 + 1] = accumRing[slot * 2 + 1] * invW
        }

        if (isCenter) {
            if (centerEndFrame <= chunkStartFrame) centerStartFrame = flushStart
            centerEndFrame = maxOf(centerEndFrame, commitEnd)
        } else {
            vocalWriteFrames = maxOf(vocalWriteFrames, commitEnd)
        }
    }

    private fun writeStftVocalWithOverlapAdd(vocalPcm: FloatArray, chunkStartFrame: Long) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val validLen = (actualEnd - chunkStartFrame).toInt().coerceIn(0, CHUNK_SAMPLES)
        val overlap = if (vocalWriteFrames == 0L) 0 else minOf(CROSSFADE_SAMPLES, validLen)
        for (i in 0 until validLen) {
            val idx = (((chunkStartFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = vocalPcm[i * 2].let { if (it.isFinite()) it else 0.0f }
            val sR = vocalPcm[i * 2 + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlap) {
                val ramp = VrChunking.crossfadeWeight(i, overlap)
                vocalRing[idx] = (1.0f - ramp) * vocalRing[idx] + ramp * sL
                vocalRing[idx + 1] = (1.0f - ramp) * vocalRing[idx + 1] + ramp * sR
            } else {
                vocalRing[idx] = sL
                vocalRing[idx + 1] = sR
            }
        }
        vocalWriteFrames = actualEnd
    }

    private fun writeStftCenterWithOverlapAdd(centerPcm: FloatArray, chunkStartFrame: Long) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val validLen = (actualEnd - chunkStartFrame).toInt().coerceIn(0, CHUNK_SAMPLES)
        val hasOverlap = centerEndFrame > chunkStartFrame
        val overlap = if (hasOverlap) minOf(minOf(CROSSFADE_SAMPLES.toLong(), centerEndFrame - chunkStartFrame).toInt(), validLen) else 0
        for (i in 0 until validLen) {
            val idx = (((chunkStartFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = centerPcm[2 * i].let { if (it.isFinite()) it else 0.0f }
            val sR = centerPcm[2 * i + 1].let { if (it.isFinite()) it else 0.0f }
            if (i < overlap) {
                val ramp = VrChunking.crossfadeWeight(i, overlap)
                centerRing[idx] = (1.0f - ramp) * centerRing[idx] + ramp * sL
                centerRing[idx + 1] = (1.0f - ramp) * centerRing[idx + 1] + ramp * sR
            } else {
                centerRing[idx] = sL
                centerRing[idx + 1] = sR
            }
        }
        if (!hasOverlap) centerStartFrame = chunkStartFrame
        centerEndFrame = actualEnd
    }

    fun release() {
        lock.withLock {
            if (!running) return
            running = false
            active = false
            seekGeneration.incrementAndGet()
            workCond.signalAll()
            pacingCond.signalAll()
        }
        var interrupted = false
        while (workerThread.isAlive) {
            try {
                workerThread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        withPipelineState {
            dspBridge.close()
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
