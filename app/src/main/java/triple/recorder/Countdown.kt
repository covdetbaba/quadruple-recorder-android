package triple.recorder

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

/**
 * The count between pressing Record and the start (Settings > General > Start countdown). Pure: times are
 * milliseconds on any steady clock, so it is tested on the PC.
 */
class CountdownClock(val seconds: Int, val startMs: Long) {
    init { require(seconds > 0) { "a countdown needs at least 1 s" } }

    val endMs: Long get() = startMs + seconds * 1000L

    fun done(nowMs: Long): Boolean = nowMs >= endMs

    private fun left(nowMs: Long): Long = endMs - max(nowMs, startMs)

    /** The number shown: the seconds left rounded up ([seconds] at the press, 1 in the last second, 0 when done). */
    fun remaining(nowMs: Long): Int = if (done(nowMs)) 0 else ((left(nowMs) + 999) / 1000).toInt().coerceIn(1, seconds)

    /** How much of the shown second is still to run: 1 when the number appears, towards 0 just before it changes. */
    fun fractionOfSecond(nowMs: Long): Float {
        if (done(nowMs)) return 0f
        val r = left(nowMs) % 1000
        return if (r == 0L) 1f else r / 1000f
    }

    /** Milliseconds until the shown number changes (or the count ends). */
    fun nextChangeIn(nowMs: Long): Long {
        if (done(nowMs)) return 0
        val r = left(nowMs) % 1000
        return if (r == 0L) 1000 else r
    }

    /**
     * Whether a tap may cancel now: not in the first [CANCEL_GUARD_MS] after Record, so the second tap of a double
     * tap, a bouncing finger or a touch while the phone goes into a pocket does not undo the press.
     */
    fun cancelAllowed(nowMs: Long): Boolean = nowMs - startMs >= CANCEL_GUARD_MS

    companion object {
        /** The choices in Settings (0 = start at once). */
        val CHOICES = listOf(0, 3, 5, 10)
        val LABELS = listOf("Off", "3 s", "5 s", "10 s")

        /** Taps on Cancel or the number are ignored this long after Record. */
        const val CANCEL_GUARD_MS = 500L

        /** The count's wake lock lasts the count plus this much (the start itself), then lets go by itself. */
        const val WAKE_EXTRA_MS = 60_000L

        /** A stored value made safe: 0 (off) to 60 s. */
        fun clean(s: Int): Int = s.coerceIn(0, 60)

        /** The Settings choice nearest to a stored value. */
        fun choiceIndex(s: Int): Int = CHOICES.indices.minByOrNull { abs(CHOICES[it] - s) } ?: 0

        /** How long the processor is held awake for a count of [seconds]: never forever, even if the start hangs. */
        fun wakeMs(seconds: Int): Long = clean(seconds).coerceAtLeast(1) * 1000L + WAKE_EXTRA_MS
    }
}

/**
 * Runs the start countdown for the whole app, so it goes on when the screen turns off or the main screen is
 * rebuilt: a beep (when Settings > Start and stop beeps is on) and a light tick each second, then [Hub.record]
 * off the main thread, exactly as an immediate Record.
 *
 * With the screen off the processor may sleep between ticks, and the count runs on the uptime clock, which stops
 * while it sleeps: the count holds a partial wake lock (with a time limit) until Record has been sent. The
 * foreground service is started at the press too, while the app is still in front: Android may refuse to start
 * it from the background when the count ends in a pocket.
 *
 * Only a deliberate tap cancels it (the Cancel button, the big number or Back, not in the first half second);
 * a cancel says "Start cancelled" in the log and vibrates briefly. Main thread only, except [clock].
 */
