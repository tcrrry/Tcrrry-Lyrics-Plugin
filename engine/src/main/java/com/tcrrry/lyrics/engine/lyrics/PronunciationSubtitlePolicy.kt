package com.tcrrry.lyrics.engine.lyrics

import android.icu.text.Transliterator
import android.os.Build
import java.text.Normalizer
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale

/**
 * Reject redundant Latin-script echoes and Mandarin (普通话) Pinyin/Zhuyin tracks
 * while preserving Cantonese, Japanese, Korean, and non-Mandarin pronunciations.
 */
internal object PronunciationSubtitlePolicy {
    enum class SongPronunciationScope {
        MANDARIN,
        CANTONESE,
        MIXED_CHINESE,
        JAPANESE,
        KOREAN,
        OTHER,
    }

    private enum class LineVerdict {
        MANDARIN,
        CANTONESE,
        NEUTRAL,
    }

    private val bopomofoRegex = Regex("[\\u3100-\\u312F\\u31A0-\\u31BF]")
    private val kanaRegex = Regex("[\\u3040-\\u30FF]")
    private val hangulRegex = Regex("[\\uAC00-\\uD7AF\\u1100-\\u11FF\\u3130-\\u318F]")
    private val mandarinToneCharRegex = Regex("[āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜüĀÁǍÀĒÉĚÈĪÍǏÌŌÓǑÒŪÚǓÙǕǗǙǛÜ]")
    private val asciiWordRegex = Regex("[A-Za-z]+(?:['’\\-][A-Za-z]+)*")
    private val tokenSplitRegex = Regex("['’\\-]+")

    private val validPinyinSyllables: Set<String> = hashSetOf(
        "a", "o", "e", "ai", "ei", "ao", "ou", "an", "en", "ang", "eng", "er",
        "ba", "bo", "bai", "bei", "bao", "ban", "ben", "bang", "beng", "bi", "bie", "biao", "bian", "bin", "bing", "bu",
        "pa", "po", "pai", "pei", "pao", "pou", "pan", "pen", "pang", "peng", "pi", "pie", "piao", "pian", "pin", "ping", "pu",
        "ma", "mo", "me", "mai", "mei", "mao", "mou", "man", "men", "mang", "meng", "mi", "mie", "miao", "miu", "mian", "min", "ming", "mu",
        "fa", "fo", "fei", "fou", "fan", "fen", "fang", "feng", "fu",
        "da", "de", "dai", "dei", "dao", "dou", "dan", "den", "dang", "deng", "di", "dia", "die", "diao", "diu", "dian", "ding", "dong", "du", "duo", "dui", "duan", "dun",
        "ta", "te", "tai", "tei", "tao", "tou", "tan", "tang", "teng", "ti", "tie", "tiao", "tian", "ting", "tong", "tu", "tuo", "tui", "tuan", "tun",
        "na", "ne", "nai", "nei", "nao", "nou", "nan", "nen", "nang", "neng", "ni", "nie", "niao", "niu", "nian", "nin", "niang", "ning", "nong", "nu", "nuo", "nuan", "nv", "nve", "nue",
        "la", "le", "lo", "lai", "lei", "lao", "lou", "lan", "lang", "leng", "li", "lia", "lie", "liao", "liu", "lian", "lin", "liang", "ling", "long", "lu", "luo", "luan", "lun", "lv", "lve", "lue",
        "ga", "ge", "gai", "gei", "gao", "gou", "gan", "gen", "gang", "geng", "gong", "gu", "gua", "guo", "guai", "gui", "guan", "gun", "guang",
        "ka", "ke", "kai", "kei", "kao", "kou", "kan", "ken", "kang", "keng", "kong", "ku", "kua", "kuo", "kuai", "kui", "kuan", "kun", "kuang",
        "ha", "he", "hai", "hei", "hao", "hou", "han", "hen", "hang", "heng", "hong", "hu", "hua", "huo", "huai", "hui", "huan", "hun", "huang",
        "ji", "jia", "jie", "jiao", "jiu", "jian", "jin", "jiang", "jing", "jiong", "ju", "jue", "juan", "jun",
        "qi", "qia", "qie", "qiao", "qiu", "qian", "qin", "qiang", "qing", "qiong", "qu", "que", "quan", "qun",
        "xi", "xia", "xie", "xiao", "xiu", "xian", "xin", "xiang", "xing", "xiong", "xu", "xue", "xuan", "xun",
        "zha", "zhe", "zhi", "zhai", "zhei", "zhao", "zhou", "zhan", "zhen", "zhang", "zheng", "zhong", "zhu", "zhua", "zhuo", "zhuai", "zhui", "zhuan", "zhun", "zhuang",
        "cha", "che", "chi", "chai", "chao", "chou", "chan", "chen", "chang", "cheng", "chong", "chu", "chua", "chuo", "chuai", "chui", "chuan", "chun", "chuang",
        "sha", "she", "shi", "shai", "shei", "shao", "shou", "shan", "shen", "shang", "sheng", "shu", "shua", "shuo", "shuai", "shui", "shuan", "shun", "shuang",
        "re", "ri", "rao", "rou", "ran", "ren", "rang", "reng", "rong", "ru", "rua", "ruo", "rui", "ruan", "run",
        "za", "ze", "zi", "zai", "zei", "zao", "zou", "zan", "zen", "zang", "zeng", "zong", "zu", "zuo", "zui", "zuan", "zun",
        "ca", "ce", "ci", "cai", "cao", "cou", "can", "cen", "cang", "ceng", "cong", "cu", "cuo", "cui", "cuan", "cun",
        "sa", "se", "si", "sai", "sao", "sou", "san", "sen", "sang", "seng", "song", "su", "suo", "sui", "suan", "sun",
        "ya", "yo", "ye", "yai", "yao", "you", "yan", "yin", "yang", "ying", "yong", "yu", "yue", "yuan", "yun",
        "wa", "wo", "wai", "wei", "wan", "wen", "wang", "weng", "wu",
    )

