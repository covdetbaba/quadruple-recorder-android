package triple.recorder.link

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The link between the phone app and the watch app (a Galaxy Watch on Wear OS). This file is compiled into
 * both apps from common/, so the two sides always agree on it. It uses no Android class, so the unit tests
 * run it on the PC.
 *
 * Transport: the Wearable Data Layer of Google Play services. Both apps carry the same application id
 * (triple.recorder) and the same signing key, because the Data Layer connects only apps that match in both.
 * Requests and answers travel as small messages (MessageClient). The recorded file travels over a channel
 * (ChannelClient) after Stop.
 *
 * Recording: the watch writes every sensor event into its own file ([WatchFileWriter]), so a busy or
 * interrupted Bluetooth link costs no sample. After Stop the phone fetches the file ([writeFetch],
 * [readFetch]) and turns it into the same CSV files as the phone's own sensors.
 *
 * Time: every watch timestamp is SystemClock.elapsedRealtimeNanos() of the WATCH. The phone measures the
 * offset between the two clocks with [Ping] and [Pong] before and after the recording and maps every
 * watch timestamp onto the phone's clock.
 *
 * All numbers are big-endian (DataOutputStream). Strings are modified UTF-8 (writeUTF).
 */
object WatchLink {
    /** Protocol version. A peer with another version is refused (the phone says which app to update). */
    const val VERSION = 1

    /** Capability declared by the watch app (res/values/wear.xml). The phone looks for nodes that have it. */
    const val CAPABILITY = "triple_recorder_watch"

    //---------------------------------------------------------------- phone -> watch messages
    /** [Ping]: the watch answers [PONG] at once. */
    const val PING = "/rec/ping"
    /** Empty: the watch answers [STATUS]. */
    const val STATUS_GET = "/rec/status_get"
    /** [Start]: the watch registers its sensors and starts its file, then sends [STATUS]. */
    const val START = "/rec/start"
    /** Session name (UTF-8 bytes): the watch stops its sensors, closes its file and sends [STATUS]. */
    const val STOP = "/rec/stop"
    /** [Preview]: chart points of one stream while no recording runs (or stream -1: none). */
    const val PREVIEW = "/rec/preview"
    /** Session name (UTF-8 bytes): the phone has the file and has checked it, so the watch may delete it. */
    const val DONE = "/rec/done"

    //---------------------------------------------------------------- watch -> phone messages
    /** [Pong]. */
    const val PONG = "/rec/pong"
    /** [Status]: sent as the answer to [STATUS_GET], [START] and [STOP], and once a second while recording. */
    const val STATUS = "/rec/status"
    /** [Live]: chart points, a few messages a second while the phone wants them. */
    const val LIVE = "/rec/live"

    //---------------------------------------------------------------- channels (opened by the phone)
    /** Path prefix + session name: the watch writes [FetchHeader] and then the file, gzip-compressed. */
    const val FETCH = "/rec/fetch/"

    //---------------------------------------------------------------- streams
    /** Stream numbers: the same streams, files and columns as the phone's own sensors. */
    const val ACCEL = 0
    const val GYRO = 1
    const val ORIENTATION = 2
    val STREAM_KEYS = listOf("accel", "gyro", "orientation")

    /** Values kept per sample: accelerometer / gyroscope 3 (6 uncalibrated), orientation 5 (x, y, z, w, heading accuracy). */
    fun width(stream: Int, extra: Boolean): Int = when (stream) {
        ACCEL, GYRO -> if (extra) 6 else 3
        ORIENTATION -> 5
        else -> throw IllegalArgumentException("stream $stream")
    }

    /** Android sensor type numbers (android.hardware.Sensor.TYPE_*), repeated here because this file has no Android. */
    const val TYPE_ACCELEROMETER = 1
    const val TYPE_GYROSCOPE = 4
    const val TYPE_ROTATION_VECTOR = 11
    const val TYPE_GAME_ROTATION_VECTOR = 15
    const val TYPE_GYROSCOPE_UNCALIBRATED = 16
    const val TYPE_ACCELEROMETER_UNCALIBRATED = 35

