package modal.field.yost

/** The link to one sensor. BleLink implements it on the phone; tests use a simulated sensor. */
interface Transport {
    val name: String
    val rx: RxBuffer
    val connected: Boolean
    /** Send bytes. Throws LinkLostException if the link is down. */
    fun write(data: ByteArray)
    /**
     * A held link with nothing to do (set up, or recording onboard): ask for the quietest connection
     * interval, so the ring's 100 Hz stream keeps its radio time. Measured on the Galaxy A26: 13 Yost
     * links held at the balanced interval starved the ring. Nothing happens in tests.
     */
    fun idle() {}
    /** Re-establish a dropped link (blocking). Throws LinkLostException if it fails within timeoutMs. */
    fun reconnect(timeoutMs: Long)
    /**
     * Ask the radio for short connection intervals (true, only while downloading) or for the
     * balanced default (false). Held idle links stay balanced: the ring's 100 Hz stream needs
     * the radio time. Nothing happens on links that cannot choose (tests).
     */
    fun fast(on: Boolean) {}
}

class LinkLostException(msg: String) : Exception(msg)
/** The reply did not come in time, although the link is still up. */
class LateReplyException(msg: String) : Exception(msg)
/** The sensor answered with an error status. */
class CommandFailedException(msg: String) : Exception(msg)

/** Bytes received from one sensor: filled by the Bluetooth callback, consumed by the worker thread. */
class RxBuffer {
    private val lock = Object()
    private var buf = ByteArray(16384)
    private var start = 0
    private var end = 0

    val length: Int get() = synchronized(lock) { end - start }

    fun append(data: ByteArray) = synchronized(lock) {
        val n = data.size
        if (end + n > buf.size) {
            val live = end - start
            if (live + n > buf.size) {
                var cap = buf.size
                while (live + n > cap) cap *= 2
                val nb = ByteArray(cap)
                System.arraycopy(buf, start, nb, 0, live)
                buf = nb
            } else {
                System.arraycopy(buf, start, buf, 0, live)
            }
            start = 0
            end = live
        }
        System.arraycopy(data, 0, buf, end, n)
        end += n
        lock.notifyAll()
    }

    fun peek(n: Int): ByteArray = synchronized(lock) { buf.copyOfRange(start, start + minOf(n, end - start)) }

    fun read(n: Int): ByteArray = synchronized(lock) {
        val k = minOf(n, end - start)
        val out = buf.copyOfRange(start, start + k)
        start += k
        out
    }

    fun skip(n: Int) = synchronized(lock) { start += minOf(n, end - start) }

    fun clear() = synchronized(lock) { start = 0; end = 0 }

    /** Index of the first "\r\n" from the front, or -1. */
    fun indexOfCrLf(): Int = synchronized(lock) {
        for (i in start until end - 1) if (buf[i] == '\r'.code.toByte() && buf[i + 1] == '\n'.code.toByte()) return i - start
        -1
    }

    /** Wait until at least n bytes are here. False on deadline, or as soon as alive() turns false. */
    fun awaitLength(n: Int, deadlineMs: Long, alive: () -> Boolean): Boolean = synchronized(lock) {
        while (end - start < n) {
            if (!alive()) return false
            val left = deadlineMs - System.currentTimeMillis()
            if (left <= 0) return false
            lock.wait(minOf(left, 250L))
        }
        true
    }

    /** Wait until something arrives or the deadline passes. */
    fun awaitAny(deadlineMs: Long) = synchronized(lock) {
        val have = end - start
        while (end - start == have) {
            val left = deadlineMs - System.currentTimeMillis()
            if (left <= 0) return
            lock.wait(left)
        }
    }

    /** Wake any waiting reader (used when the link drops). */
    fun poke() = synchronized(lock) { lock.notifyAll() }
}
