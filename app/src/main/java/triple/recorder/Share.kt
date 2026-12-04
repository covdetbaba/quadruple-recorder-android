package triple.recorder

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.widget.ProgressBar
import android.widget.TextView
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * Where each file of a session goes inside its ZIP: "<session>/session.txt", the files below "<session>/raw/yost/"
 * and below "<session>/synced/", the same folders as in Documents/<folder>/<session>. Pure, tested on the PC.
 */
object ZipPaths {
    private val BAD = Regex("[\\u0000-\\u001F\\\\/:*?\"<>|]")

    /** One folder or file name made safe inside a ZIP (no slashes, no "." or ".."). Null when nothing is left. */
    fun segment(s: String): String? {
        val t = s.replace(BAD, "_").trim()
        return if (t.isEmpty() || t == "." || t == "..") null else t
    }

    /** The session folder as MediaStore names it: "Documents/<folder>/<session>". */
    fun root(folder: String, session: String): String = "Documents/" + folder.trim().trim('/') + "/" + session

    /** A MediaStore path as plain segments: "\" as "/", no empty segments. */
    private fun segs(path: String?): List<String> = (path ?: "").replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }

    private fun isDataFolder(seg: String) = seg.equals("raw", ignoreCase = true) || seg.equals("synced", ignoreCase = true)

    private fun startsWith(path: List<String>, prefix: List<String>): Boolean =
        prefix.isNotEmpty() && path.size >= prefix.size && prefix.indices.all { path[it].equals(prefix[it], ignoreCase = true) }

    /**
     * The session folder of a set of files, from where MediaStore says they lie ([relativePaths]). It is
     * Documents/<folder>/<session> when any file lies there. Otherwise it is the folder the files have in common, each
     * file's folder taken above its raw/ or synced/ (the session folder was renamed or moved in My Files, or the
     * folder setting changed since). A file moved away on its own does not move the root: the folder most of the
     * files share wins. "" when nothing is known.
     */
    fun sessionRoot(relativePaths: List<String?>, folder: String, session: String): String {
        val expected = segs(root(folder, session))
        val paths = relativePaths.map { segs(it) }
        if (paths.any { startsWith(it, expected) }) return expected.joinToString("/")
        //each file's own guess at its session folder: its folder, cut above raw/ or synced/
        val guesses = paths.filter { it.isNotEmpty() }.map { p -> p.indexOfFirst { isDataFolder(it) }.let { i -> if (i >= 0) p.take(i) else p } }
            .filter { it.isNotEmpty() }
        if (guesses.isEmpty()) return ""
        val counts = LinkedHashMap<String, Int>()
        val firstSpelling = HashMap<String, List<String>>()
        for (g in guesses) {
            val key = g.joinToString("/").lowercase()
            counts[key] = (counts[key] ?: 0) + 1
            firstSpelling.getOrPut(key) { g }
        }
        val best = counts.entries.maxByOrNull { it.value }!!.key
        return firstSpelling.getValue(best).joinToString("/")
    }

    /**
     * The ZIP entry of one file, from where MediaStore says it lies ([relativePath], e.g.
     * "Documents/Quadruple_Recorder/<session>/raw/yost/") and its [displayName]: the part below the session folder
     * [sessionRoot] (see [sessionRoot]) is kept under "<session>/". A file outside it keeps what lies under the
     * last "/<session>/" of its path, or from its raw/ or synced/ folder on, or goes to the top.
     */
    fun entryUnder(relativePath: String?, displayName: String?, sessionRoot: String, session: String): String {
        val top = segment(session) ?: "session"
        val rel = segs(relativePath)
        val root = segs(sessionRoot)
        val sub: List<String> = when {
            root.isNotEmpty() && startsWith(rel, root) -> rel.drop(root.size)
            else -> {
                val i = rel.indexOfLast { it == session }
                val j = rel.indexOfFirst { isDataFolder(it) }
                when {
                    i >= 0 -> rel.drop(i + 1)
                    j >= 0 -> rel.drop(j)
                    else -> emptyList()
                }
            }
        }
        val parts = sub.mapNotNull { segment(it) }
        val name = segment(displayName ?: "") ?: "file"
        return (listOf(top) + parts + name).joinToString("/")
    }

    /** [entryUnder] with the session folder where the app puts it: Documents/<folder>/<session>. */
    fun entryName(relativePath: String?, displayName: String?, folder: String, session: String): String =
        entryUnder(relativePath, displayName, root(folder, session), session)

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

