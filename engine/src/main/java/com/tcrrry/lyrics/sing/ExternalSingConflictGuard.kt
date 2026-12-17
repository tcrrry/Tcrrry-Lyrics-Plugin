package com.tcrrry.lyrics.sing

import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Proxy
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic conflict guard against sibling `AudioEnhancer` (`com.excent.audioenhancer`).
 *
 * When both plugins are installed in Apple Music and `AudioEnhancer` has its `SING` module
 * enabled (either persisted in `modules-v2` or already mounted in the ExoPlayer audio sink),
 * `Tcrrry-Lyrics-Plugin` automatically yields and disables its own vocal separation module.
 */
object ExternalSingConflictGuard {
    const val AUDIO_ENHANCER_PLUGIN_ID = "com.excent.audioenhancer"
    const val AUDIO_ENHANCER_SETTINGS_FILE = "modules-v2"
    private const val AUDIO_ENHANCER_BACKUP_FILE = "modules-v2.bak"
    private const val POLL_INTERVAL_MS = 1500L

    @JvmStatic
    fun pluginsRootDir(ourDataDir: File?): File? =
        ourDataDir?.parentFile?.parentFile

    @JvmStatic
    fun isAudioEnhancerPluginEnabled(ourDataDir: File?): Boolean {
        val installedFile = pluginsRootDir(ourDataDir)?.let { File(it, "installed.json") } ?: return false
        if (!installedFile.isFile) return false
        return try {
            val root = JSONObject(installedFile.readText(Charsets.UTF_8))
            val entry = root.optJSONObject(AUDIO_ENHANCER_PLUGIN_ID) ?: return false
            !entry.optBoolean("deleted", false) && entry.optBoolean("enabled", false)
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun audioEnhancerDataDir(ourDataDir: File?): File? =
        ourDataDir?.parentFile?.let { File(it, AUDIO_ENHANCER_PLUGIN_ID) }

    @JvmStatic
    fun isAudioEnhancerSingEnabled(ourDataDir: File?): Boolean {
        if (!isAudioEnhancerPluginEnabled(ourDataDir)) return false
        val aeDir = audioEnhancerDataDir(ourDataDir) ?: return false
        val primary = File(aeDir, AUDIO_ENHANCER_SETTINGS_FILE)
        val backup = File(aeDir, AUDIO_ENHANCER_BACKUP_FILE)
        val target = when {
            primary.isFile && primary.length() > 0L -> primary
            backup.isFile && backup.length() > 0L -> backup
            else -> return false
        }
        return try {
            val props = Properties()
            FileInputStream(target).use { props.load(it) }
            props.getProperty("SING")?.trim()?.equals("true", ignoreCase = true) == true
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun isExternalSingProxy(processor: Any?): Boolean {
        if (processor == null) return false
        if (!Proxy.isProxyClass(processor.javaClass)) return false
        return try {
            val handler = Proxy.getInvocationHandler(processor) ?: return false
            if (handler is SingProxyAudioProcessor) return false
            val clsName = handler.javaClass.name
            clsName.contains("SingProxyAudioProcessor")
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun watchAudioEnhancer(ourDataDir: File?, onConflict: () -> Unit): AutoCloseable {
        val triggered = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val aeDir = audioEnhancerDataDir(ourDataDir)
        val installedFile = pluginsRootDir(ourDataDir)?.let { File(it, "installed.json") }
        var lastModified = -1L
        var lastLength = -1L
        var lastInstalledMod = -1L
        var lastInstalledLen = -1L

        fun checkNow(force: Boolean) {
            if (closed.get() || triggered.get()) return
            val f = aeDir?.let { File(it, AUDIO_ENHANCER_SETTINGS_FILE) }
            val curMod = if (f != null && f.isFile) f.lastModified() else 0L
            val curLen = if (f != null && f.isFile) f.length() else 0L
            val curInstMod = if (installedFile != null && installedFile.isFile) installedFile.lastModified() else 0L
            val curInstLen = if (installedFile != null && installedFile.isFile) installedFile.length() else 0L
            if (!force && curMod == lastModified && curLen == lastLength &&
                curInstMod == lastInstalledMod && curInstLen == lastInstalledLen
            ) {
                return
            }
            lastModified = curMod
            lastLength = curLen
            lastInstalledMod = curInstMod
            lastInstalledLen = curInstLen
            if (isAudioEnhancerSingEnabled(ourDataDir) && triggered.compareAndSet(false, true)) {
                onConflict()
            }
        }

        checkNow(force = true)
        if (triggered.get()) {
            return AutoCloseable { closed.set(true) }
        }

        val observer: FileObserver? = if (aeDir != null && aeDir.isDirectory) {
            try {
                val mask = FileObserver.CLOSE_WRITE or
                    FileObserver.MOVED_TO or
                    FileObserver.CREATE or
                    FileObserver.MODIFY
                @Suppress("DEPRECATION")
                object : FileObserver(aeDir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null || path.startsWith(AUDIO_ENHANCER_SETTINGS_FILE)) {
                            checkNow(force = true)
                        }
                    }
                }.apply { startWatching() }
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
        val pollTask = object : Runnable {
            override fun run() {
                if (closed.get() || triggered.get()) return
                checkNow(force = false)
                if (!closed.get() && !triggered.get()) {
                    handler?.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
        handler?.postDelayed(pollTask, POLL_INTERVAL_MS)

        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                runCatching { observer?.stopWatching() }
                handler?.removeCallbacks(pollTask)
            }
        }
    }
}
