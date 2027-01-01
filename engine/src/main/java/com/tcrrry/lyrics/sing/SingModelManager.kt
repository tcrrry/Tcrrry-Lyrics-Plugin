/*
 * On-demand model resource manager for AM++ Sing.
 * Separates large model weights from the base plugin ZIP, providing progress tracking,
 * cancellation, SHA-256 integrity verification, catalog update discovery, and safe failure handling.
 */
package com.tcrrry.lyrics.sing

import com.tcrrry.lyrics.sources.LyricsTraffic
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class SingDownloadProgress(
    val fileName: String,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val fraction: Float,
    val stage: String
)

data class SingCatalogUpdateResult(
    val currentVersion: Int,
    val remoteVersion: Int,
    val hasUpdate: Boolean,
    val snapshot: SingCatalogSnapshot,
    val message: String
)

class SingModelManager @JvmOverloads constructor(
    dataDirectory: File,
    val externalModelsDir: File? = null,
    val siblingModelsDir: File? = null
) {
    companion object {
        private const val TAG = "AM++_Sing_Models"
    }

    val modelsDir: File = File(dataDirectory, "sing-models")
    private val catalogCacheFile: File = File(modelsDir, "catalog-cache.json")
    private val lfsCacheFile: File = File(modelsDir, "lfs-cache.json")

    @Volatile
    private var cachedCatalog: SingCatalogSnapshot = loadCachedOrBuiltInCatalog()

    fun catalog(): SingCatalogSnapshot = cachedCatalog

    fun modelFile(version: SingModelVersion): File {
        val internalFile = File(modelsDir, version.fileName)
        if (internalFile.isFile) return internalFile
        val extFile = externalModelsDir?.let { File(it, version.fileName) }
        if (extFile != null && extFile.isFile) return extFile
        val sibFile = siblingModelsDir?.let { File(it, version.fileName) }
        if (sibFile != null && sibFile.isFile) return sibFile
        return internalFile
    }

    fun checkIntegrity(version: SingModelVersion): SingModelIntegrity {
        val file = modelFile(version)
        return SingModelCatalog.verifyIntegrity(file, version)
    }

    /** Fast UI-safe existence & byte-length check without computing SHA-256 on the main thread. */
    fun quickIntegrityCheck(version: SingModelVersion): SingModelIntegrity {
        val file = modelFile(version)
        if (!file.isFile) return SingModelIntegrity.MISSING
        if (version.sizeBytes > 0L && file.length() != version.sizeBytes) {
            return SingModelIntegrity.SIZE_MISMATCH
        }
        return SingModelIntegrity.READY
    }

    fun isReady(version: SingModelVersion): Boolean =
        checkIntegrity(version) == SingModelIntegrity.READY

    fun statusDescription(version: SingModelVersion): String = when (checkIntegrity(version)) {
        SingModelIntegrity.READY -> "已下载并校验通过 (${formatMb(version.sizeBytes)})"
        SingModelIntegrity.MISSING -> "未下载 (${formatMb(version.sizeBytes)})"
        SingModelIntegrity.SIZE_MISMATCH -> "文件大小不匹配（可能未下载完整），请重新下载"
        SingModelIntegrity.CORRUPTED -> "SHA-256 校验失败（文件已损坏），请重新下载"
    }

    fun listInstalledFiles(): List<File> {
        fun collect(dir: File?): List<File> =
            dir?.listFiles { f ->
                f.isFile && (f.name.endsWith(".onnx", true) ||
                    f.name.endsWith(".mnn", true) ||
                    f.name.endsWith(".vinet", true))
            }?.toList().orEmpty()
        val merged = LinkedHashMap<String, File>()
        for (f in collect(siblingModelsDir)) merged[f.name] = f
        for (f in collect(externalModelsDir)) merged[f.name] = f
        for (f in collect(modelsDir)) merged[f.name] = f
        return merged.values.sortedBy { it.name }
    }

    fun isDeletableLocally(version: SingModelVersion): Boolean {
        val internalFile = File(modelsDir, version.fileName)
        if (internalFile.exists()) return true
        val extFile = externalModelsDir?.let { File(it, version.fileName) }
        return extFile != null && extFile.exists()
    }

    fun isReusedFromSiblingOnly(version: SingModelVersion): Boolean =
        !isDeletableLocally(version) &&
            (siblingModelsDir?.let { File(it, version.fileName).isFile } == true)

    fun deleteModel(version: SingModelVersion): Boolean {
        val internalFile = File(modelsDir, version.fileName)
        val extFile = externalModelsDir?.let { File(it, version.fileName) }
        val tmp = File(modelsDir, "${version.fileName}.tmp")
        tmp.delete()
        val okInt = !internalFile.exists() || internalFile.delete()
        val okExt = extFile == null || !extFile.exists() || extFile.delete()
        return okInt && okExt
    }

    /**
     * Downloads [version] atomically with progress reporting and mandatory SHA-256 verification.
     * Never corrupts an existing valid file; cleans up temporary files on failure/cancel.
     */
    @Throws(IOException::class)
    fun downloadModel(
        version: SingModelVersion,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (SingDownloadProgress) -> Unit = {}
    ): File {
        if (!modelsDir.exists() && !modelsDir.mkdirs() && !modelsDir.isDirectory) {
            throw IOException("无法创建模型目录: ${modelsDir.absolutePath}")
        }
        val existingReady = checkIntegrity(version) == SingModelIntegrity.READY
        val existingTarget = modelFile(version)
        if (existingReady) {
            onProgress(
                SingDownloadProgress(
                    fileName = version.fileName,
                    bytesDownloaded = existingTarget.length(),
                    totalBytes = existingTarget.length(),
                    fraction = 1.0f,
                    stage = "模型已就绪"
                )
            )
            return existingTarget
        }
        if (version.url.isBlank() && version.fallbackUrl.isBlank()) {
            val dropDir = externalModelsDir?.absolutePath
                ?: "/sdcard/Android/data/com.apple.android.music/files/sing-models"
            throw IOException("本地加速模型 ${version.fileName} 尚未放入设备目录 ($dropDir)")
        }

        val target = File(modelsDir, version.fileName)
        val tmp = File(modelsDir, "${version.fileName}.tmp")
        tmp.delete()
        try {
            val onProgressReport: (Long, Long) -> Unit = { done, total ->
                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                onProgress(
                    SingDownloadProgress(
                        fileName = version.fileName,
                        bytesDownloaded = done,
                        totalBytes = total,
                        fraction = frac * 0.92f,
                        stage = "正在下载 ${version.fileName}"
                    )
                )
            }
            try {
                downloadWithRedirects(version.url, tmp, version.sizeBytes, cancelFlag, onProgressReport)
            } catch (primaryError: IOException) {
                if (cancelFlag.get() || version.fallbackUrl.isBlank()) throw primaryError
                Log.w(TAG, "Primary URL failed for ${version.fileName}, retrying fallback mirror: ${primaryError.message}")
                tmp.delete()
                onProgress(
                    SingDownloadProgress(
                        fileName = version.fileName,
                        bytesDownloaded = 0L,
                        totalBytes = version.sizeBytes,
                        fraction = 0f,
                        stage = "主源失败，正在切换镜像下载..."
                    )
                )
                downloadWithRedirects(version.fallbackUrl, tmp, version.sizeBytes, cancelFlag, onProgressReport)
            }
            if (cancelFlag.get()) throw IOException("下载已取消")
            onProgress(
                SingDownloadProgress(
                    fileName = version.fileName,
                    bytesDownloaded = tmp.length(),
                    totalBytes = version.sizeBytes.takeIf { it > 0L } ?: tmp.length(),
                    fraction = 0.95f,
                    stage = "正在校验 SHA-256 完整性..."
                )
            )
            val integrity = SingModelCatalog.verifyIntegrity(tmp, version)
            if (integrity != SingModelIntegrity.READY) {
                throw IOException(
                    when (integrity) {
                        SingModelIntegrity.SIZE_MISMATCH ->
                            "模型文件大小校验失败：期望 ${version.sizeBytes} B，实际 ${tmp.length()} B"
                        SingModelIntegrity.CORRUPTED ->
                            "模型 SHA-256 校验失败，文件可能损坏或下载被篡改"
                        else -> "模型文件验证失败 ($integrity)"
                    }
                )
            }
            if (target.exists() && !target.delete()) {
                throw IOException("无法覆盖旧模型文件: ${target.name}")
            }
            if (!tmp.renameTo(target)) {
                throw IOException("无法保存已校验的模型文件: ${target.name}")
            }
            onProgress(
                SingDownloadProgress(
                    fileName = version.fileName,
                    bytesDownloaded = target.length(),
                    totalBytes = target.length(),
                    fraction = 1.0f,
                    stage = "下载并校验完成"
                )
            )
            return target
        } catch (e: IOException) {
            tmp.delete()
            throw e
        } catch (t: Throwable) {
            tmp.delete()
            throw IOException("模型下载失败: ${t.message}", t)
        }
    }

    /**
     * Fetches the latest remote catalog (`models.json` + Git-LFS SHA-256 tree) from HuggingFace.
     */
    @Throws(IOException::class)
    fun refreshCatalog(cancelFlag: AtomicBoolean = AtomicBoolean(false)): SingCatalogUpdateResult {
        val currentVersion = cachedCatalog.version
        val catalogText = fetchText(SingModelCatalog.REMOTE_CATALOG_URL, cancelFlag)
        val lfsText = try {
            fetchText(SingModelCatalog.REMOTE_LFS_TREE_URL, cancelFlag)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to fetch LFS tree metadata, falling back to built-in SHA-256 table: ${t.message}")
            null
        }
        val lfsMap = if (lfsText != null) {
            try {
                SingModelCatalog.parseLfsTreeJson(lfsText)
            } catch (_: Throwable) {
                emptyMap()
            }
        } else {
            emptyMap()
        }
        val parsed = SingModelCatalog.mergeBuiltInSpecialists(
            SingModelCatalog.parseCatalogJson(catalogText, lfsMap)
        )
        if (parsed.models.isEmpty()) {
            throw IOException("远端模型清单为空")
        }
        modelsDir.mkdirs()
        try {
            catalogCacheFile.writeText(catalogText, Charsets.UTF_8)
            if (lfsText != null) lfsCacheFile.writeText(lfsText, Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to persist cached catalog: ${t.message}")
        }
        cachedCatalog = parsed
        val hasUpdate = parsed.version > currentVersion
        val msg = if (hasUpdate) {
            "发现新版本模型目录 v${parsed.version}（原 v$currentVersion），共 ${parsed.models.size} 个模型"
        } else {
            "模型目录已是最新 (v${parsed.version})，共 ${parsed.models.size} 个模型"
        }
        return SingCatalogUpdateResult(currentVersion, parsed.version, hasUpdate, parsed, msg)
    }

    private fun loadCachedOrBuiltInCatalog(): SingCatalogSnapshot {
        return try {
            if (catalogCacheFile.isFile) {
                val lfs = if (lfsCacheFile.isFile) {
                    try {
                        SingModelCatalog.parseLfsTreeJson(lfsCacheFile.readText(Charsets.UTF_8))
                    } catch (_: Throwable) {
                        emptyMap()
                    }
                } else {
                    emptyMap()
                }
                val parsed = SingModelCatalog.mergeBuiltInSpecialists(
                    SingModelCatalog.parseCatalogJson(catalogCacheFile.readText(Charsets.UTF_8), lfs)
                )
                if (parsed.models.isNotEmpty() && parsed.version >= SingModelCatalog.CATALOG_VERSION) {
                    return parsed
                }
            }
            SingModelCatalog.builtInCatalog()
        } catch (_: Throwable) {
            SingModelCatalog.builtInCatalog()
        }
    }

    private fun fetchText(urlStr: String, cancelFlag: AtomicBoolean): String {
        val tmp = File.createTempFile("sing_cat_", ".tmp", modelsDir.apply { mkdirs() })
        try {
            downloadWithRedirects(urlStr, tmp, -1L, cancelFlag) { _, _ -> }
            return tmp.readText(Charsets.UTF_8)
        } finally {
            tmp.delete()
        }
    }

    private fun downloadWithRedirects(
        urlStr: String,
        dest: File,
        expectedSize: Long,
        cancelFlag: AtomicBoolean,
        onBytes: (Long, Long) -> Unit
    ) {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            if (cancelFlag.get()) throw IOException("下载已取消")
            LyricsTraffic.begin(LyricsTraffic.Source.SING)
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "AMPlusPlus-AudioEnhancer-Sing/1.0")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("下载重定向缺少 Location (HTTP $code)")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("服务器返回错误 HTTP $code")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
                var downloaded = 0L
                val buf = ByteArray(65536)
                var lastReportMs = 0L
                LyricsTraffic.count(conn.inputStream, LyricsTraffic.Source.SING).use { input ->
                    FileOutputStream(dest).use { output ->
                        while (true) {
                            if (cancelFlag.get()) throw IOException("下载已取消")
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 80L || (total > 0L && downloaded >= total)) {
                                lastReportMs = now
                                onBytes(downloaded, total)
                            }
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("下载重定向次数过多")
    }

    private fun formatMb(bytes: Long): String =
        if (bytes <= 0L) "未知大小" else String.format("%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
}