/**
 * What happens to a finished ZIP when a screen can take it: a cancel at any time wins (the share sheet never opens
 * after Cancel), a ZIP that waited long while the app was away is not pushed at the user any more. Pure.
 */
object ZipHandOver {
    enum class Action { WAIT, SEND, CANCELLED, FAILED, STALE }

    /** A finished ZIP is handed over this long after it was made at most (the user may have moved on). */
    const val STALE_MS = 10 * 60_000L

    fun decide(finished: Boolean, cancelled: Boolean, hasFile: Boolean, ageMs: Long): Action = when {
        !finished -> Action.WAIT
        cancelled -> Action.CANCELLED
        !hasFile -> Action.FAILED
        ageMs > STALE_MS -> Action.STALE
        else -> Action.SEND
    }
}

/** Packs one session (its files in Documents, by their content URIs) into a ZIP in the app's cache. */
object SessionZip {
    class Item(val uri: Uri, val relativePath: String?, val name: String?, val size: Long, val modifiedMs: Long)

    /** [item] null: the file is gone ([noAccess]: Android no longer lets this app read it, e.g. after a reinstall). */
    class Probe(val item: Item?, val noAccess: Boolean)

    class Result(val file: File?, val written: Int, val missing: Int, val noAccess: Int, val cancelled: Boolean, val error: String?)

    class Cancelled : Exception()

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

    /** Copies [input] to [out] in pieces, stopping as soon as [cancelled] is set (a large synced file takes a while). */
    fun copy(input: InputStream, out: OutputStream, cancelled: AtomicBoolean, bufferSize: Int = 1 shl 16): Long {
        val buf = ByteArray(bufferSize)
        var total = 0L
        while (true) {
            if (cancelled.get()) throw Cancelled()
            val n = input.read(buf)
            if (n < 0) return total
            out.write(buf, 0, n)
            total += n
        }
    }

    /**
     * Builds "<session>.zip" in the share folder. [progress] gets the step ("checking" or "packing"), files done,
     * files in all and the entry name. A cancel stops it at any point up to the finished file (which is then not
     * made). Not on the main thread.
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
            if (noAccess > 0) "Android no longer allows the app to read these files (the app may have been reinstalled). Share them from My Files."
            else "the files are no longer in Documents (moved or deleted).")
        //the session folder from where the files really lie: still right after it was renamed or moved in My Files
        val root = ZipPaths.sessionRoot(items.map { it.relativePath }, folder, session)
        val names = ZipPaths.unique(items.map { ZipPaths.entryUnder(it.relativePath, it.name, root, session) })
        val out = File(dir, ZipPaths.zipName(session))
        val tmp = File(dir, out.name + "." + System.nanoTime() + ".part")
        var written = 0
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmp), 1 shl 16)).use { z ->
                z.setComment("Quadruple Recorder session $session")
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
                        copy(ins, z, cancelled)
                        z.closeEntry()
                    }
                    written++
                }
                //a cancel while the last file was packed: no ZIP
                if (cancelled.get()) throw Cancelled()
            }
            if (cancelled.get()) throw Cancelled()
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

/**
 * Sharing a session: one ZIP that keeps the folders, or every file on its own.
 *
 * A ZIP can take tens of seconds, longer than a screen may live (dark mode switching at dusk, a font size change,
 * the screen going off): the packing belongs to the app, not to the screen that asked for it. Each screen that
 * shares calls [attach] when it comes to the front and [detach] when it leaves. The progress dialog lives on the
 * screen in front, and a ZIP finished while no screen was in front is handed to the next one that comes. Main
 * thread only.
 */
object Share {
    private fun subject(session: String) = "Quadruple Recorder recording $session"

    private val main = Handler(Looper.getMainLooper())

    /** The screen in front that can show the dialog and the share sheet, and its way to say things. */
    private class Host(val a: Activity, val kit: Kit, val say: (String, Int) -> Unit)