    private val cantoneseMarkerSyllables: Set<String> = hashSetOf(
        "m", "ng",
        "ga", "go", "goi", "gau", "ngo", "ho", "hoi", "hung",
        "fong", "fung", "sei", "soeng", "do", "pung", "yiu",
        "yau", "yat", "jung", "juk", "jyun", "ceoi", "zo", "zoi", "zyu", "wui",
        "naan", "bat", "cit", "dik", "fut", "gam", "gok", "dak", "zeoi", "waan",
        "gaa", "cing", "zyun", "syu", "ceot", "mat",
        "dim", "sam", "jam", "lam", "kam", "nam", "tam", "gim", "tim", "lim",
        "sip", "tip", "kip", "lip", "dip", "jip", "hap", "kap", "lap", "sap",
        "sat", "fat", "cat", "gat", "hat", "kat", "lat",
        "sik", "dik", "jik", "lik", "mik", "nik", "pik", "tik", "wik", "zik",
        "lok", "mok", "nok", "pok", "sok", "tok", "wok", "zok", "gok", "hok",
        "luk", "muk", "nuk", "puk", "suk", "tuk", "wuk", "zuk", "guk", "fuk",
    )

    private val polyphonicMandarinReadings: Map<Int, Set<String>> = mapOf(
        '还'.code to setOf("hai", "huan"),
        '還'.code to setOf("hai", "huan"),
        '乐'.code to setOf("le", "yue"),
        '樂'.code to setOf("le", "yue"),
        '长'.code to setOf("chang", "zhang"),
        '長'.code to setOf("chang", "zhang"),
        '行'.code to setOf("xing", "hang"),
        '重'.code to setOf("chong", "zhong"),
        '着'.code to setOf("zhe", "zhao", "zhuo"),
        '著'.code to setOf("zhe", "zhao", "zhuo", "zhu"),
        '的'.code to setOf("de", "di"),
        '地'.code to setOf("di", "de"),
        '得'.code to setOf("de", "dei"),
        '了'.code to setOf("le", "liao"),
        '没'.code to setOf("mei", "mo"),
        '沒'.code to setOf("mei", "mo"),
        '都'.code to setOf("dou", "du"),
        '给'.code to setOf("gei", "ji"),
        '給'.code to setOf("gei", "ji"),
        '那'.code to setOf("na", "nei"),
        '这'.code to setOf("zhe", "zhei"),
        '這'.code to setOf("zhe", "zhei"),
        '哪'.code to setOf("na", "nei", "ne"),
        '谁'.code to setOf("shui", "shei"),
        '誰'.code to setOf("shui", "shei"),
        '觉'.code to setOf("jue", "jiao"),
        '覺'.code to setOf("jue", "jiao"),
        '和'.code to setOf("he", "huo", "hu"),
        '为'.code to setOf("wei"),
        '為'.code to setOf("wei"),
        '会'.code to setOf("hui", "kuai"),
        '會'.code to setOf("hui", "kuai"),
        '发'.code to setOf("fa"),
        '發'.code to setOf("fa"),
        '只'.code to setOf("zhi"),
        '隻'.code to setOf("zhi"),
        '空'.code to setOf("kong"),
        '难'.code to setOf("nan"),
        '難'.code to setOf("nan"),
        '数'.code to setOf("shu"),
        '數'.code to setOf("shu"),
        '曲'.code to setOf("qu"),
        '落'.code to setOf("luo", "la"),
        '薄'.code to setOf("bao", "bo"),
        '血'.code to setOf("xue", "xie"),
        '露'.code to setOf("lu", "lou"),
        '色'.code to setOf("se", "shai"),
        '藏'.code to setOf("cang", "zang"),
        '朝'.code to setOf("chao", "zhao"),
        '传'.code to setOf("chuan", "zhuan"),
        '傳'.code to setOf("chuan", "zhuan"),
        '调'.code to setOf("diao", "tiao"),
        '調'.code to setOf("diao", "tiao"),
        '弹'.code to setOf("dan", "tan"),
        '彈'.code to setOf("dan", "tan"),
        '假'.code to setOf("jia"),
        '间'.code to setOf("jian"),
        '間'.code to setOf("jian"),
        '似'.code to setOf("si", "shi"),
        '宿'.code to setOf("su", "xiu"),
        '相'.code to setOf("xiang"),
        '兴'.code to setOf("xing"),
        '興'.code to setOf("xing"),
        '应'.code to setOf("ying"),
        '應'.code to setOf("ying"),
        '转'.code to setOf("zhuan"),
        '轉'.code to setOf("zhuan"),
        '曾'.code to setOf("ceng", "zeng"),
        '解'.code to setOf("jie", "xie"),
        '差'.code to setOf("cha", "chai", "ci"),
        '参'.code to setOf("can", "shen", "cen"),
        '參'.code to setOf("can", "shen", "cen"),
        '单'.code to setOf("dan", "shan", "chan"),
        '單'.code to setOf("dan", "shan", "chan"),
        '盛'.code to setOf("sheng", "cheng"),
        '称'.code to setOf("cheng", "chen"),
        '稱'.code to setOf("cheng", "chen"),
        '省'.code to setOf("sheng", "xing"),
        '强'.code to setOf("qiang", "jiang"),
        '強'.code to setOf("qiang", "jiang"),
        '系'.code to setOf("xi", "ji"),
        '係'.code to setOf("xi", "ji"),
        '泊'.code to setOf("bo", "po"),
        '模'.code to setOf("mo", "mu"),
        '埋'.code to setOf("mai", "man"),
        '脉'.code to setOf("mai", "mo"),
        '脈'.code to setOf("mai", "mo"),
        '秘'.code to setOf("mi", "bi"),
        '祕'.code to setOf("mi", "bi"),
        '屏'.code to setOf("ping", "bing"),
        '塞'.code to setOf("sai", "se"),
        '厦'.code to setOf("sha", "xia"),
        '廈'.code to setOf("sha", "xia"),
        '率'.code to setOf("lu", "lv", "shuai"),
        '咽'.code to setOf("yan", "ye"),
        '折'.code to setOf("zhe", "she"),
        '恶'.code to setOf("e", "wu"),
        '惡'.code to setOf("e", "wu"),
        '奇'.code to setOf("qi", "ji"),
        '圈'.code to setOf("quan", "juan"),
        '降'.code to setOf("jiang", "xiang"),
        '劲'.code to setOf("jin", "jing"),
        '勁'.code to setOf("jin", "jing"),
        '校'.code to setOf("xiao", "jiao"),
        '爪'.code to setOf("zhua", "zhao"),
        '剥'.code to setOf("bo", "bao"),
        '剝'.code to setOf("bo", "bao"),
        '削'.code to setOf("xue", "xiao"),
        '刹'.code to setOf("cha", "sha"),
        '剎'.code to setOf("cha", "sha"),
        '熟'.code to setOf("shu", "shou"),
        '粘'.code to setOf("nian", "zhan"),
        '黏'.code to setOf("nian", "zhan"),
        '抹'.code to setOf("mo", "ma"),
        '啊'.code to setOf("a", "ya"),
        '呀'.code to setOf("ya"),
        '哦'.code to setOf("o", "e"),
        '呢'.code to setOf("ne"),
        '绿'.code to setOf("lv", "lu"),
        '綠'.code to setOf("lv", "lu"),
        '女'.code to setOf("nv", "nu"),
        '略'.code to setOf("lve", "lue"),
        '虐'.code to setOf("nve", "nue"),
        '什'.code to setOf("shen", "shi"),
        '么'.code to setOf("me", "ma", "mo"),
        '麼'.code to setOf("me", "ma", "mo"),
        '说'.code to setOf("shuo", "shui"),
        '說'.code to setOf("shuo", "shui"),
        '处'.code to setOf("chu"),
        '處'.code to setOf("chu"),
        '干'.code to setOf("gan"),
        '幹'.code to setOf("gan"),
        '看'.code to setOf("kan"),
        '好'.code to setOf("hao"),
        '要'.code to setOf("yao"),
        '便'.code to setOf("bian", "pian"),
        '角'.code to setOf("jiao", "jue"),
        '结'.code to setOf("jie"),
        '結'.code to setOf("jie"),
        '倒'.code to setOf("dao"),
        '当'.code to setOf("dang"),
        '當'.code to setOf("dang"),
        '分'.code to setOf("fen"),
        '合'.code to setOf("he", "ge"),
        '漂'.code to setOf("piao"),
        '散'.code to setOf("san"),
        '正'.code to setOf("zheng"),
        '种'.code to setOf("zhong"),
        '種'.code to setOf("zhong"),
        '作'.code to setOf("zuo"),
        '中'.code to setOf("zhong"),
        '乘'.code to setOf("cheng", "sheng"),
        '挑'.code to setOf("tiao"),
        '担'.code to setOf("dan"),
        '擔'.code to setOf("dan"),
        '少'.code to setOf("shao"),
        '更'.code to setOf("geng"),
        '背'.code to setOf("bei"),
        '大'.code to setOf("da", "dai"),
        '喝'.code to setOf("he"),
        '弄'.code to setOf("nong", "long"),
        '巷'.code to setOf("xiang", "hang"),
        '卡'.code to setOf("ka", "qia"),
        '佛'.code to setOf("fo", "fu"),
        '咱'.code to setOf("zan", "za"),
        '咳'.code to setOf("ke", "hai"),
        '咯'.code to setOf("ge", "ka", "lo"),
    )