    /** The Android sensor type of a stream: [extra] = uncalibrated (accelerometer, gyroscope) or with compass (orientation). */
    fun sensorType(stream: Int, extra: Boolean): Int = when (stream) {
        ACCEL -> if (extra) TYPE_ACCELEROMETER_UNCALIBRATED else TYPE_ACCELEROMETER
        GYRO -> if (extra) TYPE_GYROSCOPE_UNCALIBRATED else TYPE_GYROSCOPE
        ORIENTATION -> if (extra) TYPE_ROTATION_VECTOR else TYPE_GAME_ROTATION_VECTOR
        else -> throw IllegalArgumentException("stream $stream")
    }

    /** The sensor types the watch reports in [Status.sensors] (present or not). */
    val TYPES_OF_INTEREST = listOf(TYPE_ACCELEROMETER, TYPE_ACCELEROMETER_UNCALIBRATED, TYPE_GYROSCOPE,
        TYPE_GYROSCOPE_UNCALIBRATED, TYPE_GAME_ROTATION_VECTOR, TYPE_ROTATION_VECTOR)

    //---------------------------------------------------------------- watch states
    const val IDLE = 0
    const val RECORDING = 1
    /** Stop asked: the watch is closing its file. */
    const val STOPPING = 2
    /** Start failed or the file could not be written: [Status.message] says why. */
    const val FAILED = 3

    fun stateWord(state: Int): String = when (state) {
        IDLE -> "idle"; RECORDING -> "recording"; STOPPING -> "stopping"; FAILED -> "failed"; else -> "state $state"
    }

    internal fun bytes(write: (DataOutputStream) -> Unit): ByteArray {
        val b = ByteArrayOutputStream(256)
        DataOutputStream(b).use { write(it) }
        return b.toByteArray()
    }

    internal fun input(data: ByteArray) = DataInputStream(ByteArrayInputStream(data))

    /** A session name sent as UTF-8 bytes ([STOP], [DONE]). */
    fun nameBytes(name: String): ByteArray = name.toByteArray(Charsets.UTF_8)
    fun nameOf(data: ByteArray): String = String(data, Charsets.UTF_8)
}

//==================================================================== messages

/** Phone -> watch: [token] is the phone's elapsedRealtimeNanos() when it sent the ping. */
class Ping(val version: Int, val token: Long) {
    fun encode(): ByteArray = WatchLink.bytes { it.writeInt(version); it.writeLong(token) }
    companion object {
        fun decode(d: ByteArray): Ping = WatchLink.input(d).let { Ping(it.readInt(), it.readLong()) }
    }
}

/**
 * Watch -> phone: the ping's [token], and the watch's elapsedRealtimeNanos() when the ping arrived ([rxNs])
 * and when this answer was sent ([txNs]). The phone keeps the try with the shortest round trip
 * (its own round trip minus the watch's txNs - rxNs).
 */
class Pong(val version: Int, val token: Long, val rxNs: Long, val txNs: Long) {
    fun encode(): ByteArray = WatchLink.bytes { it.writeInt(version); it.writeLong(token); it.writeLong(rxNs); it.writeLong(txNs) }
    companion object {
        fun decode(d: ByteArray): Pong = WatchLink.input(d).let { Pong(it.readInt(), it.readLong(), it.readLong(), it.readLong()) }
    }
}

/** One stream the phone asks for: [sensorType] = Android type, [periodUs] = sampling period asked of Android. */
class StreamRequest(val stream: Int, val extra: Boolean, val sensorType: Int, val periodUs: Int) {
    val width: Int get() = WatchLink.width(stream, extra)
    internal fun write(o: DataOutputStream) { o.writeByte(stream); o.writeBoolean(extra); o.writeInt(sensorType); o.writeInt(periodUs) }
    companion object {
        internal fun read(i: DataInputStream) = StreamRequest(i.readUnsignedByte(), i.readBoolean(), i.readInt(), i.readInt())
    }
}

