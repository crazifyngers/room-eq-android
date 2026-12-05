package app.roomeq.android.engine

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * v0.3.1: the name and place of a session export. The default is the phone's public Downloads folder, in a Download/RoomEQ folder
 * (so it is easy to find and upload); the file is named room-eq-<speaker>-<yyyymmdd>-<hhmm>.json with the speaker's name made file-safe.
 */
object ExportNaming {
    /** The folder under Downloads, as MediaStore's RELATIVE_PATH wants it (no leading slash, trailing slash). */
    const val RELATIVE_DIR = "Download/RoomEQ/"
    const val MIME = "application/json"

    /** Letters and digits only; any run of anything else becomes one "_"; "speaker" when nothing is left. At most 40 characters. */
    fun fileSafe(speaker: String): String {
        val s = speaker.trim().replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').take(40).trim('_')
        return s.ifEmpty { "speaker" }
    }

    /** room-eq-Living_Room-20261205-1430.json */
    fun fileName(speaker: String, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val f = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).apply { timeZone = zone }
        return "room-eq-${fileSafe(speaker)}-${f.format(Date(nowMs))}.json"
    }
}

/** Where an export went: [name] is the file name, [where] the folder as the user finds it ("Download/RoomEQ"), [path] the two together. */
class SavedExport(val name: String, val where: String, val uri: String?) {
    val path: String get() = "$where/$name"

    /** The message after an export: "Saved to Downloads: Download/RoomEQ/room-eq-... (and copied)". */
    fun message(copiedChars: Int?): String =
        "Session export saved to ${path}" + (copiedChars?.let { " and copied ($it characters)" } ?: "") + "."
}
