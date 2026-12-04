package triple.recorder.watch

import triple.recorder.link.Pong
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync

/**
 * The watch clock against the phone clock, without Android (so the unit tests run it on the PC).
 *
 * The watch stamps everything with its own SystemClock.elapsedRealtimeNanos(). The phone sends a [triple.recorder.link.Ping]
 * at its time t1 and receives the [Pong] at t2. The watch took the ping at rxNs and sent the answer at txNs. The
 * watch read its clock somewhere between t1 and t2, so (NTP style): watch mid = (rxNs + txNs) / 2 belongs to phone
 * mid = (t1 + t2) / 2, within half the round trip (t2 - t1) - (txNs - rxNs). Of a burst of tries the one with the
 * shortest round trip is kept, as the Yost engine does with [ClockSync].
 *
 * Units follow [ClockSync] and [ClockFit]: offset in us = watch time in us minus session time in us, and session
 * time = (phone elapsedRealtimeNanos - t0Nanos) / 1000.
 */
object WatchClock {
    /** One answered ping on the session clock. All values in us. */
    class Try(val offsetUs: Long, val atUs: Long, val rttUs: Long)

    /** One try from the phone's send time [t1Ns], its receive time [t2Ns] and the watch's [rxNs] and [txNs], or null when the times make no sense. */
    fun sample(t1Ns: Long, t2Ns: Long, rxNs: Long, txNs: Long, t0Nanos: Long): Try? {
        if (t2Ns < t1Ns || txNs < rxNs) return null
        val rttNs = (t2Ns - t1Ns) - (txNs - rxNs)
        if (rttNs < 0) return null
        val phoneMid = t1Ns + (t2Ns - t1Ns) / 2
        val watchMid = rxNs + (txNs - rxNs) / 2
        val sessionNs = phoneMid - t0Nanos
        return Try(Math.floorDiv(watchMid - sessionNs, 1000L), Math.floorDiv(sessionNs, 1000L), rttNs / 1000L)
    }

    /** The try with the shortest round trip, as a [ClockSync] that counts every answered try (null without one). */
    fun best(tries: List<Try>): ClockSync? {
        val b = tries.minByOrNull { it.rttUs } ?: return null
        return ClockSync(b.offsetUs, b.atUs, b.rttUs, tries.size)
    }

    /**
     * Phone time (elapsedRealtimeNanos) of a watch timestamp: t0 + round(fit.sessionUs(watchNs / 1000) * 1000). The
     * part below 1 us is added back afterwards, so the files keep the watch's full nanosecond resolution (the
     * drift over that part is far below 1 ns).
     */
    fun phoneNs(fit: ClockFit, t0Nanos: Long, watchNs: Long): Long {
        val us = Math.floorDiv(watchNs, 1000L)
        val rest = Math.floorMod(watchNs, 1000L)
        return t0Nanos + Math.round(fit.sessionUs(us) * 1000.0) + rest
    }

    /**
     * The mapping of a recording: the start and stop measurements when there are any. With only one of them the
     * offset is taken as constant ([ClockFit] with that one as its start). With none, [rough] (from status
     * messages) is used when there is one.
     */
    fun fit(start: ClockSync?, end: ClockSync?, rough: ClockSync?): ClockFit = when {
        start != null -> ClockFit(start, end)
        end != null -> ClockFit(end, null)
        else -> ClockFit(rough, null)
    }

    /**
     * A rough offset from status messages when no ping was answered: the message with the shortest delay is taken
     * ([rxNs] = phone time it arrived, [watchNs] = watch time it was made). Its one-way delay is not measured, so
     * the offset comes out too small by that delay (and t_s late by it). [rttUs] is set to 0 and the info text says
     * the uncertainty is not known.
     */
    fun rough(rxNs: Long, watchNs: Long, t0Nanos: Long, messages: Int): ClockSync {
        val sessionNs = rxNs - t0Nanos
        return ClockSync(Math.floorDiv(watchNs - sessionNs, 1000L), Math.floorDiv(sessionNs, 1000L), 0L, messages)
    }

    /**
     * How fast an unmeasured watch clock may run against the phone's, in ppm. Both clocks are quartz clocks that
     * nothing corrects (elapsedRealtime), and such clocks drift by some tens of ppm.
     */
    const val DRIFT_BOUND_PPM = 50.0

    /** The longest time (us) from the one measurement of [fit] to a sample between [firstUs] and [lastUs] (session time). */
    fun farthestUs(fit: ClockFit, firstUs: Long, lastUs: Long): Long {
        val at = fit.start?.atUs ?: return 0L
        return maxOf(Math.abs(firstUs - at), Math.abs(lastUs - at))
    }