/**
 * Phone -> watch: start recording [session] with [streams]. [maxLatencyUs] = max report latency for sensors
 * with a hardware FIFO (0 = deliver every event at once). [chartStream] (-1 = none) and [chartHz] = the chart
 * points the watch sends ([Live]) while it records.
 */
class Start(val version: Int, val session: String, val streams: List<StreamRequest>, val maxLatencyUs: Int,
            val chartStream: Int, val chartHz: Float) {
    fun encode(): ByteArray = WatchLink.bytes { o ->
        o.writeInt(version); o.writeUTF(session); o.writeByte(streams.size)
        for (s in streams) s.write(o)
        o.writeInt(maxLatencyUs); o.writeByte(chartStream + 1); o.writeFloat(chartHz)
    }
    companion object {
        fun decode(d: ByteArray): Start = WatchLink.input(d).let { i ->
            val v = i.readInt(); val name = i.readUTF(); val n = i.readUnsignedByte()
            val streams = List(n) { StreamRequest.read(i) }
            Start(v, name, streams, i.readInt(), i.readUnsignedByte() - 1, i.readFloat())
        }
    }
}

/** Phone -> watch: send [Live] points of [stream] (-1 = stop sending) at about [hz] points a second, for [seconds] (then stop by itself). */
class Preview(val version: Int, val stream: Int, val extra: Boolean, val hz: Float, val seconds: Int) {
    fun encode(): ByteArray = WatchLink.bytes { o -> o.writeInt(version); o.writeByte(stream + 1); o.writeBoolean(extra); o.writeFloat(hz); o.writeInt(seconds) }
    companion object {
        fun decode(d: ByteArray): Preview = WatchLink.input(d).let { i -> Preview(i.readInt(), i.readUnsignedByte() - 1, i.readBoolean(), i.readFloat(), i.readInt()) }
    }
}

/** One sensor of the watch as Android describes it ([present] = false: the watch has none of this type). */
class SensorInfo(val type: Int, val present: Boolean, val name: String, val vendor: String, val version: Int,
                 val minDelayUs: Int, val maxDelayUs: Int, val maxRange: Float, val resolution: Float,
                 val fifoReserved: Int, val fifoMax: Int, val wakeUp: Boolean) {
    /** Top rate in Hz (1e6 / minDelay), 0 when Android does not say. */
    val topHz: Double get() = if (minDelayUs > 0) 1e6 / minDelayUs else 0.0
    internal fun write(o: DataOutputStream) {
        o.writeInt(type); o.writeBoolean(present); o.writeUTF(name); o.writeUTF(vendor); o.writeInt(version)
        o.writeInt(minDelayUs); o.writeInt(maxDelayUs); o.writeFloat(maxRange); o.writeFloat(resolution)
        o.writeInt(fifoReserved); o.writeInt(fifoMax); o.writeBoolean(wakeUp)
    }
    companion object {
        internal fun read(i: DataInputStream) = SensorInfo(i.readInt(), i.readBoolean(), i.readUTF(), i.readUTF(), i.readInt(),
            i.readInt(), i.readInt(), i.readFloat(), i.readFloat(), i.readInt(), i.readInt(), i.readBoolean())
        fun absent(type: Int) = SensorInfo(type, false, "", "", 0, 0, 0, 0f, 0f, 0, 0, false)
    }
}

/** Samples of one stream written so far in the current (or last) recording. The times are on the watch clock. */
class StreamCount(val stream: Int, val count: Long, val firstNs: Long, val lastNs: Long) {
    /** Mean rate so far (Hz), 0 before two samples. */
    val rateHz: Double get() = if (count >= 2 && lastNs > firstNs) (count - 1) * 1e9 / (lastNs - firstNs) else 0.0
    internal fun write(o: DataOutputStream) { o.writeByte(stream); o.writeLong(count); o.writeLong(firstNs); o.writeLong(lastNs) }
    companion object {
        internal fun read(i: DataInputStream) = StreamCount(i.readUnsignedByte(), i.readLong(), i.readLong(), i.readLong())
    }
}

