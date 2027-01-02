// Generated from the NeriPlayer USB output-format resolver (GPL-3.0).
// Source pin and extraction recipe: tools/sync_neri_kotlin.py.
package moe.ouom.neriplayer.core.player.usb.sink

internal data class ResolvedUsbOutputFormat(
    val sampleRate: Int,
    val channelCount: Int,
    val bitDepth: Int,
    val subslotBytes: Int,
    val bufferDurationMs: Int,
    val description: String,
    val alternativeSampleRates: List<Int> = emptyList(),
    val allowBitDepthFallback: Boolean = true,
    val alternativeChannelCounts: List<Int> = emptyList()
)

internal object UsbExclusiveOutputFormatResolver {
    internal fun openCandidates(
        preferred: ResolvedUsbOutputFormat
    ): List<ResolvedUsbOutputFormat> {
        val candidates = LinkedHashMap<String, ResolvedUsbOutputFormat>()
        val rateMode = candidateRateMode(preferred.description)
        val bitMode = candidateBitMode(preferred.description)
        val policy = candidatePolicy(preferred.description)
        val allowBitDepthFallback = preferred.allowBitDepthFallback &&
            policy != "system_fallback"
        val candidateRates = buildList {
            add(preferred.sampleRate)
            addAll(preferred.alternativeSampleRates)
        }.filter { it > 0 }.distinct()

        val candidateChannels = (listOf(preferred.channelCount) + preferred.alternativeChannelCounts)
            .filter { it > 0 }.distinct()

        fun addCandidate(sampleRate: Int, bitDepth: Int, subslotBytes: Int, channelCount: Int) {
            val normalizedSubslotBytes = subslotBytes.coerceAtLeast((bitDepth + 7) / 8)
            val candidate = preferred.copy(
                sampleRate = sampleRate,
                channelCount = channelCount,
                bitDepth = bitDepth,
                subslotBytes = normalizedSubslotBytes,
                description = buildDescription(
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                    bitDepth = bitDepth,
                    subslotBytes = normalizedSubslotBytes,
                    rateMode = rateMode,
                    bitMode = bitMode,
                    policy = policy
                )
            )
            candidates.putIfAbsent(candidate.description, candidate)
        }

        val layouts = candidateBitLayouts(preferred, allowBitDepthFallback)
        candidateRates.forEach { sampleRate ->
            layouts.forEach { layout ->
                // 同一采样率和位深下先换声道数，声道不匹配比降采样率代价小
                candidateChannels.forEach { channels ->
                    addCandidate(sampleRate, layout.bitDepth, layout.subslotBytes, channels)
                }
            }
        }
        return candidates.values.toList()
    }

    private data class CandidateBitLayout(val bitDepth: Int, val subslotBytes: Int)

    private fun candidateBitLayouts(
        preferred: ResolvedUsbOutputFormat,
        allowBitDepthFallback: Boolean
    ): List<CandidateBitLayout> {
        val primary: List<CandidateBitLayout>
        val fallback: List<CandidateBitLayout>
        when (preferred.bitDepth) {
            24 -> {
                primary = listOf(
                    CandidateBitLayout(24, preferred.subslotBytes),
                    CandidateBitLayout(24, 4),
                    CandidateBitLayout(24, 3)
                )
                fallback = listOf(CandidateBitLayout(32, 4), CandidateBitLayout(16, 2))
            }
            32 -> {
                primary = listOf(CandidateBitLayout(32, 4))
                fallback = listOf(CandidateBitLayout(24, 3), CandidateBitLayout(24, 4), CandidateBitLayout(16, 2))
            }
            16 -> {
                primary = listOf(CandidateBitLayout(16, 2))
                fallback = listOf(CandidateBitLayout(24, 3), CandidateBitLayout(24, 4), CandidateBitLayout(32, 4))
            }
            else -> return emptyList()
        }
        return if (allowBitDepthFallback) primary + fallback else primary
    }

    private fun candidateRateMode(description: String): String {
        return description.valueAfterDescriptionKey("rateMode") ?: "follow_source"
    }

    private fun candidateBitMode(description: String): String {
        return description.valueAfterDescriptionKey("bitMode") ?: "auto"
    }

    private fun candidatePolicy(description: String): String {
        return description.valueAfterDescriptionKey("policy") ?: "closest_supported"
    }

    private fun String.valueAfterDescriptionKey(key: String): String? {
        val regex = Regex("(?:^|\\s)${Regex.escape(key)}=([^\\s]+)")
        return regex.find(this)?.groupValues?.getOrNull(1)
    }

    private fun buildDescription(
        sampleRate: Int,
        channelCount: Int,
        bitDepth: Int,
        subslotBytes: Int,
        rateMode: String,
        bitMode: String,
        policy: String
    ): String {
        return "rate=$sampleRate channels=$channelCount bits=$bitDepth subslot=$subslotBytes " +
            "rateMode=$rateMode bitMode=$bitMode policy=$policy"
    }

}
