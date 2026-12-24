package dev.kifranei.ampp.addon.share

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import dev.kifranei.ampp.media.MediaRuntime
import dev.kifranei.ampp.media.TargetCapabilityInstall

internal class AddonCardSharingFeature {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val worker by lazy { Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AM++ card image export").apply { isDaemon = true }
    } }

    fun install(target: AddonCardSharingIntegration): TargetCapabilityInstall {
        if (Build.VERSION.SDK_INT < 29) return TargetCapabilityInstall.Unsupported("卡片图片保存需要 Android 10+")
        MediaRuntime.context.onClose { worker.shutdownNow() }
        return target.install(::export, ::shareLink)
    }

    /**
     * Send the Apple Music song page link instead of a rendered image. WeChat/QQ unfurl it into
     * their native music/link card, which looks closer to a first-party share than a plain image
     * and needs no story-template rendering at all.
     */
    private fun shareLink(activity: Activity, title: String, url: String, packageName: String) {
        main.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            runCatching {
                check(url.isNotBlank()) { "no Apple Music link for link share" }
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    setPackage(packageName)
                }
                try {
                    activity.startActivity(send)
                    MediaRuntime.log("card_sharing: music link $url delivered directly to $packageName")
                } catch (e: android.content.ActivityNotFoundException) {
                    error("target app not installed: $packageName")
                }
            }.onFailure {
                MediaRuntime.log("card_sharing: link share to $packageName failed", it)
                Toast.makeText(activity.applicationContext, "分享链接失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun export(image: AddonNativeShareImage, target: AddonShareTarget) {
        worker.execute {
            runCatching {
                val bitmap = AddonNativeShareImageComposer.compose(image)
                try {
                    when (target) {
                        AddonShareTarget.SAVE -> save(image, bitmap)
                        AddonShareTarget.SYSTEM -> share(image, bitmap, null)
                        AddonShareTarget.WECHAT -> share(image, bitmap, "com.tencent.mm")
                        AddonShareTarget.QQ -> share(image, bitmap, "com.tencent.mobileqq")
                    }
                } finally { bitmap.recycle() }
            }.onFailure { reportFailure(image, it) }
        }
    }

    private fun save(image: AddonNativeShareImage, bitmap: Bitmap) {
        val resolver = image.activity.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "AMpp-${image.kind.filenameTag}-${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AM++")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val destination = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(destination)).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            check(resolver.update(destination, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null) == 1)
        } catch (error: Throwable) { resolver.delete(destination, null, null); throw error }
        main.post { Toast.makeText(image.activity.applicationContext, image.kind.savedMessage(language(image)), Toast.LENGTH_SHORT).show() }
        MediaRuntime.log("card_sharing: native background and ${image.kind.filenameTag} card saved")
    }

    /** [packageName] null = system chooser; otherwise launch the app's share Activity directly. */
    private fun share(image: AddonNativeShareImage, bitmap: Bitmap, packageName: String?) {
        val folder = File(checkNotNull(image.activity.getExternalFilesDir(Environment.DIRECTORY_PICTURES)), "ampp-card-share")
        check(folder.isDirectory || folder.mkdirs())
        val file = File(folder, "${image.kind.filenameTag}-${UUID.randomUUID()}.png")
        try {
            file.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
        } catch (error: Throwable) { file.delete(); throw error }
        main.post {
            if (image.activity.isFinishing || image.activity.isDestroyed) return@post
            runCatching {
                val uri = image.shareUri(file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, image.title)
                    clipData = ClipData.newRawUri("${image.kind.filenameTag} card", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (packageName != null) setPackage(packageName)
                }
                if (packageName == null) {
                    image.activity.startActivity(Intent.createChooser(send, image.kind.shareTitle(language(image)))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    MediaRuntime.log("card_sharing: native background and ${image.kind.filenameTag} card delivered to system sharing")
                } else {
                    // Android 11+ package-visibility can make resolveActivity() return null even
                    // for installed apps; launch directly and let ActivityNotFoundException surface.
                    try {
                        image.activity.startActivity(send)
                        MediaRuntime.log("card_sharing: native ${image.kind.filenameTag} card delivered directly to $packageName")
                    } catch (e: android.content.ActivityNotFoundException) {
                        error("target app not installed: $packageName")
                    }
                }
            }.onFailure { reportFailure(image, it) }
        }
    }

    private fun language(image: AddonNativeShareImage) = image.activity.resources.configuration.locales[0].language

    private fun reportFailure(image: AddonNativeShareImage, error: Throwable) {
        MediaRuntime.log("native ${image.kind.filenameTag} card export failed", error)
        main.post { Toast.makeText(image.activity.applicationContext, image.kind.failureMessage(language(image)), Toast.LENGTH_SHORT).show() }
    }
}
