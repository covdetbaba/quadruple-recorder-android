package triple.recorder.phone

import triple.recorder.LiveSource
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The newest points of one phone sensor for the live chart: fed on the sensor thread, read by the
 * screen. A 500 Hz stream is thinned to about [targetHz] points per second (every k-th event, k from
 * the event rate measured each second) so it costs the screen no more than a 100 Hz one.
 *
 * [rateHz] is the rate of these chart points (what snapshot() holds per second), so
 * chartSeconds x rateHz points span chartSeconds. The sensor's own event rate is [eventHz].
 */
class Trace(
    override val title: String,
    override val unit: String,
    override val channels: List<String>,
    private val capacity: Int = 6000,          //60 s at 100 points/s: the widest chart setting
    private val targetHz: Double = 100.0,
    /** The clock of the timestamps given to tick() (elapsedRealtimeNanos on the phone). */
    private val nowNs: () -> Long,
) : LiveSource {
    private val data = Array(channels.size) { FloatArray(capacity) }
    private var next = 0                //guarded by this
    private var size = 0                //guarded by this

    //producer-only state (sensor thread)
    private var every = 1
    private var skip = 0
    private var winOn = false
    private var winStart = 0L
    private var winEvents = 0
    private var winPoints = 0

    @Volatile private var lastNs = 0L
    @Volatile private var any = false
    @Volatile private var pointHz = 0.0
    /** Events per second from the sensor, measured over the last second. */
    @Volatile var eventHz = 0.0; private set

    /** Producer, before a new listener's first event: thin for this event rate until it is measured. */
    fun expect(eventHz: Double) {
        if (eventHz.isFinite() && eventHz > 0) every = max(1, (eventHz / targetHz).roundToInt())
        skip = 0
    }

    /** Producer, for every event: true when this event should become a chart point (then call push). */
    fun tick(tNs: Long): Boolean {
        lastNs = tNs
        any = true
        val keep = skip == 0
        skip++
        if (skip >= every) skip = 0
        if (!winOn || tNs < winStart) {
            //first event, or the clock went back (another sensor type): start a new window here
            winOn = true; winStart = tNs; winEvents = 0; winPoints = 0
        } else {
            winEvents++
            if (keep) winPoints++
            val dt = tNs - winStart
            if (dt >= 1_000_000_000L) {
                val s = dt / 1e9
                eventHz = winEvents / s
                pointHz = winPoints / s
                every = max(1, (eventHz / targetHz).roundToInt())
                winStart = tNs; winEvents = 0; winPoints = 0
            }
        }
        return keep
    }

    /** Producer: one chart point (missing channels ignored). */
    @Synchronized fun push(a: Float, b: Float, c: Float) {
        data[0][next] = a
        if (data.size > 1) data[1][next] = b
        if (data.size > 2) data[2][next] = c
        next = (next + 1) % capacity
        if (size < capacity) size++
    }

    @Synchronized override fun snapshot(max: Int, out: Array<FloatArray>): Int {
        val chs = minOf(data.size, out.size)
        var n = minOf(max, size)
        for (ch in 0 until chs) n = minOf(n, out[ch].size)
        if (n <= 0) return 0
        for (ch in 0 until chs) {
            val src = data[ch]
            val dst = out[ch]
            for (i in 0 until n) dst[i] = src[(next - n + i + capacity) % capacity]
        }
        return n
    }

    override val rateHz: Double get() = if (ageMs > 2000) 0.0 else pointHz
    override val sampleHz: Double get() = if (ageMs > 2000) 0.0 else eventHz

    override val ageMs: Long
        get() {
            if (!any) return Long.MAX_VALUE
            return max(0L, (nowNs() - lastNs) / 1_000_000L)
        }
}
