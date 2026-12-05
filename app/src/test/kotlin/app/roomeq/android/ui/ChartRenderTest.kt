package app.roomeq.android.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View.MeasureSpec
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Draws a chart with hatched low-SNR zones and both fit-range legend entries, in both themes (app/build/screenshots/widgets). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ChartRenderTest {
    private fun render(name: String) {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val f = DoubleArray(200) { 20.0 * Math.pow(1000.0, it / 199.0) }
        val v = CurveView(a).apply {
            title = "Hatch check"
            series = listOf(CurveView.Series("Measured", f, DoubleArray(f.size) { -30.0 + 3 * Math.sin(it / 9.0) }, Pal.of(a).series[0]))
            goal = CurveView.Goal(f, DoubleArray(f.size) { -30.0 }, 1.5, "± 1.5 dB goal band")
            fitRange = 30.0 to 5000.0
            excluded = listOf(25.0 to 40.0, 300.0 to 420.0)
        }
        val dm = a.resources.displayMetrics
        v.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
        val bmp = Bitmap.createBitmap(v.measuredWidth, v.measuredHeight, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Pal.of(a).card); v.draw(c)
        val dir = File("build/screenshots/widgets").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(File(dir, "$name.png").length() > 1000)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = render("hatch-light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = render("hatch-dark")
}