    /** One ZIP being packed, or packed and not yet handed over. */
    private class Job(val session: String, val folder: String, val uris: List<Uri>) {
        val cancelled = AtomicBoolean(false)
        @Volatile var step = "checking"
        @Volatile var done = 0
        @Volatile var total = 0
        @Volatile var entry = ""
        /** Set on the main thread when the worker is done. */
        var result: SessionZip.Result? = null
        var finishedAt = 0L
        var dialog: AlertDialog? = null
        var bar: ProgressBar? = null
        var line: TextView? = null
    }

    private var host: Host? = null
    private var job: Job? = null

    /** A screen that shares came to the front (onResume): it shows a running ZIP's progress, or gets a ZIP finished meanwhile. */
    fun attach(a: Activity, kit: Kit, say: (String, Int) -> Unit) {
        host = Host(a, kit, say)
        val j = job ?: return
        if (j.result == null) showProgress(j) else handOver(j)
    }

    /** The screen leaves the front (onPause): its dialog goes with its window, while the packing continues. */
    fun detach(a: Activity) {
        if (host?.a !== a) return
        host = null
        job?.let { hideProgress(it) }
    }

    /** Share the files themselves (those still in Documents). */
    fun files(a: Activity, session: String, uris: List<Uri>, say: (String, Int) -> Unit) {
        if (uris.isEmpty()) { say("This recording has no files in Documents to share.", Pal.AMBER); return }
        val app = a.applicationContext
        thread(name = "share-check") {
            var noAccess = 0
            val ok = uris.filter { u -> val p = SessionZip.describe(app, u); if (p.noAccess) noAccess++; p.item != null }
            main.post {
                //the screen that asked may have been rebuilt meanwhile: the one in front shows it
                val h = host ?: return@post
                if (ok.isEmpty()) {
                    h.say(if (noAccess > 0) "Android no longer allows the app to read these files (the app may have been reinstalled). Share them from My Files."
                        else "The files are no longer in Documents (moved or deleted).", Pal.AMBER)
                    return@post
                }
                if (ok.size < uris.size) h.say("${uris.size - ok.size} of ${uris.size} files are missing. The other ${ok.size} are shared.", Pal.AMBER)
                val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "text/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(ok))
                    putExtra(Intent.EXTRA_SUBJECT, subject(session))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try { h.a.startActivity(Intent.createChooser(send, "Share $session")) } catch (e: Exception) { h.say("Cannot share: ${e.message}", Pal.RED) }
            }
        }
    }

    /** Pack the session into one ZIP (with a progress dialog that can cancel), then share it. [a] must be attached. */
    fun zip(a: Activity, kit: Kit, session: String, folder: String, uris: List<Uri>, say: (String, Int) -> Unit) {
        if (uris.isEmpty()) { say("This recording has no files in Documents to share.", Pal.AMBER); return }
        if (host?.a !== a) host = Host(a, kit, say)
        job?.let { j ->
            if (j.result == null) {
                if (j.session != session) say("${j.session} is still being packed. Wait for it to finish, or cancel it first.", Pal.AMBER)
                showProgress(j)
                return
            }
            //finished while no screen was in front: that one first
            val same = j.session == session
            handOver(j)
            if (same) return
        }
        val j = Job(session, folder, uris)
        job = j
        showProgress(j)
        val app = a.applicationContext
        var lastUi = 0L
        thread(name = "zip") {
            val r = try {
                SessionZip.build(app, session, folder, uris, j.cancelled) { step, done, total, entry ->
                    j.step = step; j.done = done; j.total = total; j.entry = entry
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUi >= 80 || done + 1 == total) {
                        lastUi = now
                        main.post { showProgressNumbers(j) }
                    }
                }
            } catch (t: Throwable) {
                SessionZip.Result(null, 0, 0, 0, false, t.message ?: t.javaClass.simpleName)
            }
            main.post {
                j.result = r
                j.finishedAt = SystemClock.elapsedRealtime()
                when {
                    //cancelled after the worker's last look: the ZIP is not wanted
                    job !== j || j.cancelled.get() -> { try { r.file?.delete() } catch (_: Exception) {} }
                    host != null -> handOver(j)
                    //no screen in front: it waits for the next one (attach)
                }
            }
        }
    }