object StartCountdown {
    interface Listener {
        /** Started, cancelled or the number changed. */
        fun countdownChanged()
        /** Record was sent; [problem] is why nothing started (null = recording). */
        fun countdownFinished(problem: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile var clock: CountdownClock? = null; private set
    /** SystemClock.uptimeMillis() when the count ended and Record was sent (0 = never). */
    @Volatile var firedAt = 0L; private set
    var listener: Listener? = null
    private var app: Context? = null
    private var shown = -1
    private var tone: ToneGenerator? = null
    /** Settings > Start and stop beeps, read at the press; the vibration ticks either way. */
    private var beeps = true
    private val wakeLock = Any()
    private var wake: PowerManager.WakeLock? = null

    val running: Boolean get() = clock != null
    /** The count has ended and Hub.record is being called (until it returns): the lock-screen flags stay on. */
    @Volatile var firing = false; private set

    /** Whether a tap may cancel the running count now (see [CountdownClock.cancelAllowed]). */
    fun cancelAllowed(): Boolean = clock?.cancelAllowed(SystemClock.uptimeMillis()) ?: false

    /** Start counting [seconds] (over 0). Returns false when nothing was started. */
    fun start(ctx: Context, seconds: Int): Boolean {
        if (seconds <= 0) return false
        main.removeCallbacks(stepRun)
        val a = ctx.applicationContext
        app = a
        beeps = try { AppSettings.load(a).cues } catch (_: Exception) { true }
        clock = CountdownClock(seconds, SystemClock.uptimeMillis())
        shown = -1
        holdAwake(a, CountdownClock.wakeMs(seconds))
        try {
            FieldService.update(a, "Recording starts in $seconds s")
            FieldService.start(a)
        } catch (_: Exception) {}
        step()
        return true
    }

    /** Stop counting; nothing is recorded. Returns false when no count was running. */
    fun cancel(): Boolean {
        if (clock == null) return false
        clock = null
        main.removeCallbacks(stepRun)
        letSleep()
        try { Hub.info("Start cancelled: nothing recorded.") } catch (_: Exception) {}
        cancelCue()
        app?.let { releaseService(it, 15) }
        listener?.countdownChanged()
        return true
    }

    private val stepRun = Runnable { step() }

    private fun step() {
        val c = clock ?: return
        val now = SystemClock.uptimeMillis()
        if (c.done(now)) {
            clock = null
            cue(go = true)
            fire()
            listener?.countdownChanged()
            return
        }
        val left = c.remaining(now)
        if (left != shown) {
            shown = left
            cue(go = false)
            listener?.countdownChanged()
        }
        main.postDelayed(stepRun, c.nextChangeIn(now).coerceAtLeast(5))
    }

    private fun fire() {
        val a = app ?: run { letSleep(); return }
        firedAt = SystemClock.uptimeMillis()
        //what the result card shows of the last recording, before Hub.record clears its marks
        try { LastResult.capture() } catch (_: Exception) {}
        firing = true
        thread(name = "record") {
            val problem = try { Hub.record(a) } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                          finally { firing = false }
            //recording: the service holds the processor from here on
            letSleep()
            //the phone may be in a pocket by now: a refused start beeps and vibrates (when alerts are on)
            if (problem != null) {
                try { Hub.alert("Not recording: $problem") } catch (_: Exception) {}
                main.post { releaseService(a, 15) }
            }
            main.post { listener?.countdownFinished(problem) }
        }
    }

    private fun holdAwake(a: Context, ms: Long) {
        synchronized(wakeLock) {
            try {
                val w = wake ?: a.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TripleRecorder:countdown")
                    ?.apply { setReferenceCounted(false) }
                wake = w
                w?.acquire(ms)
            } catch (_: Exception) {}
        }
    }

    private fun letSleep() {
        synchronized(wakeLock) {
            try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        }
    }

    /**
     * The service started for the count goes again once nothing needs it (no recording, no count, no device held).
     * Only once it runs: stopping a foreground service before it reached the foreground makes Android end the app.
     */
    private fun releaseService(a: Context, triesLeft: Int) {
        if (running) return
        //a start that failed part-way ends through SAVING (devices being stopped): wait for it, then let go
        if (Hub.phase == Hub.Phase.SAVING) { main.postDelayed({ releaseService(a, triesLeft) }, 2000); return }
        if (Hub.phase != Hub.Phase.IDLE) return
        if (Hub.anyConnected) { try { FieldService.update(a, "Devices connected.") } catch (_: Exception) {}; return }
        if (FieldService.running) { FieldService.stop(a); return }
        if (triesLeft > 0) main.postDelayed({ releaseService(a, triesLeft - 1) }, 1000)
    }

    private fun cue(go: Boolean) {
        if (beeps) try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, if (go) 450 else 110)
        } catch (_: Exception) {}
        try {
            app?.getSystemService(Vibrator::class.java)?.vibrate(
                VibrationEffect.createPredefined(if (go) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_TICK))
        } catch (_: Exception) {}
    }

    /** Two short buzzes: a cancel the user did not see (a pocket, the screen off) is still felt. */
    private fun cancelCue() {
        try {
            app?.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 70, 90, 70), -1))
        } catch (_: Exception) {}
    }
}
