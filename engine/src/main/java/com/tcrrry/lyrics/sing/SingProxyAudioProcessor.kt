package com.tcrrry.lyrics.sing

import org.francasio.sing.audio.PcmOutput
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Dynamic ExoPlayer `com.google.android.exoplayer2.audio.AudioProcessor` proxy backed by
 * [SingAudioProcessor].
 *
 * Why this exists:
 * AM++ loads plugins asynchronously on `ampp-plugin-onload` AFTER Apple Music has often already
 * constructed `ExoMediaPlayer` / `SVAudioRendererV2` / `DefaultAudioSink` with
 * `VocalsAudioProcessor == null`. By injecting this standards-compliant `AudioProcessor` proxy
 * directly into `DefaultAudioSink` (including its live `Configuration.availableAudioProcessors`
 * array), real-time vocal separation works reliably even when Apple Music never created a native
 * `VocalsAudioProcessor`, while yielding automatically if a native `VocalsAudioProcessor` is
 * already active to guarantee zero double processing.
 */
internal class SingProxyAudioProcessor @JvmOverloads constructor(
    private val processor: SingAudioProcessor,
    private val audioProcessorInterface: Class<*>,
    private val audioFormatClass: Class<*>,
    private val isNativeVocalsActive: () -> Boolean,
    private val onActiveInput: () -> Unit = {},
    private val shouldControlEngine: () -> Boolean = { true },
    private val sinkDraining: () -> Boolean = { false }
) : InvocationHandler {

    private val emptyBuffer: ByteBuffer = try {
        (audioProcessorInterface.getField("EMPTY_BUFFER").get(null) as? ByteBuffer)
            ?: ByteBuffer.allocateDirect(0).order(ByteOrder.LITTLE_ENDIAN)
    } catch (_: Throwable) {
        ByteBuffer.allocateDirect(0).order(ByteOrder.LITTLE_ENDIAN)
    }
    private val notSetFormat: Any = audioFormatClass.getField("NOT_SET").get(null)!!
    private val formatSampleRateField: Field = audioFormatClass.getField("sampleRate")
    private val formatChannelCountField: Field = audioFormatClass.getField("channelCount")
    private val formatEncodingField: Field = audioFormatClass.getField("encoding")
    private val formatCtor: Constructor<*>? = try {
        audioFormatClass.getConstructor(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        )
    } catch (_: Throwable) {
        null
    }

    @Volatile private var configuredSampleRate: Int = -1
    @Volatile private var configuredChannelCount: Int = -1
    @Volatile private var configuredEncoding: Int = -1
    @Volatile private var inputEnded: Boolean = false

    // configure() can describe the NEXT track while the current track still drains.
    private var streamRate = -1
    private var streamEncoding = -1
    private var backingBuffer: ByteBuffer = emptyBuffer
    private var outputBuffer: ByteBuffer = emptyBuffer

    private val allocator = SingAudioProcessor.OutputBufferAllocator { count ->
        if (count <= 0) {
            outputBuffer = emptyBuffer
            emptyBuffer
        } else {
            if (backingBuffer.capacity() < count || backingBuffer === emptyBuffer) {
                backingBuffer = ByteBuffer.allocateDirect(count).order(ByteOrder.LITTLE_ENDIAN)
            } else {
                backingBuffer.clear()
                backingBuffer.order(ByteOrder.LITTLE_ENDIAN)
            }
            outputBuffer = backingBuffer
            backingBuffer
        }
    }

    val proxyInstance: Any = Proxy.newProxyInstance(
        audioProcessorInterface.classLoader,
        arrayOf(audioProcessorInterface),
        this
    )

    fun configureRaw(sampleRate: Int, channelCount: Int, encoding: Int): Boolean {
        processor.reportConfiguredChannelCount(channelCount)
        if (channelCount == 2 && sampleRate in 8000..384000 && PcmOutput.isSupportedEncoding(encoding)) {
            configuredSampleRate = sampleRate
            configuredChannelCount = channelCount
            configuredEncoding = encoding
            return true
        }
        configuredSampleRate = -1
        configuredChannelCount = -1
        configuredEncoding = -1
        return false
    }

    fun isConfiguredStereo(): Boolean =
        configuredChannelCount == 2 &&
            configuredSampleRate in 8000..384000 &&
            PcmOutput.isSupportedEncoding(configuredEncoding)

    fun isActiveNow(): Boolean =
        processor.isEnabled && !isNativeVocalsActive() && isConfiguredStereo()

    fun createAudioFormat(sampleRate: Int, channelCount: Int, encoding: Int): Any? {
        return try {
            formatCtor?.newInstance(sampleRate, channelCount, encoding)
        } catch (_: Throwable) {
            null
        }
    }

    // DefaultAudioSink queues EOS *before* processBuffers delivers its last
    // partially consumed input. Commit EOS only on an empty pull after that input.
    private var awaitingFinalInput = false
    private var inputBlocked = false

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        return when (method.name) {
            "configure" -> {
                val fmt = args?.firstOrNull()
                if (fmt == null) {
                    configuredSampleRate = -1
                    configuredChannelCount = -1
                    configuredEncoding = -1
                    notSetFormat
                } else {
                    val sr = formatSampleRateField.getInt(fmt)
                    val ch = formatChannelCountField.getInt(fmt)
                    val enc = formatEncodingField.getInt(fmt)
                    configureRaw(sr, ch, enc)
                    // Always return input AudioFormat (like AutoMixPcmEqualizer / SonicAudioProcessor)
                    // so ExoPlayer 2.11 DefaultAudioSink.configure() never sees channelCount == -1
                    // when this processor is inactive (e.g. multichannel Atmos or Sing OFF).
                    fmt
                }
            }
            "isActive" -> isActiveNow()
            "queueInput" -> {
                val buf = args?.firstOrNull() as? ByteBuffer ?: return null
                if (!buf.hasRemaining()) return null
                // A resampler before this proxy can still emit PCM after our
                // first EOS pull. DefaultAudioSink never queues EOS twice for
                // the same index. Keep the old format and re-arm the final pull.
                if (inputEnded && !awaitingFinalInput && streamRate > 0 &&
                    processor.isEnabled && processor.isStreamOwner(this) && sinkDraining()) {
                    if (!processor.isEnded(this)) return null
                    awaitingFinalInput = true
                }
                val finishing = awaitingFinalInput && streamRate > 0 && processor.isEnabled && processor.isStreamOwner(this)
                if (inputEnded && !finishing) {
                    if (streamRate > 0 && processor.isStreamOwner(this) && processor.isEnabled && !processor.isEnded(this)) {
                        // Let getOutput drain this stream before accepting the next one.
                        return null
                    }
                    // New stream on this sink: adopt the configured
                    // (next-track) format instead of decoding its PCM
                    // with the previous track's rate/encoding.
                    inputEnded = false
                    streamRate = -1
                    streamEncoding = -1
                    awaitingFinalInput = false
                }
                if (!finishing && !isActiveNow()) {
                    val bytes = buf.remaining()
                    val out = allocator.allocate(bytes)
                    out.clear()
                    PcmOutput.copy(buf, out)
                    buf.position(buf.limit())
                    out.position(bytes)
                    out.flip()
                    return null
                }
                if (streamRate <= 0) {
                    streamRate = configuredSampleRate
                    streamEncoding = configuredEncoding
                }
                // A retired fading-out stream must not flip the active
                // sink back to itself (burst/clock would follow it).
                if (!processor.wouldRejectStream(this)) onActiveInput()
                processor.processDirect(
                    inputBuffer = buf,
                    sampleRate = streamRate,
                    channelCount = 2,
                    encoding = streamEncoding,
                    allocator = allocator,
                    owner = this
                )
                inputBlocked = buf.hasRemaining()
                null
            }
            "queueEndOfStream" -> {
                inputEnded = true
                awaitingFinalInput = streamRate > 0 && processor.isEnabled && processor.isStreamOwner(this) && !processor.isEndOfStream
                inputBlocked = false
                null
            }
            "getOutput" -> {
                // 1.5.1.17 priming watchdog: host may stop pulling
                // after tail burst; drain pending even before EOS.
                if (!inputEnded && streamRate > 0 && processor.isStreamOwner(this) &&
                    processor.isEnabled && !outputBuffer.hasRemaining()) {
                    processor.drainPendingDirect(
                        sampleRate = streamRate, channelCount = 2,
                        encoding = streamEncoding, allocator = allocator, owner = this
                    )
                }
                if (inputEnded && streamRate > 0 && processor.isStreamOwner(this) && processor.isEnabled && !outputBuffer.hasRemaining()) {
                    if (awaitingFinalInput && !inputBlocked) {
                        awaitingFinalInput = false
                        processor.onEndOfStream(this)
                    }
                    if (!awaitingFinalInput) {
                        processor.drainPendingDirect(
                            sampleRate = streamRate,
                            channelCount = 2,
                            encoding = streamEncoding,
                            allocator = allocator,
                            owner = this
                        )
                    }
                }
                val out = outputBuffer
                outputBuffer = emptyBuffer
                out
            }
            "isEnded" -> {
                if (!inputEnded) {
                    false
                } else if (!processor.isStreamOwner(this) || !processor.isEnabled || streamRate <= 0) {
                    !outputBuffer.hasRemaining()
                } else {
                    !awaitingFinalInput && !outputBuffer.hasRemaining() && processor.isEnded(this)
                }
            }
            "flush" -> {
                streamRate = -1
                awaitingFinalInput = false
                inputBlocked = false
                outputBuffer = emptyBuffer
                inputEnded = false
                if (processor.isEnabled && !isNativeVocalsActive()) {
                    processor.reset(this)
                }
                null
            }
            "reset" -> {
                streamRate = -1
                awaitingFinalInput = false
                inputBlocked = false
                outputBuffer = emptyBuffer
                backingBuffer = emptyBuffer
                inputEnded = false
                configuredSampleRate = -1
                configuredChannelCount = -1
                configuredEncoding = -1
                if (processor.isEnabled && !isNativeVocalsActive()) {
                    processor.reset(this)
                }
                null
            }
            "hashCode" -> System.identityHashCode(this)
            "equals" -> proxy === args?.firstOrNull()
            "toString" -> "SingProxyAudioProcessor(active=${isActiveNow()}, sr=$configuredSampleRate, ch=$configuredChannelCount, enc=$configuredEncoding)"
            else -> null
        }
    }
}
