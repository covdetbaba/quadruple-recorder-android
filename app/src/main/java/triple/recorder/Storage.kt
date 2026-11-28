package triple.recorder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Copies a finished session into Documents/<folder>/... on the phone. The files show up in
 * My Files and over USB, and can be shared.
 */
object Storage {
    fun exportDir(ctx: Context, src: File, relFolder: String): List<Uri> {
        val out = ArrayList<Uri>()
        val files = src.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
        for (f in files) {
            val sub = f.parentFile!!.relativeTo(src).path.replace('\\', '/')
            val rel = "${Environment.DIRECTORY_DOCUMENTS}/$relFolder/" + (if (sub.isEmpty()) "" else "$sub/")
            val mime = if (f.name.endsWith(".csv")) "text/csv" else "text/plain"
            val uri = try { create(ctx, rel, f.name, mime) } catch (e: IllegalArgumentException) { create(ctx, rel, f.name, "text/plain") }
            ctx.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            out.add(uri)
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
