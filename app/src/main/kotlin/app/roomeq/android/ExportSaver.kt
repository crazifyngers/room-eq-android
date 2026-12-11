package app.roomeq.android

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.roomeq.android.engine.ExportNaming
import app.roomeq.android.engine.SavedExport
import java.io.File

/**
 * v0.3.1: writes a session export where the user can find it.
 *
 *  - Android 10 and newer (API 29+): the public Downloads folder through MediaStore.Downloads, in Download/RoomEQ/. No permission and no prompt:
 *    an app may add its own files to Downloads through MediaStore.
 *  - Android 8 and 9 (minSdk 26 to 28): public Downloads would need the WRITE_EXTERNAL_STORAGE permission (a runtime prompt, and access to
 *    every file on shared storage). That is more than an export is worth, so the file goes to the app's own external Download folder
 *    (Android/data/<app>/files/Download/RoomEQ/, readable with a file manager and no permission), and "Export to..." (the save-as picker)
 *    puts a copy in any public folder the user picks.
 */
object ExportSaver {
    /** [sdk] and [publicDownloadsDir] are parameters for the tests; the app uses the defaults. */
    fun saveToDownloads(ctx: Context, name: String, text: String, sdk: Int = Build.VERSION.SDK_INT): SavedExport {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (sdk >= Build.VERSION_CODES.Q && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return viaMediaStore(ctx, name, bytes)
        val base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "Download")
        val dir = File(base, "RoomEQ").apply { mkdirs() }
        val f = uniqueFile(dir, name)
        f.writeBytes(bytes)
        return SavedExport(f.name, "Android/data/${ctx.packageName}/files/Download/RoomEQ", Uri.fromFile(f).toString())
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.Q)
    private fun viaMediaStore(ctx: Context, name: String, bytes: ByteArray): SavedExport {
        val r = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, ExportNaming.MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, ExportNaming.RELATIVE_DIR)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw java.io.IOException("Downloads would not take the file")
        try {
            (r.openOutputStream(uri) ?: throw java.io.IOException("could not open the new file in Downloads")).use { it.write(bytes) }
            r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { r.delete(uri, null, null) }
            throw e
        }
        // MediaStore adds " (1)" when the name is taken: show the name it really stored
        val stored = runCatching {
            r.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: name
        return SavedExport(stored, ExportNaming.RELATIVE_DIR.trimEnd('/'), uri.toString())
    }

    /** "name.json", then "name (1).json", ... so a second export in the same minute does not replace the first. */
    internal fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        var i = 1
        val stem = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
        while (f.exists()) { f = File(dir, "$stem ($i)" + if (ext.isEmpty()) "" else ".$ext"); i++ }
        return f
    }

    /** Writes [text] to a document the user picked with the save-as picker ([uri] from ACTION_CREATE_DOCUMENT). */
    fun writeTo(ctx: Context, uri: Uri, text: String) {
        (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("could not open the file you picked")).use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }
}
