package triple.recorder

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Lends the session ZIPs in the app's cache (cache/share/) to the app the user shares them with, read only,
 * by a one-time grant (FLAG_GRANT_READ_URI_PERMISSION). Not exported. Plays the part of AndroidX's
 * FileProvider without the library: one flat folder, one name per link, nothing else reachable.
 */
class ShareProvider : ContentProvider() {
    companion object {
        fun authority(ctx: Context): String = ctx.packageName + ".share"
        fun dir(ctx: Context): File = File(ctx.cacheDir, "share")

        fun uriFor(ctx: Context, f: File): Uri =
            Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(authority(ctx)).appendPath(f.name).build()
    }

    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File? {
        val ctx = context ?: return null
        val seg = uri.pathSegments
        if (seg.size != 1) return null
        val name = ShareNames.safe(seg[0]) ?: return null
        val d = dir(ctx)
        val f = File(d, name)
        return try { if (f.canonicalFile.parentFile == d.canonicalFile && f.isFile) f else null } catch (_: Exception) { null }
    }

    override fun getType(uri: Uri): String {
        val n = uri.lastPathSegment ?: ""
        return if (n.endsWith(".zip", ignoreCase = true)) "application/zip" else "application/octet-stream"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Shared files are read only.")
        val f = fileFor(uri) ?: throw FileNotFoundException("No such shared file.")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        val wanted = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cols = ArrayList<String>()
        val values = ArrayList<Any>()
        for (c in wanted) when (c) {
            OpenableColumns.DISPLAY_NAME -> { cols.add(c); values.add(f.name) }
            OpenableColumns.SIZE -> { cols.add(c); values.add(f.length()) }
        }
        return MatrixCursor(cols.toTypedArray(), 1).apply { addRow(values.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("read only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read only")
}
