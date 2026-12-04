package triple.recorder.yost

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The TSS-3 command protocol, as implemented by the Yost Labs Python API (yostlabs 2026.10.27):
 *  - binary command: 0xF9, command number, little-endian parameters, checksum (num + sum(params)) % 256
 *  - reply: a header (fields chosen by the "header" setting), then the data. The header's
 *    checksum is sum(data) % 256 and its echo is the command number
 *  - settings in ASCII: "?key;key\n" -> "key=value;key=value\r\n", "!key=value;key=value\n" -> "err,count\r\n"
 */
object Tss3 {
    const val START_WITH_HEADER = 0xF9
    const val START_NO_HEADER = 0xF7

    //Header fields in wire order: status b, timestamp u32, echo u8, checksum u8, serial u32, length u16
    const val H_STATUS = 1
    const val H_TIMESTAMP = 2
    const val H_ECHO = 4
    const val H_CHECKSUM = 8
    const val H_SERIAL = 16
    const val H_LENGTH = 32
    /** What this app uses: status (to see command errors), echo, checksum and length. */
    const val APP_HEADER = H_STATUS or H_ECHO or H_CHECKSUM or H_LENGTH

    const val CMD_UNTARED_EULER = 7
    const val CMD_CORRECTED_GYRO = 38
    const val CMD_CORRECTED_ACCEL = 39
    const val CMD_GET_TIMESTAMP = 94
    const val CMD_SET_TIMESTAMP = 95
    const val CMD_TARE = 96
    const val CMD_START_LOGGING = 60
    const val CMD_STOP_LOGGING = 61
    const val CMD_LOGGING_STATUS = 64
    const val CMD_STREAMING_LABEL = 83
    const val CMD_STOP_STREAMING = 86
    const val CMD_NEXT_DIR_ITEM = 171
    const val CMD_CHANGE_DIR = 172
    const val CMD_OPEN_FILE = 173
    const val CMD_CLOSE_FILE = 174
    const val CMD_FILE_REMAINING = 175
    const val CMD_FILE_READ_BYTES = 177
    const val CMD_SET_CURSOR = 179
    const val CMD_BATTERY_PERCENT = 202

    /** Output formats of the streamable commands (Yost specifiers), for parsing logged records. */
    val OUT_FORMATS: Map<Int, String> = mapOf(
        0 to "ffff", 1 to "fff", 2 to "fffffffff", 3 to "ffff", 4 to "ffffff", 5 to "ffff",
        6 to "ffff", 7 to "fff", 8 to "fffffffff", 9 to "ffff", 10 to "ffffff", 11 to "ffffff", 12 to "ffffff",
        13 to "f", 14 to "f", 15 to "f", 16 to "f", 17 to "f",
        32 to "fffffffff", 33 to "fff", 34 to "fff", 35 to "fff",
        37 to "fffffffff", 38 to "fff", 39 to "fff", 40 to "fff", 41 to "fff", 42 to "fff",
        43 to "f", 44 to "f", 45 to "f", 46 to "f", 47 to "f",
        51 to "fff", 52 to "fff", 53 to "fff", 54 to "fff", 55 to "fff", 56 to "fff",
        63 to "Bbbbbb", 65 to "fff", 66 to "fff", 67 to "fff",
        94 to "U", 200 to "I", 201 to "f", 202 to "b", 203 to "b",
        214 to "b", 215 to "dd", 216 to "f", 217 to "b", 218 to "f", 219 to "b", 238 to "fff", 250 to "b",
    )

    /** CSV labels the desktop suite writes for the default channels (used if the sensor does not say). */
    val DEFAULT_LABELS: Map<Int, String> = mapOf(
        94 to "time64", 0 to "qx,qy,qz,qw", 39 to "cAx,cAy,cAz", 38 to "cGx,cGy,cGz",
    )

    fun formatSize(f: String): Int = f.sumOf {
        when (it) { 'f' -> 4; 'd' -> 8; 'b' -> 1; 'B' -> 2; 'u' -> 4; 'U' -> 8; 'i' -> 1; 'I' -> 2; 'l' -> 4; 'L' -> 8
            else -> throw IllegalArgumentException("variable-size field '$it' cannot be logged in binary") }.toInt()
    }

    fun frame(cmd: Int, params: ByteArray = ByteArray(0), header: Boolean = true): ByteArray {
        val out = ByteArray(params.size + 3)
        out[0] = (if (header) START_WITH_HEADER else START_NO_HEADER).toByte()
        out[1] = cmd.toByte()
        params.copyInto(out, 2)
        out[out.size - 1] = ((cmd + params.sumOf { it.toInt() and 0xFF }) and 0xFF).toByte()
        return out
    }

