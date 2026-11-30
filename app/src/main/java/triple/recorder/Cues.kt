package triple.recorder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The start and stop sounds (Settings > Start and stop beeps), made to be told apart by ear alone, with the
 * phone in a trouser pocket:
 *
 * - [TICK]: each countdown second, one short beep;
 * - [COUNT_END]: the end of the countdown (the devices are being started, not yet recording), a quick falling
 *   two-note "dee-doo";
 * - [GO]: every device records, one long high beep;
 * - [STOP]: Stop, two beeps with a gap.
 *
 * Alerts (Settings > Beep and vibrate) keep their own double chirp and two buzzes in [Hub.alert].
 *
 * The notes are DTMF pairs. Up to 1.3.1 every cue was ToneGenerator's PROP_BEEP, a fixed ~35 ms chirp
 * (Android plays the shorter of the asked and the defined length), so only the vibration told them apart.
 */
enum class Cue(val steps: List<CueStep>) {
    TICK(listOf(CueStep.low(120))),
    COUNT_END(listOf(CueStep.high(100), CueStep.low(200))),
    GO(listOf(CueStep.high(800))),
    STOP(listOf(CueStep.low(180), CueStep.silence(180), CueStep.low(180)));

    /** From the first sound to the end of the last, in ms. */
    val lengthMs: Int get() = steps.sumOf { it.ms }
}

/** One part of a [Cue]: two sine tones [f1] + [f2] Hz (0 Hz = silence) for [ms] milliseconds. */
data class CueStep(val f1: Double, val f2: Double, val ms: Int) {
    init { require(ms > 0) { "a cue step needs a length" } }

    val sounding: Boolean get() = f1 > 0

    companion object {
        /** The DTMF "1" pair. */
        fun low(ms: Int) = CueStep(697.0, 1209.0, ms)
        /** The DTMF "D" pair, the highest. */
        fun high(ms: Int) = CueStep(941.0, 1633.0, ms)
        fun silence(ms: Int) = CueStep(0.0, 0.0, ms)
    }
}

/** A cue as sound samples. Pure, so it is tested on the PC. */
object CueSound {
    /** Peak of the two tones together (the level ToneGenerator gives a DTMF pair at full volume). */
    const val PEAK = 0.9
    /** Each note fades in and out over this long, so it starts and ends without a click. */
    const val FADE_MS = 5.0

    /**
     * 16-bit mono samples at [rate] Hz: the whole cue in one buffer, so its gaps and its pitch step keep their
     * length even when the phone's audio output starts late (it does, by ~0.15 s, after a few seconds of quiet).
     */
    fun render(cue: Cue, rate: Int): ShortArray {
        val out = ShortArray(samples(cue.lengthMs, rate))
        var at = 0
        for (s in cue.steps) {
            val n = samples(s.ms, rate)
            if (s.sounding) {
                val fade = FADE_MS * rate / 1000.0
                for (i in 0 until n) {
                    val t = i.toDouble() / rate
                    val ramp = min(1.0, min(i + 0.5, n - i - 0.5) / fade)
                    val v = ramp * PEAK / 2 * (sin(2 * PI * s.f1 * t) + sin(2 * PI * s.f2 * t))
                    out[at + i] = (v * Short.MAX_VALUE).roundToInt().toShort()
                }
            }
            at += n
        }
        return out
    }

    fun samples(ms: Int, rate: Int): Int = (ms.toLong() * rate / 1000).toInt()
}

/**
 * Plays [Cue]s on its own thread, so a busy main thread (the screen being rebuilt at Record) cannot delay a cue.
 * Each cue is one clip at the notification volume. A cue never runs into the one before it: it starts
 * [GAP_MS] after that one ends (with the phone alone, every device records about 0.25 s after the end of the
 * countdown, and the go beep would otherwise swallow the end-of-count cue).
 */
object CuePlayer {
    /** Silence between two cues that would otherwise touch. */
    const val GAP_MS = 250L
    private const val RATE = 48_000

    private val handler: Handler by lazy { Handler(HandlerThread("cues").apply { start() }.looper) }
    /** Cue thread only: the samples of each cue, made once. */
    private val clips = HashMap<Cue, ShortArray>()
    /** Uptime when the last cue planned ends (cue thread only). */
    private var busyUntil = 0L

    fun play(cue: Cue) {
        try {
            handler.post {
                val now = SystemClock.uptimeMillis()
                val t0 = startAt(now, busyUntil)
                busyUntil = t0 + cue.lengthMs
                //logcat only (not the session log): when each cue starts, for checking cue timing over USB
                Log.i(TAG, "[CUE] ${cue.name} ${cue.lengthMs} ms" + if (t0 > now) ", after the cue before it (+${t0 - now} ms)" else "")
                if (t0 <= now) sound(cue) else handler.postAtTime({ sound(cue) }, t0)
            }
        } catch (_: Exception) {}
    }

    /** When a cue asked at [now] starts: at once, or [GAP_MS] after the cue that plays until [busyUntil]. */
    fun startAt(now: Long, busyUntil: Long): Long = if (now >= busyUntil + GAP_MS) now else busyUntil + GAP_MS

    private fun sound(cue: Cue) {
        var track: AudioTrack? = null
        try {
            val pcm = clips.getOrPut(cue) { CueSound.render(cue, RATE) }
            val t = AudioTrack(
                AudioAttributes.Builder().setLegacyStreamType(AudioManager.STREAM_NOTIFICATION).build(),
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                pcm.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
            track = t
            t.write(pcm, 0, pcm.size)
            t.play()
            //let go once it has played, with room for a late start
            handler.postDelayed({ try { t.release() } catch (_: Exception) {} }, cue.lengthMs + 1500L)
        } catch (_: Exception) {
            //no audio now (another app holds it, the track could not be made): nothing to play, try again next time
            try { track?.release() } catch (_: Exception) {}
        }
    }
}
