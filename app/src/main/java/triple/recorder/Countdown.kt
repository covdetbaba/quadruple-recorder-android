package triple.recorder

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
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

    companion object {
        /** The choices in Settings (0 = start at once). */
        val CHOICES = listOf(0, 3, 5, 10)
        val LABELS = listOf("Off", "3 s", "5 s", "10 s")

        /** A stored value made safe: 0 (off) to 60 s. */
        fun clean(s: Int): Int = s.coerceIn(0, 60)

        /** The Settings choice nearest to a stored value. */
        fun choiceIndex(s: Int): Int = CHOICES.indices.minByOrNull { abs(CHOICES[it] - s) } ?: 0
    }
}

/**
 * Runs the start countdown for the whole app, so it goes on when the screen turns off or the main screen is
 * rebuilt: a beep and a light tick each second, then [Hub.record] off the main thread, exactly as an
 * immediate Record. A tap on Record (or on the big number) cancels it. Main thread only, except [clock].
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

    val running: Boolean get() = clock != null

    /** Start counting [seconds] (over 0). Returns false when nothing was started. */
    fun start(ctx: Context, seconds: Int): Boolean {
        if (seconds <= 0) return false
        main.removeCallbacks(stepRun)
        app = ctx.applicationContext
        clock = CountdownClock(seconds, SystemClock.uptimeMillis())
        shown = -1
        step()
        return true
    }

    /** Stop counting; nothing is recorded. Returns false when no count was running. */
    fun cancel(): Boolean {
        if (clock == null) return false
        clock = null
        main.removeCallbacks(stepRun)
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
        val a = app ?: return
        firedAt = SystemClock.uptimeMillis()
        thread(name = "record") {
            val problem = try { Hub.record(a) } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            //the phone may be in a pocket by now: a refused start beeps and vibrates (when alerts are on)
            if (problem != null) try { Hub.alert("Not recording: $problem") } catch (_: Exception) {}
            main.post { listener?.countdownFinished(problem) }
        }
    }

    private fun cue(go: Boolean) {
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, if (go) 450 else 110)
        } catch (_: Exception) {}
        try {
            app?.getSystemService(Vibrator::class.java)?.vibrate(
                VibrationEffect.createPredefined(if (go) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_TICK))
        } catch (_: Exception) {}
    }
}
