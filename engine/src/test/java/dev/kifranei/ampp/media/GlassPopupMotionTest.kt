package dev.kifranei.ampp.media

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GlassPopupMotionTest {
    @Test fun pivotPlacesTopRightMenuNearTopRightAndCenterCardAtCenter() {
        val (topX, topY) = GlassPopupMotion.pivotFor(GlassPopupMotion.Style.TOP_RIGHT_MENU, 300, 500, 3f)
        assertEquals(240f, topX, 0.01f)
        assertEquals(36f, topY, 0.01f)
        assertTrue(topX > 150f && topY < 250f)

        val (cx, cy) = GlassPopupMotion.pivotFor(GlassPopupMotion.Style.CENTER_CARD, 300, 500, 3f)
        assertEquals(150f, cx, 0.01f)
        assertEquals(250f, cy, 0.01f)

        val (tlx, tly) = GlassPopupMotion.pivotFor(GlassPopupMotion.Style.TOP_LEFT_MENU, 300, 500, 3f)
        assertEquals(60f, tlx, 0.01f)
        assertEquals(36f, tly, 0.01f)

        val (blx, bly) = GlassPopupMotion.pivotFor(GlassPopupMotion.Style.BOTTOM_LEFT_MENU, 300, 500, 3f)
        assertEquals(60f, blx, 0.01f)
        assertEquals(464f, bly, 0.01f)
    }

    @Test fun leftMenuStylesRevealAndConcealCleanly() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        for (style in listOf(GlassPopupMotion.Style.TOP_LEFT_MENU, GlassPopupMotion.Style.BOTTOM_LEFT_MENU)) {
            val root = FrameLayout(activity)
            val card = FrameLayout(activity)
            root.addView(card, FrameLayout.LayoutParams(280, 360))
            activity.setContentView(root, ViewGroup.LayoutParams(1080, 1920))
            card.measure(
                View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            )
            card.layout(24, 400, 304, 760)
            val controller = GlassPopupMotion.Controller(style, card)
            controller.prepareHidden()
            assertEquals(0f, card.alpha, 0.001f)
            controller.revealIfNeeded(card.width, card.height)
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
            assertEquals(1f, card.alpha, 0.05f)
            var done = 0
            controller.conceal { done++ }
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
            assertEquals(1, done)
        }
    }

    @Test fun revealAndConcealCompleteOnceEvenWhenConcealCalledTwice() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val card = FrameLayout(activity)
        val scrim = ColorDrawable(Color.BLACK).apply { alpha = 0 }
        root.background = scrim
        root.addView(card, FrameLayout.LayoutParams(320, 420))
        activity.setContentView(root, ViewGroup.LayoutParams(1080, 1920))

        card.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(420, View.MeasureSpec.EXACTLY),
        )
        card.layout(700, 40, 1020, 460)

        val controller = GlassPopupMotion.Controller(
            GlassPopupMotion.Style.TOP_RIGHT_MENU,
            card,
            scrim,
            scrimMaxAlpha = 31,
        )
        controller.prepareHidden()
        assertEquals(0f, card.alpha, 0.001f)

        controller.revealIfNeeded(card.width, card.height)
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
        assertEquals(1f, card.alpha, 0.05f)
        assertFalse(controller.isDismissing)

        var completeCount = 0
        controller.conceal { completeCount++ }
        controller.conceal { completeCount++ }
        assertTrue(controller.isDismissing)

        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
        assertEquals(1, completeCount)
    }

    @Test fun layoutPositionOnScreenIgnoresScaleAndTranslationTransforms() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val card = FrameLayout(activity)
        val child = View(activity)
        card.addView(child, FrameLayout.LayoutParams(100, 100))
        root.addView(card, FrameLayout.LayoutParams(300, 400))
        activity.setContentView(root, ViewGroup.LayoutParams(1080, 1920))

        root.layout(0, 0, 1080, 1920)
        card.layout(120, 80, 420, 480)
        child.layout(10, 20, 110, 120)

        val baseline = IntArray(2)
        DialogWindowBackdrop.layoutPositionOnScreen(child, baseline)

        card.scaleX = 0.25f
        card.scaleY = 0.20f
        card.translationX = 48f
        card.translationY = -30f

        val whileScaled = IntArray(2)
        DialogWindowBackdrop.layoutPositionOnScreen(child, whileScaled)

        assertEquals(baseline[0], whileScaled[0])
        assertEquals(baseline[1], whileScaled[1])
    }
}
