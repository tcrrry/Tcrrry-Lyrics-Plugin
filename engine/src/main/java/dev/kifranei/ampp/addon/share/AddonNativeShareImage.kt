package dev.kifranei.ampp.addon.share

import android.app.Activity
import android.net.Uri
import java.io.File

/** The two image layers produced by Apple Music's native story share renderer. */
internal data class AddonNativeShareImage(
    val activity: Activity,
    val title: String,
    val cardUri: Uri,
    val backgroundUri: Uri,
    val kind: AddonSharedCardKind,
    /** Apple Music song id used to build a shareable music.apple.com link; 0 when unavailable. */
    val appleMusicId: Long = 0L,
    val shareUri: (File) -> Uri,
)
