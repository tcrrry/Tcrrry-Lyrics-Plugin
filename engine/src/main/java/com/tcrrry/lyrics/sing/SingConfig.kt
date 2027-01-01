package com.tcrrry.lyrics.sing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Properties

/**
 * Independent persisted configuration for the AM++ Sing (real-time vocal separation) module.
 * Stored atomically in its own file (`sing-v1.properties`) so existing AM++ `modules-v2`
 * settings are never migrated, mutated, or reset.
 */
data class SingConfig @JvmOverloads constructor(
    val selectedModelId: String = "",
    val selectedVersionFile: String = "",
    val hardwareTarget: HardwareTarget = HardwareTarget.AUTO,
    val cpuThreads: Int = DEFAULT_CPU_THREADS,
    val vocalVolume: Float = DEFAULT_VOCAL_VOLUME,
    val accompanimentVolume: Float = DEFAULT_ACCOMPANIMENT_VOLUME,
    val preserveSide: Boolean = false,
    val twoWaySlider: Boolean = true,
    val allowZeroFloor: Boolean = true,
    val smoothVocalRamp: Boolean = true,
    val ecoMode: Boolean = true,
    val mnnLowPrecision: Boolean = true,
    val catalogVersion: Int = 3,
    val qualityMode: QualityMode = QualityMode.STANDARD,
    val purityMode: PurityMode = PurityMode.OFF
) {
    enum class PurityMode(val key: String, val label: String) {
        OFF("off", "关闭"),
        STANDARD("standard", "自然净化"),
        DEEP("deep", "深度净化"),
        GENTLE("gentle", "保真净化");

        companion object {
            @JvmStatic
            fun fromKey(raw: String?): PurityMode {
                if (raw.isNullOrBlank()) return OFF
                return entries.firstOrNull { it.key.equals(raw.trim(), ignoreCase = true) } ?: OFF
            }
        }
    }

    val vocalPurityFilter: Boolean
        get() = purityMode != PurityMode.OFF

    enum class QualityMode(val key: String, val label: String, val overlapFactor: Int) {
        STANDARD("standard", "标准 (1×)", 1),
        HIGH("high", "高纯净 (2× 去边)", 2),
        ULTRA("ultra", "极致 (4× 集成)", 4),
        HYBRID("hybrid", "混合 (2× 重叠 + 双极性)", 2);

        companion object {
            @JvmStatic
            fun fromKey(raw: String?): QualityMode {
                if (raw.isNullOrBlank()) return STANDARD
                return entries.firstOrNull { it.key.equals(raw.trim(), ignoreCase = true) } ?: STANDARD
            }
        }
    }

    enum class HardwareTarget(val key: String, val label: String) {
        AUTO("AUTO", "自动选择（优先 NPU / GPU）"),
        NPU("NPU", "高通 QNN / 联发科 APU"),
        GPU("GPU", "GPU 加速（MNN OpenCL/Vulkan）"),
        NNAPI("NNAPI", "Android NNAPI (APU / GPU)"),
        CPU("CPU", "CPU 回退（XNNPACK / NEON）");

        companion object {
            @JvmStatic
            fun fromKey(raw: String?): HardwareTarget {
                if (raw.isNullOrBlank()) return AUTO
                return entries.firstOrNull { it.key.equals(raw.trim(), ignoreCase = true) } ?: AUTO
            }
        }
    }

    companion object {
        const val SCHEMA_VERSION = "1"
        const val MIN_CPU_THREADS = 1
        const val MAX_CPU_THREADS = 8
        const val DEFAULT_CPU_THREADS = 4
        const val DEFAULT_VOCAL_VOLUME = 0.15f
        const val DEFAULT_ACCOMPANIMENT_VOLUME = 1.0f

        @JvmStatic
        fun defaults(): SingConfig = SingConfig()

        @JvmStatic
        fun clampGain(value: Float): Float =
            if (!value.isFinite()) 1.0f else value.coerceIn(0.0f, 1.0f)

        @JvmStatic
        fun clampThreads(threads: Int): Int =
            threads.coerceIn(MIN_CPU_THREADS, MAX_CPU_THREADS)

        @JvmStatic
        @Throws(IOException::class)
        fun decode(bytes: ByteArray): SingConfig {
            val props = Properties()
            props.load(ByteArrayInputStream(bytes))
            val version = props.getProperty("version", SCHEMA_VERSION)
            if (version != SCHEMA_VERSION) {
                throw IOException("Unsupported Sing config version: $version")
            }
            fun bool(key: String, def: Boolean): Boolean =
                props.getProperty(key)?.trim()?.toBooleanStrictOrNull() ?: def

            fun flt(key: String, def: Float): Float =
                props.getProperty(key)?.trim()?.toFloatOrNull()?.let { clampGain(it) } ?: def

            fun integer(key: String, def: Int): Int =
                props.getProperty(key)?.trim()?.toIntOrNull() ?: def

            val rawPurity = props.getProperty("purityMode")
            val resolvedPurityMode = if (!rawPurity.isNullOrBlank()) {
                PurityMode.fromKey(rawPurity)
            } else if (bool("vocalPurityFilter", false)) {
                PurityMode.STANDARD
            } else {
                PurityMode.OFF
            }

            return SingConfig(
                selectedModelId = props.getProperty("selectedModelId", "").trim(),
                selectedVersionFile = props.getProperty("selectedVersionFile", "").trim(),
                hardwareTarget = HardwareTarget.fromKey(props.getProperty("hardwareTarget")),
                cpuThreads = clampThreads(integer("cpuThreads", DEFAULT_CPU_THREADS)),
                vocalVolume = flt("vocalVolume", DEFAULT_VOCAL_VOLUME),
                accompanimentVolume = flt("accompanimentVolume", DEFAULT_ACCOMPANIMENT_VOLUME),
                preserveSide = bool("preserveSide", false),
                twoWaySlider = bool("twoWaySlider", true),
                allowZeroFloor = bool("allowZeroFloor", true),
                smoothVocalRamp = bool("smoothVocalRamp", true),
                ecoMode = bool("ecoMode", true),
                mnnLowPrecision = bool("mnnLowPrecision", true),
                catalogVersion = integer("catalogVersion", 3).coerceAtLeast(1),
                qualityMode = QualityMode.fromKey(props.getProperty("qualityMode")),
                purityMode = resolvedPurityMode
            )
        }
    }

    fun sanitized(): SingConfig = copy(
        selectedModelId = selectedModelId.trim(),
        selectedVersionFile = selectedVersionFile.trim(),
        cpuThreads = clampThreads(cpuThreads),
        vocalVolume = clampGain(vocalVolume),
        accompanimentVolume = clampGain(accompanimentVolume),
        catalogVersion = catalogVersion.coerceAtLeast(1)
    )

    @Throws(IOException::class)
    fun encode(): ByteArray {
        val clean = sanitized()
        val props = Properties()
        props.setProperty("version", SCHEMA_VERSION)
        props.setProperty("selectedModelId", clean.selectedModelId)
        props.setProperty("selectedVersionFile", clean.selectedVersionFile)
        props.setProperty("hardwareTarget", clean.hardwareTarget.key)
        props.setProperty("cpuThreads", clean.cpuThreads.toString())
        props.setProperty("vocalVolume", clean.vocalVolume.toString())
        props.setProperty("accompanimentVolume", clean.accompanimentVolume.toString())
        props.setProperty("preserveSide", clean.preserveSide.toString())
        props.setProperty("twoWaySlider", clean.twoWaySlider.toString())
        props.setProperty("allowZeroFloor", clean.allowZeroFloor.toString())
        props.setProperty("smoothVocalRamp", clean.smoothVocalRamp.toString())
        props.setProperty("ecoMode", clean.ecoMode.toString())
        props.setProperty("mnnLowPrecision", clean.mnnLowPrecision.toString())
        props.setProperty("catalogVersion", clean.catalogVersion.toString())
        props.setProperty("qualityMode", clean.qualityMode.key)
        props.setProperty("purityMode", clean.purityMode.key)
        props.setProperty("vocalPurityFilter", clean.vocalPurityFilter.toString())
        val out = ByteArrayOutputStream()
        props.store(out, "AM++ AudioEnhancer Sing Settings")
        return out.toByteArray()
    }
}

/**
 * Atomic file store for [SingConfig] (`sing-v1.properties`).
 */
class SingConfigStore(private val directory: File) {
    private val file = File(directory, "sing-v1.properties")
    private val tempFile = File(directory, "sing-v1.properties.tmp")

    @Synchronized
    @Throws(IOException::class)
    fun read(): SingConfig {
        if (!file.isFile) return SingConfig.defaults()
        return SingConfig.decode(file.readBytes())
    }

    @Synchronized
    @Throws(IOException::class)
    fun write(config: SingConfig) {
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Failed to create Sing config directory: ${directory.absolutePath}")
        }
        val payload = config.encode()
        tempFile.writeBytes(payload)
        if (!tempFile.renameTo(file)) {
            file.writeBytes(payload)
            tempFile.delete()
        }
    }
}
