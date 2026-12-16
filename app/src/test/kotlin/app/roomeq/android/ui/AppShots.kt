package app.roomeq.android.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import app.roomeq.android.ui.kit.AppScreen
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.io.File

/**
 * Screenshots of the app-level screens of the redesign (speakers list, speaker page, Settings, Listen and compare, mic check, dB SPL
 * calibration): app/build/screenshots-redesign/app/<light|dark>/<name>.png at the phone's size (412 x 915 dp at 420 dpi with the qualifiers
 * \"w412dp-h915dp-notnight-420dpi\" / \"-night-\"). A sheet shown with BottomSheetView.showIn(screen.root) is part of [AppScreen.root], so
 * [screen] draws it with its scrim.
 */
internal object AppShots {
    fun dir(tag: String): File = File("build/screenshots-redesign/app/$tag").apply { mkdirs() }

    fun settle() = shadowOf(Looper.getMainLooper()).idle()

    /** Lays [root] out at the phone's size (taps and finds need a laid-out tree). */
    fun lay(a: Activity, root: View) { val dm = a.resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }

    /** The screen as the phone shows it, with any sheet or snackbar over it. */
    fun screen(a: Activity, screen: AppScreen, name: String, tag: String) = view(a, screen.root, screen.s.bg, name, tag)

    /** Any full-screen view (an activity that is not an [AppScreen]). */
    fun view(a: Activity, root: View, bg: Int, name: String, tag: String) {
        settle()
        val dm = a.resources.displayMetrics
        ShotKit.layout(root, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(bg); root.draw(it) }
        val f = File(dir(tag), "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    /** All the text under [v], one view per line, with non-breaking and narrow spaces made plain. */
    fun text(v: View): String = ((if (v is android.widget.TextView) v.text.toString() + "\n" else "") +
        ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")).replace('\u00A0', ' ').replace('\u202F', ' ')
}
