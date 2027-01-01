/*
 * Model catalog metadata reused from Sing for Android / Francasio/sing-android-weights-db
 * (https://github.com/22cms/sing-for-android, GPL-3.0).
 * Extended with exact Git-LFS SHA-256 verification and update discovery for AM++ (2026-12-09).
 */
package com.tcrrry.lyrics.sing

import org.francasio.sing.audio.backend.SingModelSpec
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

enum class SingModelIntegrity {
    MISSING,
    SIZE_MISMATCH,
    CORRUPTED,
    READY
}

data class SingModelVersion @JvmOverloads constructor(
    val precision: String,
    val fileName: String,
    val format: String,
    val sizeBytes: Long,
    val sha256: String,
    val description: String,
    val url: String = SingModelCatalog.HF_BASE_URL + fileName,
    val fallbackUrl: String = ""
) {
    val isOnnx: Boolean get() = format.equals("onnx", ignoreCase = true) || fileName.endsWith(".onnx", true)
    val isMnn: Boolean get() = format.equals("mnn", ignoreCase = true) || fileName.endsWith(".mnn", true)
    val isVinet: Boolean get() = format.equals("vinet", ignoreCase = true) || fileName.endsWith(".vinet", true)
    val sizeMb: Double get() = sizeBytes.toDouble() / (1024.0 * 1024.0)

    val engineKey: String
        get() = when {
            isVinet -> "native"
            isMnn -> "mnn"
            else -> "onnx"
        }

    val engineBadge: String
        get() = when {
            isVinet -> "Native"
            isMnn -> "MNN"
            else -> "ONNX"
        }

    val precisionBadge: String
        get() = precision.uppercase()

    val shortDisplayTitle: String
        get() = when {
            isVinet -> "Native NEON (FP32)"
            precision.equals("qdq16", ignoreCase = true) -> "$engineBadge INT16 QDQ"
            precision.equals("int8", ignoreCase = true) -> "$engineBadge INT8 (低负载)"
            else -> "$engineBadge ${precision.uppercase()}"
        }

    val sizeFormatted: String
        get() = if (sizeBytes > 0L) String.format(java.util.Locale.US, "%.1f MB", sizeMb) else "未知大小"
}

data class SingModelEntry(
    val id: String,
    val name: String,
    val description: String,
    val fftSize: Int,
    val numBins: Int,
    val compensation: Float,
    val isInstrumental: Boolean,
    val isTimeDomain: Boolean,
    val isVrModel: Boolean,
    val keepsBackingVocals: Boolean,
    val blockSize: Int,
    val sampleRate: Int,
    val versions: List<SingModelVersion>
) {
    val isDefaultModel: Boolean
        get() = id.equals("uvr_mdxnet_1", ignoreCase = true)

    val isPureVocalRecommended: Boolean
        get() = id.equals("uvr_mdxnet_voc_ft", ignoreCase = true)

    val isViNNetModel: Boolean
        get() = isTimeDomain || id.startsWith("apple_sing", ignoreCase = true) ||
            versions.any { it.isVinet }

    val familyName: String
        get() = when {
            isViNNetModel -> "Vi-NNet"
            isVrModel -> "VR 3-Band"
            else -> "MDX-NET"
        }

    val targetStemKey: String
        get() = if (isInstrumental) "instrumental" else "vocal"

    val targetStemLabel: String
        get() = if (isInstrumental) "伴奏输出" else "人声输出"
    fun toModelSpec(version: SingModelVersion): SingModelSpec = SingModelSpec(
        id = id,
        name = name,
        fileName = version.fileName,
        precision = version.precision,
        fftSize = fftSize,
        numBins = numBins,
        compensation = compensation,
        isInstrumental = isInstrumental,
        isTimeDomain = isTimeDomain,
        isVrModel = isVrModel,
        isNativeEngine = version.isVinet,
        isMnnEngine = version.isMnn,
        blockSize = blockSize,
        sampleRate = sampleRate
    )
}

data class SingCatalogSnapshot(
    val version: Int,
    val models: List<SingModelEntry>
) {
    fun findModel(modelId: String): SingModelEntry? =
        models.firstOrNull { it.id == modelId }

    fun findVersion(modelId: String, fileName: String): SingModelVersion? =
        findModel(modelId)?.versions?.firstOrNull { it.fileName == fileName }
}

