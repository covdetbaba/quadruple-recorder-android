package modal.field.yost

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/** Shared time for all simulated sensors. Tests move it forward to "record" without waiting. */
object World {
    @Volatile var offsetUs = 0L
    fun nowUs(): Long = System.nanoTime() / 1000 + offsetUs
}

/**
 * A simulated TSS-3 sensor speaking the same protocol as the real one: binary commands with a
 * configurable reply header, ASCII settings, onboard recording into /DATA/<folder>/data0.bin and
 * the file commands. Faults can be switched on to test recovery.
 */
class FakeSensor(override val name: String, seed: Long = 1) : Transport {
    override val rx = RxBuffer()
    @Volatile override var connected = false
    @Volatile var reachable = true

    //Fault injection
    var dropAtRequest = mutableSetOf<Int>()     //the link drops when this request number arrives
    var lateEvery = 0                            //every Nth binary reply is held back and sent after the next request
    var damageRate = 0.0                         //fileReadBytes replies damaged with this probability
    var shortRate = 0.0
    var rejectLogSettings = false
    /** The stop command is carried out but its reply is lost, so the app sends it again. */
    var loseStopReply = false
    /** Called when this sensor stops recording (tests advance the clock to space the stops out). */
    var onStop: () -> Unit = {}
    /** The recording ends this long after it started, whatever the app does (a sensor switching off). */
    var diesAfterUs = 0L
    /** The log_slots value the last recording used. */
    var lastLoggedSlots = ""
    private val rng = Random(seed)
    var requests = 0
        private set
    @Volatile var stoppedAtNs = 0L
    @Volatile var firstReadAtNs = 0L
    private var held: ByteArray? = null

    val settings = linkedMapOf(
        "header" to "46", "serial_number" to "0x123456",
        "log_slots" to "94,0", "log_hz" to "50.000000", "log_data_mode" to "1", "log_header_enabled" to "1",
        "log_file_mode" to "0", "log_folder_mode" to "0", "log_start_event" to "0", "log_stop_event" to "0",
        "log_immediate_output" to "0")
    private var clockSetUs = 0L
    private var worldAtSet = World.nowUs() - 5_000_000_000L    //an unset clock is far from the others
    private val phaseUs = rng.nextInt(10_000).toLong()
    private var recStart = -1L
    private var recording = false
    private var cwd = "/"
    private var dirIter: Iterator<DirItem>? = null
    val files = linkedMapOf<String, ByteArray>()                  //path -> content
    val folders = linkedSetOf("2026-11-19_00-16-19")             //an older recording of the user's
    private var openPath: String? = null
    private var cursor = 0L
    private val inbuf = java.io.ByteArrayOutputStream()

    init { files["/DATA/2026-11-19_00-16-19/data0.bin"] = ByteArray(480) }

    fun clockUs() = clockSetUs + (World.nowUs() - worldAtSet)

    override fun reconnect(timeoutMs: Long) {
        if (!reachable) { Thread.sleep(minOf(timeoutMs, 50)); throw LinkLostException("$name unreachable") }
        connected = true
    }

    private fun drop() { connected = false; rx.poke() }

    override fun write(data: ByteArray) {
        if (!connected) throw LinkLostException("$name is not connected")
        synchronized(this) {
            inbuf.write(data)
            process()
        }
    }

    private fun process() {
        while (true) {
            val b = inbuf.toByteArray()
            if (b.isEmpty()) return
            val used = when (b[0].toInt() and 0xFF) {
                0xF7, 0xF9 -> binary(b)
                '?'.code, '!'.code -> ascii(b)
                else -> 1
            }
            if (used == 0) return
            inbuf.reset(); inbuf.write(b, used, b.size - used)
        }
    }

    private val inLen = mapOf(83 to 1, 177 to 2, 179 to 8)
    private val stringParam = setOf(172, 173)

