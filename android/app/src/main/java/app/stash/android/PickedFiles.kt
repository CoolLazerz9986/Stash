// Path: android/app/src/main/java/app/stash/android/PickedFiles.kt
package app.stash.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns

/**
 * Files the user ticked in the system file picker, waiting to be uploaded. The list is kept in [Prefs], and read access
 * is persisted where the file's app allows it, so a run that waits for Wi-Fi can still open the files later.
 */
object PickedFiles {
    /** How many files can be taken in one go: Android limits how many lasting file grants an app may hold. */
    fun room(ctx: Context): Int =
        ((if (Build.VERSION.SDK_INT >= 30) 500 else 120) - ctx.contentResolver.persistedUriPermissions.size).coerceAtLeast(0)

    fun save(ctx: Context, uris: List<Uri>) {
        clear(ctx)
        for (u in uris) {
            try {
                ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // this app only gave temporary access: it still works if the run starts soon
            }
        }
        Prefs(ctx).pickedFiles = uris.map { it.toString() }.toSet()
    }

    /** Forgets the selection and gives the file access back. Folder access is not touched. */
    fun clear(ctx: Context) {
        val p = Prefs(ctx)
        for (text in p.pickedFiles) {
            try {
                ctx.contentResolver.releasePersistableUriPermission(Uri.parse(text), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // there was no lasting access to give back
            }
        }
        p.pickedFiles = emptySet()
    }

    /** Name, size and type of each waiting file. A file that can't be described is still listed, so it counts as failed. */
    fun load(ctx: Context): List<BackupFile> = Prefs(ctx).pickedFiles.map { describe(ctx, Uri.parse(it)) }
        .sortedBy { it.name.lowercase() }

    private fun describe(ctx: Context, uri: Uri): BackupFile {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = 0L // 0 = unknown; the exact size is counted while hashing
        var modified = 0L
        var mime = "application/octet-stream"
        try {
            mime = ctx.contentResolver.getType(uri) ?: mime
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (n >= 0) name = c.getString(n) ?: name
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (s >= 0) size = c.getLong(s)
                    val m = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (m >= 0) modified = c.getLong(m)
                }
            }
        } catch (e: Exception) {
            // keep the fallbacks
        }
        return BackupFile(uri, name, size, mime, modified)
    }
}