/**
 * Authoritative Sing model catalog (upstream v3, retaining all 6 models / 23 files including
 * `apple_sing` / `vi_nnet_fp32.vinet`) with exact Git-LFS SHA-256 digests and sizes.
 */
object SingModelCatalog {
    const val CATALOG_VERSION = 3
    const val HF_BASE_URL = "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/"
    const val REMOTE_CATALOG_URL = HF_BASE_URL + "models.json"
    const val REMOTE_LFS_TREE_URL = "https://huggingface.co/api/models/Francasio/sing-android-weights-db/tree/main"

    @JvmField
    val CURATED_MODEL_IDS: List<String> = listOf(
        "uvr_mdxnet_1",
        "uvr_mdxnet_kara_2",
        "apple_sing",
        "uvr_mdxnet_voc_ft",
        "kim_vocal_2"
    )

    @JvmStatic
    fun isCuratedModel(modelId: String): Boolean =
        CURATED_MODEL_IDS.any { it.equals(modelId, ignoreCase = true) }

    /**
     * Filters catalog models for the settings UI: always shows the 5 curated mainline models
     * (in curated priority order, pinning 9703 first), plus any legacy model that is currently
     * selected or already has a local/reused file on disk.
     */
    @JvmStatic
    fun visibleModelsForUi(
        models: List<SingModelEntry>,
        selectedModelId: String,
        hasLocalFiles: (SingModelEntry) -> Boolean = { false }
    ): List<SingModelEntry> {
        val byId = LinkedHashMap<String, SingModelEntry>(models.size)
        for (m in models) {
            byId.putIfAbsent(m.id.lowercase(), m)
        }
        val out = ArrayList<SingModelEntry>(models.size)
        val seen = HashSet<String>()
        for (curatedId in CURATED_MODEL_IDS) {
            val match = byId[curatedId] ?: continue
            out.add(match)
            seen.add(match.id.lowercase())
        }
        for (m in models) {
            val key = m.id.lowercase()
            if (key in seen) continue
            if (m.id.equals(selectedModelId, ignoreCase = true) || hasLocalFiles(m)) {
                out.add(m)
                seen.add(key)
            }
        }
        return out
    }

    /**
     * Picks the single version shown in simple mode for [model]:
     * prefers the currently selected version, then an already-local version,
     * then the device-recommended downloadable version.
     */
    @JvmStatic
    fun primaryDisplayVersion(
        model: SingModelEntry,
        profile: SingDeviceProfile,
        target: SingConfig.HardwareTarget,
        selectedModelId: String,
        selectedVersionFile: String,
        isLocalVersion: (SingModelVersion) -> Boolean = { false }
    ): SingModelVersion? {
        if (model.versions.isEmpty()) return null
        if (model.id.equals(selectedModelId, ignoreCase = true) && selectedVersionFile.isNotBlank()) {
            model.versions.firstOrNull { it.fileName == selectedVersionFile }?.let { return it }
        }
        val recommended = selectRecommendedVersion(model, profile, target)
        if (isLocalVersion(recommended)) return recommended
        model.versions.firstOrNull { isLocalVersion(it) }?.let { return it }
        if (recommended.url.isNotBlank()) return recommended
        return model.versions.firstOrNull { it.url.isNotBlank() } ?: recommended
    }

    /**
     * Returns versions shown in the expanded advanced format/precision list, hiding
     * dead-URL placeholders unless the user already selected or has them locally.
     */
    @JvmStatic
    fun advancedDisplayVersions(
        model: SingModelEntry,
        selectedModelId: String,
        selectedVersionFile: String,
        isLocalVersion: (SingModelVersion) -> Boolean = { false }
    ): List<SingModelVersion> =
        model.versions.filter { ver ->
            ver.url.isNotBlank() ||
                (model.id.equals(selectedModelId, ignoreCase = true) && ver.fileName == selectedVersionFile) ||
                isLocalVersion(ver)
        }

