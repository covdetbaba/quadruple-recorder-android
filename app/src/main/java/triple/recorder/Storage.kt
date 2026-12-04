package triple.recorder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Copies a finished session into a subfolder of Documents/<folder>/ on the phone. The files appear in
 * My Files and over USB, and can be shared.
 */
object Storage {
    /**
     * Copy every file under [src] to Documents/[relFolder], keeping its sub-folders, and return their URIs. All or nothing:
     * when one file fails, the ones already copied are taken out again (the session is still whole in the app's
     * storage and is copied again later), so Documents never holds half a recording.
     */
    fun exportDir(ctx: Context, src: File, relFolder: String): List<Uri> {
        val out = ArrayList<Uri>()
        try {
            val files = src.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
            for (f in files) {
                val sub = f.parentFile!!.relativeTo(src).path.replace('\\', '/')
                val rel = "${Environment.DIRECTORY_DOCUMENTS}/$relFolder/" + (if (sub.isEmpty()) "" else "$sub/")
                val mime = if (f.name.endsWith(".csv")) "text/csv" else "text/plain"
                val uri = try { create(ctx, rel, f.name, mime) } catch (e: IllegalArgumentException) { create(ctx, rel, f.name, "text/plain") }
                out.add(uri)
                val o = ctx.contentResolver.openOutputStream(uri) ?: throw IOException("could not open $rel${f.name}")
                o.use { s -> f.inputStream().use { it.copyTo(s) } }
                ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
        } catch (e: Exception) {
            for (u in out) try { ctx.contentResolver.delete(u, null, null) } catch (_: Exception) {}
            throw e
        }
        return out
    }

    private fun create(ctx: Context, relDir: String, fileName: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return ctx.contentResolver.insert(collection, values) ?: throw IOException("could not create $relDir$fileName")
    }
}
