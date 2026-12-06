package com.tcrrry.lyrics.listentogether

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal interface DirectTransport {
    fun isReady(): Boolean
    fun acceptAnswer(payload: String)
    fun send(message: String)
    fun diagnosticSummary(): String = ""
    fun close()
}

internal data class DirectRoomCode(
    val session: String,
    val kind: String,
    val sdp: String = "",
    val version: Int = 2,
    val secret: String = "",
    val candidates: List<String> = emptyList(),
    val nat: String = "",
) {
    fun isUdpV3(): Boolean = version == 3

    fun v3PayloadJson(): String {
        val arr = JSONArray()
        candidates.forEach { arr.put(it) }
        return JSONObject()
            .put("session", session)
            .put("kind", kind)
            .put("secret", secret)
            .put("candidates", arr)
            .put("nat", nat)
            .toString()
    }

    fun encode(): String {
        if (version == 3) {
            val arr = JSONArray()
            candidates.forEach { arr.put(it) }
            val json = JSONObject()
                .put("s", session)
                .put("t", if (kind == "offer") "o" else "a")
                .put("k", secret)
                .put("c", arr)
                .put("n", nat.ifEmpty { "unk" })
            return V3_PREFIX + Base64.encodeToString(json.toString().toByteArray(Charsets.UTF_8), FLAGS)
        }
        val json = JSONObject().put("session", session).put("type", kind).put("sdp", sdp)
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
        return PREFIX + Base64.encodeToString(compressed.toByteArray(), FLAGS)
    }

    companion object {
        private const val PREFIX = "tcrrry-p2p-v2:"
        private const val V3_PREFIX = "tcrrry-p2p-v3:"
        internal const val MAX_INPUT_LENGTH = 48_000
        private const val MAX_DECODED_BYTES = 36_000
        private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        private val token = Regex("tcrrry-p2p-v([123]):([A-Za-z0-9_-]+)")
        private val sessionId = Regex("[a-f0-9]{32}")
        private val v3Secret = Regex("[A-Za-z0-9_-]{16,64}")
        private val v3Candidate = Regex("""(\d{1,3}\.){3}\d{1,3}:(\d{1,5})""")
        private val v3Ipv6Endpoint = Regex("""^\[([0-9a-fA-F:]+)\]:(\d{1,5})$""")
        private val v3NatTypes = setOf("cone", "sym", "lan", "unk", "v6")

        fun isValidIpv4Endpoint(value: String): Boolean {
            val idx = value.lastIndexOf(':')
            if (idx <= 0 || idx >= value.lastIndex) return false
            if (!v3Candidate.matches(value)) return false
            val ip = value.substring(0, idx)
            val port = value.substring(idx + 1).toIntOrNull() ?: return false
            if (port !in 1..65535) return false
            val parts = ip.split('.')
            return parts.size == 4 && parts.all { part ->
                val n = part.toIntOrNull() ?: return@all false
                n in 0..255 && (part.length == 1 || !part.startsWith("0"))
            }
        }

        fun isValidIpv6Endpoint(value: String): Boolean {
            val match = v3Ipv6Endpoint.matchEntire(value) ?: return false
            val inner = match.groupValues[1]
            val port = match.groupValues[2].toIntOrNull() ?: return false
            if (port !in 1..65535 || !inner.contains(':')) return false
            return runCatching { InetAddress.getByName(inner) is Inet6Address }.getOrDefault(false)
        }

        fun isValidEndpoint(value: String): Boolean = isValidIpv6Endpoint(value) || isValidIpv4Endpoint(value)

        fun parse(raw: String): DirectRoomCode? {
            if (raw.length > MAX_INPUT_LENGTH) return null
            val match = token.find(raw) ?: return null
            val ver = match.groupValues[1]
            return runCatching {
                val bytes = Base64.decode(match.groupValues[2], FLAGS)
                if (ver == "3") {
                    require(bytes.size <= 4_096)
                    val data = JSONObject(String(bytes, Charsets.UTF_8))
                    val session = data.getString("s")
                    val t = data.getString("t")
                    val kind = when (t) {
                        "o" -> "offer"
                        "a" -> "answer"
                        else -> throw IllegalArgumentException("Invalid kind")
                    }
                    val secret = data.getString("k")
                    val nat = data.optString("n", "unk")
                    require(sessionId.matches(session))
                    require(v3Secret.matches(secret))
                    require(nat in v3NatTypes)
                    val arr = data.getJSONArray("c")
                    require(arr.length() in 1..12)
                    val list = ArrayList<String>(arr.length())
                    for (i in 0 until arr.length()) {
                        val endpoint = arr.getString(i)
                        require(isValidEndpoint(endpoint))
                        list += endpoint
                    }
                    DirectRoomCode(
                        session = session,
                        kind = kind,
                        sdp = "",
                        version = 3,
                        secret = secret,
                        candidates = list,
                        nat = nat,
                    )
                } else {
                    val payload = if (ver == "2") decompress(bytes) else bytes
                    val data = JSONObject(String(payload, Charsets.UTF_8))
                    val session = data.getString("session")
                    val kind = data.getString("type")
                    val sdp = data.getString("sdp")
                    require(sessionId.matches(session) && kind in setOf("offer", "answer"))
                    require(sdp.length in 1..24_000 && sdp.startsWith("v=0") && sdp.contains("m=application "))
                    DirectRoomCode(session, kind, sdp)
                }
            }.getOrNull()
        }

        private fun decompress(compressed: ByteArray): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4_096)
            GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= MAX_DECODED_BYTES)
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        }
    }
}

