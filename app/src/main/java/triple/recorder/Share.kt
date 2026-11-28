package triple.recorder

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.widget.ProgressBar
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * Where each file of a session goes inside its ZIP: "<session>/session.txt", "<session>/raw/yost/...",
 * "<session>/synced/...", the same folders as in Documents/<folder>/<session>. Pure, tested on the PC.
 */
object ZipPaths {
    private val BAD = Regex("[\\u0000-\\u001F\\\\/:*?\"<>|]")

    /** One folder or file name made safe inside a ZIP (no slashes, no "." or ".."); null when nothing is left. */
    fun segment(s: String): String? {
        val t = s.replace(BAD, "_").trim()
        return if (t.isEmpty() || t == "." || t == "..") null else t
    }

    /** The session folder as MediaStore names it: "Documents/<folder>/<session>". */
    fun root(folder: String, session: String): String = "Documents/" + folder.trim().trim('/') + "/" + session

    /**
     * The ZIP entry of one file, from where MediaStore says it lies ([relativePath], e.g.
     * "Documents/Triple_Recorder/<session>/raw/yost/") and its [displayName]. A file outside the expected
     * folder keeps what lies under the last "/<session>/" of its path, or goes to the top.
     */
    fun entryName(relativePath: String?, displayName: String?, folder: String, session: String): String {
        val top = segment(session) ?: "session"
        val rel = (relativePath ?: "").replace('\\', '/').trim().trim('/')
        val rootPath = root(folder, session).trim('/')
        val sub = when {
            rel.equals(rootPath, ignoreCase = true) -> ""
            rel.startsWith("$rootPath/", ignoreCase = true) -> rel.substring(rootPath.length + 1)
            else -> {
                val segs = rel.split('/')
                val i = segs.lastIndexOf(session)
                if (i >= 0) segs.drop(i + 1).joinToString("/") else ""
            }
        }
        val parts = sub.split('/').mapNotNull { segment(it) }
        val name = segment(displayName ?: "") ?: "file"
        return (listOf(top) + parts + name).joinToString("/")
    }

    /** Entry names made unique in order (ignoring case): a second "a.csv" becomes "a (2).csv". */
    fun unique(names: List<String>): List<String> {
        val seen = HashSet<String>()
        return names.map { n ->
            if (seen.add(n.lowercase())) n
            else {
                val slash = n.lastIndexOf('/')
                val dot = n.lastIndexOf('.').takeIf { it > slash + 1 } ?: n.length
                var k = 2
                var c: String
                do { c = n.substring(0, dot) + " ($k)" + n.substring(dot); k++ } while (!seen.add(c.lowercase()))
                c
            }
        }
    }

    /** The ZIP's own file name. */
    fun zipName(session: String): String = (segment(session) ?: "session") + ".zip"
}

/** The file name a share link may name: one plain name, no hidden files, no way out of the share folder. Pure. */
object ShareNames {
    fun safe(seg: String?): String? {
        if (seg.isNullOrEmpty() || seg.length > 200) return null
        if (seg.startsWith('.') || seg.contains('/') || seg.contains('\\') || seg.contains("..")) return null
        if (seg.any { it.code < 0x20 }) return null
        return seg
    }
}

/** Packs one session (its files in Documents, by their content URIs) into a ZIP in the app's cache. */
object SessionZip {
    class Item(val uri: Uri, val relativePath: String?, val name: String?, val size: Long, val modifiedMs: Long)

    /** [item] null: the file is gone ([noAccess]: Android no longer lets this app read it, e.g. after a reinstall). */
    class Probe(val item: Item?, val noAccess: Boolean)

    class Result(val file: File?, val written: Int, val missing: Int, val noAccess: Int, val cancelled: Boolean, val error: String?)

    private class Cancelled : Exception()