/**
 * Watch -> phone: what the watch app is doing. [watchNs] = the watch's elapsedRealtimeNanos() when it was
 * made. [stored] = recordings kept on the watch that the phone has not confirmed ([WatchLink.DONE]).
 * [battery] = -1 when unknown. [message] = the last problem in words (empty = none).
 */
class Status(
    val version: Int,
    val appVersion: String,
    val model: String,
    val android: String,
    val battery: Int,
    val charging: Boolean,
    val state: Int,
    val session: String,
    val message: String,
    val watchNs: Long,
    val sensors: List<SensorInfo>,
    val counts: List<StreamCount>,
    val stored: List<String>,
    val freeBytes: Long,
) {
    fun encode(): ByteArray = WatchLink.bytes { o ->
        o.writeInt(version); o.writeUTF(appVersion); o.writeUTF(model); o.writeUTF(android)
        o.writeInt(battery); o.writeBoolean(charging); o.writeByte(state); o.writeUTF(session); o.writeUTF(message.take(2000))
        o.writeLong(watchNs)
        o.writeByte(sensors.size); for (s in sensors) s.write(o)
        o.writeByte(counts.size); for (c in counts) c.write(o)
        val st = stored.take(50)
        o.writeByte(st.size); for (s in st) o.writeUTF(s)
        o.writeLong(freeBytes)
    }
    fun count(stream: Int): StreamCount? = counts.firstOrNull { it.stream == stream }
    fun sensor(type: Int): SensorInfo? = sensors.firstOrNull { it.type == type }
    companion object {
        fun decode(d: ByteArray): Status = WatchLink.input(d).let { i ->
            val version = i.readInt()
            if (version != WatchLink.VERSION) throw IOException("watch protocol $version, phone protocol ${WatchLink.VERSION}")
            Status(version, i.readUTF(), i.readUTF(), i.readUTF(), i.readInt(), i.readBoolean(), i.readUnsignedByte(),
                i.readUTF(), i.readUTF(), i.readLong(),
                List(i.readUnsignedByte()) { SensorInfo.read(i) },
                List(i.readUnsignedByte()) { StreamCount.read(i) },
                List(i.readUnsignedByte()) { i.readUTF() },
                i.readLong())
        }
    }
}

/**
 * Watch -> phone: chart points of one stream, oldest first. [t] = watch elapsedRealtimeNanos of each point,
 * [v] = [width] values per point as Android delivered them (accelerometer in m/s^2).
 */
class Live(val version: Int, val stream: Int, val width: Int, val t: LongArray, val v: FloatArray) {
    val size: Int get() = t.size
    fun encode(): ByteArray = WatchLink.bytes { o ->
        o.writeInt(version); o.writeByte(stream); o.writeByte(width); o.writeShort(t.size)
        for (k in t.indices) { o.writeLong(t[k]); for (j in 0 until width) o.writeFloat(v[k * width + j]) }
    }
    companion object {
        fun decode(d: ByteArray): Live = WatchLink.input(d).let { i ->
            val version = i.readInt(); val stream = i.readUnsignedByte(); val width = i.readUnsignedByte(); val n = i.readUnsignedShort()
            val t = LongArray(n); val v = FloatArray(n * width)
            for (k in 0 until n) { t[k] = i.readLong(); for (j in 0 until width) v[k * width + j] = i.readFloat() }
            Live(version, stream, width, t, v)
        }
    }
}

//==================================================================== the watch's recording file

