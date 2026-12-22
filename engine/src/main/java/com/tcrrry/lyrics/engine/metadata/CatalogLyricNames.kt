package com.tcrrry.lyrics.engine.metadata

/** Exact Apple catalog identities only. An edited manual query must not be silently redirected. */
internal object CatalogLyricNames {
    @Volatile var provider: ((Long) -> List<Pair<String, String>>)? = null

    fun alternate(id: Long, title: String, artist: String, version: (String) -> Set<String>): Pair<String,String>? {
        if (id <= 0 || title.isBlank() || artist.isBlank()) return null
        val rows = provider?.invoke(id) ?: return null
        val policy = MediaMetadataTranslationPolicy
        val sameTitle = { a: String -> policy.normalizeForCompare(a) == policy.normalizeForCompare(title) }
        val sameArtist = { a: String -> policy.artistNamesMatch(a, artist) }
        if (rows.none { sameTitle(it.first) && sameArtist(it.second) }) return null
        val input = version(title)
        return rows.firstOrNull { (t, a) ->
            t.isNotBlank() && a.isNotBlank() && (!sameTitle(t) || !sameArtist(a)) && version(t) == input
        }
    }
}
