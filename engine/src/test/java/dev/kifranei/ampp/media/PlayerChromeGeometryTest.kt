package dev.kifranei.ampp.media

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerChromeGeometryTest {
    @Test
    fun activeCornerRadiiClipsTopOnlyDuringFocusedSlideAndFillsCornersAtRestOrUnfocused() {
        // Actively sliding in portrait while focused -> match top system corner radius, keep bottom square.
        assertEquals(
            110f to 0f,
            PlayerChromeGeometry.activeCornerRadii(
                systemCorners = true,
                portrait = true,
                expansion = 0.65f,
                hasWindowFocus = true,
                systemTopRadius = 110f,
            ),
        )
        // Fully expanded at rest -> 0f on all 4 corners so notification shade scale/blur never exposes black corners.
        assertEquals(
            0f to 0f,
            PlayerChromeGeometry.activeCornerRadii(
                systemCorners = true,
                portrait = true,
                expansion = 1.0f,
                hasWindowFocus = true,
                systemTopRadius = 110f,
            ),
        )
        // Window lost focus mid-slide (e.g., pulling down notification shade / Recents) -> 0f full-bleed.
        assertEquals(
            0f to 0f,
            PlayerChromeGeometry.activeCornerRadii(
                systemCorners = true,
                portrait = true,
                expansion = 0.7f,
                hasWindowFocus = false,
                systemTopRadius = 110f,
            ),
        )
        // Disabled or landscape -> 0f.
        assertEquals(
            0f to 0f,
            PlayerChromeGeometry.activeCornerRadii(
                systemCorners = false,
                portrait = true,
                expansion = 0.5f,
                hasWindowFocus = true,
                systemTopRadius = 110f,
            ),
        )
        assertEquals(
            0f to 0f,
            PlayerChromeGeometry.activeCornerRadii(
                systemCorners = true,
                portrait = false,
                expansion = 0.5f,
                hasWindowFocus = true,
                systemTopRadius = 110f,
            ),
        )
    }
}