    /** What MediaStore knows of one file. Not on the main thread. */
    fun describe(ctx: Context, uri: Uri): Probe = try {
        val cols = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
        ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            if (!c.moveToFirst()) Probe(null, false)
            else Probe(Item(uri, c.getString(0), c.getString(1), if (c.isNull(2)) -1 else c.getLong(2),
                if (c.isNull(3)) 0 else c.getLong(3) * 1000), false)
        } ?: Probe(null, false)
    } catch (_: SecurityException) { Probe(null, true) } catch (_: Exception) { Probe(null, false) }

    /** Old ZIPs go after a day (a share target may still be reading a newer one). */
    private fun cleanOld(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            val age = now - f.lastModified()
            if (age > 24 * 3600_000L || (f.name.endsWith(".part") && age > 3600_000L)) f.delete()
        }
    }

    /**
     * Builds "<session>.zip" in the share folder. [progress] gets the step ("checking" or "packing"), files done,
     * files in all and the entry name. Not on the main thread.
     */
    fun build(ctx: Context, session: String, folder: String, uris: List<Uri>, cancelled: AtomicBoolean,
              progress: (String, Int, Int, String) -> Unit): Result {
        val dir = ShareProvider.dir(ctx)
        dir.mkdirs()
        try { cleanOld(dir) } catch (_: Exception) {}
        var missing = 0
        var noAccess = 0
        val items = ArrayList<Item>()
        for ((i, u) in uris.withIndex()) {
            if (cancelled.get()) return Result(null, 0, 0, 0, true, null)
            progress("checking", i, uris.size, "")
            val p = describe(ctx, u)
            when {
                p.item != null -> items.add(p.item)
                p.noAccess -> noAccess++
                else -> missing++
            }
        }
        if (items.isEmpty()) return Result(null, 0, missing, noAccess, false,
            if (noAccess > 0) "Android no longer lets the app read these files (was the app reinstalled?). Share them from My Files."
            else "the files are no longer in Documents (moved or deleted).")
        val names = ZipPaths.unique(items.map { ZipPaths.entryName(it.relativePath, it.name, folder, session) })
        val out = File(dir, ZipPaths.zipName(session))
        val tmp = File(dir, out.name + "." + System.nanoTime() + ".part")
        var written = 0
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmp), 1 shl 16)).use { z ->
                z.setComment("Triple Recorder session $session")
                for ((i, item) in items.withIndex()) {
                    if (cancelled.get()) throw Cancelled()
                    progress("packing", i, items.size, names[i])
                    var denied = false
                    val input = try { ctx.contentResolver.openInputStream(item.uri) } catch (_: SecurityException) { denied = true; null }
                                catch (_: Exception) { null }
                    if (input == null) { if (denied) noAccess++ else missing++; continue }
                    input.use { ins ->
                        val e = ZipEntry(names[i])
                        if (item.modifiedMs > 0) e.time = item.modifiedMs
                        z.putNextEntry(e)
                        ins.copyTo(z, 1 shl 16)
                        z.closeEntry()
                    }
                    written++
                }
            }
            if (written == 0) { tmp.delete(); return Result(null, 0, missing, noAccess, false, "none of the files could be read.") }
            out.delete()
            if (!tmp.renameTo(out)) throw IOException("could not name the ZIP file")
            return Result(out, written, missing, noAccess, false, null)
        } catch (_: Cancelled) {
            tmp.delete()
            return Result(null, written, missing, noAccess, true, null)
        } catch (e: Exception) {
            tmp.delete()
            val why = e.message ?: e.javaClass.simpleName
            return Result(null, written, missing, noAccess, false, if (why.contains("ENOSPC", true) || why.contains("No space", true))
                "the phone's storage is full." else why)
        }
    }
}

/** Sharing a session: one ZIP that keeps the folders, or every file on its own. */
object Share {
    private fun subject(session: String) = "Triple Recorder recording $session"

