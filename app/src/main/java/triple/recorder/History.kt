package triple.recorder

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The recordings made with this app (newest first, at most [MAX]), kept in SharedPreferences "history" so the
 * Recordings screen can list them and share them again. The files themselves live in Documents/<folder>/<name>.
 */
object History {
    const val MAX = 100

    class Entry(
        val name: String,
        val folder: String,
        /** System.currentTimeMillis() at the Record press. */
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
    ) {
        val lossless: Boolean? get() = when {
            verdicts.any { it.second == false } -> false
            verdicts.isNotEmpty() && verdicts.all { it.second == true } -> true
            else -> null
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name); put("folder", folder); put("wall", wallMs); put("dur", durationS)
            put("verdicts", JSONArray(verdicts.map { JSONObject().put("k", it.first).put("v", it.second ?: JSONObject.NULL) }))
            put("summaries", JSONArray(summaries.map { JSONObject().put("k", it.first).put("s", it.second) }))
            put("uris", JSONArray(uris)); put("saved", savedToDocuments); put("sync", syncRows); put("marks", marks)
        }

        companion object {
            fun fromJson(o: JSONObject): Entry {
                val v = o.optJSONArray("verdicts") ?: JSONArray()
                val s = o.optJSONArray("summaries") ?: JSONArray()
                val u = o.optJSONArray("uris") ?: JSONArray()
                return Entry(o.optString("name"), o.optString("folder"), o.optLong("wall"), o.optDouble("dur", 0.0),
                    (0 until v.length()).map { i -> v.getJSONObject(i).let { it.optString("k") to (if (it.isNull("v")) null else it.optBoolean("v")) } },
                    (0 until s.length()).map { i -> s.getJSONObject(i).let { it.optString("k") to it.optString("s") } },
                    (0 until u.length()).map { u.getString(it) }, o.optBoolean("saved", true), o.optInt("sync", 0), o.optInt("marks", 0))
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("history", Context.MODE_PRIVATE)

    @Synchronized fun list(ctx: Context): List<Entry> = try {
        val a = JSONArray(prefs(ctx).getString("entries", "[]"))
        (0 until a.length()).mapNotNull { i -> try { Entry.fromJson(a.getJSONObject(i)) } catch (_: Exception) { null } }
    } catch (_: Exception) { emptyList() }

    @Synchronized fun add(ctx: Context, e: Entry) {
        val all = (listOf(e) + list(ctx).filter { it.name != e.name }).take(MAX)
        prefs(ctx).edit().putString("entries", JSONArray(all.map { it.toJson() }).toString()).apply()
    }

    /** Forget one entry (the files in Documents stay). */
    @Synchronized fun remove(ctx: Context, name: String) {
        val all = list(ctx).filter { it.name != name }
        prefs(ctx).edit().putString("entries", JSONArray(all.map { it.toJson() }).toString()).apply()
    }
}
