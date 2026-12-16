package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.ExportSaver
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/**
 * Where the export file goes (Downloads through MediaStore on Android 10+, the app's own Download folder before), and the
 * speaker page's session menu (Export, Delete session) with its delete confirmation. A stand-in MediaStore provider records what the app asks Downloads to store. Nothing here reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ExportAndDeleteUiTest {
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    /** The part of MediaStore.Downloads the app uses: insert (name, folder, type), write, finish (IS_PENDING 0), read the stored name. */
    class FakeMedia : ContentProvider() {
        val inserted = ArrayList<ContentValues>(); val updates = ArrayList<ContentValues>(); val deleted = ArrayList<Uri>()
        val dir: File = java.nio.file.Files.createTempDirectory("media").toFile()
        override fun onCreate() = true
        override fun insert(uri: Uri, v: ContentValues?): Uri? {
            inserted += ContentValues(v)
            // a name that is taken becomes "name (1)", as MediaStore does
            val name = v!!.getAsString("_display_name")
            val taken = inserted.dropLast(1).count { it.getAsString("_display_name") == name }
            if (taken > 0) v.put("_display_name", name.replace(".json", " ($taken).json"))
            inserted[inserted.size - 1] = ContentValues(v)
            return Uri.parse("content://media/external/downloads/${inserted.size}")
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(dir, uri.lastPathSegment!!), ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int { updates += ContentValues(v); return 1 }
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int { deleted += uri; return 1 }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor =
            MatrixCursor(arrayOf("_display_name")).apply { addRow(arrayOf(inserted[uri.lastPathSegment!!.toInt() - 1].getAsString("_display_name"))) }
        override fun getType(uri: Uri): String? = null
    }

    @Test fun `on Android 10 and newer the export goes to Download slash RoomEQ through MediaStore with no permission`() {
        val media = FakeMedia()
        val ctx = RuntimeEnvironment.getApplication()
        media.attachInfo(ctx, android.content.pm.ProviderInfo().apply { authority = "media"; exported = true })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("media", media)
        val s1 = ExportSaver.saveToDownloads(ctx, "room-eq-Speaker_1-20261205-1430.json", "{\"a\":1}")
        assertEquals("Download/RoomEQ/room-eq-Speaker_1-20261205-1430.json", s1.path)
        val v = media.inserted[0]
        assertEquals("application/json", v.getAsString("mime_type")); assertEquals("Download/RoomEQ/", v.getAsString("relative_path")); assertEquals(1, v.getAsInteger("is_pending"))
        assertEquals("the file is made visible only after it was written", 0, media.updates.single().getAsInteger("is_pending"))
        assertEquals("{\"a\":1}", File(media.dir, "1").readText())
        // a second export in the same minute: MediaStore renames, and the message shows the name it really stored
        val s2 = ExportSaver.saveToDownloads(ctx, "room-eq-Speaker_1-20261205-1430.json", "{}")
        assertEquals("room-eq-Speaker_1-20261205-1430 (1).json", s2.name)
        assertTrue("no storage permission is asked for", ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().none { it.contains("STORAGE") })
    }

    @Test fun `before Android 10 the export goes to the app's own Download folder and a second one does not replace the first`() {
        val ctx = RuntimeEnvironment.getApplication()
        val a = ExportSaver.saveToDownloads(ctx, "room-eq-x.json", "one", sdk = 28)
        val b = ExportSaver.saveToDownloads(ctx, "room-eq-x.json", "two", sdk = 26)
        assertEquals("room-eq-x.json", a.name); assertEquals("room-eq-x (1).json", b.name)
        assertTrue(a.where, a.where.endsWith("/files/Download/RoomEQ"))
        val dir = File(ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "RoomEQ")
        assertEquals("one", File(dir, "room-eq-x.json").readText()); assertEquals("two", File(dir, "room-eq-x (1).json").readText())
    }

    @Test fun `the picked place is written with the same text`() {
        val ctx = RuntimeEnvironment.getApplication()
        val f = File.createTempFile("picked", ".json")
        ExportSaver.writeTo(ctx, Uri.fromFile(f), "{\"b\":2}")
        assertEquals("{\"b\":2}", f.readText())
    }

    // ------------------------------------------------------------------ delete

    private fun summary(id: String, name: String) = SessionSummary(id, 1_796_480_000_000L, 1_796_480_000_000L, name, "player-1", MeasureKind.RAW, SessionStatus.ENDED, 3, "Flat", false, 0, "v0.3.1")

    private fun text(v: View): String = if (v is TextView) v.text.toString() else if (v is ViewGroup) (0 until v.childCount).joinToString(" ") { text(v.getChildAt(it)) } else ""

    private fun speakerPage(): SpeakerActivity =
        Robolectric.buildActivity(SpeakerActivity::class.java, SpeakerActivity.intent(RuntimeEnvironment.getApplication(), "player-1", "Speaker 1").putExtra(HomeActivity.EXTRA_PREVIEW, true)).setup().get()

    private fun row(a: SpeakerActivity, id: String) = find(a.window.decorView) { it.tag == "session-$id" }!!
    private fun latestRoot() = ShadowDialog.getLatestDialog().window!!.decorView

    @Test fun `on the speaker page a long press opens the session menu, Delete asks first, in red, and deleting removes only that file`() {
        val a = speakerPage()
        val store = AppState.sessionStore
        // two sessions on the phone (counted by id: AppState's store is shared with other tests in this JVM)
        val ids = listOf("20261205-100000-p-0001", "20261205-110000-p-0002")
        fun ours() = store.list().map { it.id }.filter { it in ids }
        for (id in ids) {
            val s = app.roomeq.android.engine.SavedSession(id, 1L, 1L, "v0.3.1", 22, "player-1", "Speaker 1", "40", MeasureKind.RAW, SessionStatus.ENDED, app.roomeq.android.engine.SessionSettings("player-1", "Speaker 1"))
            store.save(s)
        }
        assertEquals(2, ours().size)
        a.previewSessions(listOf(summary(ids[0], "Speaker 1"), summary(ids[1], "Speaker 1"))); settle()
        // press and hold: the session's menu (the same as its ⋯), with Export and a red Delete session
        assertTrue(row(a, ids[0]).performLongClick()); settle()
        val menu = a.screenView.root   // the menu is a sheet inside the screen, not a dialog window
        assertNotNull("the session menu is a sheet", find(menu) { it.tag == "sheet-session-menu" })
        assertNotNull(find(menu) { it.tag == "menu-export" })
        assertNotNull(find(menu) { it.tag == "menu-delete-session" })
        assertEquals("opening the menu deletes nothing", 2, ours().size)
        find(menu) { it.tag == "menu-delete-session" }!!.performClick(); settle()
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        val body = text(d.window!!.decorView)
        assertTrue(body, body.contains("Delete this session?") && body.contains("This can't be undone") && body.contains("The speaker's EQ is not changed") && body.contains("Speaker 1"))
        assertEquals("said once", 1, Regex("be undone").findAll(body).count())
        assertEquals("asking deletes nothing", 2, ours().size)
        // Keep keeps it
        val keep = find(d.window!!.decorView) { it is TextView && it.text.toString() == "Keep" }!!; keep.performClick(); settle()
        assertEquals(2, ours().size)
        row(a, ids[0]).performLongClick(); settle()
        find(a.screenView.root) { it.tag == "menu-delete-session" }!!.performClick(); settle()
        val d2 = ShadowDialog.getLatestDialog() as AlertDialog
        val del = find(d2.window!!.decorView) { it is TextView && it.text.toString() == "Delete" }!!
        assertNotNull(del.background); del.performClick()
        repeat(100) { settle(); if (ours().size == 1) return@repeat; Thread.sleep(20) }; settle()
        assertEquals("only the long-pressed session is gone", listOf(ids[1]), ours())
        assertNull("its row is gone from the page", find(a.window.decorView) { it.tag == "session-${ids[0]}" })
        assertNotNull(find(a.window.decorView) { it.tag == "session-${ids[1]}" })
    }

    @Test fun `the row's more button holds Export, which opens the session and saves its export, and Delete session`() {
        val a = speakerPage()
        val id = "20261205-120000-p-0003"
        a.previewSessions(listOf(summary(id, "Speaker 1"))); settle()
        val more = find(a.window.decorView) { it.tag == "session-$id-more" }!!
        more.performClick(); settle()
        val menu = a.screenView.root
        assertNotNull(find(menu) { it.tag == "sheet-session-menu" })
        assertTrue(text(find(menu) { it.tag == "menu-delete-session" }!!).contains("Delete session"))
        find(menu) { it.tag == "menu-export" }!!.performClick(); settle()
        val started = shadowOf(a).nextStartedActivity
        assertEquals(SessionActivity::class.java.name, started.component!!.className)
        assertEquals(id, started.getStringExtra("id"))
        assertEquals(SessionActivity.THEN_EXPORT, started.getStringExtra(SessionActivity.EXTRA_THEN))
    }

    private fun find(root: View, pred: (View) -> Boolean): View? {
        if (pred(root)) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) find(root.getChildAt(i), pred)?.let { return it }
        return null
    }
}
