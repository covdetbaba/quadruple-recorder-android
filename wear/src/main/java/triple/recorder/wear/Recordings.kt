package triple.recorder.wear

import android.content.Context
import triple.recorder.link.FetchHeader
import triple.recorder.link.writeFetch
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.max

/**
 * The recording files on the watch: filesDir/recordings/<session>.trw. A file stays until the phone has
 * fetched and checked it ([triple.recorder.link.WatchLink.DONE]). The phone fetches a recording right after
 * its Stop. A file it did not get whole stays here, and the phone app fetches it later only when the user asks
 * for it (Settings > Watch > Fetch recordings kept on the watch) while this app is open.
 * Only the [KEEP] newest are kept: the watch has little storage, and a recording the phone never asks for
 * again must not fill it.
 */
object Recordings {
    const val KEEP = 20
    private const val EXT = ".trw"
    private const val MAX_NAME = 120

    fun dir(ctx: Context): File = File(ctx.filesDir, "recordings")

    /**
     * A session name made safe as a file name: letters, digits, '.', '_' and '-' stay, every other character
     * becomes '_', at most [MAX_NAME] characters. The phone's names pass unchanged, and a name that went
     * through here once comes out the same again, so a name from [triple.recorder.link.Status.stored] finds
     * its file.
     */
    fun safeName(session: String): String {
        val b = StringBuilder(minOf(session.length, MAX_NAME))
        for (c in session) {
            if (b.length >= MAX_NAME) break
            val ok = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '_' || c == '-'
            b.append(if (ok) c else '_')
        }
        return if (b.isEmpty()) "session" else b.toString()
    }

    fun file(ctx: Context, session: String): File = file(dir(ctx), session)

    /** The file of [session] in the recordings folder [dir]. */
    fun file(dir: File, session: String): File = File(dir, safeName(session) + EXT)

    /** The recordings kept on the watch, newest first, without [open] (the file still being written). */
    fun stored(ctx: Context, open: File?): List<File> {
        val all = try { dir(ctx).listFiles() } catch (_: Exception) { null } ?: return emptyList()
        return all.filter { it.isFile && it.name.endsWith(EXT) && it != open }
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
    }

    /** Session names of [files] (the file names without the extension). */
    fun names(files: List<File>): List<String> = files.map { it.name.removeSuffix(EXT) }

    /** Delete the oldest recordings beyond [KEEP], counting [open] as one of them. [open] itself is never deleted. */
    fun prune(ctx: Context, open: File?) {
        val keep = if (open != null) KEEP - 1 else KEEP
        for (f in stored(ctx, open).drop(max(keep, 0))) try { f.delete() } catch (_: Exception) {}
    }

    /** The phone has the recording [session]: delete it, unless it is [open]. */
    fun delete(ctx: Context, session: String, open: File?): Boolean = delete(dir(ctx), session, open)

    /** [delete] in the recordings folder [dir]. */
    fun delete(dir: File, session: String, open: File?): Boolean {
        val f = file(dir, session)
        if (open != null && f == open) return false
        return try { f.delete() } catch (_: Exception) { false }
    }

    /**
     * Answer the phone's FETCH of [file] on the channel's [out], and close [out]. [open]: the file is still
     * being written. It is never sent then, because the phone would get a file without its end. The answer is
     * the header alone with [FetchHeader.ERROR], so the phone tries again. NO_SUCH would tell it that the watch
     * has no such recording, and it would stop asking. A closed file goes out whole ([writeFetch]), and a
     * missing one gets [FetchHeader.NO_SUCH].
     */
    fun answerFetch(out: OutputStream, file: File, open: Boolean) {
        if (!open) { writeFetch(out, file); return }
        //the header of writeFetch: magic, result, length and CRC-32, nothing after it
        val d = DataOutputStream(out)
        try {
            d.writeInt(FetchHeader.MAGIC); d.writeInt(FetchHeader.ERROR); d.writeLong(0); d.writeLong(0); d.flush()
        } finally {
            try { d.close() } catch (_: IOException) {}
        }
    }
}