    val KNOWN_SHA256: Map<String, Pair<Long, String>> = linkedMapOf(
        "UVR_MDXNET_1_9703_qdq16.onnx" to (14953687L to "c19f65e7dffc1491649b2db28840c68fc0605bf1c4a0be2ea363b36f2d68c982"),
        "UVR_MDXNET_1_9703_fp16.onnx" to (14871285L to "05cf0ad7faec2ef445bba2ded5278cc8140a328cfae24738989490ddefdf6a54"),
        "UVR_MDXNET_1_9703.onnx" to (29704436L to "e02220e80d8253f4c2209f8924298b2b686bbdf2868b788ff5500fb9bd94aadc"),
        "UVR_MDXNET_1_9703_fp16.mnn" to (14927872L to "a044b896bf031d19bed7ea93ac0899c29a2e86c35be2410a33608b991d677084"),
        "UVR_MDXNET_1_9703_fp32.mnn" to (29734476L to "026536bc24cde0401901aab31bca7da1cb5e21ba7cfbaf03349f44f7f582e787"),

        "Kim_Inst_qdq16.onnx" to (33479205L to "478d4bed56aab22174eb7543681f9507f5546ebf822c88974842164f8a2d1b58"),
        "Kim_Inst_fp16.onnx" to (33398745L to "e4570660715266d13a9a06c1a54e9d2075b9393da1cc73807cc786f5fe6ff458"),
        "Kim_Inst.onnx" to (66759214L to "86b1940e7122fbdd2beadc65507cbff6c352d79012a8a7e60d56db98532af5f7"),
        "Kim_Inst_fp16.mnn" to (33475920L to "85bc4f6930745eef6241849f1e1dfb514e5b2d969fb80e4f796fa5ed1b8ece76"),
        "Kim_Inst_fp32.mnn" to (66794140L to "19bde1312304356d1d7ad1ec025e820e2f173a3765567f5fd3fbd1ab66e92080"),

        "12_SP-UVR-3B-44100_qdq16.onnx" to (16055020L to "d84131e0412e18903c18fc8064847e7c3b1eb37f735e7cbff5427f6032b6abf2"),
        "12_SP-UVR-3B-44100_fp16.onnx" to (15913584L to "6626d1ce1eaf0a38699b1f737a1f6876764459aa1de9bc84e6cebc8ca4b44f87"),
        "12_SP-UVR-3B-44100.onnx" to (31710459L to "e32eb6dd0222833709165ca5dc1487a8b9458fb9f31dbc713b3ca01ae2ea7a50"),
        "12_SP-UVR-3B-44100_fp16.mnn" to (15908948L to "18bb122b20a05b15ce49d8970c9bb88affdcb203e6de391aef49316290beb2cd"),

        "UVR_MDXNET_KARA_qdq16.onnx" to (14953986L to "b51524d17f4364646848a48befcf028071c9aac266a98adf6b59fca63068cb45"),
        "UVR_MDXNET_KARA_fp16.onnx" to (14871587L to "518a6c27aa189cc872c5c3b3644c04d12531dd2e8480a7616bf949ae0b9a846f"),
        "UVR_MDXNET_KARA.onnx" to (29704738L to "4e1cddd765cac6a55785cf28938d02b4ca100cf9ad84d9d86ff1118a50fff8fe"),
        "UVR_MDXNET_KARA_fp16.mnn" to (14928548L to "a7295694e200faefb241d751fed676249e63fc193f0d358c78995f59b5385377"),

        "UVR_MDXNET_KARA_2_qdq16.onnx" to (26493259L to "cb9eb6d44bcf70431c09ad9d36cd31eff8818c4bbf52450d3921cda81e9fa4cb"),
        "UVR_MDXNET_KARA_2_fp16.onnx" to (26412801L to "2bebf0b77b3347e0e44cad872e352ca9ae82204244aa47f513de4e04a8f866f9"),
        "UVR_MDXNET_KARA_2.onnx" to (52787030L to "c05b3b7a3ab73362c85511dd0386ad173f28570e23ce1d8d3f87391396a85c08"),
        "UVR_MDXNET_KARA_2_fp16.mnn" to (26472360L to "2a771920eea255fe1b43ee9b1a860af3fc7b436cfe7f891b8279c45b7ed50a4f"),

        "UVR-MDX-NET-Voc_FT.onnx" to (66762490L to "534b2070fcc7df514b13ef660dc8cbb328679c2374d04354a5c42bb14ecce111"),
        "UVR-MDX-NET-Voc_FT_fp16.mnn" to (33475924L to "05620ace119e41ee9329ab868392207d17f59db59d7279544c15c6c01baed6ce"),
        "UVR-MDX-NET-Voc_FT_int8.mnn" to (16996868L to "371c3f43f540db55aba76fc7d3cee1acf38b3e79f570baca2649ba6b82d547b4"),
        "Kim_Vocal_2.onnx" to (66759214L to "ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b"),
        "Kim_Vocal_2_fp16.mnn" to (33475924L to "70cc41b916bcc84b4e31d8ffddf4601843a3488c520daff5565ac5ca7dc0b94b"),
        "Kim_Vocal_2_int8.mnn" to (16996868L to "506372fabe9b8fad5a2776f5ed93a316c363c529f4e788aa397d99aedffdd520"),

        "vi_nnet_fp32.vinet" to (30386316L to "0a88d710faad69d24b45a77d2ffadb55b9ef2982cf9af0c7c57606643aec8a29")
    )