    /** Share the files themselves (those still in Documents). */
    fun files(a: Activity, session: String, uris: List<Uri>, say: (String, Int) -> Unit) {
        if (uris.isEmpty()) { say("This recording has no files in Documents to share.", Pal.AMBER); return }
        val app = a.applicationContext
        thread(name = "share-check") {
            var noAccess = 0
            val ok = uris.filter { u -> val p = SessionZip.describe(app, u); if (p.noAccess) noAccess++; p.item != null }
            a.runOnUiThread {
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                if (ok.isEmpty()) {
                    say(if (noAccess > 0) "Android no longer lets the app read these files (reinstalled?). Share them from My Files."
                        else "The files are no longer in Documents (moved or deleted).", Pal.AMBER)
                    return@runOnUiThread
                }
                if (ok.size < uris.size) say("${uris.size - ok.size} of ${uris.size} files are gone; sharing the other ${ok.size}.", Pal.AMBER)
                val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "text/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(ok))
                    putExtra(Intent.EXTRA_SUBJECT, subject(session))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try { a.startActivity(Intent.createChooser(send, "Share $session")) } catch (e: Exception) { say("Cannot share: ${e.message}", Pal.RED) }
            }
        }
    }

    /** Pack the session into one ZIP (with a progress dialog that can cancel), then share it. */
    fun zip(a: Activity, kit: Kit, session: String, folder: String, uris: List<Uri>, say: (String, Int) -> Unit) {
        if (uris.isEmpty()) { say("This recording has no files in Documents to share.", Pal.AMBER); return }
        val cancelled = AtomicBoolean(false)
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 1000
            progressTintList = ColorStateList.valueOf(Pal.MINT)
            indeterminateTintList = ColorStateList.valueOf(Pal.MINT)
            progressBackgroundTintList = ColorStateList.valueOf(Pal.alpha(Pal.TEXT, 40))
        }
        val line = kit.text(12f, Pal.MUTED, Faces.MONO).apply {
            text = "checking the files…"; maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        }
        val box = kit.column()
        box.addView(kit.text(13.5f, Pal.TEXT2).apply { text = session; maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE })
        box.addView(bar, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(14) })
        box.addView(line, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(8); bottomMargin = kit.px(6) })
        val d = kit.dialog("Packing a ZIP", box)
            .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show()
        val app = a.applicationContext
        var lastUi = 0L
        thread(name = "zip") {
            val r = SessionZip.build(app, session, folder, uris, cancelled) { step, done, total, entry ->
                val now = SystemClock.uptimeMillis()
                if (now - lastUi >= 80 || done + 1 == total) {
                    lastUi = now
                    a.runOnUiThread {
                        if (step == "packing") {
                            bar.isIndeterminate = false
                            bar.progress = if (total > 0) ((done + 1) * 1000L / total).toInt() else 0
                        }
                        line.text = "$step ${done + 1} of $total" + (if (entry.isEmpty()) "" else " · " + entry.substringAfter('/'))
                    }
                }
            }
            a.runOnUiThread {
                try { d.dismiss() } catch (_: Exception) {}
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                val f = r.file
                when {
                    r.cancelled -> say("ZIP not made (cancelled).", Pal.TEXT2)
                    f == null -> say("Could not make the ZIP: ${r.error}", Pal.RED)
                    else -> {
                        if (r.missing + r.noAccess > 0) say("${r.missing + r.noAccess} file(s) could not be read and are not in the ZIP.", Pal.AMBER)
                        send(a, session, f, say)
                    }
                }
            }
        }
    }

    private fun send(a: Activity, session: String, f: File, say: (String, Int) -> Unit) {
        val uri = ShareProvider.uriFor(a, f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject(session))
            putExtra(Intent.EXTRA_TITLE, f.name)
            clipData = ClipData.newRawUri(f.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { a.startActivity(Intent.createChooser(send, "Share ${f.name} (${size(f.length())})")) }
        catch (e: Exception) { say("Cannot share: ${e.message}", Pal.RED) }
    }

    fun size(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.0f kB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
