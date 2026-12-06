package com.tcrrry.lyrics.engine.lyrics

/** Compare dictionary-backed Japanese readings with provider spellings.
 * Offsets always refer to the supplied letters, never to a rewritten reading.
 * Callers must keep Latin lyric text out of this matcher.
 */
internal object JapaneseReadingMatch {
    private val aliases = listOf(
        // Providers may expand contracted kana (じゃ -> ji a, しょ -> xi yo).
        // Match the complete known syllable; do not drop arbitrary letters.
        "sha" to listOf("sya", "shiya", "xiya", "xia"),
        "shu" to listOf("syu", "shiyu", "xiyu", "xiu"),
        "sho" to listOf("syo", "shiyo", "xiyo", "xio"),
        "cha" to listOf("tya", "chiya", "ciya", "tiya", "qiya", "qia", "cia"),
        "chu" to listOf("tyu", "chiyu", "ciyu", "tiyu", "qiyu", "qiu", "ciu"),
        "cho" to listOf("tyo", "chiyo", "ciyo", "tiyo", "qiyo", "qio", "cio"),
        "ja" to listOf("jya", "jia", "zya", "dya"),
        "ju" to listOf("jyu", "jiu", "zyu", "dyu"),
        "jo" to listOf("jyo", "jio", "zyo", "dyo"),
        "nya" to listOf("niya"), "nyu" to listOf("niyu"), "nyo" to listOf("niyo"),
        "hya" to listOf("hiya"), "hyu" to listOf("hiyu"), "hyo" to listOf("hiyo"),
        "bya" to listOf("biya"), "byu" to listOf("biyu"), "byo" to listOf("biyo"),
        "pya" to listOf("piya"), "pyu" to listOf("piyu"), "pyo" to listOf("piyo"),
        "mya" to listOf("miya"), "myu" to listOf("miyu"), "myo" to listOf("miyo"),
        "rya" to listOf("riya", "liya", "lya"), "ryu" to listOf("riyu", "liyu", "lyu"), "ryo" to listOf("riyo", "liyo", "lyo"),
        "tsu" to listOf("cu", "tu"), "shi" to listOf("xi", "si"),
        "chi" to listOf("ci", "ti", "qi"), "ji" to listOf("zi", "di"), "zu" to listOf("du", "dzu"), "fu" to listOf("hu"),
        "fa" to listOf("hufa", "fua"), "fi" to listOf("hufi", "fui"), "fe" to listOf("hufe", "fue"), "fo" to listOf("hufo", "fuo"),
        "kya" to listOf("kiya"), "kyu" to listOf("kiyu"), "kyo" to listOf("kiyo"),
        "gya" to listOf("giya"), "gyu" to listOf("giyu"), "gyo" to listOf("giyo"),
        // Some provider romanizations omit the written geminate or long vowel.
        // Match a complete known phonetic sequence; never skip arbitrary letters.
        "tchi" to listOf("chi", "qi", "ci", "ti"),
        "tcha" to listOf("cha", "tya", "qia", "cia"),
        "tchu" to listOf("chu", "tyu", "qiu", "ciu"),
        "tcho" to listOf("cho", "tyo", "qio", "cio"),
        "ttsu" to listOf("tsu", "cu", "tu"),
        "sshi" to listOf("shi", "xi", "si"),
        "ou" to listOf("o", "oo"), "oo" to listOf("o", "ou"),
        "uu" to listOf("u"), "aa" to listOf("a"), "ii" to listOf("i"),
        "ee" to listOf("e", "ei"), "ei" to listOf("e", "ee"),
        "nn" to listOf("n")
    )

    fun ends(canonical: String, supplied: String, offset: Int): List<Int> {
        if (canonical.isEmpty() || offset !in 0..supplied.length) return emptyList()
        val ends = linkedSetOf<Int>()
        if (supplied.startsWith(canonical, offset)) ends += offset + canonical.length
        val visited = HashSet<Pair<Int, Int>>()
        var budget = 4096
        fun match(index: Int, position: Int) {
            if (--budget < 0 || !visited.add(index to position)) return
            if (index == canonical.length) { ends += position; return }
            if (position >= supplied.length) return
            if (canonical[index] == supplied[position]) match(index + 1, position + 1)
            if (canonical[index] !in "aeioun" && canonical.getOrNull(index + 1) == canonical[index])
                match(index + 1, position)
            for ((from, alternatives) in aliases) {
                if (!canonical.startsWith(from, index)) continue
                for (to in alternatives) if (supplied.startsWith(to, position))
                    match(index + from.length, position + to.length)
            }
            if (canonical[index] == 'r' && canonical.getOrNull(index + 1)?.let { it in "aeiouy" } == true && supplied[position] == 'l')
                match(index + 1, position + 1)
            if (canonical[index] == 'n' && canonical.getOrNull(index + 1)?.let { it in "bpm" } == true && supplied[position] == 'm')
                match(index + 1, position + 1)
            if (canonical[index] == 'n' && canonical.getOrNull(index + 1) != 'n' && supplied.startsWith("nn", position))
                match(index + 1, position + 2)
            // Some providers write isolated vowels as yi/wu. Do not turn the
            // vowel inside ki/shi/etc. into an arbitrary extra consonant.
            if (index == 0 || canonical[index - 1] in "aeioun") {
                val extra = when (canonical[index]) { 'i' -> "yi"; 'u' -> "wu"; else -> null }
                if (extra != null && supplied.startsWith(extra, position)) match(index + 1, position + 2)
            }
        }
        match(0, offset)
        // Exhaustion must not accept an incompletely explored fuzzy match.
        return if (budget >= 0) ends.toList() else ends.filter { supplied.substring(offset, it) == canonical }
    }
}