    fun u16(v: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
    fun u64(v: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
    fun cstr(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII) + 0
    fun readU64(b: ByteArray, off: Int = 0): Long = ByteBuffer.wrap(b, off, 8).order(ByteOrder.LITTLE_ENDIAN).long
}

/** Where each field sits in a reply header for a given header bitfield. */
class HeaderFormat(val bits: Int) {
    val size: Int
    private val statusAt: Int
    private val echoAt: Int
    private val checksumAt: Int
    private val lengthAt: Int

    init {
        var off = 0
        fun field(bit: Int, len: Int): Int { if (bits and bit == 0) return -1; val at = off; off += len; return at }
        statusAt = field(Tss3.H_STATUS, 1)
        field(Tss3.H_TIMESTAMP, 4)
        echoAt = field(Tss3.H_ECHO, 1)
        checksumAt = field(Tss3.H_CHECKSUM, 1)
        field(Tss3.H_SERIAL, 4)
        lengthAt = field(Tss3.H_LENGTH, 2)
        size = off
    }

    val usable: Boolean get() = echoAt >= 0 && checksumAt >= 0 && lengthAt >= 0
    fun status(h: ByteArray) = if (statusAt < 0) 0 else h[statusAt].toInt() and 0xFF
    fun echo(h: ByteArray) = h[echoAt].toInt() and 0xFF
    fun checksum(h: ByteArray) = h[checksumAt].toInt() and 0xFF
    fun length(h: ByteArray) = (h[lengthAt].toInt() and 0xFF) or ((h[lengthAt + 1].toInt() and 0xFF) shl 8)
}

data class DirItem(val isDir: Boolean, val name: String, val size: Long)

/**
 * One sensor's commands over a Transport. Every call either returns the sensor's answer or
 * throws LinkLostException / LateReplyException / CommandFailedException.
 *
 * One request at a time: every request (write + its reply) runs under [io]. Two threads on one
 * link (the live chart and the recorder) would otherwise read each other's replies. [io] is
 * re-entrant and can be shared with the caller (SensorUnit.io), so a whole step (arm, start,
 * download) can hold it across many requests.
 */
class Tss3Sensor(val link: Transport, val io: ReentrantLock = ReentrantLock()) {
    @Volatile var header = HeaderFormat(0)
        private set
    @Volatile var replyTimeoutMs = 5000L
    @Volatile var sends = 3
    /** Quiet time before a repeated request. Download uses it between re-reads. */
    @Volatile var retryQuietMs = 200L

    private fun alive() = link.connected

    /** Throw away whatever is still arriving until nothing has come for quietMs. */
    fun drain(quietMs: Long = 300, limitMs: Long = 5000) {
        io.withLock {
            val stop = System.currentTimeMillis() + limitMs
            var last = System.currentTimeMillis()
            while (System.currentTimeMillis() < stop) {
                val n = link.rx.length
                if (n > 0) { link.rx.skip(n); last = System.currentTimeMillis() }
                else if (System.currentTimeMillis() - last >= quietMs) return
                link.rx.awaitAny(minOf(stop, System.currentTimeMillis() + quietMs))
                if (!alive()) throw LinkLostException("${link.name} is not connected")
            }
        }
    }

    /**
     * Bring the sensor into a known state: stop any streaming (sent blind, since the header is
     * not known yet), clear the buffer, and set the reply header this app parses. Returns the
     * header bits the sensor had, so they can be put back afterwards.
     */
    fun init(): Int {
        io.withLock {
            link.write(Tss3.frame(Tss3.CMD_STOP_STREAMING, header = false))
            drain(400, 8000)
            val original = readSettings("header")["header"]?.trim()?.toIntOrNull()
                ?: throw CommandFailedException("${link.name}: could not read its header setting")
            if (original != Tss3.APP_HEADER) {
                val (err, _) = writeSettings(listOf("header" to Tss3.APP_HEADER.toString()))
                if (err != 0) throw CommandFailedException("${link.name} refused the header setting (error $err)")
            }
            header = HeaderFormat(Tss3.APP_HEADER)
            return original
        }
    }

    /**
     * After a reconnect: clear the buffer and check the reply header is still the app's. Returns
     * true if it was not: the sensor was switched off and on (settings back to its own, any
     * onboard recording ended) and the header has been set again.
     */
    fun resync(): Boolean {
        io.withLock {
            link.write(Tss3.frame(Tss3.CMD_STOP_STREAMING, header = false))
            drain(300, 5000)
            if (!header.usable) { init(); return false }
            val now = try { readSettings("header")["header"]?.trim()?.toIntOrNull() }
                      catch (e: LateReplyException) { null }   //cannot tell here. The next command will tell.
            if (now == null || now == Tss3.APP_HEADER) return false
            val (err, _) = writeSettings(listOf("header" to Tss3.APP_HEADER.toString()))
            if (err != 0) throw CommandFailedException("${link.name} refused the header setting (error $err)")
            return true
        }
    }

    //------------------------------------------------------------ binary commands
    /** @param tries how often the request is sent when no reply comes. It is 1 for requests that must not be repeated blind. */
    fun command(cmd: Int, params: ByteArray = ByteArray(0), maxLen: Int = 0,
                timeoutMs: Long = replyTimeoutMs, tries: Int = sends): ByteArray {
        io.withLock {
            check(header.usable) { "init() must run first" }
            val frame = Tss3.frame(cmd, params)
            repeat(maxOf(1, tries)) {
                if (!alive()) throw LinkLostException("${link.name} is not connected")
                link.write(frame)
                val reply = awaitReply(cmd, maxLen, System.currentTimeMillis() + timeoutMs)
                if (reply != null) return reply
            }
            if (!alive()) throw LinkLostException("${link.name} is not connected")
            throw LateReplyException("${link.name}: no reply to command $cmd")
        }
    }

    private fun awaitReply(cmd: Int, maxLen: Int, deadline: Long): ByteArray? {
        val hs = header.size
        val rx = link.rx
        while (true) {
            if (!rx.awaitLength(hs, deadline, ::alive)) {
                if (!alive()) throw LinkLostException("${link.name} is not connected")
                return null
            }
            val h = rx.peek(hs)
            val len = header.length(h)
            if (header.echo(h) != cmd || len > maxLen) { rx.skip(1); continue }
            if (!rx.awaitLength(hs + len, deadline, ::alive)) {
                if (!alive()) throw LinkLostException("${link.name} is not connected")
                return null
            }
            val all = rx.peek(hs + len)
            val data = all.copyOfRange(hs, hs + len)
            if ((data.sumOf { it.toInt() and 0xFF } and 0xFF) != header.checksum(h)) { rx.skip(1); continue }
            rx.skip(hs + len)
            val status = header.status(h)
            if (status != 0) throw CommandFailedException("${link.name}: command $cmd failed (status $status)")
            return data
        }
    }

    fun stopStreaming() = command(Tss3.CMD_STOP_STREAMING)
    /** tries = 1: a lost reply must not send a second start (the caller checks the logging status instead). */
    fun startLogging(tries: Int = sends) = command(Tss3.CMD_START_LOGGING, tries = tries)
    fun stopLogging() = command(Tss3.CMD_STOP_LOGGING)
    fun loggingStatus(timeoutMs: Long = replyTimeoutMs, tries: Int = sends): Int =
        command(Tss3.CMD_LOGGING_STATUS, maxLen = 1, timeoutMs = timeoutMs, tries = tries)[0].toInt() and 0xFF
    fun batteryPercent(timeoutMs: Long = replyTimeoutMs, tries: Int = sends): Int =
        command(Tss3.CMD_BATTERY_PERCENT, maxLen = 1, timeoutMs = timeoutMs, tries = tries)[0].toInt() and 0xFF
    /** The sensor's clock in microseconds. */
    fun timestamp(timeoutMs: Long = replyTimeoutMs, tries: Int = sends): Long =
        Tss3.readU64(command(Tss3.CMD_GET_TIMESTAMP, maxLen = 8, timeoutMs = timeoutMs, tries = tries))
    fun setTimestamp(us: Long) = command(Tss3.CMD_SET_TIMESTAMP, Tss3.u64(us))
    /** Zero the orientation with the current one (tared channels count from here). */
    fun tare() = command(Tss3.CMD_TARE)
    /** One three-float reading (39 corrected accel g, 38 corrected gyro, 7 untared Euler radians). */
    fun vector3(cmd: Int, timeoutMs: Long = replyTimeoutMs, tries: Int = sends): FloatArray {
        val d = command(cmd, maxLen = 12, timeoutMs = timeoutMs, tries = tries)
        if (d.size < 12) throw CommandFailedException("${link.name}: incomplete reply to command $cmd")
        val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        return floatArrayOf(bb.getFloat(0), bb.getFloat(4), bb.getFloat(8))
    }
    fun streamingLabel(cmd: Int, timeoutMs: Long = replyTimeoutMs, tries: Int = sends): String =
        command(Tss3.CMD_STREAMING_LABEL, byteArrayOf(cmd.toByte()), maxLen = 256, timeoutMs = timeoutMs, tries = tries)
            .toString(Charsets.US_ASCII).trimEnd('\u0000')
    fun changeDirectory(path: String) = command(Tss3.CMD_CHANGE_DIR, Tss3.cstr(path))
    fun openFile(path: String) = command(Tss3.CMD_OPEN_FILE, Tss3.cstr(path))
    fun closeFile() = command(Tss3.CMD_CLOSE_FILE)
    fun fileRemaining(): Long = Tss3.readU64(command(Tss3.CMD_FILE_REMAINING, maxLen = 8))
    fun setCursor(offset: Long) = command(Tss3.CMD_SET_CURSOR, Tss3.u64(offset))
    fun fileReadBytes(n: Int): ByteArray = command(Tss3.CMD_FILE_READ_BYTES, Tss3.u16(n), maxLen = n)

    /** The whole listing under one lock: the directory iterator lives on the sensor. */
    fun listDirectory(path: String): List<DirItem> {
        io.withLock {
            changeDirectory(path)
            val items = ArrayList<DirItem>()
            while (true) {
                val d = command(Tss3.CMD_NEXT_DIR_ITEM, maxLen = 512)
                val type = d[0].toInt() and 0xFF
                if (type == 128) break
                if (type == 255) throw CommandFailedException("${link.name}: directory listing failed")
                val nul = (1 until d.size).firstOrNull { d[it].toInt() == 0 } ?: throw CommandFailedException("invalid directory entry")
                val name = String(d, 1, nul - 1, Charsets.US_ASCII)
                val size = if (d.size >= nul + 9) Tss3.readU64(d, nul + 1) else 0L
                items.add(DirItem(type == 1, name, size))
            }
            return items
        }
    }

    //------------------------------------------------------------ ASCII settings
    fun readSettings(vararg keys: String): Map<String, String> {
        io.withLock {
            val cmd = "?${keys.joinToString(";")}\n".toByteArray(Charsets.US_ASCII)
            repeat(sends) {
                if (!alive()) throw LinkLostException("${link.name} is not connected")
                link.write(cmd)
                val line = awaitLine(System.currentTimeMillis() + replyTimeoutMs) { looksLikeSettings(it) }
                if (line != null) {
                    val out = LinkedHashMap<String, String>()
                    line.split(';').forEachIndexed { i, kv ->
                        val eq = kv.indexOf('=')
                        if (eq > 0) out[kv.substring(0, eq)] = kv.substring(eq + 1)
                        else if (i < keys.size) out[keys[i]] = kv
                    }
                    return out
                }
            }
            if (!alive()) throw LinkLostException("${link.name} is not connected")
            throw LateReplyException("${link.name}: no reply to reading ${keys.joinToString()}")
        }
    }

    /** Returns (error, number of settings applied). */
    fun writeSettings(pairs: List<Pair<String, String>>): Pair<Int, Int> {
        io.withLock {
            val cmd = "!${pairs.joinToString(";") { "${it.first}=${it.second}" }}\n".toByteArray(Charsets.US_ASCII)
            repeat(sends) {
                if (!alive()) throw LinkLostException("${link.name} is not connected")
                link.write(cmd)
                val line = awaitLine(System.currentTimeMillis() + replyTimeoutMs) { WRITE_REPLY.matches(it) }
                if (line != null) {
                    val (e, n) = line.split(',').map { it.trim().toInt() }
                    return e to n
                }
            }
            if (!alive()) throw LinkLostException("${link.name} is not connected")
            throw LateReplyException("${link.name}: no reply to writing ${pairs.joinToString { it.first }}")
        }
    }

    private fun looksLikeSettings(line: String): Boolean {
        if (line.isEmpty() || line.any { it.code < 32 || it.code > 126 }) return false
        return line.split(';').all { kv ->
            kv == KEY_ERROR || (kv.indexOf('=') > 0 && kv.substring(0, kv.indexOf('=')).none { it in " :;" })
        }
    }

    private fun awaitLine(deadline: Long, valid: (String) -> Boolean): String? {
        val rx = link.rx
        while (System.currentTimeMillis() < deadline) {
            val at = rx.indexOfCrLf()
            if (at < 0) {
                if (!alive()) throw LinkLostException("${link.name} is not connected")
                rx.awaitAny(deadline)
                continue
            }
            val text = String(rx.peek(at), Charsets.ISO_8859_1)
            if (valid(text)) { rx.skip(at + 2); return text }
            rx.skip(1)   //Not a settings reply (late binary bytes): move on one byte, as the Python API does
        }
        return null
    }

    companion object {
        /** What the sensor answers for a setting it does not have (or that cannot be read). */
        const val KEY_ERROR = "<KEY_ERROR>"
        private val WRITE_REPLY = Regex("^\\d{1,3},\\d{1,3}$")
    }
}
