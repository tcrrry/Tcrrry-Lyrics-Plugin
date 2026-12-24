package dev.kifranei.ampp.addon

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import dev.kifranei.ampp.media.PopupGlassStyle

/**
 * Floating menu material that follows the Kifranei "弹窗液态玻璃样式" choice:
 * - 同底栏 (BOTTOM_BAR): same vibrancy/blur/lens/surface as AM++'s liquid-glass bottom bar.
 * - 同更多菜单 (MORE_MENU): the menu's own deeper blur with a light neutral contrast scrim.
 * - 无磨砂 (NO_FROST): vibrancy + blur/lens without any surface tint.
 */
internal fun Modifier.addonMenuBackdropGlass(backdrop: Backdrop, shape: Shape): Modifier =
    when (PopupGlassStyle.current) {
        PopupGlassStyle.BOTTOM_BAR -> compatDrawBackdrop(
            backdrop,
            shape = { shape },
            effects = {
                vibrancy()
                blur(4.dp.toPx())
                val edge = minOf(24.dp.toPx(), size.minDimension * 0.375f)
                lens(edge, edge)
            },
            onDrawSurface = { drawRect(Color(0xFF1C1C1E).copy(alpha = .18f)) },
        ).clip(shape)

        PopupGlassStyle.MORE_MENU -> compatDrawBackdrop(
            backdrop,
            shape = { shape },
            effects = {
                vibrancy()
                blur(20.dp.toPx())
                lens(8.dp.toPx(), 12.dp.toPx())
            },
            // Very light neutral scrim: keeps the artwork visible through the blur but stops
            // bright cover art from washing out the white menu text.
            onDrawSurface = { drawRect(Color(0xFF101014).copy(alpha = .28f)) },
            fallbackSurface = { drawRect(Color.Black.copy(alpha = .38f)) },
        ).clip(shape)

        PopupGlassStyle.NO_FROST -> compatDrawBackdrop(
            backdrop,
            shape = { shape },
            effects = {
                vibrancy()
                blur(20.dp.toPx())
                lens(20.dp.toPx(), 32.dp.toPx())
            },
            onDrawSurface = {},
            fallbackSurface = { drawRect(Color.Black.copy(alpha = .25f)) },
        ).clip(shape)
    }
