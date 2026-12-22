package com.tcrrry.lyrics.engine.metadata

import java.text.Normalizer
import java.util.Locale

internal enum class MediaTextRole {
    SONG,
    ARTIST,
}

internal data class SubtitleSegment(
    val prefix: String,
    val core: String,
    val suffix: String,
    val inferredRole: MediaTextRole,
)

/**
 * Pure-JVM filtering, parsing, and strict Chinese-only validation rules for
 * external list & player song/artist translation overlays.
 */
internal object MediaMetadataTranslationPolicy {

    private val HANZI_REGEX = Regex("""[\u4E00-\u9FFF\u3400-\u4DBF]""")
    private val KANA_REGEX = Regex("""[\u3040-\u30FF\u31F0-\u31FF]""")
    private val HANGUL_REGEX = Regex("""[\uAC00-\uD7AF\u1100-\u11FF\u3130-\u318F]""")
    private val LATIN_WORD_REGEX = Regex("""[A-Za-z]{2,}""")
    private val CYRILLIC_REGEX = Regex("""[\u0400-\u04FF]{2,}""")
    private val PURE_NUMBER_OR_TIME_REGEX = Regex("""^[\d\s:.,/+%-]+$""")
    private val YEAR_REGEX = Regex("""^(19|20)\d{2}\s*年?$""")
    private val COUNT_OR_DURATION_REGEX = Regex(
        """^\d+\s*(首歌曲|首歌|首|张专辑|位艺人|个歌单|分钟|小时|秒|songs?|tracks?|albums?|artists?|playlists?|min(?:ute)?s?|hr?s?|sec(?:ond)?s?)\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PARENS_HANZI_REGEX = Regex("""[（(][^）()]*[\u4E00-\u9FFF][^）()]*[）)]\s*$""")
    private val SOUNDTRACK_NOTE_REGEX = Regex(
        """^(?:日剧|韩剧|美剧|泰剧|台剧|国产剧|电视剧|网剧|电影|动画电影|剧场版|动画|番剧|TV动画|游戏|手游|广告|综艺|纪录片|主题曲|片头曲|片尾曲|插曲|推广曲|宣传曲|印象曲).*?(?:《[^》]+》|主题曲|片头曲|片尾曲|插曲|原声|OST|CM曲|ED|OP).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val EDITION_SUFFIX_REGEX = Regex(
        """\s*[\[(（]\s*(?:国语版?|中文版?|粤语版?|日语版?|日文版?|韩语版?|英文版?|现场版?|纯音乐|伴奏|live[^\]）)]*|ver\.?[^\]）)]*)\s*[\])）]\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_STRIP_REGEX = Regex("""\s*[\[(（](?:feat\.?|ft\.?|featuring|with|prod\.?)[^\]）)]*[\])）]""", RegexOption.IGNORE_CASE)
    private val VERSION_STRIP_REGEX = Regex(
        """\s*[\[(（][^\]）)]*(?:remaster|deluxe|explicit|clean|radio\s*edit|single\s*version|album\s*version|bonus\s*track|digital\s*master)[^\]）)]*[\])）]""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val TOKEN_SPLIT_REGEX = Regex("""[\s/,&·・•\-_()+]+""")
    private val BULLET_SPLIT_REGEX = Regex("""\s*[·•・]\s*""")

    private val UI_BLACKLIST = setOf(
        "play", "shuffle", "repeat", "autoplay", "up next", "history", "clear", "search",
        "library", "home", "browse", "radio", "new", "listen now", "songs", "albums",
        "artists", "playlists", "genres", "compilations", "downloaded", "downloads",
        "made for you", "recently played", "recently added", "top songs", "essential albums",
        "singles & eps", "music videos", "similar artists", "about", "lyrics", "credits",
        "apple music", "lossless", "hi-res lossless", "dolby atmos", "spatial audio",
        "explicit", "clean", "live", "karaoke", "edit", "done", "cancel", "add", "delete",
        "remove", "share", "favorite", "favorites", "favourite", "favourites", "more",
        "see all", "show all", "view all", "unknown artist", "various artists",
        "播放", "随机播放", "单曲循环", "列表循环", "自动播放", "待播清单", "历史记录",
        "清除", "搜索", "资料库", "主页", "浏览", "广播", "新发现", "现在就听", "歌曲",
        "专辑", "艺人", "歌手", "歌单", "播放列表", "类型", "合辑", "已下载", "下载",
        "为你推荐", "最近播放", "最近添加", "热门歌曲", "精选专辑", "单曲与 ep", "单曲",
        "音乐视频", "类似艺人", "关于", "歌词", "演职员", "无损", "高解析度无损",
        "杜比全景声", "空间音频", "编辑", "完成", "取消", "添加", "删除", "移除", "分享",
        "收藏", "更多", "查看全部", "群星", "未知艺人",
    )

    private val MEDIA_TYPE_PREFIXES = setOf(
        "歌曲", "专辑", "单曲", "ep", "歌单", "播放列表", "音乐视频", "电台", "广播",
        "song", "album", "single", "playlist", "music video", "station", "radio", "track",
    )

    private val ARTIST_ONLY_LABELS = setOf(
        "艺人", "歌手", "artist", "artists",
    )

    fun containsHanzi(text: String): Boolean = HANZI_REGEX.containsMatchIn(text)
    fun containsKana(text: String): Boolean = KANA_REGEX.containsMatchIn(text)
    fun containsHangul(text: String): Boolean = HANGUL_REGEX.containsMatchIn(text)

    fun normalizeForCompare(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_REGEX, "")

    fun normalizeQueryText(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace(FEAT_STRIP_REGEX, "")
            .replace(VERSION_STRIP_REGEX, "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    fun cacheKey(role: MediaTextRole, text: String, artistContext: String = ""): String {
        val normText = normalizeForCompare(normalizeQueryText(text)).ifBlank { normalizeForCompare(text) }
        return when (role) {
            MediaTextRole.ARTIST -> "artist|$normText"
            MediaTextRole.SONG -> {
                val normArtist = normalizeForCompare(artistContext)
                if (normArtist.isNotBlank()) "song|$normText|$normArtist" else "song|$normText"
            }
        }
    }

    fun isEligibleForTranslation(text: String, role: MediaTextRole): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 2 || trimmed.length > 140) return false
        val lower = Normalizer.normalize(trimmed, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (lower in UI_BLACKLIST) return false
        if (PURE_NUMBER_OR_TIME_REGEX.matches(trimmed)) return false
        if (YEAR_REGEX.matches(trimmed)) return false
        if (COUNT_OR_DURATION_REGEX.matches(trimmed)) return false
        if (TRAILING_PARENS_HANZI_REGEX.containsMatchIn(trimmed)) return false

        val hasHanzi = containsHanzi(trimmed)
        val hasKana = containsKana(trimmed)
        val hasHangul = containsHangul(trimmed)
        val hasLatinWord = LATIN_WORD_REGEX.containsMatchIn(trimmed)
        val hasCyrillic = CYRILLIC_REGEX.containsMatchIn(trimmed)

        if (!hasKana && !hasHangul && !hasLatinWord && !hasCyrillic) {
            return false
        }
        if (hasHanzi && !hasKana && !hasHangul && !hasCyrillic) {
            val hanziCount = HANZI_REGEX.findAll(trimmed).count()
            val latinCount = trimmed.count { it in 'a'..'z' || it in 'A'..'Z' }
            if (hanziCount >= 2 && latinCount < hanziCount * 3) return false
        }
        if (role == MediaTextRole.ARTIST && trimmed.length > 80) return false
        return true
    }

    fun extractSubtitleSegment(raw: String, regional: Boolean = false): SubtitleSegment? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lower = Normalizer.normalize(trimmed, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (lower in ARTIST_ONLY_LABELS || lower in MEDIA_TYPE_PREFIXES || lower in UI_BLACKLIST) return null

        val matchList = BULLET_SPLIT_REGEX.findAll(trimmed).toList()
        if (matchList.isEmpty()) {
            if (!regional && !isEligibleForTranslation(trimmed, MediaTextRole.ARTIST)) return null
            return SubtitleSegment(prefix = "", core = trimmed, suffix = "", inferredRole = MediaTextRole.ARTIST)
        }

        val bounds = mutableListOf<Pair<Int, Int>>()
        var cursor = 0
        for (m in matchList) {
            bounds += cursor to m.range.first
            cursor = m.range.last + 1
        }
        bounds += cursor to trimmed.length

        for (idx in bounds.indices) {
            val (start, end) = bounds[idx]
            val seg = trimmed.substring(start, end).trim()
            val segLower = Normalizer.normalize(seg, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            if (seg.isEmpty() || segLower in MEDIA_TYPE_PREFIXES || segLower in ARTIST_ONLY_LABELS ||
                YEAR_REGEX.matches(seg) || COUNT_OR_DURATION_REGEX.matches(seg) ||
                PURE_NUMBER_OR_TIME_REGEX.matches(seg) || segLower in UI_BLACKLIST
            ) {
                continue
            }
            if (!regional && !isEligibleForTranslation(seg, MediaTextRole.ARTIST)) return null
            val prefix = trimmed.substring(0, start)
            val suffix = trimmed.substring(end)
            return SubtitleSegment(prefix = prefix, core = seg, suffix = suffix, inferredRole = MediaTextRole.ARTIST)
        }
        return null
    }

    fun isArtistRowSubtitle(subtitle: String?): Boolean {
        val s = subtitle?.trim()?.lowercase(Locale.ROOT) ?: return false
        return s in ARTIST_ONLY_LABELS
    }

    fun extractArtistContext(subtitle: String?): String {
        val raw = subtitle?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val seg = extractSubtitleSegment(raw)
        if (seg != null) return seg.core
        val parts = raw.split(BULLET_SPLIT_REGEX).map(String::trim).filter(String::isNotEmpty)
        return parts.firstOrNull { part ->
            val l = Normalizer.normalize(part, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            l !in MEDIA_TYPE_PREFIXES && l !in ARTIST_ONLY_LABELS && !YEAR_REGEX.matches(part) &&
                !COUNT_OR_DURATION_REGEX.matches(part) && !PURE_NUMBER_OR_TIME_REGEX.matches(part)
        }.orEmpty()
    }

    /**
     * Strictly validates that [candidate] is a genuine Chinese translation of [raw]:
     * - Must contain Hanzi and ZERO Japanese Kana / Korean Hangul (never shows Japanese as Chinese).
     * - Must not be a version-tag wrapper around the original title (e.g. `inside you (Live at...)` or `Anniversary (中文版)`).
     * - Strips MLKit trailing periods and rejects soundtrack notes.
     */
    // Offline Apple JP credits, scoped to verified recordings, never to a bare homonym.
    private val credits = mapOf(
        cacheKey(MediaTextRole.SONG, "最低な君", "Haruki Hamano") to "浜野はるき", // 1856929499
        cacheKey(MediaTextRole.SONG, "stay with me", "Lilas Ikuta") to "幾田りら", // 1887508214
    )
    fun verifiedCredit(artist: String, title: String) = credits[cacheKey(MediaTextRole.SONG, title, artist)]

    fun japaneseArtist(raw: String, candidate: String?): String? {
        val name = candidate?.trim() ?: return null
        if (name.length !in 1..36 || name == raw.trim() || containsKana(raw) || containsHangul(raw) ||
            !LATIN_WORD_REGEX.containsMatchIn(raw) || containsHangul(name)) return null
        if (!containsKana(name) && !containsHanzi(name)) return null
        val group = Regex("""[&,、，＆;；/／+＋×]|\b(?:feat|with|and|ft)\b""", RegexOption.IGNORE_CASE)
        return name.takeUnless { group.containsMatchIn(it) || group.containsMatchIn(raw) }
    }

    fun plausibleArtist(value: String) = HANZI_REGEX.findAll(value).count() <= 10 || value.contains('·')

    fun cleanTranslationCandidate(
        raw: String,
        candidate: String?,
        role: MediaTextRole,
        fromOfflineMt: Boolean = false,
    ): String? {
        var cleaned = candidate
            ?.trim()
            ?.removePrefix("「")?.removeSuffix("」")
            ?.removePrefix("『")?.removeSuffix("』")
            ?.removePrefix("\"")?.removeSuffix("\"")
            ?.replace(Regex("""\s+"""), " ")
            ?.trim()
            ?: return null

        if (fromOfflineMt) {
            cleaned = cleaned.trimEnd('.', '。', ' ', '\u3000')
            // MLKit ja->en->zh pivot sometimes romanizes leading Kanji proper nouns
            // (e.g. "中洲ロンリーナイト" -> "Nakasu 孤独之夜"). Restore the original Kanji prefix.
            if (!LATIN_WORD_REGEX.containsMatchIn(raw)) {
                val leadingHanzi = Regex("""^([\u4E00-\u9FFF\u3400-\u4DBF]{2,6})""").find(raw.trim())?.groupValues?.get(1)
                val leadingLatin = Regex("""^([A-Za-z]{2,20})\s+""").find(cleaned)
                if (leadingHanzi != null && leadingLatin != null) {
                    cleaned = leadingHanzi + cleaned.substring(leadingLatin.range.last + 1)
                }
            }
        }
        if (role == MediaTextRole.SONG) {
            cleaned = cleaned.replace(EDITION_SUFFIX_REGEX, "").trim()
        }
        if (role == MediaTextRole.ARTIST && !plausibleArtist(cleaned)) return null
        if (EDITION_SUFFIX_REGEX.matches("($cleaned)")) return null
        if (cleaned.isEmpty() || cleaned.length > 40) return null
        if (cleaned.length > raw.length * 3 + 18) return null

        // Strictly reject Japanese Kana or Korean Hangul in Chinese translations.
        if (containsKana(cleaned) || containsHangul(cleaned)) return null
        if (!containsHanzi(cleaned)) return null
        if (role == MediaTextRole.SONG && SOUNDTRACK_NOTE_REGEX.matches(cleaned)) return null
        // Pure non-Latin source titles should not produce a translation starting with stray romaji.
        if (!LATIN_WORD_REGEX.containsMatchIn(raw) && Regex("""^[A-Za-z]{2,}""").containsMatchIn(cleaned)) return null

        val normRaw = normalizeForCompare(normalizeQueryText(raw)).ifBlank { normalizeForCompare(raw) }
        val normClean = normalizeForCompare(cleaned)
        if (normClean.isEmpty() || normClean == normRaw) return null
        if (normClean.length >= 2 && normRaw.contains(normClean)) return null

        // Reject version wrappers that just echo back the original Latin/raw title with extra tags
        // (e.g., "inside you(Live at ...)", "Anniversary(中文版)").
        if (normRaw.length >= 3 && normClean.startsWith(normRaw)) return null

        // Reject mostly-Latin strings that only contain 1 stray Hanzi.
        val hanziCount = HANZI_REGEX.findAll(cleaned).count()
        val latinCount = cleaned.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (latinCount > 0 && hanziCount < 2) return null
        if (latinCount > 0 && latinCount > hanziCount * 5) return null

        return cleaned
    }

    // Whole words only. Never transliterate arbitrary Latin artist names as Japanese.
    private val artistReadings = mapOf(
        "soala" to "索阿拉", "ayane" to "阿雅内", "uru" to "乌露", "milet" to "米蕾",
        "maco" to "玛可", "l-baby" to "艾尔·贝比", "aimer" to "艾梅",
        "yoasobi" to "约阿索比", "yuka" to "优卡", "yuri" to "尤里", "reona" to "蕾欧娜",
        "lilas ikuta" to "伊库塔·莉拉", "haruki hamano" to "哈马诺·哈鲁基",
    )
    fun artistReading(raw: String): String? = artistReadings[raw.trim().lowercase(Locale.ROOT)]?.let { "音译·$it" }

    private val commonTitles = mapOf(
        "memories" to "回忆", "just you" to "只有你", "瞳をとじて" to "闭上双眼",
        "あの日にかえりたい" to "想回到那一天",
        "arigatou" to "谢谢", "arigato" to "谢谢", "ありがとう" to "谢谢",
        "sayonara" to "再见", "さよなら" to "再见", "aishiteru" to "我爱你",
        "愛してる" to "我爱你", "会いたい" to "想见你", "ごめんね" to "对不起",
        "ファーストラヴ" to "初恋", "ファーストラブ" to "初恋", "first love" to "初恋",
        "lonely girl" to "孤独的女孩", "inside you" to "在你心里", "lovey-dovey" to "卿卿我我",
        "イエナイ" to "说不出口", "言えない" to "说不出口", "カサネアイ" to "交叠的爱", "kasaneai" to "交叠的爱",
        "good night" to "晚安", "goodbye" to "再见", "i miss you" to "我想你",
        "i love you" to "我爱你", "forever" to "永远", "yesterday" to "昨天",
        "tomorrow" to "明天", "rainbow" to "彩虹", "one more time" to "再来一次",
    )
    private val bilingual = Regex("""^(.+?)\s*[（(]([^()（）]+)[)）]$""")
    fun nameParts(raw: String): List<String> {
        val match = bilingual.matchEntire(raw.trim()) ?: return listOf(raw.trim())
        return listOf(match.groupValues[1].trim(), match.groupValues[2].trim())
    }

    fun localTitle(raw: String): String? = commonTitles[normalizeQueryText(raw).lowercase(Locale.ROOT)]

    fun detectOfflineSourceLanguage(text: String): String? = when {
        containsHangul(text) -> "ko"
        containsKana(text) -> "ja"
        LATIN_WORD_REGEX.containsMatchIn(text) -> "en"
        CYRILLIC_REGEX.containsMatchIn(text) -> "ru"
        else -> null
    }

    /**
     * Prepares a song title for offline MT (e.g. inserts missing space after apostrophe in
     * "Dreamin'sad Boy" -> "Dreamin' sad Boy" so MLKit translates the whole phrase cleanly).
     */
    fun prepareForOfflineMt(text: String): String =
        normalizeQueryText(text)
            .replace(Regex("""([A-Za-z]')([A-Za-z]{2,})"""), "$1 $2")
            .trim()

    fun artistNamesMatch(wanted: String, candidate: String): Boolean {
        val left = normalizeForCompare(wanted)
        val right = normalizeForCompare(candidate)
        if (left.isEmpty() || right.isEmpty()) return false
        if (left == right) return true
        val leftTokens = tokenize(wanted)
        val rightTokens = tokenize(candidate)
        if (leftTokens.size >= 2 && rightTokens.size >= 2 && leftTokens.toSet() == rightTokens.toSet()) {
            return true
        }
        return false
    }

    /**
     * Exact normalized title comparison (strips feat./remaster tags only).
     * Deliberately strict so unrelated songs sharing a single word never cross-match.
     */
    fun songTitlesMatch(wanted: String, candidate: String): Boolean {
        val left = normalizeForCompare(normalizeQueryText(wanted))
        val right = normalizeForCompare(normalizeQueryText(candidate))
        if (left.isEmpty() || right.isEmpty()) return false
        return left == right
    }

    private fun tokenize(raw: String): List<String> =
        Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .split(TOKEN_SPLIT_REGEX)
            .map { it.replace(NON_ALNUM_REGEX, "") }
            .filter { it.length >= 2 }

    fun formatPlainDisplay(raw: String, translation: String, segment: SubtitleSegment? = null): String {
        val clean = translation.trim()
        if (clean.isEmpty()) return raw
        return if (segment != null) {
            "${segment.prefix}${segment.core} ($clean)${segment.suffix}"
        } else {
            "$raw ($clean)"
        }
    }
}