/** One stream as the watch recorded it (from the file header). */
class FileStream(
    val stream: Int,
    val extra: Boolean,
    val sensorType: Int,
    val periodUs: Int,
    /** Maximum report latency requested of Android (us). 0 = no batching. */
    val latencyUs: Int,
    val info: SensorInfo,
) {
    val width: Int get() = WatchLink.width(stream, extra)
    internal fun write(o: DataOutputStream) { o.writeByte(stream); o.writeBoolean(extra); o.writeInt(sensorType); o.writeInt(periodUs); o.writeInt(latencyUs); info.write(o) }
    companion object {
        internal fun read(i: DataInputStream) = FileStream(i.readUnsignedByte(), i.readBoolean(), i.readInt(), i.readInt(), i.readInt(), SensorInfo.read(i))
    }
}

/** The header of a watch recording file. [startNs] = watch elapsedRealtimeNanos() when the sensors were registered. */
class FileHeader(val version: Int, val session: String, val appVersion: String, val model: String, val android: String,
                 val startNs: Long, val streams: List<FileStream>)

/**
 * Writes a watch recording file. Layout: magic "TRW1", [FileHeader], then records, each a one-byte tag:
 *  - 0..15: a sample of stream (tag): timestamp (long, ns on the watch clock), width floats.
 *  - 0x40 + stream: the sensor's accuracy changed: elapsedRealtimeNanos (long), accuracy (int).
 *  - 0x50 + stream: clock check of the stream's first event: event timestamp (long), elapsedRealtimeNanos at
 *    delivery (long), offset added to every timestamp of this stream (long, 0 = the sensor runs on elapsedRealtimeNanos).
 *  - 0x7F: end: elapsedRealtimeNanos at the stop (long), then for each header stream its sample count (long).
 * A file without the end record (the watch app was stopped) is still read up to its last whole record.
 *
 * Not thread-safe: one thread writes (the watch's sensor thread).
 */
class WatchFileWriter(out: OutputStream, bufferSize: Int = 1 shl 16) {
    private val o = DataOutputStream(BufferedOutputStream(out, bufferSize))
    private var widths = IntArray(0)
    /** Samples written per header stream index. */
    var counts = LongArray(0); private set
    /** Bytes written so far (including what still sits in the buffer). */
    val size: Long get() = o.size().toLong() and 0xFFFFFFFFL

    fun header(h: FileHeader) {
        o.writeInt(MAGIC); o.writeInt(h.version); o.writeUTF(h.session); o.writeUTF(h.appVersion); o.writeUTF(h.model)
        o.writeUTF(h.android); o.writeLong(h.startNs)
        o.writeByte(h.streams.size); for (s in h.streams) s.write(o)
        widths = IntArray(16)
        for (s in h.streams) widths[s.stream] = s.width
        counts = LongArray(16)
    }

    /** One sample: values past [n] (or past the array) are written as NaN. */
    fun sample(stream: Int, tNs: Long, values: FloatArray, n: Int) {
        val w = widths[stream]
        o.writeByte(stream); o.writeLong(tNs)
        val m = minOf(n, values.size, w)
        for (k in 0 until m) o.writeFloat(values[k])
        for (k in m until w) o.writeFloat(Float.NaN)
        counts[stream]++
    }

    fun accuracy(stream: Int, nowNs: Long, accuracy: Int) { o.writeByte(0x40 + stream); o.writeLong(nowNs); o.writeInt(accuracy) }

    fun clockCheck(stream: Int, eventNs: Long, nowNs: Long, offsetNs: Long) {
        o.writeByte(0x50 + stream); o.writeLong(eventNs); o.writeLong(nowNs); o.writeLong(offsetNs)
    }

    /** Writes the end record. [streams] = the header's streams, in header order. */
    fun end(stopNs: Long, streams: List<FileStream>) {
        o.writeByte(0x7F); o.writeLong(stopNs)
        for (s in streams) o.writeLong(counts[s.stream])
    }

    fun flush() = o.flush()
    fun close() = o.close()

    companion object {
        const val MAGIC = 0x54525731   //"TRW1"
    }
}