    /**
     * Worst-case error (us) of t_s for samples from [firstUs] to [lastUs] (session time) when [fit] has one measurement
     * only, so the drift is not measured: half its round trip, plus [DRIFT_BOUND_PPM] of the time from that
     * measurement to the farther sample. Null when nothing was measured.
     */
    fun oneMeasurementBoundUs(fit: ClockFit, firstUs: Long, lastUs: Long): Long? {
        val s = fit.start ?: return null
        return s.rttUs / 2 + Math.round(farthestUs(fit, firstUs, lastUs) * DRIFT_BOUND_PPM * 1e-6)
    }
}

/**
 * Where one ping waits for its pong: the burst thread names the token it waits for, the message thread offers
 * every pong with the phone time it arrived. A pong for another token (a late answer to an earlier try) is
 * dropped, so it can never be taken for the try that waits now.
 */
class PongBox {
    private val lock = Object()
    private var token = Long.MIN_VALUE
    private var pong: Pong? = null
    private var rxNs = 0L

    /** The next pong to wait for. */
    fun expect(t: Long) = synchronized(lock) { token = t; pong = null }

    /** Message thread: a pong and the phone time it arrived. */
    fun offer(p: Pong, receivedNs: Long) = synchronized(lock) {
        if (p.token == token && pong == null) { pong = p; rxNs = receivedNs; lock.notifyAll() }
    }

    /** The pong for the expected token and its arrival time, or null after [ms]. */
    fun await(ms: Long): Pair<Pong, Long>? = synchronized(lock) {
        val end = System.nanoTime() + ms * 1_000_000L
        while (pong == null) {
            val left = end - System.nanoTime()
            if (left <= 0) break
            try { lock.wait(left / 1_000_000L + 1) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        val p = pong ?: return null
        p to rxNs
    }
}

/**
 * A burst of pings (Android-free: the engine gives it the clock, the sender and the [PongBox]). Each try waits at
 * most [timeoutMs] for its pong. Tries start about [spacingMs] apart. After [giveUpAfter] tries in a row without an
 * answer and none answered so far, the burst ends early: the watch is not answering, and finish() should not wait
 * 20 s for nothing.
 */
class ClockBurst(
    private val tries: Int = 20,
    private val spacingMs: Long = 50,
    private val timeoutMs: Long = 1000,
    private val giveUpAfter: Int = 5,
) {
    /**
     * Run it. [now] = phone elapsedRealtimeNanos. [send] sends a ping with this token and says whether the
     * message went out. [cancel] ends the burst early (the tries so far still count).
     */
    fun run(box: PongBox, t0Nanos: Long, now: () -> Long, send: (Long) -> Boolean, cancel: () -> Boolean = { false }): List<WatchClock.Try> {
        val out = ArrayList<WatchClock.Try>(tries)
        var missed = 0
        for (i in 0 until tries) {
            if (cancel()) break
            val begin = System.nanoTime()
            val t1 = now()
            box.expect(t1)
            val got = if (send(t1)) box.await(timeoutMs) else null
            if (got != null) {
                val (p, t2) = got
                WatchClock.sample(t1, t2, p.rxNs, p.txNs, t0Nanos)?.let { out.add(it) }
                missed = 0
            } else {
                missed++
                if (out.isEmpty() && missed >= giveUpAfter) break
            }
            val left = spacingMs - (System.nanoTime() - begin) / 1_000_000L
            if (left > 0 && i < tries - 1) try { Thread.sleep(left) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        return out
    }
}

/**
 * A running offset from LIVE points to the phone clock, good enough for a chart: the smallest (receive time minus
 * watch time of the newest point) over the last [window] messages. Delays are never negative, so the smallest one
 * is the closest to the true offset, and a late message never moves it. After [staleNs] without a message the
 * old values are dropped (the watch may have restarted in between).
 */
class LiveOffset(private val window: Int = 25, private val staleNs: Long = 10_000_000_000L) {
    private val d = LongArray(window)
    private var n = 0
    private var next = 0
    private var lastRx = Long.MIN_VALUE

    /** A message that arrived at phone time [rxNs] whose newest point has watch time [watchNs]. */
    @Synchronized fun add(rxNs: Long, watchNs: Long) {
        if (lastRx != Long.MIN_VALUE && rxNs - lastRx > staleNs) { n = 0; next = 0 }
        lastRx = rxNs
        d[next] = rxNs - watchNs
        next = (next + 1) % window
        if (n < window) n++
    }

    /** Phone time minus watch time, or null before the first message. */
    @Synchronized fun offsetNs(): Long? {
        if (n == 0) return null
        var m = Long.MAX_VALUE
        for (i in 0 until n) if (d[i] < m) m = d[i]
        return m
    }
}