    private object HanPinyinEngine {
        private val transliterator: Transliterator? by lazy {
            if (Build.VERSION.SDK_INT < 29) null
            else runCatching { Transliterator.getInstance("Han-Latin; Latin-ASCII") }.getOrNull()
        }
        private val lock = Any()
        private val cache = Collections.synchronizedMap(
            object : LinkedHashMap<Int, Set<String>>(1024, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Set<String>>?) = size > 4096
            },
        )

        val available: Boolean get() = transliterator != null

        fun readingsFor(codePoint: Int): Set<String> {
            cache[codePoint]?.let { return it }
            val result = LinkedHashSet<String>()
            val engine = transliterator
            if (engine != null) {
                val raw = synchronized(lock) {
                    runCatching { engine.transliterate(String(Character.toChars(codePoint))) }.getOrNull()
                }
                if (!raw.isNullOrBlank()) {
                    val cleaned = stripDiacriticsToAscii(raw)
                        .lowercase(Locale.ROOT)
                        .filter { it in 'a'..'z' }
                    if (cleaned.isNotEmpty()) {
                        result += cleaned
                        when (cleaned) {
                            "lu" -> result += "lv"
                            "nu" -> result += "nv"
                            "lue" -> result += "lve"
                            "nue" -> result += "nve"
                        }
                    }
                }
            }
            polyphonicMandarinReadings[codePoint]?.let { result.addAll(it) }
            val immutable = if (result.isEmpty()) emptySet() else result.toSet()
            cache[codePoint] = immutable
            return immutable
        }
    }

    private fun subtags(tag: String?): List<String> =
        tag?.trim()?.takeIf(String::isNotEmpty)
            ?.replace('_', '-')
            ?.lowercase(Locale.ROOT)
            ?.split('-')
            ?.filter(String::isNotEmpty)
            .orEmpty()

    fun isExplicitCantoneseTag(tag: String?): Boolean {
        val parts = subtags(tag)
        return parts.any { it == "yue" || it == "jyutping" }
    }

    fun isMandarinPronunciationTag(tag: String?): Boolean {
        val parts = subtags(tag)
        if (parts.isEmpty() || isExplicitCantoneseTag(tag)) return false
        val primary = parts.first()
        if (primary != "zh" && primary != "cmn") return false
        return parts.drop(1).any { it in setOf("latn", "bopo", "pinyin", "zhuyin", "wadegiles") }
    }

    fun isHkOrMoRegionTag(tag: String?): Boolean {
        val parts = subtags(tag)
        return parts.any { it == "hk" || it == "mo" }
    }

    fun isJapaneseTag(tag: String?): Boolean = subtags(tag).firstOrNull() == "ja"

    fun isKoreanTag(tag: String?): Boolean = subtags(tag).firstOrNull() == "ko"

    private fun normalized(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKD)
            .filter(Char::isLetterOrDigit)
            .lowercase(Locale.ROOT)

    private fun hasNonLatinLetter(text: String): Boolean =
        text.codePoints().anyMatch { code ->
            Character.isLetter(code) && Character.UnicodeScript.of(code) != Character.UnicodeScript.LATIN
        }

    private fun hasHan(text: CharSequence): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun hanCodePoints(text: CharSequence): List<Int> {
        val list = ArrayList<Int>()
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) list += cp
            i += Character.charCount(cp)
        }
        return list
    }

    private fun hasKanaOrHangul(text: CharSequence): Boolean =
        kanaRegex.containsMatchIn(text) || hangulRegex.containsMatchIn(text)

    private fun stripDiacriticsToAscii(text: String): String {
        val pre = buildString(text.length) {
            for (ch in text) {
                when (ch) {
                    'ü', 'ǖ', 'ǘ', 'ǚ', 'ǜ', 'Ü', 'Ǖ', 'Ǘ', 'Ǚ', 'Ǜ' -> append('v')
                    else -> append(ch)
                }
            }
        }
        val decomposed = Normalizer.normalize(pre, Normalizer.Form.NFKD)
        return buildString(decomposed.length) {
            for (ch in decomposed) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) append(ch)
            }
        }
    }

    private fun stripLiteralEnglishTokens(original: String, pronunciation: String): String {
        val originalAscii = asciiWordRegex.findAll(original)
            .map { it.value.replace('’', '\'').lowercase(Locale.ROOT) }
            .filter { it.any { ch -> ch in 'a'..'z' } }
            .toMutableList()
        if (originalAscii.isEmpty()) return pronunciation
        val remaining = ArrayList<String>()
        val tokens = pronunciation.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        for (raw in tokens) {
            val bare = raw.trim { !it.isLetterOrDigit() && it !in "'’-" }
                .replace('’', '\'')
                .lowercase(Locale.ROOT)
            val idx = if (bare.isNotEmpty()) originalAscii.indexOf(bare) else -1
            if (idx >= 0) {
                originalAscii.removeAt(idx)
            } else {
                remaining += raw
            }
        }
        return remaining.joinToString(" ")
    }

    private data class TokenAnalysis(
        val syllables: List<String>,
        val valid: Boolean,
        val cantoneseMarkers: Int,
        val erhuaMergedCount: Int,
    )

    private fun segmentPinyin(word: String): List<String>? {
        if (word.isEmpty() || word.length > 64) return null
        if (word in validPinyinSyllables) return listOf(word)
        // Erhua single syllable such as "huar", "zher", "nar", "wanr", "dianr".
        if (word.length >= 2 && word.endsWith('r') && word != "er") {
            val base = word.dropLast(1)
            if (base in validPinyinSyllables) return listOf(word)
        }
        val n = word.length
        val best = arrayOfNulls<List<String>>(n + 1)
        best[0] = emptyList()
        for (i in 0 until n) {
            val prefix = best[i] ?: continue
            val maxEnd = minOf(n, i + 7)
            for (j in maxEnd downTo i + 1) {
                val sub = word.substring(i, j)
                val isErhua = j == n && sub.length >= 2 && sub.endsWith('r') && sub != "er" &&
                    sub.dropLast(1) in validPinyinSyllables
                if (sub in validPinyinSyllables || isErhua) {
                    val candidate = prefix + sub
                    val current = best[j]
                    if (current == null || candidate.size < current.size) {
                        best[j] = candidate
                    }
                }
            }
        }
        return best[n]
    }

    private fun analyzeToken(rawToken: String): TokenAnalysis {
        val hasToneSixOrNonMandarinDigit = rawToken.any { it == '6' }
        val lowerAscii = stripDiacriticsToAscii(rawToken).lowercase(Locale.ROOT)
        val pieces = lowerAscii.split(tokenSplitRegex).filter(String::isNotEmpty)
        if (pieces.isEmpty()) return TokenAnalysis(emptyList(), valid = true, cantoneseMarkers = 0, erhuaMergedCount = 0)
        val syllables = ArrayList<String>()
        var cantoneseMarkers = if (hasToneSixOrNonMandarinDigit) 1 else 0
        var allValid = true
        var erhuaCount = 0

        for (piece in pieces) {
            val clean = piece.trim { !it.isLetterOrDigit() }
            if (clean.isEmpty()) continue
            val withoutTone = clean.trimEnd { it in '1'..'6' }
            if (clean.length > withoutTone.length && clean.last() == '6') {
                cantoneseMarkers++
            }
            if (withoutTone.isEmpty()) continue
            if (!withoutTone.all { it in 'a'..'z' }) {
                allValid = false
                continue
            }
            val seg = segmentPinyin(withoutTone)
            if (seg == null) {
                allValid = false
                if (withoutTone in cantoneseMarkerSyllables || hasCantoneseOrthography(withoutTone)) {
                    cantoneseMarkers++
                }
                syllables += withoutTone
            } else {
                for (s in seg) {
                    val isErhua = s.endsWith('r') && s != "er" && s.dropLast(1) in validPinyinSyllables
                    if (isErhua) erhuaCount++
                    if (s in cantoneseMarkerSyllables || hasCantoneseOrthography(s)) {
                        cantoneseMarkers++
                    }
                    syllables += s
                }
            }
        }
        return TokenAnalysis(syllables, allValid, cantoneseMarkers, erhuaCount)
    }

    private fun hasCantoneseOrthography(s: String): Boolean {
        if ("aa" in s || "eo" in s || "oe" in s || "oi" in s) return true
        if (s.startsWith("gw") || s.startsWith("kw") || s.startsWith("ng")) return true
        val last = s.lastOrNull() ?: return false
        if (last in charArrayOf('p', 't', 'k', 'm')) return true
        return false
    }

    private fun syllableMatchesReadings(syllable: String, expected: Set<String>): Boolean {
        if (expected.isEmpty()) return false
        if (syllable in expected) return true
        // Support erhua: e.g. "huar" matches "hua"
        if (syllable.length >= 2 && syllable.endsWith('r') && syllable != "er") {
            val base = syllable.dropLast(1)
            if (base in expected) return true
        }
        // Support u/v interchange on lv/lu, nv/nu, lve/lue, nve/nue
        val alt = syllable.replace('v', 'u')
        if (alt in expected) return true
        val altV = syllable.replace('u', 'v')
        if (altV in expected) return true
        return false
    }

    private fun matchRatio(hanChars: List<Int>, actualSyllables: List<String>): Double {
        if (hanChars.isEmpty() || actualSyllables.isEmpty()) return 0.0
        val expectedList = hanChars.map { HanPinyinEngine.readingsFor(it) }
        val n = expectedList.size
        val m = actualSyllables.size
        // Exact order-preserving greedy / DP LCS alignment
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (a in 1..n) {
            for (b in 1..m) {
                var best = maxOf(dp[a - 1][b], dp[a][b - 1])
                val syl = actualSyllables[b - 1]
                if (syllableMatchesReadings(syl, expectedList[a - 1])) {
                    best = maxOf(best, dp[a - 1][b - 1] + 1)
                    // If this syllable is erhua (e.g. "huar") and next Han is 儿/兒, credit both characters!
                    if (a + 1 <= n && syl.endsWith('r') && syl != "er" &&
                        (hanChars[a] == '儿'.code || hanChars[a] == '兒'.code)
                    ) {
                        dp[a + 1][b] = maxOf(dp[a + 1][b], dp[a - 1][b - 1] + 2)
                    }
                }
                dp[a][b] = maxOf(dp[a][b], best)
            }
        }
        val matched = dp[n][m]
        val denominator = maxOf(n, m)
        return matched.toDouble() / denominator.toDouble()
    }

    private fun verdictForLine(original: String, pronunciation: String): LineVerdict {
        if (hasKanaOrHangul(pronunciation)) return LineVerdict.CANTONESE
        if (bopomofoRegex.containsMatchIn(pronunciation)) return LineVerdict.MANDARIN
        if (!pronunciation.codePoints().anyMatch {
                Character.isLetter(it) && Character.UnicodeScript.of(it) == Character.UnicodeScript.LATIN
            }
        ) {
            return LineVerdict.NEUTRAL
        }

        val hasToneDiacritic = mandarinToneCharRegex.containsMatchIn(pronunciation)
        val filteredPron = stripLiteralEnglishTokens(original, pronunciation)
        if (filteredPron.isBlank()) return LineVerdict.NEUTRAL

        val rawWords = filteredPron.trim().split(Regex("\\s+")).filter { word ->
            word.any { Character.isLetter(it) }
        }
        if (rawWords.isEmpty()) return LineVerdict.NEUTRAL

        val analyses = rawWords.map(::analyzeToken)
        val allSyllables = analyses.flatMap { it.syllables }
        if (allSyllables.isEmpty()) return LineVerdict.NEUTRAL

        val cantoneseMarkers = analyses.sumOf { it.cantoneseMarkers }
        val invalidTokens = analyses.count { !it.valid }
        val hanChars = hanCodePoints(original)
        val hanCount = hanChars.size

        if (HanPinyinEngine.available && hanCount > 0) {
            val ratio = matchRatio(hanChars, allSyllables)
            if (cantoneseMarkers > 0 && ratio < 0.5) return LineVerdict.CANTONESE
            if (hanCount >= 2 && cantoneseMarkers == 0 && invalidTokens == 0 && ratio >= 0.65) {
                return LineVerdict.MANDARIN
            }
            if (hanCount >= 3 && cantoneseMarkers == 0 && ratio >= 0.70) {
                return LineVerdict.MANDARIN
            }
            if (hanCount == 1 && cantoneseMarkers == 0 && invalidTokens == 0 && ratio >= 1.0 && hasToneDiacritic) {
                return LineVerdict.MANDARIN
            }
            if (hanCount >= 2 && ratio < 0.35) {
                return LineVerdict.CANTONESE
            }
            // Tone diacritics like ā á ǎ à ǖ ǘ ǚ ǜ with zero Cantonese markers and all valid Pinyin syllables.
            if (hasToneDiacritic && cantoneseMarkers == 0 && invalidTokens == 0 && allSyllables.size >= hanCount) {
                return LineVerdict.MANDARIN
            }
            return LineVerdict.NEUTRAL
        }

        // Fallback if ICU Han-Latin is unavailable
        if (cantoneseMarkers > 0) return LineVerdict.CANTONESE
        if (hasToneDiacritic && invalidTokens == 0 && allSyllables.size >= hanCount) {
            return LineVerdict.MANDARIN
        }
        return LineVerdict.NEUTRAL
    }

    fun classifySong(
        pairs: List<Pair<String, String?>>,
        rootLanguage: String? = null,
        transliterationLanguage: String? = null,
    ): SongPronunciationScope {
        if (isExplicitCantoneseTag(rootLanguage) || isExplicitCantoneseTag(transliterationLanguage)) {
            return SongPronunciationScope.CANTONESE
        }
        val nonBlankOriginals = pairs.map { it.first }.filter(String::isNotBlank)
        if (isJapaneseTag(rootLanguage) || isJapaneseTag(transliterationLanguage)) {
            return SongPronunciationScope.JAPANESE
        }

        var kanaLines = 0
        var hangulLines = 0
        var mandarinLines = 0
        var cantoneseLines = 0
        for ((orig, pron) in pairs) {
            if (orig.isNotBlank()) {
                if (kanaRegex.containsMatchIn(orig)) kanaLines++
                if (hangulRegex.containsMatchIn(orig)) hangulLines++
            }
            val value = pron?.trim()?.takeIf(String::isNotBlank) ?: continue
            if (!hasHan(orig) || hasKanaOrHangul(orig)) continue
            when (verdictForLine(orig, value)) {
                LineVerdict.MANDARIN -> mandarinLines++
                LineVerdict.CANTONESE -> cantoneseLines++
                LineVerdict.NEUTRAL -> Unit
            }
        }

        if (isMandarinPronunciationTag(transliterationLanguage)) {
            if (!isHkOrMoRegionTag(transliterationLanguage)) {
                return SongPronunciationScope.MANDARIN
            }
            return if (cantoneseLines > mandarinLines) SongPronunciationScope.CANTONESE else SongPronunciationScope.MANDARIN
        }

        if (kanaLines > 0) {
            return when {
                mandarinLines == 0 -> SongPronunciationScope.JAPANESE
                mandarinLines >= kanaLines -> SongPronunciationScope.MANDARIN
                else -> SongPronunciationScope.MIXED_CHINESE
            }
        }
        if (hangulLines > 0) {
            return when {
                mandarinLines == 0 -> SongPronunciationScope.KOREAN
                mandarinLines >= hangulLines -> SongPronunciationScope.MANDARIN
                else -> SongPronunciationScope.MIXED_CHINESE
            }
        }

        return when {
            mandarinLines == 0 && cantoneseLines == 0 -> SongPronunciationScope.OTHER
            mandarinLines >= 3 && cantoneseLines >= 3 -> SongPronunciationScope.MIXED_CHINESE
            mandarinLines > cantoneseLines -> SongPronunciationScope.MANDARIN
            else -> SongPronunciationScope.CANTONESE
        }
    }

    fun usable(
        original: String,
        pronunciation: String?,
        scope: SongPronunciationScope = SongPronunciationScope.OTHER,
    ): String? {
        val value = pronunciation?.trim()?.takeIf(String::isNotBlank) ?: return null
        val normalizedValue = normalized(value)
        if (normalizedValue.isEmpty() || normalizedValue == normalized(original)) return null
        if (!hasNonLatinLetter(original) && !hasNonLatinLetter(value)) return null

        if (hasHan(original) && !hasKanaOrHangul(original)) {
            if (bopomofoRegex.containsMatchIn(value)) return null
            return when (scope) {
                SongPronunciationScope.JAPANESE,
                SongPronunciationScope.KOREAN,
                SongPronunciationScope.CANTONESE -> value
                SongPronunciationScope.MANDARIN -> null
                SongPronunciationScope.MIXED_CHINESE,
                SongPronunciationScope.OTHER -> {
                    if (verdictForLine(original, value) == LineVerdict.MANDARIN) null else value
                }
            }
        }
        return value
    }

    fun hasUsablePronunciation(
        lyrics: String,
        romanizedLyrics: String,
        romanizedWordLyrics: String = "",
        wordLyrics: String = "",
    ): Boolean {
        val effectivePron = romanizedLyrics.ifBlank {
            if (romanizedWordLyrics.isBlank()) "" else wordLinesToLrc(romanizedWordLyrics)
        }
        if (effectivePron.isBlank()) return false
        val effectiveOrig = lyrics.ifBlank {
            if (wordLyrics.isBlank()) "" else wordLinesToLrc(wordLyrics)
        }
        val stamp = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]")
        fun parse(raw: String): List<Pair<Long, String>> = raw.lineSequence().flatMap { line ->
            val matches = stamp.findAll(line).toList()
            val text = stamp.replace(line, "").trim()
            if (text.isBlank() || matches.isEmpty()) emptySequence() else matches.asSequence().map { m ->
                val frac = m.groupValues[3].takeIf(String::isNotEmpty)?.let { ("0.$it".toDouble() * 1000).toLong() } ?: 0L
                (m.groupValues[1].toLong() * 60_000L + m.groupValues[2].toLong() * 1_000L + frac) to text
            }
        }.toList()
        val orig = parse(effectiveOrig)
        val pron = parse(effectivePron)
        if (orig.isEmpty() || pron.isEmpty()) {
            val origLines = effectiveOrig.lineSequence().map { stamp.replace(it, "").trim() }.filter(String::isNotBlank).toList()
            val pronLines = effectivePron.lineSequence().map { stamp.replace(it, "").trim() }.filter(String::isNotBlank).toList()
            val pairs = origLines.zip(pronLines)
            if (pairs.isEmpty()) return false
            val scope = classifySong(pairs)
            return pairs.any { (o, p) -> usable(o, p, scope) != null }
        }
        val pairs = orig.map { (start, text) ->
            val match = pron.minByOrNull { kotlin.math.abs(it.first - start) }
                ?.takeIf { kotlin.math.abs(it.first - start) <= 1_200L }
            text to match?.second
        }
        val scope = classifySong(pairs)
        return pairs.any { (o, p) -> usable(o, p, scope) != null }
    }

    private fun wordLinesToLrc(raw: String): String {
        val linePattern = Regex("^\\[(\\d+),(\\d+)\\](.*)$")
        val tokenPattern = Regex("\\(\\d+,\\d+(?:,\\d+)?\\)")
        return raw.lineSequence().mapNotNull { line ->
            val match = linePattern.matchEntire(line.trim()) ?: return@mapNotNull null
            val start = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val text = tokenPattern.replace(match.groupValues[3], "").trim()
            if (text.isBlank()) null
            else String.format(Locale.ROOT, "[%02d:%02d.%03d]%s", start / 60000, start / 1000 % 60, start % 1000, text)
        }.joinToString("\n")
    }
}