    private fun ver(
        precision: String,
        fileName: String,
        format: String,
        description: String,
        url: String = HF_BASE_URL + fileName,
        fallbackUrl: String = ""
    ): SingModelVersion {
        val meta = KNOWN_SHA256[fileName] ?: (0L to "")
        return SingModelVersion(
            precision = precision,
            fileName = fileName,
            format = format,
            sizeBytes = meta.first,
            sha256 = meta.second,
            description = description,
            url = url,
            fallbackUrl = fallbackUrl
        )
    }

    @JvmStatic
    fun builtInCatalog(): SingCatalogSnapshot = SingCatalogSnapshot(
        version = CATALOG_VERSION,
        models = listOf(
            SingModelEntry(
                id = "uvr_mdxnet_1",
                name = "UVR-MDX-NET 1 9703",
                description = "默认推荐 · 全能主力，底噪极低、算力轻，稳跑高质量 2× / 极致 4×",
                fftSize = 6144,
                numBins = 2048,
                compensation = 1.035f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "UVR_MDXNET_1_9703_fp16.onnx", "onnx", "ONNX FP16（骁龙 8 Gen 2/3/Elite/小米 17 NPU 推荐）"),
                    ver("qdq16", "UVR_MDXNET_1_9703_qdq16.onnx", "onnx", "ONNX INT16 QDQ（骁龙 888/8 Gen 1 NPU）"),
                    ver("fp32", "UVR_MDXNET_1_9703.onnx", "onnx", "ONNX FP32（CPU XNNPACK 通用回退）"),
                    ver("fp16", "UVR_MDXNET_1_9703_fp16.mnn", "mnn", "MNN FP16（GPU OpenCL/Vulkan 加速）"),
                    ver("fp32", "UVR_MDXNET_1_9703_fp32.mnn", "mnn", "MNN FP32（高精度 GPU/CPU）")
                )
            ),
            SingModelEntry(
                id = "uvr_mdxnet_kara_2",
                name = "UVR-MDX-NET Karaoke 2",
                description = "卡拉 OK 专用 · 消除主唱同时保留自然和声与伴唱",
                fftSize = 7680,
                numBins = 3072,
                compensation = 1.035f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = true,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "UVR_MDXNET_KARA_2_fp16.onnx", "onnx", "ONNX FP16（高通 NPU 推荐）"),
                    ver("qdq16", "UVR_MDXNET_KARA_2_qdq16.onnx", "onnx", "ONNX INT16 QDQ"),
                    ver("fp32", "UVR_MDXNET_KARA_2.onnx", "onnx", "ONNX FP32（CPU XNNPACK 回退）"),
                    ver("fp16", "UVR_MDXNET_KARA_2_fp16.mnn", "mnn", "MNN FP16（GPU 加速）")
                )
            ),
            SingModelEntry(
                id = "apple_sing",
                name = "Apple Sing (Vi-NNet 原生参考引擎)",
                description = "极速低延迟（约 0.37 秒缓冲）· 纯 CPU 轻量运行，老设备兜底",
                fftSize = 0,
                numBins = 0,
                compensation = 1.0f,
                isInstrumental = false,
                isTimeDomain = true,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 4096,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp32", "vi_nnet_fp32.vinet", "vinet", "Native NEON FP32（无需 NPU，极低启动延迟）")
                )
            ),
            SingModelEntry(
                id = "kim_inst",
                name = "Kim Instrumental",
                description = "高质量伴奏提取模型，人声消除更干净（计算量较大）",
                fftSize = 7680,
                numBins = 3072,
                compensation = 1.035f,
                isInstrumental = true,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "Kim_Inst_fp16.onnx", "onnx", "ONNX FP16（高通 NPU 旗舰推荐）"),
                    ver("qdq16", "Kim_Inst_qdq16.onnx", "onnx", "ONNX INT16 QDQ（旧款高通 NPU）"),
                    ver("fp32", "Kim_Inst.onnx", "onnx", "ONNX FP32（CPU XNNPACK 回退）"),
                    ver("fp16", "Kim_Inst_fp16.mnn", "mnn", "MNN FP16（GPU OpenCL/Vulkan 加速）"),
                    ver("fp32", "Kim_Inst_fp32.mnn", "mnn", "MNN FP32（高精度 GPU/CPU）")
                )
            ),
            SingModelEntry(
                id = "uvr_mdxnet_voc_ft",
                name = "UVR-MDX-NET Voc FT (纯人声旗舰)",
                description = "高带宽直出纯人声专精模型（3072 bins / 17.64 kHz），精细微调去伴奏残留，干听清唱首选",
                fftSize = 7680,
                numBins = 3072,
                compensation = 1.021f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver(
                        precision = "int8",
                        fileName = "UVR-MDX-NET-Voc_FT_int8.mnn",
                        format = "mnn",
                        description = "MNN INT8 权重量化（16 MB 体积减半、纯 CPU 低负载、0% GPU 占用，37.4 dB 近无损，天玑全大核最省电首选）",
                        url = ""
                    ),
                    ver(
                        precision = "fp16",
                        fileName = "UVR-MDX-NET-Voc_FT_fp16.mnn",
                        format = "mnn",
                        description = "MNN FP16（天玑 Immortalis-G720 / 移动 GPU OpenCL 极速加速，干听纯人声最佳）",
                        url = ""
                    ),
                    ver(
                        precision = "fp32",
                        fileName = "UVR-MDX-NET-Voc_FT.onnx",
                        format = "onnx",
                        description = "ONNX FP32（XNNPACK 全大核 / 兼容备用，直出高纯净纯人声）",
                        url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR-MDX-NET-Voc_FT.onnx",
                        fallbackUrl = "https://huggingface.co/Politrees/UVR_resources/resolve/main/models/MDXNet/UVR-MDX-NET-Voc_FT.onnx"
                    )
                )
            ),
            SingModelEntry(
                id = "kim_vocal_2",
                name = "Kim Vocal 2 (自然纯人声)",
                description = "自然饱满人声直出模型（3072 bins / 17.64 kHz），齿音与泛音更柔和，伪影极少",
                fftSize = 7680,
                numBins = 3072,
                compensation = 1.009f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver(
                        precision = "int8",
                        fileName = "Kim_Vocal_2_int8.mnn",
                        format = "mnn",
                        description = "MNN INT8 权重量化（16 MB 体积减半、纯 CPU 低负载、0% GPU 占用，自然温润纯人声首选）",
                        url = ""
                    ),
                    ver(
                        precision = "fp16",
                        fileName = "Kim_Vocal_2_fp16.mnn",
                        format = "mnn",
                        description = "MNN FP16（天玑 Immortalis-G720 / 移动 GPU OpenCL 极速加速，人声更温润自然）",
                        url = ""
                    ),
                    ver(
                        precision = "fp32",
                        fileName = "Kim_Vocal_2.onnx",
                        format = "onnx",
                        description = "ONNX FP32（XNNPACK 全大核 / 兼容备用，人声更温润自然）",
                        url = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/Kim_Vocal_2.onnx",
                        fallbackUrl = "https://huggingface.co/Politrees/UVR_resources/resolve/main/models/MDXNet/Kim_Vocal_2.onnx"
                    )
                )
            ),
            SingModelEntry(
                id = "vr_3b_44100",
                name = "12_SP-UVR-3B (VR 3-Band)",
                description = "3 频段 VR 架构分离模型，人声细节自然、伪影极少",
                fftSize = 768,
                numBins = 769,
                compensation = 1.0f,
                isInstrumental = false,
                isTimeDomain = false,
                isVrModel = true,
                keepsBackingVocals = false,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "12_SP-UVR-3B-44100_fp16.onnx", "onnx", "ONNX FP16（高通 NPU 推荐）"),
                    ver("qdq16", "12_SP-UVR-3B-44100_qdq16.onnx", "onnx", "ONNX INT16 QDQ（旧款高通 NPU）"),
                    ver("fp32", "12_SP-UVR-3B-44100.onnx", "onnx", "ONNX FP32（CPU XNNPACK 回退）"),
                    ver("fp16", "12_SP-UVR-3B-44100_fp16.mnn", "mnn", "MNN FP16（GPU OpenCL/Vulkan 加速）")
                )
            ),
            SingModelEntry(
                id = "uvr_mdxnet_kara",
                name = "UVR-MDX-NET Karaoke",
                description = "卡拉 OK 专用模型，消除主唱并保留和声/伴唱",
                fftSize = 6144,
                numBins = 2048,
                compensation = 1.035f,
                isInstrumental = true,
                isTimeDomain = false,
                isVrModel = false,
                keepsBackingVocals = true,
                blockSize = 0,
                sampleRate = 44100,
                versions = listOf(
                    ver("fp16", "UVR_MDXNET_KARA_fp16.onnx", "onnx", "ONNX FP16（高通 NPU 推荐）"),
                    ver("qdq16", "UVR_MDXNET_KARA_qdq16.onnx", "onnx", "ONNX INT16 QDQ"),
                    ver("fp32", "UVR_MDXNET_KARA.onnx", "onnx", "ONNX FP32（CPU XNNPACK 回退）"),
                    ver("fp16", "UVR_MDXNET_KARA_fp16.mnn", "mnn", "MNN FP16（GPU 加速）")
                )
            )
        )
    )

    /**
     * Parses remote HuggingFace `models.json` and merges known or remote-provided SHA-256 digests.
     */
    @JvmStatic
    fun parseCatalogJson(
        jsonText: String,
        lfsChecksums: Map<String, Pair<Long, String>> = emptyMap()
    ): SingCatalogSnapshot {
        val root = MinimalJson.parseObject(jsonText)
        val version = root.intOr("version", CATALOG_VERSION)
        val modelsArr = root.listOrEmpty("models")
        val builtInById = builtInCatalog().models.associateBy { it.id }
        val entries = ArrayList<SingModelEntry>(modelsArr.size)
        for (rawModel in modelsArr) {
            val obj = rawModel as? Map<*, *> ?: continue
            val networkType = obj.strOr("networkType", "").trim()
            if (networkType.equals("band_scnet", ignoreCase = true)) continue
            val id = obj.strOr("id", "").trim()
            if (id.isEmpty()) continue
            val fallback = builtInById[id]
            val versionsArr = obj.listOrEmpty("versions")
            val versions = ArrayList<SingModelVersion>(versionsArr.size)
            for (rawVer in versionsArr) {
                val vObj = rawVer as? Map<*, *> ?: continue
                val fileName = vObj.strOr("file", vObj.strOr("fileName", "")).trim()
                if (fileName.isEmpty()) continue
                val fmt = vObj.strOr("format", "").trim().ifEmpty {
                    when {
                        fileName.endsWith(".mnn", true) -> "mnn"
                        fileName.endsWith(".vinet", true) -> "vinet"
                        else -> "onnx"
                    }
                }
                val lfs = lfsChecksums[fileName] ?: KNOWN_SHA256[fileName]
                val sizeBytes = vObj.longOr("sizeBytes", 0L).takeIf { it > 0L }
                    ?: lfs?.first
                    ?: (vObj.doubleOr("sizeMb", 0.0) * 1024.0 * 1024.0).toLong()
                val sha256 = vObj.strOr("sha256", "").trim().lowercase()
                    .ifEmpty { lfs?.second ?: "" }
                val url = vObj.strOr("url", "").trim().ifEmpty { HF_BASE_URL + fileName }
                versions.add(
                    SingModelVersion(
                        precision = vObj.strOr("precision", "fp32").trim(),
                        fileName = fileName,
                        format = fmt,
                        sizeBytes = sizeBytes,
                        sha256 = sha256,
                        description = vObj.strOr("description", "").trim(),
                        url = url
                    )
                )
            }
            if (versions.isEmpty()) continue
            entries.add(
                SingModelEntry(
                    id = id,
                    name = obj.strOr("name", fallback?.name ?: id),
                    description = obj.strOr("description", fallback?.description ?: ""),
                    fftSize = obj.intOr("fftSize", fallback?.fftSize ?: 6144),
                    numBins = obj.intOr("numBins", fallback?.numBins ?: 2048),
                    compensation = obj.doubleOr("compensation", (fallback?.compensation ?: 1.035f).toDouble()).toFloat(),
                    isInstrumental = obj.boolOr("isInstrumental", fallback?.isInstrumental ?: false),
                    isTimeDomain = obj.boolOr("isTimeDomain", fallback?.isTimeDomain ?: false),
                    isVrModel = obj.boolOr("isVrModel", fallback?.isVrModel ?: false),
                    keepsBackingVocals = obj.boolOr("keepsBackingVocals", fallback?.keepsBackingVocals ?: false),
                    blockSize = obj.intOr("blockSize", fallback?.blockSize ?: 0),
                    sampleRate = obj.intOr("sampleRate", fallback?.sampleRate ?: 44100),
                    versions = versions
                )
            )
        }
        return SingCatalogSnapshot(version, entries)
    }

    @JvmStatic
    fun mergeBuiltInSpecialists(snapshot: SingCatalogSnapshot): SingCatalogSnapshot {
        val existingIds = snapshot.models.mapTo(HashSet()) { it.id }
        val builtInSpecialists = builtInCatalog().models.filter {
            (it.id == "uvr_mdxnet_voc_ft" || it.id == "kim_vocal_2") && it.id !in existingIds
        }
        if (builtInSpecialists.isEmpty()) return snapshot
        return snapshot.copy(models = snapshot.models + builtInSpecialists)
    }

    /**
     * Parses HuggingFace `/api/models/.../tree/main` JSON array to extract exact LFS SHA-256 and byte sizes.
     */
    @JvmStatic
    fun parseLfsTreeJson(jsonText: String): Map<String, Pair<Long, String>> {
        val arr = MinimalJson.parseArray(jsonText)
        val out = LinkedHashMap<String, Pair<Long, String>>()
        for (rawItem in arr) {
            val item = rawItem as? Map<*, *> ?: continue
            val path = item.strOr("path", "").trim()
            val lfs = item["lfs"] as? Map<*, *> ?: continue
            val oid = lfs.strOr("oid", "").trim().lowercase()
            val size = lfs.longOr("size", 0L)
            if (path.isNotEmpty() && oid.length == 64 && size > 0L) {
                out[path] = size to oid
            }
        }
        return out
    }

    private fun Map<*, *>.strOr(key: String, def: String): String =
        (this[key] as? String) ?: def

    private fun Map<*, *>.intOr(key: String, def: Int): Int =
        (this[key] as? Number)?.toInt() ?: def

    private fun Map<*, *>.longOr(key: String, def: Long): Long =
        (this[key] as? Number)?.toLong() ?: def

    private fun Map<*, *>.doubleOr(key: String, def: Double): Double =
        (this[key] as? Number)?.toDouble() ?: def

    private fun Map<*, *>.boolOr(key: String, def: Boolean): Boolean =
        (this[key] as? Boolean) ?: def

    private fun Map<*, *>.listOrEmpty(key: String): List<*> =
        (this[key] as? List<*>) ?: emptyList<Any?>()

    /** Minimal zero-dependency RFC-8259 JSON parser (works identically on Android and pure JVM). */
    private object MinimalJson {
        fun parseObject(text: String): Map<String, Any?> {
            val p = Parser(text)
            val v = p.parseValue()
            @Suppress("UNCHECKED_CAST")
            return v as? Map<String, Any?> ?: throw IllegalArgumentException("Expected JSON object")
        }

        fun parseArray(text: String): List<Any?> {
            val p = Parser(text)
            val v = p.parseValue()
            return v as? List<Any?> ?: throw IllegalArgumentException("Expected JSON array")
        }

        private class Parser(private val s: String) {
            private var pos = 0

            fun parseValue(): Any? {
                skipWs()
                if (pos >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
                return when (val c = s[pos]) {
                    '{' -> parseObj()
                    '[' -> parseArr()
                    '"' -> parseStr()
                    't' -> { expect("true"); true }
                    'f' -> { expect("false"); false }
                    'n' -> { expect("null"); null }
                    '-', in '0'..'9' -> parseNum()
                    else -> throw IllegalArgumentException("Unexpected JSON char '$c' at $pos")
                }
            }

            private fun parseObj(): Map<String, Any?> {
                pos++ // '{'
                skipWs()
                val map = LinkedHashMap<String, Any?>()
                if (pos < s.length && s[pos] == '}') { pos++; return map }
                while (true) {
                    skipWs()
                    val key = parseStr()
                    skipWs()
                    if (pos >= s.length || s[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                    pos++
                    map[key] = parseValue()
                    skipWs()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated object")
                    when (s[pos++]) {
                        '}' -> return map
                        ',' -> continue
                        else -> throw IllegalArgumentException("Expected ',' or '}' at ${pos - 1}")
                    }
                }
            }

            private fun parseArr(): List<Any?> {
                pos++ // '['
                skipWs()
                val list = ArrayList<Any?>()
                if (pos < s.length && s[pos] == ']') { pos++; return list }
                while (true) {
                    list.add(parseValue())
                    skipWs()
                    if (pos >= s.length) throw IllegalArgumentException("Unterminated array")
                    when (s[pos++]) {
                        ']' -> return list
                        ',' -> continue
                        else -> throw IllegalArgumentException("Expected ',' or ']' at ${pos - 1}")
                    }
                }
            }

            private fun parseStr(): String {
                if (pos >= s.length || s[pos] != '"') throw IllegalArgumentException("Expected '\"' at $pos")
                pos++
                val sb = StringBuilder()
                while (pos < s.length) {
                    val c = s[pos++]
                    if (c == '"') return sb.toString()
                    if (c == '\\') {
                        if (pos >= s.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = s[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                }
                throw IllegalArgumentException("Unterminated string")
            }

            private fun parseNum(): Number {
                val start = pos
                if (s[pos] == '-') pos++
                var isFloat = false
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos < s.length && s[pos] == '.') {
                    isFloat = true; pos++
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                    isFloat = true; pos++
                    if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                    while (pos < s.length && s[pos] in '0'..'9') pos++
                }
                val token = s.substring(start, pos)
                return if (isFloat) token.toDouble() else token.toLong()
            }

            private fun expect(lit: String) {
                if (!s.startsWith(lit, pos)) throw IllegalArgumentException("Expected $lit at $pos")
                pos += lit.length
            }

            private fun skipWs() {
                while (pos < s.length && s[pos] <= ' ') pos++
            }
        }
    }

    /**
     * Picks the best variant of [model] for [profile] and [target].
     */
    @JvmStatic
    fun selectRecommendedVersion(
        model: SingModelEntry,
        profile: SingDeviceProfile,
        target: SingConfig.HardwareTarget
    ): SingModelVersion {
        if (model.versions.size == 1) return model.versions.first()
        fun find(format: String, precision: String): SingModelVersion? =
            model.versions.firstOrNull {
                it.format.equals(format, true) && it.precision.equals(precision, true)
            }

        return when (target) {
            SingConfig.HardwareTarget.NPU -> {
                if (profile.supportsHtpFp16) {
                    find("onnx", "fp16") ?: find("onnx", "qdq16") ?: find("onnx", "fp32")
                } else {
                    find("onnx", "qdq16") ?: find("onnx", "fp16") ?: find("onnx", "fp32")
                }
            }
            SingConfig.HardwareTarget.GPU -> {
                find("mnn", "fp16") ?: find("mnn", "fp32") ?: find("onnx", "fp32")
            }
            SingConfig.HardwareTarget.NNAPI -> {
                find("onnx", "fp16") ?: find("onnx", "fp32") ?: find("mnn", "fp16")
            }
            SingConfig.HardwareTarget.CPU -> {
                find("vinet", "fp32") ?: find("onnx", "fp32") ?: find("mnn", "fp32")
            }
            SingConfig.HardwareTarget.AUTO -> {
                when {
                    profile.supportsHtpFp16 -> find("onnx", "fp16") ?: find("onnx", "qdq16")
                    profile.supportsQnnHtp -> find("onnx", "qdq16") ?: find("onnx", "fp16")
                    else -> find("mnn", "fp16") ?: find("onnx", "fp32") ?: find("vinet", "fp32")
                }
            }
        } ?: model.versions.first()
    }

    @JvmStatic
    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @JvmStatic
    fun verifyIntegrity(file: File, version: SingModelVersion): SingModelIntegrity {
        if (!file.isFile || file.length() <= 0L) return SingModelIntegrity.MISSING
        if (version.sizeBytes > 0L && file.length() != version.sizeBytes) {
            return SingModelIntegrity.SIZE_MISMATCH
        }
        if (version.sha256.isNotBlank()) {
            val actual = try {
                computeSha256(file)
            } catch (_: Throwable) {
                return SingModelIntegrity.CORRUPTED
            }
            if (!actual.equals(version.sha256, ignoreCase = true)) {
                return SingModelIntegrity.CORRUPTED
            }
        }
        return SingModelIntegrity.READY
    }
}