    private fun binary(b: ByteArray): Int {
        if (b.size < 3) return 0
        val cmd = b[1].toInt() and 0xFF
        val plen = if (cmd in stringParam) { val z = (2 until b.size).firstOrNull { b[it].toInt() == 0 } ?: return 0; z - 2 + 1 } else inLen[cmd] ?: 0
        if (b.size < 3 + plen) return 0
        val params = b.copyOfRange(2, 2 + plen)
        requests++
        if (requests in dropAtRequest) { drop(); return 3 + plen }
        var status = 0
        var out = ByteArray(0)
        val bb = { n: Int -> ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN) }
        when (cmd) {
            86 -> {}
            60 -> { if (!recording) startRec() else status = 1 }
            61 -> {
                if (recording) {
                    stopRec(); stoppedAtNs = System.nanoTime(); onStop()
                    if (loseStopReply) { loseStopReply = false; return 3 + plen }
                } else status = 1         //a real sensor refuses to stop when it is not recording
            }
            64 -> out = byteArrayOf(if (recording) 1 else 0)
            202 -> out = byteArrayOf(77)
            94 -> out = bb(8).putLong(clockUs()).array()
            83 -> { val c = params[0].toInt() and 0xFF
                    out = Tss3.cstr(Tss3.DEFAULT_LABELS[c] ?: (1..(Tss3.OUT_FORMATS[c]?.length ?: 1)).joinToString(",") { "v${c}_$it" }) }
            172 -> { val p = String(params, 0, params.size - 1); if (p == "/" || p == "/DATA" || (p.startsWith("/DATA/") && p.removePrefix("/DATA/") in folders)) { cwd = p; dirIter = listing(p).iterator() } else status = 1 }
            171 -> { val it = dirIter; out = if (it == null || !it.hasNext()) byteArrayOf(128.toByte(), 0) + ByteArray(8)
                     else { val d = it.next(); byteArrayOf(if (d.isDir) 1 else 0) + Tss3.cstr(d.name) + bb(8).putLong(d.size).array() } }
            173 -> { val p = String(params, 0, params.size - 1); if (files.containsKey(p)) { openPath = p; cursor = 0 } else status = 1 }
            174 -> openPath = null
            175 -> out = bb(8).putLong((files[openPath]?.size ?: 0) - cursor).array()
            179 -> cursor = ByteBuffer.wrap(params).order(ByteOrder.LITTLE_ENDIAN).long
            177 -> {
                if (firstReadAtNs == 0L) firstReadAtNs = System.nanoTime()
                val n = ByteBuffer.wrap(params).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                val f = files[openPath]
                if (f == null) status = 1 else {
                    val end = minOf(f.size.toLong(), cursor + n).toInt()
                    out = f.copyOfRange(cursor.toInt(), end); cursor = end.toLong()
                    if (out.size > 8 && rng.nextDouble() < damageRate) {            //bytes lost, gap filled by late bytes
                        val i = rng.nextInt(out.size - 4); val k = 1 + rng.nextInt(3)
                        out = (out.copyOfRange(0, i) + out.copyOfRange(i + k, out.size) + ByteArray(k) { rng.nextInt(256).toByte() })
                    }
                    if (out.size > 2 && rng.nextDouble() < shortRate) out = out.copyOfRange(0, rng.nextInt(out.size))
                }
            }
            else -> status = 1
        }
        if ((b[0].toInt() and 0xFF) == 0xF9) reply(cmd, status, out)
        return 3 + plen
    }

    private fun reply(cmd: Int, status: Int, data: ByteArray) {
        val bits = settings["header"]!!.toInt()
        val h = java.io.ByteArrayOutputStream()
        val le = { n: Int, v: Long -> ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array().copyOfRange(0, n) }
        if (bits and 1 != 0) h.write(status)
        if (bits and 2 != 0) h.write(le(4, clockUs()))
        if (bits and 4 != 0) h.write(cmd)
        if (bits and 8 != 0) h.write(data.sumOf { it.toInt() and 0xFF } and 0xFF)
        if (bits and 16 != 0) h.write(le(4, 0x123456))
        if (bits and 32 != 0) h.write(le(2, data.size.toLong()))
        val packet = h.toByteArray() + data
        if (lateEvery > 0 && requests % lateEvery == 0) { held = packet; return }
        held?.let { rx.append(it); held = null }
        rx.append(packet)
    }

    private fun ascii(b: ByteArray): Int {
        val nl = b.indexOf('\n'.code.toByte())
        if (nl < 0) return 0
        val text = String(b, 1, nl - 1)
        if (b[0] == '?'.code.toByte()) {
            val ans = text.split(';').joinToString(";") { k -> settings[k]?.let { "$k=$it" } ?: "<KEY_ERROR>" }
            rx.append("$ans\r\n".toByteArray())
        } else {
            var ok = 0
            var err = 0
            for (kv in text.split(';')) {
                val (k, v) = kv.split('=', limit = 2)
                if (k == "timestamp") { clockSetUs = v.toLong(); worldAtSet = World.nowUs(); ok++; continue }
                if (rejectLogSettings && k.startsWith("log_")) { err = 1; continue }
                if (k in settings) { settings[k] = v; ok++ } else err = 2
            }
            rx.append("$err,$ok\r\n".toByteArray())
        }
        return nl + 1
    }

    private fun listing(p: String): List<DirItem> = when (p) {
        "/" -> listOf(DirItem(true, "DATA", 0))
        "/DATA" -> folders.map { DirItem(true, it, 0) }
        else -> files.filterKeys { it.startsWith("$p/") }.map { (k, v) -> DirItem(false, k.substringAfterLast('/'), v.size.toLong()) }
    }

    private fun startRec() { recording = true; recStart = clockUs() }

    private fun stopRec() {
        recording = false
        val stop = if (diesAfterUs > 0) minOf(clockUs(), recStart + diesAfterUs) else clockUs()
        val hz = settings["log_hz"]!!.toDouble()
        val interval = Math.round(1e6 / hz)
        val slots = settings["log_slots"]!!.split(',').map { it.trim().substringBefore(':').toInt() }
        lastLoggedSlots = settings["log_slots"]!!
        val formats = slots.map { Tss3.OUT_FORMATS[it]!! }
        val size = formats.sumOf { Tss3.formatSize(it) }
        val folder = "2026-11-21_00-%02d-%02d".format((stop / 60_000_000L) % 60, (stop / 1_000_000L) % 60) + "_$name"
        folders.add(folder)
        val first = recStart + phaseUs
        val n = ((stop - first) / interval).toInt()
        val bb = ByteBuffer.allocate(maxOf(0, n) * size).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            val ts = first + i * interval + (if (i % 37 == 5) 700 else 0) - (if (i % 37 == 6) 700 else 0)  //jitter pairs
            bb.putLong(ts)
            for (f in formats.drop(1)) for (c in f) when (c) { 'f' -> bb.putFloat((i % 100) / 100f); 'd' -> bb.putDouble(i / 100.0); 'b', 'i' -> bb.put((i % 100).toByte()); 'B', 'I' -> bb.putShort((i % 1000).toShort()); 'u', 'l' -> bb.putInt(i); else -> bb.putLong(i.toLong()) }
        }
        files["/DATA/$folder/data0.bin"] = bb.array()
    }
}

