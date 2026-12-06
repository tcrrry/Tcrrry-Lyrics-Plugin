package com.tcrrry.lyrics.listentogether

import android.net.Uri
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class DirectRoomPeerTest {
    @Test fun loadsBundledPageAndStartsOnlyAfterJavascriptIsReady() {
        val events = mutableListOf<String>()
        val html = "<!doctype html><title>P2P room</title>"
        val peer = DirectRoomPeer(RuntimeEnvironment.getApplication(), html, null) { type, _ -> events += type }
        try {
            val field = DirectRoomPeer::class.java.getDeclaredField("view").apply { isAccessible = true }
            val view = field.get(peer) as WebView
            val shadow = shadowOf(view)
            val origin = shadow.lastLoadedUrl
            assertEquals("https://tcrrry-direct.invalid/room", origin)
            val response = requireNotNull(shadow.webViewClient.shouldInterceptRequest(view, Request(origin)))
            assertEquals(200, response.statusCode)
            assertEquals(html, response.data.bufferedReader().use { it.readText() })
            assertEquals(403, shadow.webViewClient.shouldInterceptRequest(view, Request(origin, false))?.statusCode)
            assertEquals(403, shadow.webViewClient.shouldInterceptRequest(view, Request("https://example.com"))?.statusCode)

            shadow.webViewClient.onPageFinished(view, "about:blank")
            assertNull(shadow.lastEvaluatedJavascript)
            val bridge = shadow.getJavascriptInterface("DirectBridge") as DirectRoomPeer.Bridge
            bridge.event("""{"type":"ready"}""")
            bridge.event("""{"type":"ready"}""")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("window.directRoom(\"host\", \"\")", shadow.lastEvaluatedJavascript)
            assertEquals(listOf("ready"), events)
        } finally {
            peer.close()
        }
    }

    private class Request(private val address: String, private val mainFrame: Boolean = true) : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(address)
        override fun isForMainFrame(): Boolean = mainFrame
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }
}
