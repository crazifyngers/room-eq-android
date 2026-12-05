package app.roomeq.android.capture

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import app.roomeq.android.engine.CalNames

/**
 * The name the file picker shows for [uri] (OpenableColumns.DISPLAY_NAME), e.g. "UMM-6_0000000_90deg.txt".
 * Uri.lastPathSegment is not that name: for the downloads provider it is an opaque id such as "msf:1000012345".
 * Asks for the column by name first; if the provider ignores the projection (some return only their own columns) it reads every
 * column and takes the one called _display_name. Falls back to the last path segment (see [CalNames.isOpaque]).
 */
fun displayNameOf(cr: ContentResolver, uri: Uri): String {
    fun byProjection() = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getString(i) else null
    }
    fun byAllColumns() = cr.query(uri, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 } ?: c.getColumnIndex("_display_name")
        if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getString(i) else null
    }
    val queried = runCatching { byProjection() }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: runCatching { byAllColumns() }.getOrNull()?.takeIf { it.isNotBlank() }
    return CalNames.pick(queried, uri.lastPathSegment)
}
