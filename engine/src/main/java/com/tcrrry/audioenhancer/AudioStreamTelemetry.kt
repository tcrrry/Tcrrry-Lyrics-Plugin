package com.tcrrry.audioenhancer

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginObservation
import dev.amenhancer.plugin.api.PluginObserver
import dev.amenhancer.plugin.api.PluginRegistration
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight, read-only observer of Apple Music's live ExoPlayer audio pipeline
 * (`DefaultAudioSink.configure` / `SVAudioRendererV2`) so the enhanced audio quality
 * details dialog can display exact input/output codec, sample rate, bit depth, channels,
 * bitrate, and output route without mutating playback.
 */
internal object AudioStreamTelemetry {
    data class TrackAudioSpecs(
        val sampleRateHz: Int = 0,
        val outputSampleRateHz: Int = 0,
        val bitDepth: Int = 0,
        val channelCount: Int = 0,
        val bitrateBps: Int = 0,
        val mimeType: String? = null,
        val codecs: String? = null,
        val pcmEncoding: Int = AudioFormat.ENCODING_INVALID,
        val outputPcmEncoding: Int = AudioFormat.ENCODING_INVALID,
        val updatedAtMs: Long = 0L,
    ) {
        val hasSpecs: Boolean
            get() = sampleRateHz > 0 || outputSampleRateHz > 0 || bitDepth > 0 || !mimeType.isNullOrBlank() || !codecs.isNullOrBlank()
    }

    private const val DEFAULT_AUDIO_SINK = "com.google.android.exoplayer2.audio.DefaultAudioSink"
    private const val SV_AUDIO_RENDERER = "com.apple.android.music.playback.renderer.SVAudioRendererV2"
    private const val EXO_FORMAT = "com.google.android.exoplayer2.Format"

    private val current = AtomicReference(TrackAudioSpecs())
    private val registrations = CopyOnWriteArrayList<PluginRegistration>()
    @Volatile private var attached = false

    fun snapshot(): TrackAudioSpecs = current.get()