/** This view loads only the bundled WebRTC page. Room messages never become executable JavaScript. */
internal class DirectRoomPeer(
    context: Context,
    html: String,
    private val initialOffer: String?,
    private val onEvent: (String, String) -> Unit,
) : DirectTransport {
    private val main = Handler(Looper.getMainLooper())
    private var view: WebView? = WebView(context)
    private var started = false
    private var ready = false

    init {
        view?.apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            addJavascriptInterface(Bridge(), "DirectBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    if (request.isForMainFrame && request.method == "GET" && request.url.toString() == ORIGIN) {
                        return WebResourceResponse(
                            "text/html", "UTF-8", 200, "OK", mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
                        )
                    }
                    return WebResourceResponse(
                        "text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()),
                    )
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && this@DirectRoomPeer.view === view) onEvent("page-error", "")
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    close()
                    onEvent("page-error", "")
                    return true
                }
            }
        }
        view?.loadUrl(ORIGIN)
    }

    override fun isReady(): Boolean = ready

    override fun acceptAnswer(payload: String) = runCommand("answer", payload)

    override fun send(message: String) {
        if (ready && message.toByteArray(Charsets.UTF_8).size <= 32768) runCommand("send", message)
    }

    override fun close() {
        val old = view ?: return
        view = null
        ready = false
        old.removeJavascriptInterface("DirectBridge")
        old.destroy()
    }

    private fun runCommand(command: String, value: String) {
        view?.evaluateJavascript("window.directRoom(${JSONObject.quote(command)}, ${JSONObject.quote(value)})", null)
    }

    internal inner class Bridge {
        @JavascriptInterface
        fun event(raw: String) {
            if (raw.length > 72_000) return
            main.post {
                if (view == null) return@post
                val event = runCatching { JSONObject(raw) }.getOrNull() ?: return@post
                val type = event.optString("type")
                if (type == "ready") {
                    if (started) return@post
                    started = true
                    onEvent("ready", "")
                    if (initialOffer == null) runCommand("host", "") else runCommand("guest", initialOffer)
                    return@post
                }
                if (type == "open") ready = true
                if (type == "closed" || type == "failed") ready = false
                onEvent(type, event.optString("value"))
            }
        }
    }

    private companion object {
        const val ORIGIN = "https://tcrrry-direct.invalid/room"
    }
}
