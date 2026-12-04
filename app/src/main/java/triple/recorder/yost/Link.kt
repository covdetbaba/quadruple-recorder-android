package triple.recorder.yost

/** The link to one sensor. BleLink implements it on the phone, and tests use a simulated sensor. */
interface Transport {
    val name: String
    val rx: RxBuffer
    val connected: Boolean
    /** Send bytes. Throws LinkLostException if the link is down. */
    fun write(data: ByteArray)
    /**
     * A held link with nothing to do (set up, between recordings): the idle connection interval,
     * balanced unless the low-power experiment is switched on (measured on the Galaxy A26: low power
     * did not save the ring and made a clock round trip ~240 ms). Nothing happens in tests.
     */
    fun idle() {}
    /**
     * ONE attempt to re-establish a dropped link (blocking, at most timeoutMs). Throws
     * LinkLostException if it fails. The caller retries, with its pauses outside the shared
     * connect lock (Radio.connectLock), so a sensor that is off never keeps the lock for long.
     */
    fun reconnect(timeoutMs: Long)
    /**
     * Ask the radio for short connection intervals (true: the time-critical start and stop steps,
     * and downloads) or for the balanced default (false). Nothing happens on links that cannot
     * choose (tests).
     */
    fun fast(on: Boolean) {}
}

class LinkLostException(msg: String) : Exception(msg)
/** The sensor was switched off and on while a step ran: the step must set it up again first. */
class SensorRestartedException(msg: String) : Exception(msg)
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
