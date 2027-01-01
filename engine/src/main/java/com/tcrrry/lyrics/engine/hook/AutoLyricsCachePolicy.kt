package com.tcrrry.lyrics.engine.hook

import java.security.MessageDigest

/** Stamp rendered TTML with its actual settings, not a permanently disabling flag. */
internal class AutoLyricsCachePolicy(qualityFirst: Boolean, smoothShortUnits: Boolean, options: String,
    private val legacy: (() -> Sequence<AutoLyricsCachePolicy>)? = null,
) {
    private val hash = MessageDigest.getInstance("SHA-256")
        .digest("$qualityFirst|$smoothShortUnits|$options".toByteArray(Charsets.UTF_8))
        .joinToString("") { ((it.toInt() and 255) + 256).toString(16).substring(1) }
    private val marker = "<!--tcrrry-cache-policy-v1:$hash-->"
    fun matches(ttml: String): Boolean = marker in ttml.take(HEADER_SCAN_CHARS)
    fun accepts(ttml: String): Boolean {
        val header = ttml.take(HEADER_SCAN_CHARS)
        if (marker in header) return true
        if (!markerPattern.containsMatchIn(header)) return false
        return legacy?.invoke()?.any { it.matches(header) } == true
    }
    fun stamp(ttml: String): String = insertHeaderComment(strip(ttml), marker)

    companion object {
        private const val HEADER_SCAN_CHARS = 8192
        private val markerPattern = Regex("<!--tcrrry-cache-policy-v1:[0-9a-f]{64}-->")
        private val sourcePattern = Regex("<!--tcrrry-cache-source:(.*?)-->")
        private val enrichmentPattern = Regex("<!--tcrrry-enrichment-complete=(true|false)-->")

        private fun insertHeaderComment(ttml: String, comment: String): String {
            val declarationEnd = if (ttml.startsWith("<?xml")) (ttml.indexOf("?>") + 2).coerceAtLeast(0) else 0
            return ttml.take(declarationEnd) + comment + ttml.drop(declarationEnd)
        }

        fun strip(ttml: String): String = markerPattern.replace(ttml, "")

        // Source, settings stamp and background completion are bookkeeping.
        // Keep timing, ruby, translations and all presentation flags byte-exact.
        fun parseIdentity(ttml: String): String {
            if ("<!--tcrrry-" !in ttml) return ttml
            return enrichmentPattern.replace(sourcePattern.replace(strip(ttml), ""), "")
        }

        fun stampSource(ttml: String, source: String): String {
            val clean = sourcePattern.replace(ttml, "")
            val safe = source.replace("-->", "").replace("\n", "").replace("\r", "")
            return insertHeaderComment(clean, "<!--tcrrry-cache-source:$safe-->")
        }

        fun readSource(ttml: String): String? =
            sourcePattern.find(ttml.take(HEADER_SCAN_CHARS))?.groupValues?.get(1)?.takeIf(String::isNotBlank)

        fun stampEnrichmentComplete(ttml: String, complete: Boolean): String {
            val clean = enrichmentPattern.replace(ttml, "")
            return insertHeaderComment(clean, "<!--tcrrry-enrichment-complete=$complete-->")
        }

        private val body = Regex("(?is)<body\\b[^>]*>.*?</body\\s*>")

        fun keepTranslatedDocument(previous: String, incoming: String): Boolean {
            val source = readSource(incoming) ?: return false
            if (source != readSource(previous)) return false
            val pending = isEnrichmentIncomplete(incoming) || !TranslationOutcomeCache.canReuse(incoming, true)
            if (!pending) return false
            val previousBody = body.find(previous)?.value ?: return false
            if (previousBody != body.find(incoming)?.value) return false
            val previousRows = TtmlSubtitleTrack.subtitleValues(previous).keys
            val incomingRows = TtmlSubtitleTrack.subtitleValues(incoming).keys
            return previousRows.size > incomingRows.size && previousRows.containsAll(incomingRows)
        }

        fun isEnrichmentIncomplete(ttml: String): Boolean =
            enrichmentPattern.find(ttml.take(HEADER_SCAN_CHARS))?.groupValues?.get(1) == "false"
    }
}
