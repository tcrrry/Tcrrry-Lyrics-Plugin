/*
 * SoC & Hexagon HTP classification adapted from Sing for Android
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended for Xiaomi 17 / SM8850 (Hexagon V81) and pure-JVM testability (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import android.content.Context
import android.os.Build
import java.io.File

/**
 * Hardware capability profile for Sing inference backend & precision selection.
 */
data class SingDeviceProfile @JvmOverloads constructor(
    val socName: String,
    val primaryAbi: String,
    val supportedAbis: List<String>,
    val isArm64: Boolean,
    val isQualcomm: Boolean,
    val hexagonArch: String?,
    val supportsQnnHtp: Boolean,
    val supportsHtpFp16: Boolean,
    val cpuCores: Int,
    val recommendedThreads: Int,
    val isMediaTek: Boolean = false,
    val dimensityName: String? = null,
    val apuArch: String? = null,
    val gpuArch: String? = null,
    val supportsMediaTekApu: Boolean = false,
    val isAllBigCore: Boolean = false,
    val isEmulatedOrTranslated: Boolean = false
) {
    val recommendedOnnxPrecision: String
        get() = when {
            supportsHtpFp16 -> "fp16"
            supportsQnnHtp -> "qdq16"
            else -> "fp32"
        }

    val summaryText: String
        get() = buildString {
            append(socName.ifBlank { "未知处理器" })
            append(" · ")
            append(primaryAbi)
            if (supportsQnnHtp && hexagonArch != null) {
                append(" · QNN HTP ")
                append(hexagonArch)
                append(if (supportsHtpFp16) " (FP16)" else " (INT16)")
            } else if (supportsMediaTekApu) {
                append(" · ")
                append(dimensityName ?: socName)
                append(" · ")
                append(gpuArch ?: "GPU")
                append(" / ")
                append(apuArch ?: "APU")
            } else if (isEmulatedOrTranslated) {
                append(" · 转译/模拟器 (CPU 安全模式)")
            } else if (isQualcomm) {
                append(" · Qualcomm (GPU/CPU)")
            } else if (isMediaTek) {
                append(" · MediaTek (GPU/CPU)")
            } else {
                append(" · GPU/CPU 回退")
            }
        }

    companion object {
        private data class MediaTekSpec(
            val marketingName: String,
            val apuArch: String,
            val gpuArch: String,
            val isAllBigCore: Boolean
        )

        // Flagship MediaTek Dimensity SoC table -> (marketingName, APU, GPU, all-big-core).
        private val SOC_TO_MEDIATEK: LinkedHashMap<String, MediaTekSpec> = linkedMapOf(
            "MT6991" to MediaTekSpec("天玑 9400", "APU 890", "Immortalis-G925", true),
            "MT6989" to MediaTekSpec("天玑 9300", "APU 790", "Immortalis-G720", true),
            "MT6985" to MediaTekSpec("天玑 9200", "APU 690", "Immortalis-G715", false),
            "MT6899" to MediaTekSpec("天玑 8400", "APU 880", "Mali-G720", true),
            "MT6897" to MediaTekSpec("天玑 8300", "APU 780", "Mali-G615", false),
            "MT6983" to MediaTekSpec("天玑 9000", "APU 590", "Mali-G710", false)
        )

        // Known Qualcomm SoC -> Hexagon HTP architecture table (aligned with upstream v1.2 + SM8850/V81).
        private val SOC_TO_HEXAGON: LinkedHashMap<String, String> = linkedMapOf(
            // Snapdragon 8 Elite Gen 5 (Xiaomi 17 / HyperOS 4)
            "SM8850" to "V81",
            "KAANAPALI" to "V81",
            // Snapdragon 8 Elite (Gen 4)
            "SM8750" to "V79",
            "PAKALA" to "V79",
            "SUN" to "V79",
            // Snapdragon 8 Gen 3
            "SM8650" to "V75",
            "PINEAPPLE" to "V75",
            // Snapdragon 8s Gen 4 / 8s Gen 3 / 7+ Gen 3 / 8 Gen 2
            "SM8735" to "V73",
            "SM8635" to "V73",
            "CLIFFS" to "V73",
            "SM7675" to "V73",
            "SM8550" to "V73",
            "KALAMA" to "V73",
            // Snapdragon 8+ Gen 1 / 8 Gen 1 / 7+ Gen 2 / 7 Gen 3 / 7s Gen 2
            "SM8475" to "V69",
            "SM8450" to "V69",
            "TARO" to "V69",
            "CAPE" to "V69",
            "SM7475" to "V69",
            "SM7550" to "V69",
            "SM7450" to "V69",
            // Snapdragon 888 / 888+ / 870 / 865
            "SM8350" to "V68",
            "LAHAINA" to "V68",
            "SM8250" to "V68",
            "KONA" to "V68"
        )

        // Numeric /sys/devices/soc0/soc_id fallbacks for Qualcomm flagship SoCs.
        private val SOC_ID_TO_HEXAGON: Map<String, Pair<String, String>> = mapOf(
            "660" to ("SM8850" to "V81"),
            "618" to ("SM8750" to "V79"),
            "639" to ("SM8750" to "V79"),
            "557" to ("SM8650" to "V75"),
            "614" to ("SM8635" to "V73"),
            "519" to ("SM8550" to "V73"),
            "536" to ("SM8550" to "V73"),
            "457" to ("SM8450" to "V69"),
            "530" to ("SM8475" to "V69"),
            "415" to ("SM8350" to "V68")
        )

        private val FP16_HEXAGON_ARCHS = setOf("V73", "V75", "V79", "V81")

        @JvmStatic
        fun detectProcessAbi(
            primaryCpuAbi: String? = null,
            nativeLibraryDir: String? = null,
            osArch: String? = null,
            supportedAbis: List<String> = emptyList(),
        ): String {
            fun normalizeAbi(raw: String?): String? = when (raw?.trim()?.lowercase()) {
                "arm64-v8a", "arm64", "aarch64" -> "arm64-v8a"
                "armeabi-v7a", "armeabi", "arm", "armv7l", "armv8l" -> "armeabi-v7a"
                "x86_64", "amd64" -> "x86_64"
                "x86", "i386", "i686" -> "x86"
                else -> null
            }
            normalizeAbi(primaryCpuAbi)?.let { return it }
            if (!nativeLibraryDir.isNullOrBlank()) {
                val lower = nativeLibraryDir.replace('\\', '/').lowercase()
                when {
                    lower.endsWith("/arm64") || lower.contains("/arm64-v8a") -> return "arm64-v8a"
                    lower.endsWith("/x86_64") || lower.contains("/x86_64") -> return "x86_64"
                    lower.endsWith("/arm") || lower.contains("/armeabi-v7a") -> return "armeabi-v7a"
                    lower.endsWith("/x86") || lower.contains("/x86/") -> return "x86"
                }
            }
            normalizeAbi(osArch)?.let { return it }
            return supportedAbis.firstOrNull { normalizeAbi(it) != null }?.let(::normalizeAbi) ?: "arm64-v8a"
        }

        private fun readSystemProperty(key: String): String = try {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""
        } catch (_: Throwable) {
            ""
        }

        @JvmStatic
        @JvmOverloads
        fun detect(context: Context? = null): SingDeviceProfile {
            val socModel = try {
                if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""
            } catch (_: Throwable) {
                ""
            }
            val socManufacturer = try {
                if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else ""
            } catch (_: Throwable) {
                ""
            }
            val board = try { Build.BOARD ?: "" } catch (_: Throwable) { "" }
            val hardware = try { Build.HARDWARE ?: "" } catch (_: Throwable) { "" }
            val model = try { Build.MODEL ?: "" } catch (_: Throwable) { "" }
            val device = try { Build.DEVICE ?: "" } catch (_: Throwable) { "" }
            val deviceAbis = try {
                Build.SUPPORTED_ABIS?.toList().orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            val appInfo = try { context?.applicationInfo } catch (_: Throwable) { null }
            val appPrimaryAbi = try {
                appInfo?.javaClass?.getField("primaryCpuAbi")?.get(appInfo) as? String
            } catch (_: Throwable) {
                null
            }
            val nativeLibDir = try { appInfo?.nativeLibraryDir } catch (_: Throwable) { null }
            val osArch = try { System.getProperty("os.arch") } catch (_: Throwable) { null }
            val nativeBridge = readSystemProperty("ro.dalvik.vm.native.bridge")
            val processAbi = detectProcessAbi(
                primaryCpuAbi = appPrimaryAbi,
                nativeLibraryDir = nativeLibDir,
                osArch = osArch,
                supportedAbis = deviceAbis,
            )
            // Pin the running process ABI exclusively so Houdini/WSA arm64 processes
            // never download or dlopen x86_64 native libraries.
            val effectiveAbis = listOf(processAbi)
            val translatedByAbi = processAbi.startsWith("arm") && deviceAbis.firstOrNull()?.startsWith("x86") == true
            val bridgeActive = nativeBridge.isNotBlank() && nativeBridge != "0"
            val socId = readSysFile("/sys/devices/soc0/soc_id")
            val cpuInfo = readSysFile("/proc/cpuinfo", maxBytes = 8192)
            val cpu7MaxKhz = readSysFile("/sys/devices/system/cpu/cpu7/cpufreq/cpuinfo_max_freq")
                .toLongOrNull() ?: 0L
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            return classify(
                socModel = socModel,
                socManufacturer = socManufacturer,
                board = board,
                hardware = listOf(hardware, model, device).filter(String::isNotBlank).joinToString(" "),
                cpuInfo = cpuInfo,
                socId = socId,
                supportedAbis = effectiveAbis,
                cpuCores = cores,
                primeMaxFreqKhz = cpu7MaxKhz,
                nativeBridgeActive = translatedByAbi || bridgeActive,
            )
        }

        /**
         * Pure-JVM deterministic SoC/ABI classifier (used at runtime and in unit tests).
         */
        @JvmStatic
        @JvmOverloads
        fun classify(
            socModel: String,
            socManufacturer: String = "",
            board: String = "",
            hardware: String = "",
            cpuInfo: String = "",
            socId: String = "",
            supportedAbis: List<String> = listOf("arm64-v8a"),
            cpuCores: Int = 8,
            primeMaxFreqKhz: Long = 0L,
            nativeBridgeActive: Boolean = false
        ): SingDeviceProfile {
            val abis = supportedAbis.ifEmpty { listOf("arm64-v8a") }
            val primaryAbi = abis.first()
            val isArm64 = primaryAbi == "arm64-v8a" || abis.any { it == "arm64-v8a" }

            val combined = listOf(socModel, socManufacturer, board, hardware, cpuInfo)
                .joinToString(" ")
                .uppercase()
            val isEmulatedOrTranslated = nativeBridgeActive ||
                combined.contains("WINDOWS_X86") ||
                combined.contains("SUBSYSTEM FOR ANDROID") ||
                combined.contains("HOUDINI") ||
                combined.contains("NDK_TRANSLATION") ||
                combined.contains("GOLDFISH") ||
                combined.contains("RANCHU") ||
                hardware.trim().equals("windows", ignoreCase = true) ||
                board.trim().equals("windows", ignoreCase = true)

            var matchedSoc: String? = null
            var hexagonArch: String? = null

            for ((token, arch) in SOC_TO_HEXAGON) {
                if (combined.contains(token)) {
                    matchedSoc = token
                    hexagonArch = arch
                    break
                }
            }
            if (hexagonArch == null && socId.isNotBlank()) {
                val mapped = SOC_ID_TO_HEXAGON[socId.trim()]
                if (mapped != null) {
                    matchedSoc = mapped.first
                    hexagonArch = mapped.second
                }
            }

            var matchedMtkToken: String? = null
            var matchedMtkSpec: MediaTekSpec? = null
            if (hexagonArch == null) {
                for ((token, spec) in SOC_TO_MEDIATEK) {
                    if (combined.contains(token)) {
                        matchedMtkToken = token
                        matchedMtkSpec = spec
                        break
                    }
                }
            }

            val isQualcomm = hexagonArch != null ||
                combined.contains("QUALCOMM") ||
                combined.contains("QTI") ||
                combined.contains("QCOM") ||
                combined.contains("SNAPDRAGON") ||
                Regex("\\bSM[0-9]{4}\\b").containsMatchIn(combined)

            val isMediaTek = !isQualcomm && (
                matchedMtkSpec != null ||
                    combined.contains("MEDIATEK") ||
                    combined.contains("MTK") ||
                    combined.contains("DIMENSITY") ||
                    Regex("\\bMT6[0-9]{3}\\b").containsMatchIn(combined)
                )

            val dimensityName = when {
                matchedMtkToken == "MT6989" && primeMaxFreqKhz >= 3_300_000L -> "天玑 9300+"
                matchedMtkSpec != null -> matchedMtkSpec.marketingName
                else -> null
            }
            val apuArch = matchedMtkSpec?.apuArch
            val gpuArch = matchedMtkSpec?.gpuArch
            val isAllBigCore = matchedMtkSpec?.isAllBigCore == true
            val supportsQnnHtp = !isEmulatedOrTranslated && isArm64 && isQualcomm && hexagonArch != null
            val supportsHtpFp16 = supportsQnnHtp && hexagonArch in FP16_HEXAGON_ARCHS
            val supportsMediaTekApu = !isEmulatedOrTranslated && isArm64 && isMediaTek && apuArch != null
            val displaySoc = when {
                socModel.isNotBlank() -> socModel.trim()
                matchedSoc != null -> matchedSoc
                matchedMtkToken != null -> matchedMtkToken
                hardware.isNotBlank() -> hardware.trim()
                board.isNotBlank() -> board.trim()
                else -> "Android ($primaryAbi)"
            }
            val safeCores = cpuCores.coerceAtLeast(1)
            val recommendedThreads = if (matchedMtkToken == "MT6989") {
                4
            } else if (isAllBigCore && safeCores >= 8) {
                6
            } else {
                (safeCores / 2).coerceIn(2, 6)
            }

            return SingDeviceProfile(
                socName = displaySoc,
                primaryAbi = primaryAbi,
                supportedAbis = abis,
                isArm64 = isArm64,
                isQualcomm = isQualcomm,
                hexagonArch = hexagonArch,
                supportsQnnHtp = supportsQnnHtp,
                supportsHtpFp16 = supportsHtpFp16,
                cpuCores = safeCores,
                recommendedThreads = recommendedThreads,
                isMediaTek = isMediaTek,
                dimensityName = dimensityName,
                apuArch = apuArch,
                gpuArch = gpuArch,
                supportsMediaTekApu = supportsMediaTekApu,
                isAllBigCore = isAllBigCore,
                isEmulatedOrTranslated = isEmulatedOrTranslated
            )
        }

        private fun readSysFile(path: String, maxBytes: Int = 256): String {
            return try {
                val f = File(path)
                if (!f.isFile || !f.canRead()) return ""
                f.inputStream().use { input ->
                    val buf = ByteArray(maxBytes)
                    val n = input.read(buf)
                    if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8).trim()
                }
            } catch (_: Throwable) {
                ""
            }
        }
    }
}
