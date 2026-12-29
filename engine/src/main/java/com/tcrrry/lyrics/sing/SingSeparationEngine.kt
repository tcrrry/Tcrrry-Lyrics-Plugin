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
    const val TWO_WAY_CENTER_DEADBAND = 0.015f

    /**
     * Full-scale (delta = 1) gain crossfade duration; smaller steps scale down.
     * 1.4.9.3: 500 ms smootherstep felt like a 0.5 s pause before the preset
     * actually switched (zero-slope start). 200 ms front-loaded ease-out keeps
     * the change gradual but audible immediately, close to the pre-1.4.9.2
     * exponential (tau=25 ms) responsiveness.
     */
    const val GAIN_RAMP_FULL_SCALE_MS = 350f
    const val GAIN_RAMP_MIN_MS = 120f
    const val GAIN_RAMP_MAX_MS = 400f

    /** Initial original -> separated crossfade duration after activate/reset. */
    const val INITIAL_CROSSFADE_MS = 600L
    const val EXIT_CROSSFADE_MS = 600L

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
     * Smootherstep easing `6t^5 - 15t^4 + 10t^3` with zero first/second derivatives
     * at both ends, so gain crossfades start and land without a slope discontinuity.
     */
    @JvmStatic
    fun smootherstep(t: Float): Float {
        if (!t.isFinite()) return if (t > 0f) 1.0f else 0.0f
        val x = t.coerceIn(0.0f, 1.0f)
        return x * x * x * (x * (x * 6.0f - 15.0f) + 10.0f)
    }

    /**
     * Ease-out cubic `1-(1-t)^3`: most of the gain change lands in the first
     * third of the ramp, so a preset tap is heard at once while the tail still
     * settles without a step. (Smootherstep's zero-slope start read as a pause.)
     */
    @JvmStatic
    fun easeOutCubic(t: Float): Float {
        if (!t.isFinite()) return if (t > 0f) 1.0f else 0.0f
        val x = t.coerceIn(0.0f, 1.0f)
        val inv = 1.0f - x
        return 1.0f - inv * inv * inv
    }

    /**
     * 1.4.9.18 initial/exit crossfade curve: half linear, half
     * smootherstep. Pure smootherstep over the lengthened 600 ms fade
     * held the vocal almost still for ~150 ms, dropped it at up to
     * 1.875x mean rate mid-fade, then tailed off -- heard as the vocal
     * stuttering once or twice during the fade (field log clean: no
     * underrun/short output, crossfade wall time correct). The blend
     * keeps a gentle start/landing (slope 0.5 at both ends) with peak
     * slope 1.44x, so the vocal moves steadily through the whole fade.
     */
    @JvmStatic
    fun crossfadeRamp(t: Float): Float {
        if (!t.isFinite()) return if (t > 0f) 1.0f else 0.0f
        val x = t.coerceIn(0.0f, 1.0f)
        return 0.5f * x + 0.5f * smootherstep(x)
    }

    /**
     * Gain crossfade duration for a perceptual-gain step of [delta]: ~200 ms for a
     * full-scale change, scaled by the step size and clamped to 60..240 ms so small
     * slider nudges still settle quickly instead of crawling.
     */
    @JvmStatic
    fun gainRampDurationMs(delta: Float): Float {
        val d = if (delta.isFinite()) abs(delta) else 1.0f
        return (GAIN_RAMP_FULL_SCALE_MS * d).coerceIn(GAIN_RAMP_MIN_MS, GAIN_RAMP_MAX_MS)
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
 * Dual-gain ease-out crossfade state (pure JVM, deterministic).
 *
 * One shared timeline drives vocal + accompaniment so a preset/toggle change is a
 * true crossfade instead of two independent exponential approaches. [retarget]
 * restarts from the current smoothed gains; when a slider drag keeps moving the
 * target in the same direction mid-ramp, the easing phase is preserved (anchored
 * at the current gains) so the output keeps following instead of repeatedly
 * restarting from zero slope. [prepare] computes per-buffer endpoints for
 * [SingSeparationEngine.popAndBlend]'s linear interpolation; [commit] advances
 * the timeline only by frames actually emitted, so a starved buffer
 * (`popped == 0`) does not burn ramp time.
 */
internal class SingGainRamp(initialVocal: Float, initialAccompaniment: Float) {
    var currentVocal: Float = SingConfig.clampGain(initialVocal)
        private set
    var currentAccompaniment: Float = SingConfig.clampGain(initialAccompaniment)
        private set
    var targetVocal: Float = currentVocal
        private set
    var targetAccompaniment: Float = currentAccompaniment
        private set
    var isActive: Boolean = false
        private set

    private var startVocal: Float = currentVocal
    private var startAccompaniment: Float = currentAccompaniment
    private var phaseAnchor: Float = 0f
    private var elapsedFrames: Long = 0L
    private var durationFrames: Long = 1L

    // Per-buffer endpoints filled by prepare().
    var bufferStartVocal: Float = currentVocal
        private set
    var bufferEndVocal: Float = currentVocal
        private set
    var bufferStartAccompaniment: Float = currentAccompaniment
        private set
    var bufferEndAccompaniment: Float = currentAccompaniment
        private set

    fun snap(vocal: Float, accompaniment: Float) {
        currentVocal = SingConfig.clampGain(vocal)
        currentAccompaniment = SingConfig.clampGain(accompaniment)
        targetVocal = currentVocal
        targetAccompaniment = currentAccompaniment
        startVocal = currentVocal
        startAccompaniment = currentAccompaniment
        phaseAnchor = 0f
        elapsedFrames = 0L
        isActive = false
        bufferStartVocal = currentVocal
        bufferEndVocal = currentVocal
        bufferStartAccompaniment = currentAccompaniment
        bufferEndAccompaniment = currentAccompaniment
    }

    fun retarget(vocal: Float, accompaniment: Float, sampleRate: Int, smooth: Boolean) {
        val v = SingConfig.clampGain(vocal)
        val a = SingConfig.clampGain(accompaniment)
        if (!smooth) {
            if (v != currentVocal || a != currentAccompaniment || isActive) snap(v, a)
            return
        }
        if (v == targetVocal && a == targetAccompaniment) return
        val delta = maxOf(abs(v - currentVocal), abs(a - currentAccompaniment))
        if (delta < 1e-4f) {
            snap(v, a)
            return
        }
        val rate = sampleRate.coerceAtLeast(1)
        val newDuration = maxOf(
            1L,
            kotlin.math.ceil(SingStemMixer.gainRampDurationMs(delta) * rate / 1000.0).toLong()
        )
        val phase = if (isActive && durationFrames > 0L) {
            (elapsedFrames.toFloat() / durationFrames.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val sameDirection = isActive && phase > 0f && phase < 1f &&
            directionConsistent(v - currentVocal, targetVocal - startVocal) &&
            directionConsistent(a - currentAccompaniment, targetAccompaniment - startAccompaniment) &&
            (targetVocal != startVocal || targetAccompaniment != startAccompaniment)
        startVocal = currentVocal
        startAccompaniment = currentAccompaniment
        targetVocal = v
        targetAccompaniment = a
        durationFrames = newDuration
        if (sameDirection) {
            // Anchor the easing curve at the current phase/gains: value stays
            // continuous and still lands exactly on the new target at phase 1.
            phaseAnchor = phase
            elapsedFrames = (phase * newDuration.toFloat()).toLong().coerceIn(0L, newDuration)
        } else {
            phaseAnchor = 0f
            elapsedFrames = 0L
        }
        isActive = true
    }

    private fun directionConsistent(next: Float, previous: Float): Boolean =
        next == 0f || previous == 0f || (next > 0f) == (previous > 0f)

    private fun valueAt(start: Float, target: Float, atElapsedFrames: Long): Float {
        if (!isActive) return target
        val phase = (atElapsedFrames.toFloat() / durationFrames.toFloat()).coerceIn(0f, 1f)
        if (phase >= 1f) return target
        val anchorCurve = SingStemMixer.smootherstep(phaseAnchor)
        val denom = 1.0f - anchorCurve
        if (denom <= 1e-6f) return target
        val fraction = ((SingStemMixer.smootherstep(phase) - anchorCurve) / denom).coerceIn(0f, 1f)
        return start + (target - start) * fraction
    }

    /** Computes start/end gains for the next [frames] output frames without advancing. */
    fun prepare(frames: Int) {
        bufferStartVocal = currentVocal
        bufferStartAccompaniment = currentAccompaniment
        if (!isActive || frames <= 0) {
            bufferEndVocal = currentVocal
            bufferEndAccompaniment = currentAccompaniment
            return
        }
        val endElapsed = elapsedFrames + frames.toLong()
        bufferEndVocal = valueAt(startVocal, targetVocal, endElapsed)
        bufferEndAccompaniment = valueAt(startAccompaniment, targetAccompaniment, endElapsed)
    }

    /** Advances the timeline by frames actually emitted; `popped == 0` is a no-op. */
    fun commit(poppedFrames: Int) {
        if (poppedFrames <= 0 || !isActive) return
        elapsedFrames += poppedFrames.toLong()
        if (elapsedFrames >= durationFrames) {
            snap(targetVocal, targetAccompaniment)
            return
        }
        currentVocal = valueAt(startVocal, targetVocal, elapsedFrames)
        currentAccompaniment = valueAt(startAccompaniment, targetAccompaniment, elapsedFrames)
    }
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
        // Also land in the exportable 人声分离 diagnostic log (Logcat alone was
        // unreachable for users sending logs from the phone).
        runCatching { com.tcrrry.lyrics.plugin.PluginDiagnosticLog.recordSing(msg) }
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
        // 1.4.9.3: was 500 ms of zero output while priming (audible pause on enable);
        // burst decode normally reaches target cushion first, 200 ms is enough cushion guard.
        const val INITIAL_PREROLL_HOLD_MS = 0L // 1.4.9.4: no silent hold; dry passthrough covers priming
        const val STARVE_FALLBACK_MS = 120L
        // 1.4.9.7 priming output withhold (activate-from-passthrough only):
        // DefaultAudioSink only accepts the next decoder buffer once our
        // previous output has been written to the (full) AudioTrack queue,
        // so emitting dry at realtime pace throttles the decoder to realtime
        // and the first 5.92s STFT chunk takes ~6.1s to accumulate (1.4.9.6
        // field log). Withholding output while priming unblocks burst decode
        // exactly like the old sync-seek flush did, but the ~0.5s already
        // queued in the sink/AudioTrack keeps playing and covers
        // burst+inference (~260ms in 1.4.9.5), so there is no entry silence
        // and no seek. If burst does not materialise, fall back to dry
        // passthrough before the queued audio runs out.
        const val PRIMING_WITHHOLD_GRACE_MS = 120L
        // 1.4.9.15: queue cover is ~0.5s; withholding 584ms (field log)
        // drained it and the resume splice clicked ("zi"). Cap inside
        // the cover; by then the first chunk is already inferring, so
        // dry fallback only flashes briefly instead of backpressuring
        // a still-accumulating chunk like the 120ms fallback did.
        const val PRIMING_WITHHOLD_MAX_MS = 350L
        // 1.5.1.19 first-enable stutter: burst reached the first chunk
        // by ~115 ms (inWrite=270336 >= need=261120) but STFT inference
        // took ~247 ms, so withholding until primed (365 ms) outran
        // the sink queue cover and the onset stuttered briefly, even
        // though cushion was already 10.7 s. Once the chunk is
        // accumulated the worker is inferring and cushion is ample;
        // releasing paced dry at 200 ms refills the sink queue while
        // inference finishes, then the separated crossfade takes over
        // at the aligned frame. Cost: a short dry (original) segment
        // may be audible when inference is slow; a fast inference
        // (<200 ms total) still primes fully withheld with no dry.
        // 1.5.1.20: field log 2026-12-23 17:58 first enable in a
        // vocal passage still stuttered briefly with no underrun log:
        // withhold 214-231ms, dry release, STFT 277-282ms, primed at
        // 548-557ms, crossfade pops=8 withheld=0. The sink queue
        // cover on this device is evidently thinner than the assumed
        // ~0.5s at times, so release dry a little earlier and refill
        // deeper (dry prefill 320->480ms, crossfade prefill
        // 240->320ms below). Emission stays whole-quantum paced; the
        // extra prefill only deepens the queue, it does not speed
        // playback or steepen the per-frame gain ramp. Residual
        // limit: first chunk needs 5.92s accumulated + ~280ms QNN
        // inference, so a short dry segment before the separated
        // crossfade is inherent unless inference gets faster.
        const val PRIMING_WITHHOLD_INFER_RELEASE_MS = 170L
        const val PRIMING_WITHHOLD_PROJECTED_LIMIT_MS = 560L
        const val PRIMING_INFER_ESTIMATE_MS = 340L
        // 1.4.9.12 priming dry pacing: the old 120 ms grant only replaced
        // what the withhold grace had drained from the sink queue, and the
        // realtime allowance then trickled out as short fragments
        // (field log: popped=1748/529/176 vs a 3763-frame buffer) whenever
        // a burst-decode call found a few ms of allowance. Each fragment
        // write unblocked another decoder burst, so burst+inference CPU
        // delayed the next fragment and the queue underran in ~0.1 s cuts.
        // Prefill 240 ms (grace drain + equal headroom), then emit dry
        // only in whole ~80 ms chunks: allowance below one chunk is held
        // (output withheld, decoder keeps bursting) until a full chunk
        // has accrued at realtime pace, matching sink consumption.
        const val PRIMING_DRY_PREFILL_MS = 480L
        // 1.4.9.19: one pacing quantum for every fade/dry path (initial
        // crossfade, exit crossfade, priming dry, drain-exit dry).
        const val DRY_EMIT_QUANTUM_MS = 20L
        // 1.4.9.13 initial-crossfade pacing: field log showed the whole
        // 350 ms onset crossfade emitted in ~30 ms of wall time after a
        // withheld prime (burst calls refill a drained sink queue at
        // once), so the queue underran in 0.x s cuts around the onset.
        // Prefill 240 ms into the queue immediately, then release the
        // rest at realtime pace in whole 80 ms chunks like priming dry.
        // 1.4.9.17: crossfade lengthened 350->600ms both ways; prefill stays
        // 120ms so the remaining 480ms releases at realtime pace (whole
        // 80ms quanta), smoothing the splice without burst-refilling.
        // 1.4.9.15: 240ms prefill emitted the 350ms crossfade in 112ms
        // wall time (field log), burst-refilling a drained queue and
        // steepening the splice. 120ms still refills headroom while
        // pacing the rest closer to realtime.
        // 1.4.9.19 unified crossfade pacing (initial + exit): field log
        // 1.4.9.18 showed the withheld/reprime onset at pops=25
        // withheldPops=25 vs pops=7 withheldPops=0 for dry-fallback /
        // drain re-enable, and exit always pops=7. The quantum was only
        // a release threshold, not a size: emission was
        // min(request, allowance), so when the sink queue had drained
        // during withhold and calls burst, allowance bound every pop
        // and the fade left as irregular ~20-40 ms fragments separated
        // by withheld zeros, with only 120 ms of queue cover -- any
        // scheduling hiccup underran (probabilistic stutter). The
        // smooth paths never bound allowance: queue full, realtime
        // ~85 ms host buffers emitted whole. Fix: same allowance
        // (240 ms prefill, matching priming dry, + realtime accrual)
        // and same whole-20 ms-quantum emission on every path, so a
        // drained queue is rebuilt 240 ms deep and then fed uniform
        // quanta; on a full queue allowance never binds and host
        // buffers still pass whole (multiple quanta per pop).
        const val CROSSFADE_PACING_PREFILL_MS = 320L
        const val CROSSFADE_PACING_QUANTUM_MS = 20L
        // 1.4.9.13 reset coalescing: track change fired 8 resets in
        // ~0.8 s, each flushing rings/pending state and restarting
        // priming, followed by sink underruns every ~200 ms. Resets
        // with no input since the previous reset are the same clean
        // state and merge into it.
        const val RESET_MERGE_WINDOW_MS = 800L

        /** Pure: redundant reset with no new input since the last one. */
        internal fun shouldMergeReset(
            lastResetMs: Long,
            nowMs: Long,
            inWriteFrames: Long,
            vocalWriteFrames: Long,
            sameActive: Boolean
        ): Boolean = sameActive && lastResetMs > 0L &&
            nowMs - lastResetMs in 0L..RESET_MERGE_WINDOW_MS &&
            inWriteFrames == 0L && vocalWriteFrames == 0L

        /** Pure: crossfade frames accrued (prefill + realtime). */
        internal fun crossfadePacingAllowanceFrames(
            elapsedMs: Long,
            emittedFrames: Long,
            sampleRate: Int
        ): Long {
            val rate = sampleRate.coerceAtLeast(1).toLong()
            return rate * CROSSFADE_PACING_PREFILL_MS / 1000L +
                elapsedMs.coerceAtLeast(0L) * rate / 1000L - emittedFrames
        }

        /**
         * Pure: frames one pop may emit during a paced crossfade
         * (initial or exit; same path both ways). Emission is a whole
         * number of 20 ms quanta bounded by request/remaining/
         * allowance, so burst calls cannot fragment the fade into
         * allowance-sized pieces. 0 = withhold until one whole quantum
         * has accrued; the tail is released whole once allowance
         * covers the remaining crossfade. Emission is capped at the
         * remaining crossfade so the pop after the fade is unpaced.
         */
        internal fun pacedCrossfadeFrames(
            requestedFrames: Int,
            remainingCrossfadeFrames: Long,
            allowanceFrames: Long,
            sampleRate: Int,
            mergeTailBeyondCrossfade: Boolean = false
        ): Int {
            if (requestedFrames <= 0) return 0
            if (remainingCrossfadeFrames <= 0L) return requestedFrames
            val limit = minOf(
                requestedFrames.toLong(), remainingCrossfadeFrames, allowanceFrames
            )
            if (limit <= 0L) return 0
            if (allowanceFrames >= remainingCrossfadeFrames) {
                // 1.5.1.21 exit tail: releasing the final fragment alone
                // (field log: 1053 of a 3765-frame request, three exits)
                // starves the sink for one short buffer -- the exit
                // "zi". Merge the contiguous dry drain into the same
                // pop so the host request is filled whole; the caller
                // emits dry past the crossfade end and accounts the
                // merged frames against drain pacing.
                if (mergeTailBeyondCrossfade) return requestedFrames
                return minOf(requestedFrames.toLong(), remainingCrossfadeFrames).toInt()
            }
            val quantum = minOf(
                requestedFrames.toLong(),
                sampleRate.coerceAtLeast(1).toLong() * CROSSFADE_PACING_QUANTUM_MS / 1000L
            ).coerceAtLeast(1L)
            if (limit < quantum) return 0
            return (limit / quantum * quantum).toInt()
        }

        /** Whole-chunk dry emit size at [sampleRate]. Pure for unit tests. */
        internal fun dryEmitQuantumFrames(sampleRate: Int): Long =
            (sampleRate.coerceAtLeast(1).toLong() * DRY_EMIT_QUANTUM_MS / 1000L)
                .coerceAtLeast(1L)

        /**
         * Dry frames accrued [elapsedMs] after priming dry started:
         * upfront prefill plus realtime pace, minus already emitted.
         * Pure for unit tests.
         */
        internal fun primingDryAllowanceFrames(
            elapsedMs: Long,
            emittedFrames: Long,
            sampleRate: Int
        ): Long {
            val rate = sampleRate.coerceAtLeast(1).toLong()
            return rate * PRIMING_DRY_PREFILL_MS / 1000L +
                elapsedMs.coerceAtLeast(0L) * rate / 1000L - emittedFrames
        }

        /** Pure: drain-exit pacing seed; leaves 160ms initial allowance. */
        internal fun exitDrainSeedEmittedFrames(sampleRate: Int): Long {
            val rate = sampleRate.coerceAtLeast(1).toLong()
            return rate * (PRIMING_DRY_PREFILL_MS - 160L) / 1000L
        }

        /**
         * Frames to emit for one paced dry pop (priming dry and
         * drain-exit dry; same whole-20 ms-quantum rule as the
         * crossfades). Returns 0 (withhold) while the accrued
         * [allowanceFrames] is below one whole quantum, so the sink
         * never receives allowance-sized fragments; the exception is
         * input-bound realtime priming (allowance covers everything
         * that has arrived, e.g. seek/reset with an empty sink queue),
         * where what has arrived is passed through instead of
         * stalling. Pure.
         */
        internal fun dryEmitFrames(
            requestedFrames: Int,
            availableFrames: Long,
            allowanceFrames: Long,
            sampleRate: Int
        ): Int {
            if (requestedFrames <= 0 || availableFrames <= 0L) return 0
            val limit = minOf(
                requestedFrames.toLong(), availableFrames, allowanceFrames
            )
            if (limit <= 0L) return 0
            if (allowanceFrames >= availableFrames) {
                return minOf(requestedFrames.toLong(), availableFrames).toInt()
            }
            val quantum = minOf(requestedFrames.toLong(), dryEmitQuantumFrames(sampleRate))
            if (limit < quantum) return 0
            return (limit / quantum * quantum).toInt()
        }

        /**
         * Output frames to request from the engine for one sink call.
         * While priming or drain-exiting, request at least one whole
         * pacing quantum (the engine's pacing/cushion still bounds
         * what is emitted, in whole quanta). Steady separated
         * playback keeps the exact input cadence. Pure.
         */
        internal fun outputRequestFrames(
            requestedFrames: Int,
            primingOrExiting: Boolean,
            sampleRate: Int
        ): Int = if (primingOrExiting) {
            maxOf(requestedFrames, dryEmitQuantumFrames(sampleRate).toInt())
        } else {
            requestedFrames
        }

        /**
         * Whether to keep withholding priming output at [ageMs] after
         * activate, given [inWriteFrames] accumulated toward the
         * [needFrames] first chunk. Pure for unit tests.
         */
        internal fun shouldWithholdPrimingOutput(
            ageMs: Long,
            inWriteFrames: Long,
            needFrames: Long,
            sampleRate: Int
        ): Boolean {
            if (ageMs >= PRIMING_WITHHOLD_MAX_MS) return false
            if (ageMs < PRIMING_WITHHOLD_GRACE_MS) return true
            if (inWriteFrames >= needFrames) {
                // Worker inferring with ample cushion: withhold only
                // while priming can still beat the queue cover; past
                // the release point, paced dry refills the queue
                // (1.5.1.19, see PRIMING_WITHHOLD_INFER_RELEASE_MS).
                return ageMs < PRIMING_WITHHOLD_INFER_RELEASE_MS
            }
            if (ageMs <= 0L) return true
            val ratePerMs = inWriteFrames.toDouble() / ageMs.toDouble()
            val realtimePerMs = sampleRate.coerceAtLeast(1).toDouble() / 1000.0
            if (ratePerMs <= realtimePerMs * 1.5) return false // not bursting
            // 1.4.9.14 field log: decoder bursting at ~19x realtime
            // (105289 frames in 122ms) was projected at 642ms, just past
            // the 560ms limit, so priming fell back to dry passthrough.
            // Dry output backpressures the decoder to realtime, turning a
            // ~550ms prime into ~2s with an original-vocal flash. A strong
            // burst is proof priming will finish; keep withholding until
            // the absolute cap instead of trusting the projection.
            // 1.5.1.10 field log: medium burst ~3.75x realtime
            // (28145 frames in 170ms) fell in the grey zone, fell back
            // to dry at 170ms, dry pacing then throttled the decoder to
            // realtime and priming took 5.16s, ending in one sink
            // underrun + reprime. A >=2.5x burst is still proof the
            // decoder is bursting; keep withholding to the absolute
            // cap (queue cover) instead of strangling it early.
            if (ratePerMs > realtimePerMs * 2.5) return true
            val projectedMs = ageMs +
                ((needFrames - inWriteFrames).toDouble() / ratePerMs).toLong() +
                PRIMING_INFER_ESTIMATE_MS
            return projectedMs <= PRIMING_WITHHOLD_PROJECTED_LIMIT_MS
        }
        const val PRIMING_WATCHDOG_MS = 1000L
        const val PRIMING_WATCHDOG_POP_GAP_MS = 250L

        /** Pure: EOS during priming must drain, never withhold. Short
         * remaining input (< chunk+cushion) cannot rebuild cushion. */
        internal fun primingEosShouldDrainDry(
            endOfStream: Boolean,
            inWriteFrames: Long,
            needFrames: Long,
            targetCushionFrames: Long
        ): Boolean = endOfStream && inWriteFrames < needFrames + targetCushionFrames

        // 1.5.1.20: EOS during priming with a short tail that the host
        // never pulls (field log 2026-12-23 17:54:42: EOS at priming
        // age 20ms, inWrite=51460, then no pops/underruns/self-heal
        // for 19s -- the underrun self-heal only runs on primed pops,
        // and this engine never primed). If EOS + still buffering +
        // tail shorter than one chunk and nobody pulled for this long,
        // finalize EOS so the host advances instead of silence.
        const val PRIMING_EOS_STUCK_MS = 2500L

        /** Pure: priming-EOS stuck finalize decision. */
        internal fun primingEosStuckFinalize(
            endOfStream: Boolean,
            bufferingInitialChunk: Boolean,
            inWriteFrames: Long,
            vocalReadFrames: Long,
            needFrames: Long,
            msSinceEosOrLastPop: Long,
        ): Boolean = endOfStream && bufferingInitialChunk &&
            vocalReadFrames < inWriteFrames && inWriteFrames < needFrames &&
            msSinceEosOrLastPop >= PRIMING_EOS_STUCK_MS

        /** Pure: priming watchdog force-drain decision. */
        internal fun primingWatchdogExpired(
            primingAgeMs: Long,
            msSinceLastPop: Long,
            pendingFrames: Long
        ): Boolean = primingAgeMs >= PRIMING_WATCHDOG_MS &&
            msSinceLastPop >= PRIMING_WATCHDOG_POP_GAP_MS && pendingFrames > 0L

        // 1.5.1.19 underrun self-heal. Field log 2026-12-23 17:33:57
        // (.18, mic tapped at the transition tail): primed with a
        // stale vocalWrite=261120 against inWrite=8192=vocalRead, then
        // popped=0 underruns for 17 s until the user turned separation
        // off. Emission is clamped to inWrite, so vocalRead could
        // never reach the stale vocalWrite, isEnded stayed false, and
        // the proxy kept refusing the next stream's input. A primed
        // engine whose host keeps pulling, with zero output and zero
        // input progress for a full second, is stuck by construction
        // and must heal instead of underrunning forever.
        const val UNDERRUN_SELF_HEAL_MS = 1000L
        const val UNDERRUN_SELF_HEAL_MIN_POPS = 5
        // Pops arriving sparser than this mean pause/host stall, not a
        // continuous underrun: the stuck window restarts.
        const val UNDERRUN_SELF_HEAL_MAX_POP_GAP_MS = 600L

        enum class UnderrunSelfHealAction { NONE, FINALIZE_EOS, RESET_REPRIME }

        /**
         * Pure: decide the self-heal for a primed zero-output pop.
         * [stuckMs]/[zeroPops] describe the current continuous
         * zero-pop window with unchanged input; [popGapMs] is the gap
         * since the previous zero pop. Legitimate states never heal:
         * inactive/buffering/exiting/repriming, an EOS tail still
         * draining (vocalRead < inWrite), and an already-ended EOS
         * (host is advancing; zero pops are normal there).
         */
        internal fun underrunSelfHealAction(
            active: Boolean,
            bufferingInitialChunk: Boolean,
            modeActive: Boolean,
            endOfStream: Boolean,
            inWriteFrames: Long,
            vocalWriteFrames: Long,
            vocalReadFrames: Long,
            inProcessedFrames: Long,
            stuckMs: Long,
            zeroPops: Int,
            popGapMs: Long,
        ): UnderrunSelfHealAction {
            if (!active || bufferingInitialChunk || !modeActive) {
                return UnderrunSelfHealAction.NONE
            }
            if (stuckMs < UNDERRUN_SELF_HEAL_MS ||
                zeroPops < UNDERRUN_SELF_HEAL_MIN_POPS ||
                popGapMs > UNDERRUN_SELF_HEAL_MAX_POP_GAP_MS
            ) {
                return UnderrunSelfHealAction.NONE
            }
            if (endOfStream) {
                val tailDraining = vocalReadFrames < inWriteFrames
                val alreadyEnded = inProcessedFrames >= inWriteFrames &&
                    vocalReadFrames >= inWriteFrames &&
                    vocalReadFrames >= vocalWriteFrames
                if (tailDraining || alreadyEnded) return UnderrunSelfHealAction.NONE
                // EOS committed but isEnded can never become true
                // (stale vocalWrite beyond inWrite, or processed
                // stuck): finalize so the host advances and the next
                // stream's input is accepted again.
                return UnderrunSelfHealAction.FINALIZE_EOS
            }
            // No EOS and no input progress while the host keeps
            // pulling: reset into priming (withhold + burst, dry
            // fallback bounded) instead of silence.
            return UnderrunSelfHealAction.RESET_REPRIME
        }

        // 1.4.9.8 reprime-after-cancelled-exit: drain-exit stops accepting
        // input while the dry ring drains, so cushion (inWrite - vocalRead)
        // shrinks in realtime and vocalRead overtakes vocalWrite. Resuming
        // separated playback with cushion below one STFT hop is unstable:
        // the worker can only start the next chunk once cushion - vocalLead
        // >= hop, so vocalLead must go negative (dry raw-fallback) before
        // every chunk -- accompaniment/original alternate every hop period
        // (field log 2026-12-20: sink underrun every ~4-5 s after repeated
        // toggles). Reprime withholds output (sink queue covers, decoder
        // bursts like priming) until cushion and vocal lead are stable.
        const val REPRIME_MAX_MS = 2000L
        // 1.4.9.9 track-transition fade-in after reset (seek/flush/new
        // stream): the sink queue may still hold the previous track's
        // separated tail, so the first new-stream frames ramp in over
        // 30 ms instead of stepping (click/harsh edge). Activate does
        // not arm it: the queued dry audio is continuous there.
        const val TRANSITION_FADE_MS = 30L
        const val REPRIME_COOLDOWN_MS = 5000L

        /** Cushion below which separated playback cannot stay separated. */
        internal fun stableCushionFrames(
            isTimeDomain: Boolean,
            isVr3Band: Boolean,
            targetCushionFrames: Long
        ): Long = if (!isTimeDomain && !isVr3Band) {
            // hop + 1 s inference margin == CHUNK_SAMPLES for STFT.
            CHUNK_SAMPLES.toLong()
        } else {
            targetCushionFrames
        }

        /** Pure for unit tests: must a cancelled exit rebuild cushion first? */
        internal fun shouldReprimeOnCancel(
            cushionFrames: Long,
            vocalLeadFrames: Long,
            stableCushionFrames: Long
        ): Boolean = cushionFrames < stableCushionFrames ||
            vocalLeadFrames < stableCushionFrames / 4L

        /** Pure for unit tests: cushion rebuilt enough to resume separated. */
        internal fun reprimeResumeReady(
            cushionFrames: Long,
            vocalLeadFrames: Long,
            stableCushionFrames: Long
        ): Boolean = cushionFrames >= stableCushionFrames &&
            vocalLeadFrames >= stableCushionFrames / 2L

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
    // 1.5.1.19 underrun self-heal window (see companion): continuous
    // primed zero-output pops with unchanged input. Cleared by any
    // input progress, successful pop, EOS, reset/activate/deactivate.
    private var underrunStuckSinceMs: Long = 0L
    private var underrunStuckPops: Int = 0
    private var underrunStuckInputFrames: Long = -1L
    private var underrunLastZeroPopMs: Long = 0L

    /** Caller must hold [lock]. */
    private fun clearUnderrunStuckLocked() {
        underrunStuckSinceMs = 0L
        underrunStuckPops = 0
        underrunStuckInputFrames = -1L
        underrunLastZeroPopMs = 0L
    }
    // Initial original -> blended crossfade (frames), armed on activate/reset-active
    // so separation onset does not step abruptly from the dry mix to the stems.
    private var initialCrossfadeTotalFrames: Long = 0L
    private var initialCrossfadeRemainingFrames: Long = 0L
    private var initialCrossfadeStartMs: Long = 0L
    private var initialCrossfadeEmittedFrames: Long = 0L
    private var initialCrossfadePops: Long = 0L
    private var initialCrossfadeWithheldPops: Long = 0L
    @Volatile private var pacingWithheldOutput: Boolean = false
    private var lastResetMs: Long = 0L
    private var lastResetActive: Boolean = false
    @Volatile var mergedResetCount: Long = 0L
        private set
    // 1.4.9.4 dry-during-priming: emit original from inRing at realtime pace
    // while the first chunk infers, then crossfade at the aligned frame index.
    private var primingDryStartMs: Long = 0L
    private var primingDryEmittedFrames: Long = 0L
    private var primingActivateMs: Long = 0L
    // 1.4.9.7: armed by activate() (passthrough -> separation, sink
    // queue full of dry audio). 1.4.9.19: also armed by reset() while
    // active, with the withhold clock starting at the first input
    // frame of the new stream (see pushInput): the 1.4.9.18 field log
    // showed reset priming falling back to dry for 537 ms of original
    // vocal and taking 1173 ms to prime, because dry output
    // backpressured the decoder and the age clock had started at the
    // reset, ~800 ms before any input arrived, so the withhold cap
    // was already expired. Withholding is still bounded by
    // PRIMING_WITHHOLD_MAX_MS from first input, then dry fallback.
    @Volatile private var primingWithholdOutput: Boolean = false
    private var primingWithholdLogged: Boolean = false
    @Volatile private var lastPopMs: Long = 0L
    @Volatile private var primingPopCount: Long = 0L
    private var primingEosLogged: Boolean = false
    @Volatile private var endOfStreamMs: Long = 0L
    val isWithholdingPrimingOutput: Boolean get() = primingWithholdOutput
    /** Output intentionally withheld (priming or reprime): not an underrun. */
    val isWithholdingOutput: Boolean
        get() = primingWithholdOutput || isRepriming || pacingWithheldOutput
    val primingAgeMs: Long
        get() = if (primingActivateMs == 0L) 0L else clockMs.asLong - primingActivateMs
    /** Priming stuck >1s with pending audio and no recent pop: host
     * stopped pulling (曲末 burst swallowed tail); force a drain. */
    fun shouldForcePrimingDrain(): Boolean {
        if (!active || !isBufferingInitialChunk) return false
        val pending = maxOf(inWriteFrames - vocalReadFrames, vocalWriteFrames - vocalReadFrames)
        val gap = if (lastPopMs == 0L) Long.MAX_VALUE else clockMs.asLong - lastPopMs
        return primingWatchdogExpired(primingAgeMs, gap, pending)
    }
    private var initialCrossfadeEndLogged: Boolean = true
    // Single source of truth for the toggle lifecycle (1.4.9.8): exactly
    // one mode at a time, so exit/reprime/priming flags can never disagree.
    // EXITING = 1.4.9.4 drain-exit (crossfade blended -> dry, emit dry ring
    // until vocalRead catches inWrite, passthrough resumes aligned).
    // REPRIMING = exit cancelled with too little cushion: output withheld
    // while burst decode + worker rebuild a stable cushion (see companion).
    enum class Mode { INACTIVE, ACTIVE, EXITING, REPRIMING }

    @Volatile var mode: Mode = Mode.INACTIVE
        private set
    val exiting: Boolean get() = mode == Mode.EXITING
    val isRepriming: Boolean get() = mode == Mode.REPRIMING
    private var reprimeStartMs: Long = 0L
    private var lastReprimeEndMs: Long = -REPRIME_COOLDOWN_MS

    private fun stableCushionFrames(): Long =
        stableCushionFrames(isTimeDomain, isVr3Band, targetCushionFrames)
    private var exitCrossfadeTotalFrames: Long = 0L
    private var exitCrossfadeRemainingFrames: Long = 0L
    private var exitCrossfadeStartMs: Long = 0L
    private var exitCrossfadeEmittedFrames: Long = 0L
    private var exitCrossfadePops: Long = 0L
    private var exitCrossfadeWithheldPops: Long = 0L
    private var transitionFadeTotalFrames: Long = 0L
    private var transitionFadeRemainingFrames: Long = 0L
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
            field = value
            effectiveQualityMode = initialEffectiveQualityMode()
            if (active) {
                reset()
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

    private fun initialEffectiveQualityMode(): SingConfig.QualityMode {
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
    /** Dry/separated frames still held in the ring (1.5.1.20 drain). */
    val pendingFrames: Long get() = if (active) maxOf(0L, inWriteFrames - vocalReadFrames) else 0L
    val cushionFrames: Long get() = if (active) maxOf(0L, inWriteFrames - vocalReadFrames) else 0L
    val totalInputFrames: Long get() = inWriteFrames

    private fun hopFor(mode: SingConfig.QualityMode): Int = when (mode) {
        SingConfig.QualityMode.STANDARD -> HOP_SAMPLES
        SingConfig.QualityMode.HIGH -> HIGH_HOP_SAMPLES
        SingConfig.QualityMode.ULTRA -> ULTRA_HOP_SAMPLES
    }

    val targetCushionFrames: Long
        get() = when {
            isTimeDomain -> 88200L
            isVr3Band -> dspBridge.vrChunkSamples.toLong() + 2L * VrChunking.hopSamples(dspBridge.vrWindowFrames)
            else -> CHUNK_SAMPLES.toLong() + hopFor(effectiveQualityMode).toLong()
        }

    /** Input frames that must accumulate before the first separated frame can exist. */
    private fun firstChunkNeedFrames(): Long = when {
        isTimeDomain -> VINET_LOOKAHEAD.toLong() +
            currentBackend.modelSpec.blockSize.coerceAtLeast(1).toLong() * 2L
        isVr3Band -> dspBridge.vrChunkSamples.toLong().coerceAtLeast(1L)
        else -> CHUNK_SAMPLES.toLong()
    }

    val needsBurst: Boolean
        get() = active && mode != Mode.EXITING && !endOfStreamSignaled &&
            cushionFrames < targetCushionFrames
    val isExitDrained: Boolean get() = mode == Mode.EXITING && vocalReadFrames >= inWriteFrames

    private fun <T> withPipelineState(action: () -> T): T =
        processingLock.withLock { lock.withLock(action) }

    /** Caller must hold [lock]. Rings are only written under [lock]. */
    private fun flushRingsLocked() {
        Arrays.fill(inRing, 0.0f)
        Arrays.fill(vocalRing, 0.0f)
        Arrays.fill(centerRing, 0.0f)
        stftAccumRing?.let { Arrays.fill(it, 0.0f) }
        stftWeightRing?.let { Arrays.fill(it, 0.0f) }
        centerAccumRing?.let { Arrays.fill(it, 0.0f) }
        centerWeightRing?.let { Arrays.fill(it, 0.0f) }
        stftAccumEndFrame = 0L
        centerAccumEndFrame = 0L
    }

    /**
     * Worker-owned chunk/tensor buffers. Only safe under processingLock
     * (worker idle or between iterations): reset() runs on the audio
     * thread and must not memset buffers an in-flight inference reads,
     * so the pending-reset path flushes these on the worker instead.
     * Rings are excluded there: new-stream input may already be queued.
     */
    private fun flushWorkerBuffersLocked() {
        Arrays.fill(chunkInPcm, 0.0f)
        Arrays.fill(chunkStftTensor, 0.0f)
        Arrays.fill(chunkVocalTensor, 0.0f)
        Arrays.fill(chunkVocalPcm, 0.0f)
        Arrays.fill(chunkCenterPcm, 0.0f)
        Arrays.fill(chunkRawVocalPcm, 0.0f)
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
        lastSlowGeneration = Long.MIN_VALUE
        lastSlowHop = 0
    }

    private fun flushBuffersLocked() {
        flushRingsLocked()
        flushWorkerBuffersLocked()
    }

    /** Caller must hold [lock]. Arms the 30 ms new-stream fade-in. */
    private fun armTransitionFadeLocked() {
        val frames = (modelSampleRate.toLong() * TRANSITION_FADE_MS / 1000L)
            .coerceAtLeast(1L)
        transitionFadeTotalFrames = frames
        transitionFadeRemainingFrames = frames
    }

    private fun clearTransitionFadeLocked() {
        transitionFadeTotalFrames = 0L
        transitionFadeRemainingFrames = 0L
    }

    /** Gain for the [index]-th frame of the next emitted buffer. */
    private fun transitionFadeGainAt(index: Int): Float {
        if (transitionFadeRemainingFrames <= 0L || transitionFadeTotalFrames <= 0L) return 1.0f
        val done = transitionFadeTotalFrames - transitionFadeRemainingFrames
        if (index.toLong() >= transitionFadeRemainingFrames) return 1.0f
        val progress = (done + index + 1).toFloat() / transitionFadeTotalFrames.toFloat()
        return SingStemMixer.smootherstep(progress)
    }

    private fun consumeTransitionFade(frames: Int) {
        if (transitionFadeRemainingFrames > 0L && frames > 0) {
            transitionFadeRemainingFrames =
                maxOf(0L, transitionFadeRemainingFrames - frames.toLong())
            if (transitionFadeRemainingFrames == 0L) transitionFadeTotalFrames = 0L
        }
    }

    /** Caller must hold [lock]. Arms the ~150 ms dry -> blended onset crossfade. */
    private fun armInitialCrossfadeLocked() {
        val frames = (modelSampleRate.toLong() * SingStemMixer.INITIAL_CROSSFADE_MS / 1000L)
            .coerceAtLeast(1L)
        initialCrossfadeTotalFrames = frames
        initialCrossfadeRemainingFrames = frames
        initialCrossfadeStartMs = 0L
        initialCrossfadeEmittedFrames = 0L
        initialCrossfadePops = 0L
        initialCrossfadeWithheldPops = 0L
        initialCrossfadeEndLogged = false
    }

    fun beginExit() {
        lock.withLock {
            if (!active || mode == Mode.EXITING) return@withLock
            val wasRepriming = mode == Mode.REPRIMING
            mode = Mode.EXITING
            clearUnderrunStuckLocked()
            isBufferingInitialChunk = false
            primingDryStartMs = 0L
            primingDryEmittedFrames = 0L
            primingWithholdOutput = false
            clearTransitionFadeLocked()
            clearInitialCrossfadeLocked()
            val frames = (modelSampleRate.toLong() * SingStemMixer.EXIT_CROSSFADE_MS / 1000L).coerceAtLeast(1L)
            exitCrossfadeTotalFrames = frames
            exitCrossfadeStartMs = 0L
            exitCrossfadeEmittedFrames = 0L
            exitCrossfadePops = 0L
            exitCrossfadeWithheldPops = 0L
            // From REPRIMING the emitted stream is still dry (sink queue);
            // crossfading blended -> dry would blip accompaniment in.
            exitCrossfadeRemainingFrames =
                if (wasRepriming || vocalWriteFrames == 0L || vocalReadFrames >= vocalWriteFrames) 0L else frames
            logInfo("Sing engine exit crossfade start cushionFrames=${inWriteFrames - vocalReadFrames} t=${System.currentTimeMillis()}")
            workCond.signalAll(); pacingCond.signalAll()
        }
    }

    fun cancelExit() {
        lock.withLock {
            if (mode != Mode.EXITING) return@withLock
            clearUnderrunStuckLocked()
            clearExitCrossfadeLocked()
            primingDryStartMs = 0L
            primingDryEmittedFrames = 0L
            primingWithholdOutput = false
            starveSinceMs = 0L
            inRawFallback = false
            // Emitted stream is dry after the exit crossfade: fade back in.
            armInitialCrossfadeLocked()
            val cushion = inWriteFrames - vocalReadFrames
            val vocalLead = vocalWriteFrames - vocalReadFrames
            val stable = stableCushionFrames()
            if (!endOfStreamSignaled &&
                shouldReprimeOnCancel(cushion, vocalLead, stable)
            ) {
                // Drain consumed the cushion: resuming now would alternate
                // accompaniment/original every hop (see companion). Withhold
                // output and burst-rebuild instead; indices are preserved,
                // so playback continues aligned with no seek.
                mode = Mode.REPRIMING
                reprimeStartMs = clockMs.asLong
                logInfo("Sing engine exit cancelled -> reprime cushionFrames=$cushion vocalLeadFrames=$vocalLead stableFrames=$stable t=${System.currentTimeMillis()}")
            } else {
                mode = Mode.ACTIVE
                logInfo("Sing engine exit cancelled (re-enabled during drain) cushionFrames=$cushion vocalLeadFrames=$vocalLead t=${System.currentTimeMillis()}")
            }
            workCond.signalAll(); pacingCond.signalAll()
        }
    }

    private fun clearExitCrossfadeLocked() {
        exitCrossfadeTotalFrames = 0L
        exitCrossfadeRemainingFrames = 0L
        exitCrossfadeStartMs = 0L
        exitCrossfadeEmittedFrames = 0L
        exitCrossfadePops = 0L
        exitCrossfadeWithheldPops = 0L
    }

    private fun clearInitialCrossfadeLocked() {
        initialCrossfadeTotalFrames = 0L
        initialCrossfadeRemainingFrames = 0L
        initialCrossfadeStartMs = 0L
        initialCrossfadeEmittedFrames = 0L
        pacingWithheldOutput = false
        initialCrossfadeEndLogged = true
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
            primingDryStartMs = 0L
            primingDryEmittedFrames = 0L
            primingActivateMs = clockMs.asLong
            primingWithholdOutput = false
            primingWithholdLogged = false
                primingEosLogged = false
                endOfStreamMs = 0L
            mode = if (active) Mode.ACTIVE else Mode.INACTIVE
            clearExitCrossfadeLocked()
            if (active) armTransitionFadeLocked() else clearTransitionFadeLocked()
            lastPrimingClockSyncMs = 0L
            starveSinceMs = 0L
            inRawFallback = false
            if (active) armInitialCrossfadeLocked() else clearInitialCrossfadeLocked()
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
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = true
                primingFirstVocalAtMs = 0L
                primingDryStartMs = 0L
                primingDryEmittedFrames = 0L
                mode = Mode.ACTIVE
                clearExitCrossfadeLocked()
                lastPrimingClockSyncMs = 0L
                starveSinceMs = 0L
                inRawFallback = false
                armInitialCrossfadeLocked()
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
                flushRingsLocked()
                clearTransitionFadeLocked()
                pendingPipelineReset = true
                primingWithholdOutput = true
                primingWithholdLogged = false
                primingEosLogged = false
                endOfStreamMs = 0L
                workCond.signalAll()
                pacingCond.signalAll()
                primingActivateMs = clockMs.asLong
                logInfo("Sing engine activate: priming start withholdOutput=on(queueCoverBurst) initialCrossfade=${SingStemMixer.INITIAL_CROSSFADE_MS}ms t=${System.currentTimeMillis()}")
            }
        }
    }

    fun deactivate() {
        lock.withLock {
            if (active) {
                active = false
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = false
                primingFirstVocalAtMs = 0L
                primingDryStartMs = 0L
                primingDryEmittedFrames = 0L
                primingActivateMs = 0L
                primingWithholdOutput = false
                primingWithholdLogged = false
                primingEosLogged = false
                endOfStreamMs = 0L
                mode = Mode.INACTIVE
                clearExitCrossfadeLocked()
                lastPrimingClockSyncMs = 0L
                starveSinceMs = 0L
                inRawFallback = false
                clearTransitionFadeLocked()
                clearInitialCrossfadeLocked()
                lastEmittedL = 0.0f
                lastEmittedR = 0.0f
                endOfStreamSignaled = false
                vocalPurityDsp.reset()
                workCond.signalAll()
                pacingCond.signalAll()
                logInfo("Sing engine deactivate: passthrough restored (cushionFrames=${inWriteFrames - vocalReadFrames})")
            }
        }
        SingClockSync.reset()
    }

    fun pushInput(samples: FloatArray, frameCount: Int) = lock.withLock {
        if (!active || !running) return@withLock
        // Input progress breaks any underrun-stuck window (1.5.1.19).
        if (frameCount > 0) clearUnderrunStuckLocked()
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
        // 1.4.9.19: reset-priming withhold clock starts when the new
        // stream's first input actually arrives, not at the reset
        // (field log: ~800 ms of track-change gap had already expired
        // the withhold cap before the first frame, forcing the dry
        // fallback that backpressured priming to 1173 ms).
        if (frameCount > 0 && isBufferingInitialChunk && primingWithholdOutput &&
            primingActivateMs == 0L
        ) {
            primingActivateMs = clockMs.asLong
            logInfo("Sing priming withhold clock start on first input inWrite=$inWriteFrames t=${System.currentTimeMillis()}")
        }
        workCond.signal()
    }

    fun canAcceptInput(frameCount: Int): Boolean {
        if (mode == Mode.EXITING) return false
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
            val wasPriming = isBufferingInitialChunk || primingWithholdOutput || mode == Mode.REPRIMING
            endOfStreamSignaled = true
            if (endOfStreamMs == 0L) endOfStreamMs = clockMs.asLong
            if (wasPriming) {
                // 1.5.1.17: EOS during priming (seek to tail + enable):
                // burst swallowed the remaining audio into the ring and
                // withhold kept it there -- silence, EOS never drained,
                // host never advanced. Release withhold immediately and
                // drain (dry if cushion cannot rebuild, see popAndBlend).
                primingWithholdOutput = false
                if (mode == Mode.REPRIMING) mode = Mode.ACTIVE
                if (!primingEosLogged) {
                    primingEosLogged = true
                    logInfo("Sing EOS during priming: release withhold drain inWrite=$inWriteFrames vocalWrite=$vocalWriteFrames vocalRead=$vocalReadFrames processed=$inProcessedFrames primingAgeMs=$primingAgeMs pops=$primingPopCount shortRemaining=${primingEosShouldDrainDry(true, inWriteFrames, firstChunkNeedFrames(), targetCushionFrames)} t=${System.currentTimeMillis()}")
                }
            }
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
        if (active && endOfStreamSignaled && isBufferingInitialChunk) {
            // 1.5.1.20: short EOS tail during priming that the host
            // stopped pulling: nobody will drain it and the primed
            // underrun self-heal never runs. Finalize after the stuck
            // window so the next stream is accepted (see companion).
            val sinceMs = maxOf(endOfStreamMs, lastPopMs)
            val stuckMs = if (sinceMs == 0L) 0L else clockMs.asLong - sinceMs
            if (primingEosStuckFinalize(
                    endOfStream = true,
                    bufferingInitialChunk = true,
                    inWriteFrames = inWriteFrames,
                    vocalReadFrames = vocalReadFrames,
                    needFrames = firstChunkNeedFrames(),
                    msSinceEosOrLastPop = stuckMs,
                )
            ) {
                logInfo("Sing priming EOS stuck self-heal: finalize EOS stuckMs=$stuckMs inWrite=$inWriteFrames vocalWrite=$vocalWriteFrames vocalRead=$vocalReadFrames processed=$inProcessedFrames t=${System.currentTimeMillis()}")
                if (vocalWriteFrames > inWriteFrames) vocalWriteFrames = inWriteFrames
                if (centerEndFrame > inWriteFrames) centerEndFrame = inWriteFrames
                if (inProcessedFrames < inWriteFrames) inProcessedFrames = inWriteFrames
                vocalReadFrames = inWriteFrames
                isBufferingInitialChunk = false
                primingWithholdOutput = false
                workCond.signalAll()
                pacingCond.signalAll()
            }
        }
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
            lastPopMs = clockMs.asLong
            if (isBufferingInitialChunk) primingPopCount++
            if (mode == Mode.REPRIMING) {
                val now = clockMs.asLong
                val cushion = inWriteFrames - vocalReadFrames
                val vocalLead = vocalWriteFrames - vocalReadFrames
                val ageMs = now - reprimeStartMs
                // 1.5.1.17: timeout resume with no vocal lead drops
                // straight into raw dry fallback and lead never
                // rebuilds (read pointer keeps pace with input).
                // Stay repriming until some lead exists.
                if (!endOfStreamSignaled &&
                    !reprimeResumeReady(cushion, vocalLead, stableCushionFrames()) &&
                    (ageMs < REPRIME_MAX_MS || vocalLead <= 0L)
                ) {
                    // Withhold: sink queue keeps playing dry, decoder bursts.
                    return@withLock 0
                }
                mode = Mode.ACTIVE
                lastReprimeEndMs = now
                starveSinceMs = 0L
                inRawFallback = false
                logInfo("Sing reprime resume cushionFrames=$cushion vocalLeadFrames=$vocalLead ageMs=$ageMs timeout=${ageMs >= REPRIME_MAX_MS && !endOfStreamSignaled} t=${System.currentTimeMillis()}")
            }
            // Caller must hold lock. Dry original from inRing at vocalRead.
            fun emitDry(maxFrames: Int, paced: Boolean): Int {
                val available = maxOf(0L, inWriteFrames - vocalReadFrames)
                if (available <= 0L || maxFrames <= 0) return 0
                var limit = minOf(maxFrames.toLong(), available)
                if (paced) {
                    val now = clockMs.asLong
                    if (primingDryStartMs == 0L) {
                        primingDryStartMs = now
                        if (isBufferingInitialChunk) logInfo("Sing priming dry passthrough first frame t=$now activateAgeMs=${now - primingActivateMs} prefillMs=$PRIMING_DRY_PREFILL_MS quantumMs=$DRY_EMIT_QUANTUM_MS")
                    }
                    // Prefill the sink queue, then realtime pace in whole
                    // chunks so burst-decoded future audio is not played
                    // back fast and never reaches the sink as fragments.
                    val allowance = primingDryAllowanceFrames(
                        now - primingDryStartMs, primingDryEmittedFrames, modelSampleRate
                    )
                    limit = dryEmitFrames(maxFrames, available, allowance, modelSampleRate)
                        .toLong()
                    if (limit <= 0L) {
                        // Intentional pacing hold, not a sink underrun.
                        pacingWithheldOutput = true
                        return 0
                    }
                    pacingWithheldOutput = false
                }
                val n = limit.toInt()
            var rp = vocalReadFrames
                for (i in 0 until n) {
                    val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                    val fade = transitionFadeGainAt(i)
                    outSamples[i * 2] = inRing[idx] * fade
                    outSamples[i * 2 + 1] = inRing[idx + 1] * fade
                    rp++
                }
                consumeTransitionFade(n)
                vocalReadFrames = rp
                if (paced) primingDryEmittedFrames += n.toLong()
                lastEmittedL = outSamples[(n - 1) * 2]
                lastEmittedR = outSamples[(n - 1) * 2 + 1]
                pacingCond.signalAll()
                return n
            }
            if (mode == Mode.EXITING && exitCrossfadeRemainingFrames <= 0L) {
                // 1.4.9.15: pace drain-exit dry in whole chunks like
                // priming; unpaced fragments underran the sink and
                // clicked on exit. Counters were reset in beginExit,
                // but the exit crossfade already emitted realtime
                // audio, so seed emitted with the prefill to avoid a
                // second burst into a full queue.
                if (primingDryStartMs == 0L) {
                    // 1.4.9.16: seeding emitted=prefill made allowance
                    // zero at drain start, so the first dry chunk waited
                    // a full quantum while the sink queue drained --
                    // the exit "zi" 0.2s pause (field log: exit
                    // crossfade 349-385ms, then gap). Seed two quanta
                    // less so ~160ms of dry refills the queue at once,
                    // then realtime pacing resumes.
                    primingDryEmittedFrames = exitDrainSeedEmittedFrames(modelSampleRate)
                }
                return@withLock emitDry(framesToOutput, paced = true)
            }
            if (vocalWriteFrames == 0L || vocalReadFrames >= vocalWriteFrames) {
                if (isBufferingInitialChunk && vocalWriteFrames > 0L &&
                    !endOfStreamSignaled
                ) {
                    // 1.5.1.17: dry-fallback read pointer overtook the
                    // first separated frames (time-domain lookahead /
                    // rapid toggle): priming would emit dry forever and
                    // never reach the primed branch. Reprime instead:
                    // withhold, burst-rebuild vocal lead, then fade in.
                    isBufferingInitialChunk = false
                    primingWithholdOutput = false
                    primingDryStartMs = 0L
                    primingDryEmittedFrames = 0L
                    mode = Mode.REPRIMING
                    reprimeStartMs = clockMs.asLong
                    starveSinceMs = 0L
                    inRawFallback = false
                    armInitialCrossfadeLocked()
                    logInfo("Sing priming dry overtook vocal -> reprime cushionFrames=${inWriteFrames - vocalReadFrames} vocalLeadFrames=${vocalWriteFrames - vocalReadFrames} t=${System.currentTimeMillis()}")
                    return@withLock 0
                }
                if (isBufferingInitialChunk) {
                    val now = clockMs.asLong
                    if (now - lastPrimingClockSyncMs >= 350L) {
                        lastPrimingClockSyncMs = now
                        firePrimingPin = true
                    }
                    if (primingWithholdOutput && !endOfStreamSignaled) {
                        val ageMs = if (primingActivateMs == 0L) 0L else now - primingActivateMs
                        if (shouldWithholdPrimingOutput(
                                ageMs, inWriteFrames, firstChunkNeedFrames(), modelSampleRate
                            )
                        ) {
                            if (!primingWithholdLogged) {
                                primingWithholdLogged = true
                                logInfo("Sing priming withhold output start ageMs=$ageMs inWrite=$inWriteFrames t=${System.currentTimeMillis()}")
                            }
                            // Sink queue cover keeps playing; decoder bursts.
                            return@withLock 0
                        }
                        primingWithholdOutput = false
                        val needNow = firstChunkNeedFrames()
                        val releaseReason = when {
                            inWriteFrames >= needNow &&
                                ageMs >= PRIMING_WITHHOLD_INFER_RELEASE_MS ->
                                "chunkReadyInferringEarlyRelease"
                            ageMs >= PRIMING_WITHHOLD_MAX_MS -> "withholdCap"
                            else -> "slowBurst"
                        }
                        logInfo("Sing priming withhold fallback to dry reason=$releaseReason ageMs=$ageMs inWrite=$inWriteFrames need=$needNow cushionFrames=${inWriteFrames - vocalReadFrames} t=${System.currentTimeMillis()}")
                    }
                    // No silence while priming: original keeps playing.
                    // EOS: unpaced drain so tail plays out and isEnded
                    // can fire; pacing here would strand the tail.
                    return@withLock emitDry(framesToOutput, paced = !endOfStreamSignaled)
                }
                if (vocalWriteFrames == 0L) return@withLock 0
            }

            if (isBufferingInitialChunk) {
                // 1.5.1.10: dry-fallback prime ends with cushion/lead far
                // below stable (field log: cushion 52664, lead 34446 vs
                // stable 261120); crossfading straight in underran the
                // sink ~0.15s after the fade and forced a reprime anyway.
                // Rebuild cushion first (controlled reprime, dry queue
                // cover + decoder burst), then fade in once stable.
                if (!endOfStreamSignaled && !isTimeDomain &&
                    primingDryEmittedFrames > 0L &&
                    shouldReprimeOnCancel(
                        inWriteFrames - vocalReadFrames,
                        vocalWriteFrames - vocalReadFrames,
                        stableCushionFrames()
                    )
                ) {
                    isBufferingInitialChunk = false
                    primingWithholdOutput = false
                    primingDryStartMs = 0L
                    primingDryEmittedFrames = 0L
                    mode = Mode.REPRIMING
                    reprimeStartMs = clockMs.asLong
                    starveSinceMs = 0L
                    inRawFallback = false
                    armInitialCrossfadeLocked()
                    logInfo("Sing primed unstable -> reprime before crossfade cushionFrames=${inWriteFrames - vocalReadFrames} vocalLeadFrames=${vocalWriteFrames - vocalReadFrames} stableFrames=${stableCushionFrames()} t=${System.currentTimeMillis()}")
                    return@withLock 0
                }
                isBufferingInitialChunk = false
                primingFirstVocalAtMs = 0L
                lastPrimingClockSyncMs = 0L
                SingClockSync.reset()
                fireClockResync = true
                logInfo("Sing pipeline primed firstSeparatedFrame t=${System.currentTimeMillis()} primingAgeMs=${clockMs.asLong - primingActivateMs} withheld=${primingWithholdOutput} dryEmittedFrames=$primingDryEmittedFrames inWrite=$inWriteFrames vocalWrite=$vocalWriteFrames vocalRead=$vocalReadFrames crossfadeStart=now")
                // 1.4.9.15 splice ramp: after a withheld prime the sink
                // queue may have drained; fade the first separated
                // frames in over 30ms instead of stepping from the
                // (possibly silent) queue tail.
                if (primingWithholdOutput) armTransitionFadeLocked()
                primingWithholdOutput = false
                primingDryStartMs = 0L
                primingDryEmittedFrames = 0L
            }

            val availableVocal = (vocalWriteFrames - vocalReadFrames).toInt()
            var effectiveFramesToOutput = framesToOutput
            // 1.4.9.19: initial and exit crossfades share one pacing
            // path (240 ms prefill + realtime allowance, whole 20 ms
            // quanta). Exit previously had no pacing at all and the
            // initial fade fragmented under burst calls; now both
            // behave identically whichever queue state they start in.
            val pacingInitial = !endOfStreamSignaled &&
                initialCrossfadeRemainingFrames > 0L && mode != Mode.EXITING
            val pacingExit = !endOfStreamSignaled && !pacingInitial &&
                exitCrossfadeRemainingFrames > 0L && mode == Mode.EXITING
            if (pacingInitial || pacingExit) {
                val now = clockMs.asLong
                if (pacingInitial && initialCrossfadeStartMs == 0L) {
                    initialCrossfadeStartMs = now
                }
                if (pacingExit && exitCrossfadeStartMs == 0L) {
                    exitCrossfadeStartMs = now
                }
                val allowance = crossfadePacingAllowanceFrames(
                    now - if (pacingInitial) initialCrossfadeStartMs else exitCrossfadeStartMs,
                    if (pacingInitial) initialCrossfadeEmittedFrames else exitCrossfadeEmittedFrames,
                    modelSampleRate
                )
                val paced = pacedCrossfadeFrames(
                    framesToOutput,
                    if (pacingInitial) initialCrossfadeRemainingFrames else exitCrossfadeRemainingFrames,
                    allowance,
                    modelSampleRate,
                    mergeTailBeyondCrossfade = pacingExit
                )
                if (paced <= 0) {
                    pacingWithheldOutput = true
                    if (pacingInitial) initialCrossfadeWithheldPops++
                    else exitCrossfadeWithheldPops++
                    return@withLock 0
                }
                if (pacingInitial) initialCrossfadePops++ else exitCrossfadePops++
                pacingWithheldOutput = false
                effectiveFramesToOutput = paced
            }
            val clampedFrames = minOf(effectiveFramesToOutput, maxOf(0L, inWriteFrames - vocalReadFrames).toInt())
            if (clampedFrames <= 0) {
                // 1.5.1.19 underrun self-heal: primed, host pulling,
                // nothing to emit (vocalRead caught inWrite). Track
                // the continuous zero-pop window; heal once it proves
                // stuck (see underrunSelfHealAction). Pacing-withheld
                // pops return earlier and never reach here.
                val nowMs = clockMs.asLong
                val popGapMs = if (underrunLastZeroPopMs == 0L) 0L
                    else nowMs - underrunLastZeroPopMs
                if (underrunStuckSinceMs == 0L ||
                    underrunStuckInputFrames != inWriteFrames ||
                    popGapMs > UNDERRUN_SELF_HEAL_MAX_POP_GAP_MS
                ) {
                    underrunStuckSinceMs = nowMs
                    underrunStuckPops = 0
                    underrunStuckInputFrames = inWriteFrames
                }
                underrunStuckPops++
                underrunLastZeroPopMs = nowMs
                when (underrunSelfHealAction(
                    active = active,
                    bufferingInitialChunk = isBufferingInitialChunk,
                    modeActive = mode == Mode.ACTIVE,
                    endOfStream = endOfStreamSignaled,
                    inWriteFrames = inWriteFrames,
                    vocalWriteFrames = vocalWriteFrames,
                    vocalReadFrames = vocalReadFrames,
                    inProcessedFrames = inProcessedFrames,
                    stuckMs = nowMs - underrunStuckSinceMs,
                    zeroPops = underrunStuckPops,
                    popGapMs = popGapMs,
                )) {
                    UnderrunSelfHealAction.NONE -> Unit
                    UnderrunSelfHealAction.FINALIZE_EOS -> {
                        logInfo(
                            "Sing underrun self-heal: finalize EOS stuckMs=${nowMs - underrunStuckSinceMs} " +
                                "zeroPops=$underrunStuckPops inWrite=$inWriteFrames vocalWrite=$vocalWriteFrames " +
                                "vocalRead=$vocalReadFrames processed=$inProcessedFrames t=${System.currentTimeMillis()}"
                        )
                        // Cap stale vocal/center at the real input end
                        // and mark processing complete: isEnded turns
                        // true, the host advances, and the proxy stops
                        // refusing the next stream's input.
                        if (vocalWriteFrames > inWriteFrames) vocalWriteFrames = inWriteFrames
                        if (centerEndFrame > inWriteFrames) centerEndFrame = inWriteFrames
                        if (inProcessedFrames < inWriteFrames) inProcessedFrames = inWriteFrames
                        clearUnderrunStuckLocked()
                        workCond.signalAll()
                        pacingCond.signalAll()
                    }
                    UnderrunSelfHealAction.RESET_REPRIME -> {
                        logInfo(
                            "Sing underrun self-heal: reset/reprime stuckMs=${nowMs - underrunStuckSinceMs} " +
                                "zeroPops=$underrunStuckPops inWrite=$inWriteFrames vocalWrite=$vocalWriteFrames " +
                                "vocalRead=$vocalReadFrames processed=$inProcessedFrames t=${System.currentTimeMillis()}"
                        )
                        clearUnderrunStuckLocked()
                        // Reentrant on [lock]; reset re-arms priming
                        // withhold (clock from first new input) with
                        // the bounded dry fallback.
                        reset()
                    }
                }
                return@withLock 0
            }
            clearUnderrunStuckLocked()
            val toBlend = minOf(clampedFrames, maxOf(0, availableVocal))
            val isEosDrain = endOfStreamSignaled &&
                vocalWriteFrames >= inWriteFrames &&
                (vocalReadFrames + clampedFrames) >= inWriteFrames
            val missing = clampedFrames - toBlend

            // 1.4.9.8: separated lead exhausted with an unstable cushion
            // (cancelled exit, priming dry-fallback, burst failure) would
            // raw-fallback dry, then separated, alternating every hop.
            // Rebuild cushion by withholding instead; cooldown bounds how
            // often this can interrupt if burst decode is impossible.
            if (mode == Mode.ACTIVE && !isBufferingInitialChunk &&
                !endOfStreamSignaled && vocalWriteFrames > 0L &&
                toBlend == 0 && clampedFrames > 0 &&
                inWriteFrames - vocalReadFrames < stableCushionFrames() &&
                (vocalWriteFrames - vocalReadFrames <= 0L ||
                    clockMs.asLong - lastReprimeEndMs >= REPRIME_COOLDOWN_MS)
            ) {
                mode = Mode.REPRIMING
                reprimeStartMs = clockMs.asLong
                starveSinceMs = 0L
                inRawFallback = false
                armInitialCrossfadeLocked()
                logInfo("Sing reprime enter (starved, unstable cushion) cushionFrames=${inWriteFrames - vocalReadFrames} vocalLeadFrames=${vocalWriteFrames - vocalReadFrames} t=${System.currentTimeMillis()}")
                return@withLock 0
            }

            if (missing > 0 && !isEosDrain && mode != Mode.EXITING) {
                val now = clockMs.asLong
                if (starveSinceMs == 0L) starveSinceMs = now
                if (!inRawFallback && (now - starveSinceMs) < STARVE_FALLBACK_MS) {
                    return@withLock 0
                }
            } else if (missing == 0) {
                starveSinceMs = 0L
            }

            var appliedInitialLen = 0
            var appliedExitLen = 0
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
            val purityModeSnap = purityMode
            val staticPurityAmt = if (purityModeSnap != SingConfig.PurityMode.OFF && !rampGains) {
                SingVocalPurityFilter.purityAmount(vEnd, aEnd)
            } else {
                0f
            }
            val sampleRate = modelSampleRate
            val spectralVocal = !isInst && !isTimeDomain && !isVr3Band

            if (toBlend > 0) {
                val recoverLen = if (wasInFallback) minOf(toBlend, FALLBACK_CROSSFADE_FRAMES) else 0
                val initialTotal = initialCrossfadeTotalFrames
                val initialRemaining = initialCrossfadeRemainingFrames
                val initialDone = if (initialTotal > 0L) initialTotal - initialRemaining else 0L
                val initialLen = if (initialRemaining > 0L) {
                    minOf(toBlend.toLong(), initialRemaining).toInt()
                } else {
                    0
                }
                val exitTotal = exitCrossfadeTotalFrames
                val exitRemaining = exitCrossfadeRemainingFrames
                val exitDone = if (exitTotal > 0L) exitTotal - exitRemaining else 0L
                val exitLen = if (exitRemaining > 0L) minOf(toBlend.toLong(), exitRemaining).toInt() else 0
                appliedInitialLen = initialLen
                appliedExitLen = exitLen
                for (i in 0 until toBlend) {
                    val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                    val inL = inRing[idx]
                    val inR = inRing[idx + 1]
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
                    if (i < recoverLen || i < initialLen) {
                        // Both recoveries crossfade dry inRing -> blended; take the
                        // further-along ramp so neither reintroduces a step.
                        var ramp = 0.0f
                        if (i < recoverLen) {
                            ramp = maxOf(ramp, (i + 1).toFloat() / recoverLen.toFloat())
                        }
                        if (i < initialLen && initialTotal > 0L) {
                            val progress = (initialDone + i + 1).toFloat() / initialTotal.toFloat()
                            ramp = maxOf(ramp, SingStemMixer.crossfadeRamp(progress))
                        }
                        outSamples[i * 2] = (1.0f - ramp) * inL + ramp * blendedL
                        outSamples[i * 2 + 1] = (1.0f - ramp) * inR + ramp * blendedR
                    } else {
                        outSamples[i * 2] = blendedL
                        outSamples[i * 2 + 1] = blendedR
                    }
                    if (i < exitLen && exitTotal > 0L) {
                        val progress = (exitDone + i + 1).toFloat() / exitTotal.toFloat()
                        val ramp = SingStemMixer.crossfadeRamp(progress)
                        outSamples[i * 2] = (1.0f - ramp) * outSamples[i * 2] + ramp * inL
                        outSamples[i * 2 + 1] = (1.0f - ramp) * outSamples[i * 2 + 1] + ramp * inR
                    } else if (exitTotal > 0L && exitRemaining > 0L && i >= exitLen) {
                        // 1.5.1.21 merged exit tail: past the crossfade
                        // end the stream is dry drain, never blended.
                        outSamples[i * 2] = inL
                        outSamples[i * 2 + 1] = inR
                    }
                    val fade = transitionFadeGainAt(i)
                    if (fade < 1.0f) {
                        outSamples[i * 2] *= fade
                        outSamples[i * 2 + 1] *= fade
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
                        val fade = transitionFadeGainAt(i)
                        outSamples[i * 2] = inRing[idx] * fade
                        outSamples[i * 2 + 1] = inRing[idx + 1] * fade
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
                        val fade = transitionFadeGainAt(i)
                        if (fade < 1.0f) {
                            outSamples[i * 2] *= fade
                            outSamples[i * 2 + 1] *= fade
                        }
                        rp++
                    }
                    if (!inRawFallback) {
                        underrunFallbackCount++
                    }
                    inRawFallback = true
                }
            }

            if (initialCrossfadeRemainingFrames > 0L) {
                initialCrossfadeEmittedFrames += clampedFrames.toLong()
                initialCrossfadeRemainingFrames =
                    maxOf(0L, initialCrossfadeRemainingFrames - appliedInitialLen.toLong())
                if (initialCrossfadeRemainingFrames == 0L) {
                    initialCrossfadeTotalFrames = 0L
                    pacingWithheldOutput = false
                    if (!initialCrossfadeEndLogged) {
                        initialCrossfadeEndLogged = true
                        val durationMs = if (initialCrossfadeStartMs > 0L) {
                            clockMs.asLong - initialCrossfadeStartMs
                        } else {
                            -1L
                        }
                        logInfo("Sing initial crossfade end durationMs=$durationMs prefillMs=$CROSSFADE_PACING_PREFILL_MS quantumMs=$CROSSFADE_PACING_QUANTUM_MS pops=$initialCrossfadePops withheldPops=$initialCrossfadeWithheldPops t=${System.currentTimeMillis()}")
                    }
                    initialCrossfadeStartMs = 0L
                    initialCrossfadeEmittedFrames = 0L
                }
            }
            if (exitCrossfadeRemainingFrames > 0L) {
                exitCrossfadeEmittedFrames += clampedFrames.toLong()
                exitCrossfadeRemainingFrames =
                    maxOf(0L, exitCrossfadeRemainingFrames - appliedExitLen.toLong())
                if (exitCrossfadeRemainingFrames == 0L) {
                    exitCrossfadeTotalFrames = 0L
                    val durationMs = if (exitCrossfadeStartMs > 0L) {
                        clockMs.asLong - exitCrossfadeStartMs
                    } else {
                        -1L
                    }
                    logInfo("Sing exit crossfade end, draining dry ring cushionFrames=${inWriteFrames - vocalReadFrames} durationMs=$durationMs prefillMs=$CROSSFADE_PACING_PREFILL_MS quantumMs=$CROSSFADE_PACING_QUANTUM_MS pops=$exitCrossfadePops withheldPops=$exitCrossfadeWithheldPops t=${System.currentTimeMillis()}")
                    exitCrossfadeStartMs = 0L
                    exitCrossfadeEmittedFrames = 0L
                    // 1.5.1.21: dry frames merged into the tail pop
                    // count against drain pacing (seed + merged), so
                    // the next dry pop does not burst a second refill.
                    val mergedDryFrames = clampedFrames - appliedExitLen
                    if (mergedDryFrames > 0 && primingDryStartMs == 0L && !endOfStreamSignaled) {
                        primingDryStartMs = clockMs.asLong
                        primingDryEmittedFrames =
                            exitDrainSeedEmittedFrames(modelSampleRate) + mergedDryFrames
                    }
                }
            }
            consumeTransitionFade(clampedFrames)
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
        var merged = false
        lock.withLock {
            val nowMs = clockMs.asLong
            if (shouldMergeReset(
                    lastResetMs, nowMs, inWriteFrames, vocalWriteFrames,
                    sameActive = active == lastResetActive
                )
            ) {
                merged = true
                mergedResetCount++
                logInfo("Sing engine reset merged count=$mergedResetCount ageMs=${nowMs - lastResetMs} t=${System.currentTimeMillis()}")
                return@withLock
            }
            lastResetMs = nowMs
            lastResetActive = active
            clearUnderrunStuckLocked()
            pacingWithheldOutput = false
            // 1.4.9.9: reset previously only zeroed indices, leaving the
            // previous track in every ring/accumulator. Indices alone
            // mostly hid it, but overlap-add/weighted-ensemble reads and
            // any index slip blended stale audio into the new stream.
            // Rings are written only under lock, so flushing them here
            // is atomic vs push/pop/worker-write; worker chunk buffers
            // are flushed by applyPendingResetIfNeeded under
            // processingLock (in-flight inference must not be memset).
            val staleCushion = inWriteFrames - vocalReadFrames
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
            primingDryStartMs = 0L
            primingDryEmittedFrames = 0L
            // 1.4.9.19: withhold like activate, clock from first input
            // (0 = awaiting it; see pushInput). Bounded by
            // PRIMING_WITHHOLD_MAX_MS, then dry fallback as before.
            primingActivateMs = 0L
            primingWithholdOutput = active
            primingWithholdLogged = false
                primingEosLogged = false
                endOfStreamMs = 0L
            mode = if (active) Mode.ACTIVE else Mode.INACTIVE
            clearExitCrossfadeLocked()
            lastPrimingClockSyncMs = 0L
            starveSinceMs = 0L
            inRawFallback = false
            if (active) armInitialCrossfadeLocked() else clearInitialCrossfadeLocked()
            if (active) armTransitionFadeLocked() else clearTransitionFadeLocked()
            flushRingsLocked()
            lastEmittedL = 0.0f
            lastEmittedR = 0.0f
            pendingPipelineReset = true
            resetCount++
            if (active) logInfo("Sing engine reset: rings flushed staleCushionFrames=$staleCushion transitionFadeMs=$TRANSITION_FADE_MS t=${System.currentTimeMillis()}")
            workCond.signalAll()
            pacingCond.signalAll()
        }
        if (!merged) SingClockSync.reset()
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
                flushWorkerBuffersLocked()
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
            backend.run(chunkStftTensor, chunkVocalTensor)
            if (myGen != seekGeneration.get()) return
            val activePurityMode = purityMode
            if (!isInstrumental && activePurityMode != SingConfig.PurityMode.OFF) {
                val spectralStrength = SingVocalPurityFilter.purityAmount(vocalGainHint, accompanimentGainHint)
                if (spectralStrength > 0.05f) {
                    val fftSize = backend.modelSpec.fftSize.takeIf { it > 0 } ?: StftEngine.N_FFT
                    spectralPurityDsp.applyInPlace(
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
                        if (evalInferMs >= hopMs || (evalInferMs > budgetMs && repeatedSlow)) {
                            when (runMode) {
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