    private fun showProgress(j: Job) {
        val h = host ?: return
        if (j.dialog?.isShowing == true) return
        val kit = h.kit
        val bar = ProgressBar(h.a, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 1000
            progressTintList = ColorStateList.valueOf(Pal.MINT)
            indeterminateTintList = ColorStateList.valueOf(Pal.MINT)
            progressBackgroundTintList = ColorStateList.valueOf(Pal.alpha(Pal.TEXT, 40))
        }
        val line = kit.text(12f, Pal.MUTED, Faces.MONO).apply {
            text = "Checking the files."; maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        }
        val box = kit.column()
        box.addView(kit.text(13.5f, Pal.TEXT2).apply { text = j.session; maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE })
        box.addView(bar, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(14) })
        box.addView(line, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(8); bottomMargin = kit.px(6) })
        j.bar = bar
        j.line = line
        j.dialog = try {
            kit.dialog("Packing a ZIP", box)
                .setNegativeButton("Cancel") { _, _ -> cancel(j) }
                .setCancelable(false)
                .show()
        } catch (_: Exception) { null }
        showProgressNumbers(j)
    }

    private fun showProgressNumbers(j: Job) {
        val bar = j.bar ?: return
        val line = j.line ?: return
        if (j.total <= 0 && j.step == "checking" && j.done == 0) return
        if (j.step == "packing") {
            bar.isIndeterminate = false
            bar.progress = if (j.total > 0) ((j.done + 1) * 1000L / j.total).toInt() else 0
        }
        line.text = "${j.step} ${j.done + 1} of ${j.total}" + (if (j.entry.isEmpty()) "" else " · " + j.entry.substringAfter('/'))
    }

    private fun hideProgress(j: Job) {
        try { j.dialog?.dismiss() } catch (_: Exception) {}
        j.dialog = null
        j.bar = null
        j.line = null
    }

    /** Cancel wins at once: the job is dropped, so its ZIP can never reach the share sheet. The worker stops within one buffer. */
    private fun cancel(j: Job) {
        j.cancelled.set(true)
        hideProgress(j)
        if (job === j) job = null
        try { j.result?.file?.delete() } catch (_: Exception) {}
        host?.say?.invoke("ZIP not made (cancelled).", Pal.TEXT2)
    }

    /** A finished ZIP goes to the screen in front: shared, or why not. */
    private fun handOver(j: Job) {
        val h = host ?: return
        val r = j.result ?: return
        if (job === j) job = null
        hideProgress(j)
        val f = r.file
        when (ZipHandOver.decide(true, j.cancelled.get() || r.cancelled, f != null, SystemClock.elapsedRealtime() - j.finishedAt)) {
            ZipHandOver.Action.WAIT -> {}
            ZipHandOver.Action.CANCELLED -> { try { f?.delete() } catch (_: Exception) {}; h.say("ZIP not made (cancelled).", Pal.TEXT2) }
            ZipHandOver.Action.FAILED -> h.say("Could not make the ZIP: ${r.error}", Pal.RED)
            ZipHandOver.Action.STALE -> h.say("The ZIP of ${j.session} was ready more than 10 minutes ago, while the app was in the background, so it was not shared. To share it, create it again: Share ZIP in Recordings, or Share, then One ZIP file, on the main screen for the last recording.", Pal.TEXT2)
            ZipHandOver.Action.SEND -> {
                if (r.missing + r.noAccess > 0) h.say("${r.missing + r.noAccess} file(s) could not be read and are not in the ZIP.", Pal.AMBER)
                if (f != null) send(h, j.session, f)
            }
        }
    }

    private fun send(h: Host, session: String, f: File) {
        val uri = ShareProvider.uriFor(h.a, f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject(session))
            putExtra(Intent.EXTRA_TITLE, f.name)
            clipData = ClipData.newRawUri(f.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { h.a.startActivity(Intent.createChooser(send, "Share ${f.name} (${size(f.length())})")) }
        catch (e: Exception) { h.say("Cannot share: ${e.message}", Pal.RED) }
    }

    fun size(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.0f kB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
