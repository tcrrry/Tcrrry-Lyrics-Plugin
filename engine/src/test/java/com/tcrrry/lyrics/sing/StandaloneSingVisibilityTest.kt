package com.tcrrry.lyrics.sing

import com.tcrrry.lyrics.plugin.TestPluginContext
import dev.amenhancer.player.*
import dev.amenhancer.plugin.api.PluginCall
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class StandaloneSingVisibilityTest {
    @Test fun coldStartIsLocalAudioOnly() {
        val empty = android.os.Bundle()
        assertTrue(StandaloneSingVisibility.allowMissingState(empty, false))
        assertFalse(StandaloneSingVisibility.allowMissingState(null, false))
        assertFalse(StandaloneSingVisibility.allowMissingState(empty, true))
        val key = "com.apple.android.music.playback.playbackstate.PLAYBACK_STATE_EXTRA_VOCAL_ATTENUATION_STATE"
        empty.putInt(key, 1)
        assertTrue(StandaloneSingVisibility.allowMissingState(empty, false))
        empty.putInt(key, 2)
        assertFalse(StandaloneSingVisibility.allowMissingState(empty, false))
        empty.clear()
        empty.putBoolean("com.apple.android.music.IS_REMOTE_PLAYBACK", false)
        assertFalse(StandaloneSingVisibility.allowMissingState(empty, false))
    }

    private class Visible(var value: Boolean)

    @Test fun sharedVisibilityIsIndependentOfOverlayAndSheetInput() {
        val ctx = TestPluginContext()
        var active = true
        try {
            val reg = StandaloneSingVisibility.install(ctx, javaClass.classLoader!!) { active }
            assertTrue(StandaloneSingVisibility.bound)
            val (ctor, hook) = ctx.callbacks.entries.single()
            val vocal = MotionVocal()
            val native = PlayerSingGesture { fail("No native commands during binding") }
            var passive: Any? = null
            fun check(status: MotionStatus, overlay: String?, focused: Boolean, real: Boolean,
                      allowed: Boolean = true, edit: (Array<Any?>) -> Unit = {}) {
                val left = Visible(true)
                val a = arrayOfNulls<Any>(28)
                a[0] = true
                a[2] = overlay == "More"
                a[3] = MotionPlayer(MotionPage(overlay), 7L, false, vocal)
                a[9] = overlay == "TitleNavigation"
                a[12] = false
                a[16] = status == MotionStatus.EXPANDED
                a[17] = focused
                a[18] = MotionSheet(status)
                if (status != MotionStatus.COLLAPSED && status != MotionStatus.HIDDEN) a[19] = Any()
                a[21] = 7L
                a[23] = Visible(false)
                a[24] = left
                if (real) { a[13] = native; a[14] = vocal }
                edit(a)
                val old = a.copyOf()
                val call = PluginCall(ctor, null, a, null, null)
                hook.before(call)
                val result = call.arguments
                val changed = old.indices.filter { old[it] !== result[it] }
                if (!allowed || old[19] == null) {
                    assertEquals(emptyList<Int>(), changed)
                    return
                }
                assertEquals(if (real) listOf(23) else listOf(13,14,23), changed)
                assertSame(vocal, result[14])
                assertSame(left, result[23])
                for (v in listOf(false, true, false)) {
                    left.value = v
                    assertEquals(v, (result[23] as Visible).value)
                }
                val input = arrayOf<Any?>(vocal,result[13],null,null,null,true)
                assertEquals(!real, StandaloneSingVisibility.disablePassiveInput(input))
                assertEquals(real, input[5])
                if (real) assertSame(native, result[13]) else {
                    if (passive != null) assertSame(passive, result[13])
                    passive = result[13]
                    (result[13] as PlayerSingGesture).send(0.25f)
                }
            }
            for (st in MotionStatus.entries) {
                for (overlay in listOf(null, "More", "TitleNavigation", "QualityDetails", "FutureOverlay")) {
                    for (focused in listOf(true,false)) {
                        check(st, overlay, focused, st == MotionStatus.EXPANDED && focused && overlay == null)
                    }
                }
            }
            fun rejected(edit: (Array<Any?>) -> Unit) =
                check(MotionStatus.EXPANDED, "QualityDetails", true, false, false, edit)
            rejected { it[0] = false }
            rejected { it[12] = true }
            rejected { it[19] = null }
            rejected { it[21] = 8L }
            rejected { it[13] = native }
            rejected { it[24] = null }
            rejected { it[3] = MotionPlayer(MotionPage(null),7L,true,vocal) }
            rejected { it[3] = MotionPlayer(MotionPage(null),7L,false,null) }
            active = false
            rejected {}
            reg.close()
            assertFalse(StandaloneSingVisibility.bound)
            assertTrue(ctx.callbacks.isEmpty())
        } finally { ctx.close() }
    }
}
