/*
 * On-demand native runtime downloader & loader (Scheme A) for AM++ Sing.
 * Reuses upstream Sing for Android v1.2 DSP/MNN native libraries and Maven Central
 * ONNX Runtime / Qualcomm QNN Runtime AARs without bloating the base AM++ plugin ZIP.
 */
package com.tcrrry.lyrics.sing

import com.tcrrry.lyrics.sources.LyricsTraffic
import android.util.Log
import org.francasio.sing.util.NativeEnv
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * Downloads, verifies, extracts, and loads native runtime `.so` libraries on demand into
 * `<cacheDir>/sing_runtime/<abi>/` with read-only (`0555`) permissions (Android 14+ W^X compliant).
 */
class SingRuntimeManager @JvmOverloads constructor(
    cacheBaseDir: File,
    private val profile: SingDeviceProfile = SingDeviceProfile.detect(),
    private val siblingCacheBaseDir: File? = null
) {
    data class RemoteArtifact(
        val id: String,
        val url: String,
        val digestAlgo: String, // "SHA-256" or "SHA-1"
        val expectedDigest: String
    )

    companion object {
        private const val TAG = "AM++_Sing_Runtime"
        private const val UPSTREAM_VERSION = "v1.2"
        private const val ORT_QNN_VERSION = "1.29.0"
        private const val ORT_STD_VERSION = "1.30.0"
        private const val QNN_RUNTIME_VERSION = "2.51.0"

        val UPSTREAM_APK_BY_ABI: Map<String, RemoteArtifact> = mapOf(
            "arm64-v8a" to RemoteArtifact(
                id = "sing-dsp-v1.2-arm64",
                url = "https://github.com/22cms/sing-for-android/releases/download/$UPSTREAM_VERSION/app-arm64-v8a-release.apk",
                digestAlgo = "SHA-256",
                expectedDigest = "77b28b55ce21135ccd29d1ca41ca21305c4217f0113b36e2d4acd2d77c3e67de"
            ),
            "armeabi-v7a" to RemoteArtifact(
                id = "sing-dsp-v1.2-arm32",
                url = "https://github.com/22cms/sing-for-android/releases/download/$UPSTREAM_VERSION/app-armeabi-v7a-release.apk",
                digestAlgo = "SHA-256",
                expectedDigest = "d896f519328a43a84cb276125987f56ee74b0336295c60cd5b27386563947154"
            ),
            "x86_64" to RemoteArtifact(
                id = "sing-dsp-v1.2-x86_64",
                url = "https://github.com/22cms/sing-for-android/releases/download/$UPSTREAM_VERSION/app-x86_64-release.apk",
                digestAlgo = "SHA-256",
                expectedDigest = "65e1ad032a574bafcc2e070be339a1c4e01738793b32d78f7568cd464cfd90b0"
            )
        )

        val ORT_QNN_AAR = RemoteArtifact(
            id = "onnxruntime-android-qnn-$ORT_QNN_VERSION",
            url = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android-qnn/$ORT_QNN_VERSION/onnxruntime-android-qnn-$ORT_QNN_VERSION.aar",
            digestAlgo = "SHA-1",
            expectedDigest = "1a09d294a9df7603aa01a54fb381aaa409323d24"
        )

        val ORT_STD_AAR = RemoteArtifact(
            id = "onnxruntime-android-$ORT_STD_VERSION",
            url = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/$ORT_STD_VERSION/onnxruntime-android-$ORT_STD_VERSION.aar",
            digestAlgo = "SHA-1",
            expectedDigest = "656d941369b97c730c4dc963799b159667893a45"
        )

        val QNN_RUNTIME_AAR = RemoteArtifact(
            id = "qnn-runtime-$QNN_RUNTIME_VERSION",
            url = "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/$QNN_RUNTIME_VERSION/qnn-runtime-$QNN_RUNTIME_VERSION.aar",
            digestAlgo = "SHA-1",
            expectedDigest = "f3d9f398a405bd959b1c3afba7e754068a30f3b1"
        )

        private val DSP_LIBS = listOf("libdl_android_stub.so", "libMNN.so", "libsing_dsp.so")
        private val ORT_LIBS = listOf("libonnxruntime.so", "libonnxruntime4j_jni.so")
        private val QNN_CORE_LIBS = listOf(
            "libc++.so", "ld-android.so", "libdl_android.so", "libbase.so",
            "libdmabufheap.so", "libcutils.so", "libvndksupport.so", "libutils.so",
            "libhardware.so", "libhidlbase.so", "libvmmem.so",
            "vendor.qti.hardware.dsp@1.0.so", "libcdsprpc.so",
            "libQnnSystem.so", "libQnnHtp.so", "libQnnHtpPrepare.so"
        )

        @JvmStatic
        fun resolveSupportedAbi(profile: SingDeviceProfile): String {
            for (abi in profile.supportedAbis) {
                if (UPSTREAM_APK_BY_ABI.containsKey(abi)) return abi
            }
            return "arm64-v8a"
        }

        @JvmStatic
        fun computeDigest(file: File, algorithm: String): String {
            val md = MessageDigest.getInstance(algorithm)
            val buf = ByteArray(65536)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    val abi: String = resolveSupportedAbi(profile)
    val runtimeDir: File = File(File(cacheBaseDir, "sing_runtime"), abi)
    val qnnCacheDir: File = File(cacheBaseDir, "sing_qnn_cache")
    private val siblingRuntimeDir: File? = siblingCacheBaseDir?.let { File(File(it, "sing_runtime"), abi) }

    @Volatile private var ortLoaded = false
    @Volatile private var qnnLoaded = false

    init {
        NativeEnv.dspLoader = { loadDspLibraries() }
        NativeEnv.mnnLoader = { loadMnnLibrary() }
    }

    fun isDspInstalled(): Boolean =
        File(runtimeDir, "libsing_dsp.so").isFile && File(runtimeDir, "libMNN.so").isFile

    fun isOnnxInstalled(): Boolean =
        File(runtimeDir, "libonnxruntime.so").isFile && File(runtimeDir, "libonnxruntime4j_jni.so").isFile

    fun isQnnInstalled(): Boolean {
        if (!profile.supportsQnnHtp) return false
        val coreOk = File(runtimeDir, "libQnnHtp.so").isFile && File(runtimeDir, "libQnnSystem.so").isFile
        if (!coreOk) return false
        val arch = profile.hexagonArch ?: return true
        return File(runtimeDir, "libQnnHtp${arch}Stub.so").isFile &&
            File(runtimeDir, "libQnnHtp${arch}Skel.so").isFile
    }

    fun ensureDspReady(
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ) {
        if (!isDspInstalled()) {
            tryReuseSiblingLibs(DSP_LIBS.toSet())
        }
        if (!isDspInstalled()) {
            val artifact = UPSTREAM_APK_BY_ABI[abi]
                ?: throw IOException("不支持当前设备架构: $abi")
            downloadAndExtract(
                artifact = artifact,
                entryPrefix = "lib/$abi/",
                wantedNames = DSP_LIBS.toSet(),
                cancelFlag = cancelFlag,
                statusPrefix = "正在下载 DSP 与 MNN 运行库 ($abi)",
                onProgress = onProgress
            )
        }
        if (!loadDspLibraries()) {
            throw UnsatisfiedLinkError("无法加载 libsing_dsp.so (${runtimeDir.absolutePath})")
        }
    }

    fun ensureOnnxReady(
        requireQnn: Boolean,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ) {
        ensureDspReady(cancelFlag, onProgress)

        val useQnnBuild = profile.isArm64 && profile.supportsQnnHtp
        if (!isOnnxInstalled()) {
            tryReuseSiblingLibs(ORT_LIBS.toSet())
        }
        if (!isOnnxInstalled()) {
            val ortArtifact = if (useQnnBuild) ORT_QNN_AAR else ORT_STD_AAR
            downloadAndExtract(
                artifact = ortArtifact,
                entryPrefix = "jni/$abi/",
                wantedNames = ORT_LIBS.toSet(),
                cancelFlag = cancelFlag,
                statusPrefix = "正在下载 ONNX Runtime 运行库",
                onProgress = onProgress
            )
        }

        if (requireQnn && useQnnBuild && !isQnnInstalled()) {
            val wanted = LinkedHashSet<String>(QNN_CORE_LIBS)
            val arch = profile.hexagonArch
            if (arch != null) {
                wanted.add("libQnnHtp${arch}Stub.so")
                wanted.add("libQnnHtp${arch}Skel.so")
            }
            tryReuseSiblingLibs(wanted)
        }
        if (requireQnn && useQnnBuild && !isQnnInstalled()) {
            val wanted = LinkedHashSet<String>(QNN_CORE_LIBS)
            val arch = profile.hexagonArch
            if (arch != null) {
                wanted.add("libQnnHtp${arch}Stub.so")
                wanted.add("libQnnHtp${arch}Skel.so")
            }
            downloadAndExtract(
                artifact = QNN_RUNTIME_AAR,
                entryPrefix = "jni/$abi/",
                wantedNames = wanted,
                extraPrefix = "assets/",
                cancelFlag = cancelFlag,
                statusPrefix = "正在下载高通 QNN HTP 运行库 (${arch ?: "Hexagon"})",
                onProgress = onProgress
            )
            // Mirror upstream fallback: if libdl_android.so was not in QNN AAR, copy libdl_android_stub.so.
            val dlAndroid = File(runtimeDir, "libdl_android.so")
            val dlStub = File(runtimeDir, "libdl_android_stub.so")
            if (!dlAndroid.isFile && dlStub.isFile) {
                try {
                    dlStub.copyTo(dlAndroid, overwrite = true)
                    dlAndroid.setWritable(false, false)
                    dlAndroid.setReadable(true, false)
                    dlAndroid.setExecutable(true, false)
                } catch (_: Throwable) {}
            }
        }

        configureFastRpcPaths()
        if (requireQnn && useQnnBuild && isQnnInstalled()) {
            loadQnnLibraries()
        }
        loadOnnxLibraries()
    }

    @Synchronized
    fun loadMnnLibrary(): Boolean {
        if (NativeEnv.isMnnLoaded()) return true
        val file = File(runtimeDir, "libMNN.so")
        if (!file.isFile) return false
        return try {
            System.load(file.absolutePath)
            NativeEnv.markMnnLoaded()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load ${file.name}: ${t.message}")
            false
        }
    }

    @Synchronized
    fun loadDspLibraries(): Boolean {
        if (NativeEnv.isDspLoaded()) return true
        loadMnnLibrary()
        val stub = File(runtimeDir, "libdl_android_stub.so")
        if (stub.isFile) {
            try {
                System.load(stub.absolutePath)
            } catch (_: Throwable) {
                // Optional on Android versions where libdl_android is present.
            }
        }
        val dsp = File(runtimeDir, "libsing_dsp.so")
        if (!dsp.isFile) return false
        return try {
            System.load(dsp.absolutePath)
            NativeEnv.markDspLoaded()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load libsing_dsp.so: ${t.message}", t)
            false
        }
    }

    @Synchronized
    fun loadQnnLibraries(): Boolean {
        if (qnnLoaded) return true
        if (!isQnnInstalled()) return false
        configureFastRpcPaths()
        // Load QNN core dependencies in bottom-up order BEFORE the arch-specific HTP stub!
        for (name in QNN_CORE_LIBS) {
            val candidates = if (name == "libdl_android.so") {
                listOf("libdl_android.so", "libdl_android_stub.so")
            } else {
                listOf(name)
            }
            var loaded = false
            for (cand in candidates) {
                val f = File(runtimeDir, cand)
                if (!f.isFile) continue
                try {
                    System.load(f.absolutePath)
                    loaded = true
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "Preload $cand warning: ${t.message}")
                }
            }
            if (!loaded && (name == "libcdsprpc.so" || name == "vendor.qti.hardware.dsp@1.0.so")) {
                try {
                    System.loadLibrary(name.removePrefix("lib").removeSuffix(".so"))
                } catch (_: Throwable) {}
            }
        }
        val arch = profile.hexagonArch
        if (arch != null) {
            val stub = File(runtimeDir, "libQnnHtp${arch}Stub.so")
            if (stub.isFile) {
                try {
                    System.load(stub.absolutePath)
                } catch (t: Throwable) {
                    Log.w(TAG, "Preload ${stub.name} warning: ${t.message}")
                }
            }
        }
        qnnLoaded = true
        return true
    }

    @Synchronized
    fun loadOnnxLibraries() {
        if (ortLoaded) return
        val ort = File(runtimeDir, "libonnxruntime.so")
        val jni = File(runtimeDir, "libonnxruntime4j_jni.so")
        if (!ort.isFile || !jni.isFile) {
            throw UnsatisfiedLinkError("ONNX Runtime native libraries missing in ${runtimeDir.absolutePath}")
        }
        configureFastRpcPaths()
        System.setProperty("onnxruntime.native.path", runtimeDir.absolutePath)

        System.load(ort.absolutePath)
        System.load(jni.absolutePath)
        preInitializeOnnxRuntimeApi()
        ortLoaded = true
    }

    fun configureFastRpcPaths() {
        runtimeDir.mkdirs()
        qnnCacheDir.mkdirs()
        val existingLd = System.getenv("LD_LIBRARY_PATH") ?: ""
        if (!existingLd.split(':').contains(runtimeDir.absolutePath)) {
            val newLd = if (existingLd.isEmpty()) runtimeDir.absolutePath else "${runtimeDir.absolutePath}:$existingLd"
            NativeEnv.safeSetenv("LD_LIBRARY_PATH", newLd)
        }
        val paths = linkedSetOf(
            runtimeDir.absolutePath,
            "/vendor/lib/rfsa/adsp",
            "/vendor/dsp/cdsp",
            "/system/lib/rfsa/adsp",
            "/system/vendor/lib/rfsa/adsp",
            "/dsp"
        )
        val joined = paths.joinToString(";")
        NativeEnv.safeSetenv("ADSP_LIBRARY_PATH", joined)
        NativeEnv.safeSetenv("DSP_LIBRARY_PATH", joined)
    }

    private fun preInitializeOnnxRuntimeApi() {
        try {
            val cl = SingRuntimeManager::class.java.classLoader
            val cls = Class.forName("ai.onnxruntime.OnnxRuntime", false, cl)
            val initMethod = cls.getDeclaredMethod("initialiseAPIBase", Int::class.javaPrimitiveType)
            initMethod.isAccessible = true
            val handle = initMethod.invoke(null, 23) as Long
            val handleField = cls.getDeclaredField("ortApiHandle")
            handleField.isAccessible = true
            handleField.setLong(null, handle)

            try {
                val initProviders = cls.getDeclaredMethod("initialiseProviders", Long::class.javaPrimitiveType)
                initProviders.isAccessible = true
                val providers = initProviders.invoke(null, handle)
                val providersField = cls.getDeclaredField("providers")
                providersField.isAccessible = true
                providersField.set(null, providers)
            } catch (_: Throwable) {
                // Non-fatal if provider enumeration differs across ORT versions.
            }

            val loadedField = cls.getDeclaredField("loaded")
            loadedField.isAccessible = true
            loadedField.setBoolean(null, true)
            Log.i(TAG, "Pre-initialized ai.onnxruntime.OnnxRuntime handle=$handle")
        } catch (t: Throwable) {
            Log.w(TAG, "Pre-init OnnxRuntime reflection warning: ${t.message}")
        }
    }

    private fun tryReuseSiblingLibs(wantedNames: Set<String>) {
        val srcDir = siblingRuntimeDir ?: return
        if (!srcDir.isDirectory) return
        runtimeDir.mkdirs()
        for (name in wantedNames) {
            val target = File(runtimeDir, name)
            if (target.isFile && target.length() > 0L) continue
            val src = File(srcDir, name)
            if (!src.isFile || src.length() <= 0L) continue
            val tmp = File(runtimeDir, "$name.tmp")
            try {
                src.copyTo(tmp, overwrite = true)
                if (target.exists()) {
                    target.setWritable(true, true)
                    target.delete()
                }
                if (tmp.renameTo(target)) {
                    target.setWritable(false, false)
                    target.setReadable(true, false)
                    target.setExecutable(true, false)
                } else {
                    tmp.delete()
                }
            } catch (t: Throwable) {
                tmp.delete()
                Log.w(TAG, "Sibling runtime copy failed for $name: ${t.message}")
            }
        }
    }

    private fun downloadAndExtract(
        artifact: RemoteArtifact,
        entryPrefix: String,
        wantedNames: Set<String>,
        extraPrefix: String? = null,
        cancelFlag: AtomicBoolean,
        statusPrefix: String,
        onProgress: (String, Float) -> Unit
    ) {
        runtimeDir.mkdirs()
        val archiveFile = File(runtimeDir, "${artifact.id}.download.tmp")
        try {
            downloadFile(artifact.url, archiveFile, cancelFlag) { frac ->
                onProgress(statusPrefix, frac * 0.85f)
            }
            onProgress("正在校验 ${artifact.id} 完整性...", 0.90f)
            val actualDigest = computeDigest(archiveFile, artifact.digestAlgo)
            if (!actualDigest.equals(artifact.expectedDigest, ignoreCase = true)) {
                throw IOException("运行库校验失败 (${artifact.id}): 期望 ${artifact.expectedDigest.take(12)}，实际 ${actualDigest.take(12)}")
            }
            onProgress("正在解压 ${artifact.id}...", 0.95f)
            var extractedCount = 0
            ZipFile(archiveFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    if (cancelFlag.get()) throw IOException("下载已取消")
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    val matchesMain = name.startsWith(entryPrefix)
                    val matchesExtra = extraPrefix != null && name.startsWith(extraPrefix)
                    if (!matchesMain && !matchesExtra) continue
                    val baseName = name.substringAfterLast('/')
                    if (baseName !in wantedNames) continue

                    val target = File(runtimeDir, baseName)
                    val tmp = File(runtimeDir, "$baseName.tmp")
                    if (target.exists()) target.setWritable(true, true)
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(tmp).use { output ->
                            input.copyTo(output, 65536)
                        }
                    }
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        throw IOException("无法落盘运行库文件: ${target.name}")
                    }
                    // Android 14+ W^X requirement: native libraries loaded from writable cache must be read-only.
                    target.setWritable(false, false)
                    target.setReadable(true, false)
                    target.setExecutable(true, false)
                    extractedCount++
                }
            }
            if (extractedCount == 0) {
                throw IOException("归档 ${artifact.id} 中未找到目标架构 ($abi) 的运行库")
            }
            onProgress("${artifact.id} 已就绪", 1.0f)
        } finally {
            archiveFile.delete()
        }
    }

    private fun downloadFile(
        urlStr: String,
        dest: File,
        cancelFlag: AtomicBoolean,
        onFraction: (Float) -> Unit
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
                setRequestProperty("User-Agent", "AMPlusPlus-TcrrryLyrics-Sing/1.0")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("重定向缺少 Location: HTTP $code")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("下载失败 (HTTP $code): $currentUrl")
                }
                val total = conn.contentLengthLong
                var downloaded = 0L
                val buf = ByteArray(65536)
                LyricsTraffic.count(conn.inputStream, LyricsTraffic.Source.SING).use { input ->
                    FileOutputStream(dest).use { output ->
                        while (true) {
                            if (cancelFlag.get()) throw IOException("下载已取消")
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            if (total > 0L) {
                                onFraction((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("下载重定向次数过多: $urlStr")
    }
}