/** What reading a watch file found. */
class FileSummary(
    val header: FileHeader,
    /** Samples read per stream number. */
    val counts: Map<Int, Long>,
    /** The end record was there (the watch closed the file normally). */
    val complete: Boolean,
    /** elapsedRealtimeNanos at the stop (watch clock), or null without an end record. */
    val stopNs: Long?,
    /** Sample counts the end record states per stream (null without one). */
    val endCounts: Map<Int, Long>?,
    /** The file ended inside a record (the last, incomplete record was skipped). */
    val truncated: Boolean,
    /** A record tag that makes no sense was met: reading stopped there. */
    val badTag: Int?,
) {
    /** Every sample the end record announces was read. */
    val countsMatch: Boolean get() = endCounts != null && endCounts.all { (k, n) -> counts[k] == n }
}

/** Reads a watch recording file. */
object WatchFileReader {
    interface Visitor {
        fun header(h: FileHeader) {}
        /** [v] holds the stream's width values (reused: copy what you keep). */
        fun sample(stream: Int, tNs: Long, v: FloatArray) {}
        fun accuracy(stream: Int, nowNs: Long, accuracy: Int) {}
        fun clockCheck(stream: Int, eventNs: Long, nowNs: Long, offsetNs: Long) {}
    }

    fun read(input: InputStream, visitor: Visitor): FileSummary {
        val i = DataInputStream(java.io.BufferedInputStream(input, 1 shl 16))
        if (i.readInt() != WatchFileWriter.MAGIC) throw IOException("not a watch recording file")
        val version = i.readInt()
        if (version != WatchLink.VERSION) throw IOException("watch file version $version, but this app reads version ${WatchLink.VERSION}")
        val session = i.readUTF(); val app = i.readUTF(); val model = i.readUTF(); val android = i.readUTF(); val startNs = i.readLong()
        val streams = List(i.readUnsignedByte()) { FileStream.read(i) }
        val h = FileHeader(version, session, app, model, android, startNs, streams)
        visitor.header(h)
        val widths = IntArray(16) { -1 }
        for (s in streams) widths[s.stream] = s.width
        val bufs = Array(16) { k -> FloatArray(maxOf(widths[k], 0)) }
        val counts = HashMap<Int, Long>()
        for (s in streams) counts[s.stream] = 0L
        var complete = false; var stopNs: Long? = null; var endCounts: Map<Int, Long>? = null
        var truncated = false; var badTag: Int? = null
        try {
            while (true) {
                val tag = i.read()
                if (tag < 0) break
                when {
                    tag < 16 && widths[tag] >= 0 -> {
                        val t = i.readLong(); val b = bufs[tag]
                        for (k in b.indices) b[k] = i.readFloat()
                        counts[tag] = (counts[tag] ?: 0L) + 1
                        visitor.sample(tag, t, b)
                    }
                    tag in 0x40 until 0x50 && widths[tag - 0x40] >= 0 -> {
                        val t = i.readLong(); val a = i.readInt(); visitor.accuracy(tag - 0x40, t, a)
                    }
                    tag in 0x50 until 0x60 && widths[tag - 0x50] >= 0 -> {
                        val e = i.readLong(); val n = i.readLong(); val off = i.readLong(); visitor.clockCheck(tag - 0x50, e, n, off)
                    }
                    tag == 0x7F -> {
                        val s = i.readLong()
                        val m = LinkedHashMap<Int, Long>()
                        for (st in streams) m[st.stream] = i.readLong()
                        stopNs = s; endCounts = m; complete = true
                        break
                    }
                    else -> { badTag = tag; break }
                }
            }
        } catch (_: EOFException) {
            truncated = true
        }
        return FileSummary(h, counts, complete, stopNs, endCounts, truncated, badTag)
    }
}

//==================================================================== fetching the file over a channel

/** [result]: 0 = the file follows, 1 = the watch has no such recording, 2 = the watch could not read it. */
class FetchHeader(val result: Int, val length: Long, val crc32: Long) {
    companion object {
        const val OK = 0
        const val NO_SUCH = 1
        const val ERROR = 2
        const val MAGIC = 0x54524631   //"TRF1"
    }
}

