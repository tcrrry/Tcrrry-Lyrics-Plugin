package dev.kifranei.ampp.addon.share

internal enum class AddonSharedCardKind(val shareId: String, val saveId: String, val filenameTag: String) {
    LYRICS("amppShareLyricsImage", "amppSaveLyricsImage", "lyrics"),
    SONG("amppShareSongImage", "amppSaveSongImage", "song");

    private fun chinese(language: String) = language.equals("zh", ignoreCase = true)
    fun label(language: String) = if (chinese(language)) {
        if (this == LYRICS) "歌词卡片" else "歌曲卡片"
    } else if (this == LYRICS) "lyrics card" else "song card"
    fun saveLabel(language: String) = if (chinese(language)) "保存${label(language)}" else "Save ${label(language)}"
    fun shareTitle(language: String) = if (chinese(language)) "分享${label(language)}" else "Share ${label(language)}"
    fun savedMessage(language: String) = if (chinese(language)) "${label(language)}已保存到相册" else "Saved to Photos"
    fun failureMessage(language: String, generation: Boolean = false) = if (chinese(language)) {
        "${label(language)}${if (generation) "暂时无法生成" else "导出失败"}，请重试"
    } else if (generation) "Could not generate the card. Please try again." else "Could not export the card. Please try again."
}

/** Where a generated card is delivered. SYSTEM uses the Android chooser; WECHAT/QQ bypass it. */
internal enum class AddonShareTarget {
    SYSTEM, SAVE, WECHAT, QQ
}

/** Retain the selected action on the progress fragment while AM renders its story template. */
internal data class AddonSharedCardAction(val kind: AddonSharedCardKind, val target: AddonShareTarget) {
    val id: String get() = when (target) {
        AddonShareTarget.SYSTEM -> kind.shareId
        AddonShareTarget.SAVE -> kind.saveId
        AddonShareTarget.WECHAT -> "${kind.shareId}_wechat"
        AddonShareTarget.QQ -> "${kind.shareId}_qq"
    }
    val save: Boolean get() = target == AddonShareTarget.SAVE
    companion object {
        fun fromId(id: String?): AddonSharedCardAction? {
            if (id == null) return null
            for (kind in AddonSharedCardKind.entries) {
                when (id) {
                    kind.shareId -> return AddonSharedCardAction(kind, AddonShareTarget.SYSTEM)
                    kind.saveId -> return AddonSharedCardAction(kind, AddonShareTarget.SAVE)
                    "${kind.shareId}_wechat" -> return AddonSharedCardAction(kind, AddonShareTarget.WECHAT)
                    "${kind.shareId}_qq" -> return AddonSharedCardAction(kind, AddonShareTarget.QQ)
                }
            }
            return null
        }
    }
}
