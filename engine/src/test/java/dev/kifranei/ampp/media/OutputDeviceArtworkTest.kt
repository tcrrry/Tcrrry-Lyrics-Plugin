package dev.kifranei.ampp.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OutputDeviceArtworkTest {
    @Test fun rendersExistingArtworkAtButtonSizeAndPreservesTransparency() {
        val files = listOf("earclip", "in-ear", "airpods", "earhook", "over-ear", "wired")
        val sheet = Bitmap.createBitmap(720, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(25, 25, 28))
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f }
        files.forEachIndexed { index, name ->
            val source = checkNotNull(BitmapFactory.decodeFile(File("../assets/output-devices/$name.png").path))
            assertTrue(name, source.hasAlpha())
            val drawable = OutputAssetDrawable(source, 1f)
            drawable.setTint(Color.WHITE)
            val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 24, 24)
            drawable.draw(Canvas(bitmap))
            assertTrue(name, (0 until 24).sumOf { y -> (0 until 24).count { x -> Color.alpha(bitmap.getPixel(x, y)) > 0 } } > 30)
            canvas.drawBitmap(bitmap, index * 120f + 48, 35f, null)
            drawable.setBounds(index * 120 + 20, 85, index * 120 + 100, 165)
            drawable.draw(canvas)
            canvas.drawText(name, index * 120f + 12, 200f, text)
        }
        val file = File("build/reports/output-device-icons-existing.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { assertTrue(sheet.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
    @Test fun factoryLoadsEveryCategoryAndLegacyChoiceFromPluginAssets() {
        val plugin = com.tcrrry.lyrics.plugin.TestPluginContext
        plugin.attach()
        try {
            val factory = IosDeviceOutputDrawable.Factory(plugin.current, plugin.current.getApplication().resources)
            OutputDeviceIcon.entries.forEach { kind ->
                val drawable = factory.create().apply { this.kind = kind; setBounds(0, 0, 24, 24) }
                val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
                drawable.draw(Canvas(bitmap))
                assertTrue(kind.name, (0 until 24).any { y -> (0 until 24).any { x -> Color.alpha(bitmap.getPixel(x, y)) > 0 } })
            }
        } finally { plugin.current.close() }
    }

    @Test fun monochromeArtworkFollowsUiTint() {
        val source = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val drawable = OutputAssetDrawable(source, 1f)
        drawable.setTint(Color.RED)
        drawable.setBounds(0, 0, 24, 24)
        val output = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        drawable.draw(Canvas(output))
        assertEquals(Color.RED, output.getPixel(12, 12))
    }
}