    @Synchronized
    fun attach(context: PluginContext) {
        if (attached) return
        val loader = context.hostClassLoader ?: return
        runCatching {
            val sinkClass = Class.forName(DEFAULT_AUDIO_SINK, false, loader)
            val formatClass = Class.forName(EXO_FORMAT, false, loader)
            for (m in sinkClass.declaredMethods) {
                if (m.name != "configure") continue
                val params = m.parameterTypes
                if (params.isEmpty() || !formatClass.isAssignableFrom(params[0])) continue
                registrations += context.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (call.throwable != null) return
                        val fmt = call.arguments.firstOrNull() ?: return
                        val sink = call.receiver
                        recordFromFormatAndSink(fmt, sink)
                    }
                })
            }
        }
        runCatching {
            val rendererClass = Class.forName(SV_AUDIO_RENDERER, false, loader)
            val inputField = rendererClass.getDeclaredField("inputFormat").apply { isAccessible = true }
            for (m in rendererClass.declaredMethods) {
                if (m.name != "onInputFormatChanged" && m.name != "consumeDecoderOutputBuffers") continue
                registrations += context.hooks.observe(m, object : PluginObserver {
                    override fun after(call: PluginObservation) {
                        if (call.throwable != null) return
                        val receiver = call.receiver ?: return
                        val fmt = runCatching { inputField.get(receiver) }.getOrNull() ?: return
                        recordFromFormatAndSink(fmt, null)
                    }
                })
            }
        }
        attached = true
    }

    @Synchronized
    fun close() {
        attached = false
        for (reg in registrations) {
            runCatching { reg.close() }
        }
        registrations.clear()
        current.set(TrackAudioSpecs())
    }

    private fun recordFromFormatAndSink(fmt: Any, sink: Any?) {
        runCatching {
            val sr = readInt(fmt, "sampleRate", 0)
            val ch = readInt(fmt, "channelCount", 0)
            val enc = readInt(fmt, "pcmEncoding", AudioFormat.ENCODING_INVALID)
            val bitrate = readInt(fmt, "bitrate", 0).let { if (it > 0) it else readInt(fmt, "averageBitrate", 0) }
            val mime = readString(fmt, "sampleMimeType")
            val codecs = readString(fmt, "codecs")
            var outSr = 0
            var outEnc = AudioFormat.ENCODING_INVALID
            if (sink != null) {
                val cfg = readFieldObj(sink, "pendingConfiguration") ?: readFieldObj(sink, "configuration")
                if (cfg != null) {
                    outSr = readInt(cfg, "outputSampleRate", 0)
                    outEnc = readInt(cfg, "outputEncoding", AudioFormat.ENCODING_INVALID)
                }
            }
            val bits = bitsFromEncoding(enc).takeIf { it > 0 } ?: bitsFromEncoding(outEnc)
            val prev = current.get()
            val merged = TrackAudioSpecs(
                sampleRateHz = if (sr > 0) sr else prev.sampleRateHz,
                outputSampleRateHz = if (outSr > 0) outSr else if (sr > 0) sr else prev.outputSampleRateHz,
                bitDepth = if (bits > 0) bits else prev.bitDepth,
                channelCount = if (ch > 0) ch else prev.channelCount,
                bitrateBps = if (bitrate > 0) bitrate else if (mime != prev.mimeType || sr != prev.sampleRateHz) 0 else prev.bitrateBps,
                mimeType = mime ?: prev.mimeType,
                codecs = codecs ?: if (mime != null && mime != prev.mimeType) null else prev.codecs,
                pcmEncoding = if (enc != AudioFormat.ENCODING_INVALID) enc else prev.pcmEncoding,
                outputPcmEncoding = if (outEnc != AudioFormat.ENCODING_INVALID) outEnc else prev.outputPcmEncoding,
                updatedAtMs = System.currentTimeMillis(),
            )
            current.set(merged)
        }
    }

    fun activeOutputDeviceSummary(context: Context?): String {
        if (context == null) return "系统默认输出"
        return runCatching {
            val am = context.getSystemService(AudioManager::class.java) ?: return "系统默认输出"
            if (Build.VERSION.SDK_INT >= 31) {
                val dev = am.communicationDevice
                if (dev != null) {
                    val name = dev.productName?.toString()?.trim().orEmpty()
                    if (name.isNotBlank()) return name
                }
            }
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val preferred = outputs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
            } ?: outputs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
            } ?: outputs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (preferred != null) {
                val label = when (preferred.type) {
                    android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
                    android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 音频"
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    android.media.AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙音频"
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
                    android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "本机扬声器"
                    else -> "音频设备"
                }
                val product = preferred.productName?.toString()?.trim().orEmpty()
                if (product.isNotBlank() && !product.equals(Build.MODEL, ignoreCase = true)) {
                    "$product ($label)"
                } else {
                    label
                }
            } else {
                "系统默认输出"
            }
        }.getOrDefault("系统默认输出")
    }

    fun bitsFromEncoding(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 8
        AudioFormat.ENCODING_PCM_16BIT -> 16
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
        AudioFormat.ENCODING_PCM_32BIT -> 32
        AudioFormat.ENCODING_PCM_FLOAT -> 32
        else -> 0
    }

    fun encodingLabel(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> "16-bit PCM"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit PCM"
        AudioFormat.ENCODING_PCM_32BIT -> "32-bit PCM"
        AudioFormat.ENCODING_PCM_FLOAT -> "32-bit Float"
        else -> ""
    }

    private fun readInt(target: Any, name: String, fallback: Int): Int {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            try {
                val f = c.getDeclaredField(name)
                if (!Modifier.isStatic(f.modifiers)) {
                    f.isAccessible = true
                    return (f.get(target) as? Number)?.toInt() ?: fallback
                }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (_: Throwable) {
                return fallback
            }
        }
        return fallback
    }

    private fun readString(target: Any, name: String): String? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            try {
                val f = c.getDeclaredField(name)
                if (!Modifier.isStatic(f.modifiers)) {
                    f.isAccessible = true
                    return (f.get(target) as? String)?.takeIf { it.isNotBlank() }
                }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun readFieldObj(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            try {
                val f = c.getDeclaredField(name)
                if (!Modifier.isStatic(f.modifiers)) {
                    f.isAccessible = true
                    return f.get(target)
                }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }
}
