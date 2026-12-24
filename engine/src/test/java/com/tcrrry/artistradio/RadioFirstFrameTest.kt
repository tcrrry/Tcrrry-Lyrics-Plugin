package com.tcrrry.artistradio

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RadioFirstFrameTest {
    @Test fun firstLayoutCannotExposeExpandedSheetBeforeDialogOnShow() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val sheet = RadioDraggableSheetLayout(activity.get())
            assertEquals(0f, sheet.alpha, 0f)
            sheet.setImmediateOffset(900f)
            activity.get().setContentView(sheet)
            sheet.layout(0, 0, 500, 960)
            assertEquals(0f, sheet.alpha, 0f)
            assertEquals(900f, sheet.translationY, 0f)
        } finally { activity.close() }
    }
}
