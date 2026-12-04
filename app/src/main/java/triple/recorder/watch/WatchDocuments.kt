package triple.recorder.watch

import android.content.Context
import android.net.Uri
import triple.recorder.History
import triple.recorder.Kind
import triple.recorder.SessionZip
import triple.recorder.Storage
import triple.recorder.ZipPaths
import triple.recorder.link.fileCrc
import java.io.File
import java.io.IOException
import java.util.zip.CRC32

/**
 * Puts the files of a watch recording fetched later ([WatchEngine.fetchKept]) into Documents, through the app's own
 * code for that: [Storage.exportDir] for new files, and [SessionZip.describe] to find the files the session's save put
 * there before. Worker threads only.
 */
internal object WatchDocuments {
    /** Documents/[folder]/[dir]. [entry] = the History entry of that session (null: none known). */
    class Target(val folder: String, val dir: String, val entry: History.Entry?) {
        val path: String get() = "Documents/$folder/$dir"
    }

    /**
     * Where the session of [p] is in Documents, as History knows it: the copy the recovery made (<session>_recovered),
     * or the one its own save made. Null while the session is still in the app's storage (its copy to Documents failed
     * or has not run yet): the recovery copies that folder as a whole later, so the watch files must not go elsewhere
     * before. With no History entry (forgotten, or more than History keeps), Documents/<folder>/<session>.
     */
    fun target(ctx: Context, p: WatchPending): Target? {
        if (p.localDir.isNotEmpty() && File(p.localDir).isDirectory) return null
        val all = try { History.list(ctx) } catch (_: Exception) { emptyList() }
        val e = all.firstOrNull { it.name == p.session + "_recovered" && it.savedToDocuments }
            ?: all.firstOrNull { it.name == p.session && it.savedToDocuments }
        return if (e != null) Target(e.folder.ifBlank { p.folder }, e.name, e) else Target(p.folder, p.session, null)
    }

    /** The files this app put into raw/watch/ of [t] before (from its History entry), by "raw/watch/<name>" in lower case. */
    fun existingWatchFiles(ctx: Context, t: Target): Map<String, Uri> {
        val e = t.entry ?: return emptyMap()
        val root = ZipPaths.root(t.folder, t.dir)
        val prefix = "raw/${Kind.WATCH.folder}/"
        val out = HashMap<String, Uri>()
        for (u in e.uris) {
            val uri = try { Uri.parse(u) } catch (_: Exception) { continue }
            val item = SessionZip.describe(ctx, uri).item ?: continue
            //"<session>/raw/watch/info.txt" -> "raw/watch/info.txt"
            val sub = ZipPaths.entryUnder(item.relativePath, item.name, root, t.dir).substringAfter('/')
            if (sub.startsWith(prefix, ignoreCase = true) && sub.indexOf('/', prefix.length) < 0) out[sub.lowercase()] = uri
        }
        return out
    }

    /** What [put] did: the URIs of the files it created, and the first problem (null: every file is there and checked). */
    class Written(val newUris: List<Uri>, val error: String?)

    /**
     * Put every file under [local] (laid out like the session folder, for example raw/watch/accel.csv) into [t]. A file
     * this app wrote there before under the same name ([existing]) is replaced in place. The others are new, through
     * [Storage.exportDir] (all or nothing). Then every file is read back from Documents, and its length and CRC-32
     * compared with the local one. [work] is a scratch folder.
     */
    fun put(ctx: Context, local: File, t: Target, existing: Map<String, Uri>, work: File): Written {
        val fresh = File(work, "fresh")
        fresh.deleteRecursively()
        val replace = ArrayList<Pair<File, Uri>>()
        var newUris: List<Uri> = emptyList()
        try {
            for (f in local.walkTopDown().filter { it.isFile }.sortedBy { it.path }) {
                val sub = f.relativeTo(local).path.replace('\\', '/')
                val u = existing[sub.lowercase()]
                if (u != null) replace.add(f to u)
                else f.copyTo(File(fresh, sub), overwrite = true)
            }
            val created = ArrayList<Pair<File, Uri>>()
            //exportDir copies the files in this same order (sorted by path) and returns their URIs in it
            val freshFiles = if (fresh.isDirectory) fresh.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList() else emptyList()
            if (freshFiles.isNotEmpty()) {
                newUris = Storage.exportDir(ctx, fresh, "${t.folder}/${t.dir}")
                if (newUris.size != freshFiles.size) throw IOException("Android returned ${newUris.size} file addresses for ${freshFiles.size} files")
                for ((i, f) in freshFiles.withIndex()) created.add(f to newUris[i])
            }
            for ((f, u) in replace) {
                val o = ctx.contentResolver.openOutputStream(u, "wt") ?: throw IOException("could not open ${f.name} in Documents")
                o.use { s -> f.inputStream().use { it.copyTo(s) } }
            }
            for ((f, u) in created + replace) check(ctx, f, u)
        } catch (e: Exception) {
            return Written(newUris, e.message ?: e.javaClass.simpleName)
        } finally {
            fresh.deleteRecursively()
        }
        return Written(newUris, null)
    }

    /** Read [u] back from Documents and compare its length and CRC-32 with [f]. Throws when they differ. */
    private fun check(ctx: Context, f: File, u: Uri) {
        val (len, crc) = fileCrc(f)
        val c = CRC32()
        var n = 0L
        val input = ctx.contentResolver.openInputStream(u) ?: throw IOException("could not read ${f.name} back from Documents")
        input.use { s ->
            val b = ByteArray(1 shl 16)
            while (true) { val r = s.read(b); if (r < 0) break; c.update(b, 0, r); n += r }
        }
        if (n != len || c.value != crc) throw IOException("${f.name} in Documents does not match what was written ($n of $len bytes)")
    }

    /** The text of a file in Documents, or null when it cannot be read. */
    fun readText(ctx: Context, u: Uri): String? = try {
        ctx.contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (_: Exception) { null }

    /**
     * The History entry of [t] with the files [added], and, when [result] is given, the watch's verdict and summary
     * from the later fetch. Nothing happens without an entry.
     */
    fun updateHistory(ctx: Context, t: Target, added: List<Uri>, result: Pair<Boolean, String>?) {
        val e = (try { History.list(ctx).firstOrNull { it.name == t.dir } } catch (_: Exception) { null }) ?: t.entry ?: return
        val label = Kind.WATCH.label
        fun <T> set(list: List<Pair<String, T>>, v: T): List<Pair<String, T>> =
            if (list.any { it.first == label }) list.map { if (it.first == label) label to v else it } else list + (label to v)
        val verdicts = if (result != null) set(e.verdicts, result.first as Boolean?) else e.verdicts
        val summaries = if (result != null) set(e.summaries, result.second) else e.summaries
        val uris = e.uris + added.map { it.toString() }.filter { it !in e.uris }
        try {
            History.put(ctx, History.Entry(e.name, e.folder, e.wallMs, e.durationS, verdicts, summaries, uris, e.savedToDocuments,
                e.syncRows, e.marks, e.syncNote))
        } catch (_: Exception) {}
    }
}
