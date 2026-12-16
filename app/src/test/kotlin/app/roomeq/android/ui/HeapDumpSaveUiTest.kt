package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HeapEvidence
import app.roomeq.android.HomeActivity
import app.roomeq.android.SettingsActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Settings, Diagnostics: "Save heap dump" when the stored Music Assistant token cannot be read back: the dialog says the dump cannot be cleaned
 * (not the generic "Something went wrong"), offers no Retry (it would fail the same way every time), writes nothing, and keeps the dump.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeapDumpSaveUiTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun texts(v: View, out: MutableList<String> = ArrayList()): List<String> {
        if (v is TextView && v.text.isNotEmpty()) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }

    /** Sets or removes the stored ciphertext the secure store looks at, without needing the keystore: a token is "stored" that cannot be decrypted. */
    private fun setUnreadableToken(on: Boolean) {
        val f = app.roomeq.android.SecureStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val prefs = f.get(AppState.secure) as android.content.SharedPreferences
        prefs.edit().apply { if (on) putString("iv", "bm90LWFuLWl2").putString("ct", "bm90LWEtdG9rZW4=") else clear() }.commit()
    }

    @After fun tearDown() { runCatching { setUnreadableToken(false) }; HeapEvidence.dumpFile(ctx).delete() }

    @Test fun `Save with an unreadable stored token tells the user the dump cannot be cleaned, offers no Retry and keeps the dump`() {
        val i = Intent(ctx, SettingsActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val a = Robolectric.buildActivity(SettingsActivity::class.java, i).setup().get()
        settle()
        setUnreadableToken(true)
        val dump = HeapEvidence.dumpFile(ctx)
        dump.writeBytes(ByteArray(256) { 0x41 })

        // the Diagnostics sheet holds the heap dump card with its Save button (the dump exists, so the card is there)
        val sheet = a.diagnosticsSheet(); settle()
        val save = ShotKit.find(sheet.root) { it.tag == "heap-dump-save" }
        assertNotNull("Diagnostics offers Save heap dump while a dump exists", save)
        val ask = SettingsActivity::class.java.getDeclaredMethod("askSaveDump").apply { isAccessible = true }
        ask.invoke(a); settle()
        val dlg = a.heapDialog
        assertNotNull(dlg); assertTrue(dlg!!.isShowing)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

        // the save runs on its own thread and reports back through the main looper
        val end = System.currentTimeMillis() + 15_000
        var err: AlertDialog? = null
        while (System.currentTimeMillis() < end) {
            Thread.sleep(25); settle()
            err = (runCatching { ShadowDialog.getLatestDialog() }.getOrNull() as? AlertDialog)?.takeIf { it !== dlg && it.isShowing }
            if (err != null) break
        }
        assertNotNull("no error dialog came up", err)
        val root = err!!.window!!.decorView
        val body = texts(root).joinToString(" | ")
        assertTrue(body, body.contains("Could not save the heap dump"))
        assertTrue(body, body.contains("cannot be cleaned"))
        assertFalse(body, body.contains("Something went wrong"))
        val labels = ArrayList<String>()
        fun walk(v: View) { if (v is Button) labels += v.text.toString(); if (v is ViewGroup) for (k in 0 until v.childCount) walk(v.getChildAt(k)) }
        walk(root)
        assertTrue(labels.toString(), "Close" in labels)
        assertFalse("Retry can never work here: $labels", "Retry" in labels)
        assertTrue("the dump stays", dump.isFile)
        assertEquals(256L, dump.length())
    }
}
