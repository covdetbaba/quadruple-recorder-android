package triple.recorder

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * The recordings made with this app (newest first, at most [MAX]), kept in SharedPreferences "history" so the
 * Recordings screen can list them and share them again. The files themselves live in Documents/<folder>/<name>.
 */
object History {
    const val MAX = 100
    /**
     * Said of an unfinished session whose watch file never reached the phone. The watch app keeps its 20 newest
     * recordings that the phone has not fetched, so an older one may be gone. One still there can be fetched later
     * ([triple.recorder.watch.WatchEngine.fetchKept]): its CSV files go into this session's folder.
     */
    const val WATCH_KEPT = "The watch recording of this session may still be on the watch (the watch app keeps its 20 newest recordings " +
        "that the phone has not fetched). " + triple.recorder.watch.WatchText.KEPT_HINT

    class Entry(
        val name: String,
        val folder: String,
        /** System.currentTimeMillis() at the start of the recording (0 = not known). */
        val wallMs: Long,
        val durationS: Double,
        /** Per device type: its label and whether every sample was kept (null = not checked). */
        val verdicts: List<Pair<String, Boolean?>>,
        val summaries: List<Pair<String, String>>,
        /** content:// URIs of every file in Documents (empty when the copy to Documents failed). */
        val uris: List<String>,
        val savedToDocuments: Boolean,
        /** Rows of the synchronized files (0 = none written). */
        val syncRows: Int,
        val marks: Int,
        /**
         * The synchronized files in a few words when something is to be said: why they were not written
         * ("not written: the devices recorded together for too short a time"), or the problems found while writing
         * them ("synced: " followed by the problems). Empty when they were written without a problem, or switched off.
         */
        val syncNote: String = "",
    ) {
        val lossless: Boolean? get() = when {
            verdicts.any { it.second == false } -> false
            verdicts.isNotEmpty() && verdicts.all { it.second == true } -> true
            else -> null
        }

        /** The same recording, copied to Documents/[folder]/[name] later (the recovery): its files are [uris]. */
        fun copiedAs(name: String, folder: String, uris: List<String>): Entry =
            Entry(name, folder, wallMs, durationS, verdicts, summaries, uris, true, syncRows, marks, syncNote)

        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name); put("folder", folder); put("wall", wallMs); put("dur", durationS)
            put("verdicts", JSONArray(verdicts.map { JSONObject().put("k", it.first).put("v", it.second ?: JSONObject.NULL) }))
            put("summaries", JSONArray(summaries.map { JSONObject().put("k", it.first).put("s", it.second) }))
            put("uris", JSONArray(uris)); put("saved", savedToDocuments); put("sync", syncRows); put("marks", marks)
            put("syncNote", syncNote)
        }

        companion object {
            fun fromJson(o: JSONObject): Entry {
                val v = o.optJSONArray("verdicts") ?: JSONArray()
                val s = o.optJSONArray("summaries") ?: JSONArray()
                val u = o.optJSONArray("uris") ?: JSONArray()
                return Entry(o.optString("name"), o.optString("folder"), o.optLong("wall"), o.optDouble("dur", 0.0),
                    (0 until v.length()).map { i -> v.getJSONObject(i).let { it.optString("k") to (if (it.isNull("v")) null else it.optBoolean("v")) } },
                    (0 until s.length()).map { i -> s.getJSONObject(i).let { it.optString("k") to it.optString("s") } },
                    (0 until u.length()).map { u.getString(it) }, o.optBoolean("saved", true), o.optInt("sync", 0), o.optInt("marks", 0),
                    o.optString("syncNote", ""))
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("history", Context.MODE_PRIVATE)

    //written at once (commit): the callers run off the main thread, and the app may be stopped right after
    private fun store(ctx: Context, all: List<Entry>) {
        prefs(ctx).edit().putString("entries", JSONArray(all.map { it.toJson() }).toString()).commit()
    }

    @Synchronized fun list(ctx: Context): List<Entry> = try {
        val a = JSONArray(prefs(ctx).getString("entries", "[]"))
        (0 until a.length()).mapNotNull { i -> try { Entry.fromJson(a.getJSONObject(i)) } catch (_: Exception) { null } }
    } catch (_: Exception) { emptyList() }

    /** A recording just saved: first in the list. */
    @Synchronized fun add(ctx: Context, e: Entry) {
        store(ctx, (listOf(e) + list(ctx).filter { it.name != e.name }).take(MAX))
    }

    /**
     * Add [e], or put it in the place of the entry of the same recording: one named [replaces] (its name before the
     * recovery copied it) or [e]'s own name. Used by the recovery, so an entry that said "not in Documents yet" turns
     * into the copy that is there.
     */
    @Synchronized fun put(ctx: Context, e: Entry, replaces: String? = null) {
        store(ctx, placed(list(ctx), e, replaces))
    }

    /** Forget one entry (the files in Documents stay). */
    @Synchronized fun remove(ctx: Context, name: String) {
        store(ctx, list(ctx).filter { it.name != name })
    }

    /**
     * [all] (newest first) with [e] in the place of the entry named [replaces] or [e].name (each name once). With no
     * such entry, [e] goes before the first older one (by [Entry.wallMs], or first when its time is not known). At most [MAX].
     */
    fun placed(all: List<Entry>, e: Entry, replaces: String? = null): List<Entry> {
        val names = setOfNotNull(e.name, replaces)
        val rest = all.filter { it.name !in names }
        val at = all.indexOfFirst { it.name in names }
        val i = when {
            at >= 0 -> all.take(at).count { it.name !in names }
            e.wallMs <= 0 -> 0
            else -> rest.indexOfFirst { it.wallMs in 1 until e.wallMs }.let { if (it < 0) rest.size else it }
        }
        return (rest.take(i) + e + rest.drop(i)).take(MAX)
    }

    //------------------------------------------------------------------ recovery
    /**
     * What a session folder left in the app's storage tells about its recording: its session.txt (written at Record,
     * once every device has finished, and at the end of saving), the device folders in raw/, raw/markers.csv (a line
     * per mark as it was made) and its files' times. Read by the recovery when no History entry has the recording
     * (the app stopped before the end of saving).
     */
    class Leftover(
        /** The session folder's name. */
        val name: String,
        /** session.txt read back (null: none). */
        val text: SessionText.Parsed?,
        /** Labels of the device types with files in raw/. */
        val rawKinds: List<String>,
        val marks: Int,
        /** synced/ holds files. */
        val hasSynced: Boolean,
        /** System.currentTimeMillis() of the newest file (0: none). */
        val newestFileMs: Long,
        /**
         * raw/watch/ holds a CSV file. The fetched watch file may lie in raw/watch/ while the phone checks and
         * converts it. The watch deletes its copy only after that, so other files there do not count.
         */
        val watchCsv: Boolean = false,
    ) {
        /** The app stopped while it wrote the synchronized files: synced/ is incomplete and must not be copied. */
        val syncInterrupted: Boolean get() = text?.syncPending == true
        /** Every device had finished (its verdict is in session.txt). */
        val devicesFinished: Boolean get() = text?.verdicts?.isNotEmpty() == true
        /** Labels of the device types that took part: session.txt's list, or what raw/ holds. */
        val devices: List<String> get() = text?.devices?.takeIf { it.isNotEmpty() } ?: rawKinds
        /** The Yost sensors took part but none of their files was downloaded: the recordings are on the sensors only. */
        val yostOnSensors: Boolean get() = Kind.YOST.label in devices && Kind.YOST.label !in rawKinds
        /** The watch took part but none of its CSV files was written: the recording can only be on the watch. */
        val watchOnWatch: Boolean get() = Kind.WATCH.label in devices && !watchCsv

        companion object {
            fun read(dir: File): Leftover {
                val text = try { File(dir, "session.txt").takeIf { it.isFile }?.readText()?.let { SessionText.parse(it) } } catch (_: Exception) { null }
                val raw = Kind.values().filter { k -> hasFiles(File(dir, "raw/${k.folder}")) }.map { it.label }
                val newest = try { dir.walkTopDown().filter { it.isFile }.maxOfOrNull { it.lastModified() } ?: 0L } catch (_: Exception) { 0L }
                val watchCsv = try {
                    File(dir, "raw/${Kind.WATCH.folder}").walkTopDown().any { it.isFile && it.name.endsWith(".csv", ignoreCase = true) }
                } catch (_: Exception) { false }
                return Leftover(dir.name, text, raw, countMarks(File(dir, "raw/markers.csv")), hasFiles(File(dir, "synced")), newest, watchCsv)
            }

            private fun hasFiles(d: File) = try { d.isDirectory && d.walkTopDown().any { it.isFile } } catch (_: Exception) { false }

            /** Rows of a markers.csv (its header not counted). */
            fun countMarks(f: File): Int = try {
                if (!f.isFile) 0 else f.bufferedReader().useLines { l -> l.drop(1).count { it.isNotBlank() } }
            } catch (_: Exception) { 0 }
        }
    }

    /**
     * The moment, on this phone's clock, of a name that starts with a time stamp such as "2026-11-27_16-05-12" (null: the
     * name has no such start).
     */
    fun stampMs(name: String): Long? {
        if (name.length < 19) return null
        return try {
            SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).apply { isLenient = false }.parse(name.substring(0, 19))?.time
        } catch (_: ParseException) { null }
    }

    /** Why a device of an unfinished session has no verdict. */
    fun unfinishedSummary(label: String, left: Leftover): String =
        "not checked: the app stopped before the end of saving" + when {
            label == Kind.YOST.label && left.yostOnSensors -> ", and the recordings are on the sensors (/DATA)"
            label == Kind.WATCH.label && left.watchOnWatch -> ", and the recording may still be on the watch"
            else -> ""
        }

    /**
     * The entry of a session the recovery copied to Documents/[folder]/[name]. [old] is the entry its save left when
     * only the copy to Documents failed: everything it says stays, with the new name and files. Without one (the app
     * stopped before the end of saving), what the folder tells: the verdicts in its session.txt if every device had
     * finished, otherwise each device that took part with no verdict (null, not checked).
     */
    fun recovered(old: Entry?, left: Leftover, name: String, folder: String, uris: List<String>): Entry {
        if (old != null) return old.copiedAs(name, folder, uris)
        val p = left.text
        val devices = left.devices
        val verdicts = if (left.devicesFinished) p!!.verdicts else devices.map { it to null }
        val summaries = if (left.devicesFinished) p!!.summaries else devices.map { it to unfinishedSummary(it, left) }
        val wall = p?.wallMs ?: stampMs(left.name) ?: 0L
        val duration = p?.stopS ?: if (wall > 0 && left.newestFileMs > wall) (left.newestFileMs - wall) / 1000.0 else 0.0
        val synced = left.hasSynced && !left.syncInterrupted
        val note = when {
            left.syncInterrupted -> SessionText.NOTE_INTERRUPTED
            p != null && p.finished -> p.syncNote
            synced -> ""
            p?.syncOn == false -> ""
            else -> SessionText.NOTE_UNFINISHED
        }
        return Entry(name, folder, wall, duration, verdicts, summaries, uris, true,
            if (synced) p?.syncRows ?: 0 else 0, left.marks, note)
    }
}