class FakeFactory(val sensors: Map<String, FakeSensor>) : LinkFactory {
    val maxOpen = java.util.concurrent.atomic.AtomicInteger(0)
    private val open = java.util.concurrent.atomic.AtomicInteger(0)
    val maxOpening = java.util.concurrent.atomic.AtomicInteger(0)
    private val opening = java.util.concurrent.atomic.AtomicInteger(0)
    override fun open(id: String, name: String, timeoutMs: Long): Transport {
        val s = sensors[id]!!
        maxOpening.accumulateAndGet(opening.incrementAndGet()) { a, b -> maxOf(a, b) }
        try { Thread.sleep(15) } finally { opening.decrementAndGet() }
        if (!s.reachable) throw LinkLostException("$name unreachable")
        s.connected = true
        maxOpen.accumulateAndGet(open.incrementAndGet()) { a, b -> maxOf(a, b) }
        return s
    }
    override fun close(link: Transport) { (link as FakeSensor).connected = false; open.decrementAndGet() }
}

class DirWriter(val root: java.io.File) : SessionWriter {
    lateinit var dir: java.io.File
    override fun begin(session: String) { dir = java.io.File(root, session).apply { mkdirs() } }
    override fun csv(sensor: String, header: String, rows: Sequence<String>): String {
        val f = java.io.File(dir, "$sensor.csv")
        f.bufferedWriter().use { w -> w.write(header); w.write("\n"); rows.forEach { w.write(it); w.write("\n") } }
        return f.path
    }
    override fun text(name: String, text: String) { java.io.File(dir, name).writeText(text) }
}

class CollectEvents : RecorderEvents {
    val warnings = java.util.Collections.synchronizedList(ArrayList<String>())
    val infos = java.util.Collections.synchronizedList(ArrayList<String>())
    override fun info(text: String) { infos.add(text); println("  [INFO] $text") }
    override fun warning(text: String) { warnings.add(text); println("  [WARN] $text") }
    override fun unitChanged(unit: SensorUnit) {}
    override fun status(text: String) {}
}