/** CRC-32 and length of a file. */
fun fileCrc(f: File): Pair<Long, Long> {
    val c = CRC32()
    var n = 0L
    FileInputStream(f).use { s ->
        val b = ByteArray(1 shl 16)
        while (true) { val r = s.read(b); if (r < 0) break; c.update(b, 0, r); n += r }
    }
    return n to c.value
}

/**
 * Watch side: write [file] to the channel's [out]: magic, result, length and CRC-32 uncompressed, then the
 * file gzip-compressed. [file] = null or missing: only the header with [FetchHeader.NO_SUCH]. Closes [out].
 */
fun writeFetch(out: OutputStream, file: File?, progress: (Long) -> Unit = {}) {
    val d = DataOutputStream(BufferedOutputStream(out, 1 shl 16))
    try {
        if (file == null || !file.isFile) {
            d.writeInt(FetchHeader.MAGIC); d.writeInt(FetchHeader.NO_SUCH); d.writeLong(0); d.writeLong(0); d.flush()
            return
        }
        val (len, crc) = try { fileCrc(file) } catch (e: IOException) {
            d.writeInt(FetchHeader.MAGIC); d.writeInt(FetchHeader.ERROR); d.writeLong(0); d.writeLong(0); d.flush()
            return
        }
        d.writeInt(FetchHeader.MAGIC); d.writeInt(FetchHeader.OK); d.writeLong(len); d.writeLong(crc); d.flush()
        val z = GZIPOutputStream(d, 1 shl 16)
        FileInputStream(file).use { s ->
            val b = ByteArray(1 shl 16)
            var sent = 0L
            while (sent < len) {
                val r = s.read(b, 0, minOf(b.size.toLong(), len - sent).toInt())
                if (r < 0) break
                z.write(b, 0, r); sent += r
                progress(sent)
            }
        }
        z.finish()
        d.flush()
    } finally {
        try { d.close() } catch (_: IOException) {}
    }
}

/** What [readFetch] got. [ok] = the whole file arrived and its length and CRC-32 match. */
class FetchResult(val result: Int, val expectedLength: Long, val receivedLength: Long, val expectedCrc: Long, val receivedCrc: Long) {
    val ok: Boolean get() = result == FetchHeader.OK && receivedLength == expectedLength && receivedCrc == expectedCrc
    fun text(): String = when {
        result == FetchHeader.NO_SUCH -> "the watch has no such recording"
        result == FetchHeader.ERROR -> "the watch could not read its file"
        result != FetchHeader.OK -> "unknown answer $result"
        receivedLength != expectedLength -> "received $receivedLength of $expectedLength bytes"
        receivedCrc != expectedCrc -> "CRC-32 differs (received %08x, expected %08x)".format(receivedCrc, expectedCrc)
        else -> "$receivedLength bytes, CRC-32 %08x checked".format(receivedCrc)
    }
}

/** Phone side: read what [writeFetch] wrote from the channel's [input] into [dest] (replaced). Closes [input]. */
fun readFetch(input: InputStream, dest: File, progress: (Long, Long) -> Unit = { _, _ -> }): FetchResult {
    input.use { raw ->
        val d = DataInputStream(java.io.BufferedInputStream(raw, 1 shl 16))
        if (d.readInt() != FetchHeader.MAGIC) throw IOException("the watch sent no file header")
        val result = d.readInt(); val len = d.readLong(); val crc = d.readLong()
        if (result != FetchHeader.OK) return FetchResult(result, len, 0, crc, 0)
        val c = CRC32()
        var got = 0L
        FileOutputStream(dest).use { f ->
            val z = GZIPInputStream(d, 1 shl 16)
            val b = ByteArray(1 shl 16)
            while (true) {
                val r = try { z.read(b) } catch (e: EOFException) { -1 }
                if (r < 0) break
                f.write(b, 0, r); c.update(b, 0, r); got += r
                progress(got, len)
            }
        }
        return FetchResult(result, len, got, crc, c.value)
    }
}
