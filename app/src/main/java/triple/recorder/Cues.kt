package triple.recorder

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The start and stop sounds (Settings > Start and stop beeps), made to be told apart by ear alone, with the
 * phone in a trouser pocket:
 *
 * - [TICK]: each countdown second, one short beep.
 * - [COUNT_END]: the end of the countdown (the devices are being started, not yet recording), a quick falling
 *   two-note "dee-doo".
 * - [GO]: every device records, one long high beep.
 * - [STOP]: Stop, two beeps with a gap.
 *
 * Alerts (Settings > Beep and vibrate) keep their own double chirp and two buzzes in [Hub.alert].
 *
 * The notes are DTMF pairs. Up to 1.3.1 every cue was ToneGenerator's PROP_BEEP, a fixed ~35 ms chirp
 * (Android plays the shorter of the asked and the defined length), so only the vibration told them apart.
 */
enum class Cue(val steps: List<CueStep>, val buzz: Buzz) {
    TICK(listOf(CueStep.low(120)), Buzz.TICK),
    COUNT_END(listOf(CueStep.high(100), CueStep.low(200)), Buzz.HEAVY_CLICK),
    GO(listOf(CueStep.high(800)), Buzz.NONE),
    STOP(listOf(CueStep.low(180), CueStep.silence(180), CueStep.low(180)), Buzz.NONE);

    /** From the first sound to the end of the last, in ms. */
    val lengthMs: Int get() = steps.sumOf { it.ms }
}

/**
 * The vibration that goes with a sound. The countdown vibrates even with the beeps off. The go beep and Stop
 * do not vibrate.
 */
enum class Buzz {
    NONE, TICK, HEAVY_CLICK, ALERT;

    fun play(ctx: Context?) {
        val v = try { ctx?.getSystemService(Vibrator::class.java) } catch (_: Exception) { null } ?: return
        try {
            when (this) {
                NONE -> {}
                TICK -> v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                HEAVY_CLICK -> v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
                ALERT -> v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 150, 250), -1))
            }
        } catch (_: Exception) {}
    }
}

/**
 * The alert (Settings > Beep and vibrate): ToneGenerator's double chirp and two long buzzes, when a device needs
 * you. Kept as it was before the start and stop sounds changed.
 */
object AlertCue {
    private var tone: ToneGenerator? = null

    @Synchronized fun play(ctx: Context?) {
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
        } catch (_: Exception) {}
        Buzz.ALERT.play(ctx)
    }
}

/**
 * Whether the phone lets the cues be heard: they play on the notification stream, which silent and vibrate
 * mode, Do Not Disturb and a notification volume of 0 all silence. [problems] is pure, so it is tested on the PC.
 * [problemsNow] reads the phone's AudioManager and NotificationManager, and [volumeText] its AudioManager, so these
 * two are not tested on the PC.
 */
object SoundCheck {
    /** AudioManager.RINGER_MODE_SILENT / _VIBRATE / _NORMAL. */
    const val SILENT = 0
    const val VIBRATE = 1

    /** Why the real cues would not be heard now (empty = they would be). */
    fun problems(ringerMode: Int, doNotDisturb: Boolean, volume: Int, muted: Boolean): List<String> {
        val out = ArrayList<String>()
        when (ringerMode) {
            SILENT -> out.add("The phone is on silent. The real cues will not be heard.")
            VIBRATE -> out.add("The phone is on vibrate. The real cues will not be heard.")
        }
        if (doNotDisturb) out.add("Do Not Disturb is on. The real cues will not be heard.")
        if (ringerMode != SILENT && ringerMode != VIBRATE && (volume <= 0 || muted))
            out.add("Notification volume is 0. The real cues will not be heard. Increase it with the volume keys.")
        return out
    }

    /** The phone's state now (on the phone). */
    fun problemsNow(ctx: Context): List<String> = try {
        val am = ctx.getSystemService(AudioManager::class.java)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val dnd = nm != null && nm.currentInterruptionFilter.let {
            it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }
        problems(am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL, dnd,
            am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 1,
            am?.isStreamMute(AudioManager.STREAM_NOTIFICATION) ?: false)
    } catch (_: Exception) { emptyList() }

    /** "Notification volume 11 of 15". */
    fun volumeText(ctx: Context): String = try {
        val am = ctx.getSystemService(AudioManager::class.java)
        "Notification volume ${am.getStreamVolume(AudioManager.STREAM_NOTIFICATION)} of ${am.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)}"
    } catch (_: Exception) { "" }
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
    /** Marks the planned starts, so [stop] can drop them without the track releases. */
    private val PLANNED = Any()

    private val handler: Handler by lazy { Handler(HandlerThread("cues").apply { start() }.looper) }
    /** Cue thread only: the samples of each cue, made once. */
    private val clips = HashMap<Cue, ShortArray>()
    /** Uptime when the last cue planned ends (cue thread only). */
    private var busyUntil = 0L
    /** The clip playing or last played (cue thread only). */
    private var current: AudioTrack? = null

    fun play(cue: Cue) {
        try {
            handler.post {
                val now = SystemClock.uptimeMillis()
                val t0 = startAt(now, busyUntil)
                busyUntil = t0 + cue.lengthMs
                //logcat only (not the session log): when each cue starts, for checking cue timing over USB
                Log.i(TAG, "[CUE] ${cue.name} ${cue.lengthMs} ms" + if (t0 > now) ", after the cue before it (+${t0 - now} ms)" else "")
                if (t0 <= now) sound(cue) else handler.postAtTime({ sound(cue) }, PLANNED, t0)
            }
        } catch (_: Exception) {}
    }

    /** Silence the cue playing and drop the ones waiting (the sound demo, when another sound is asked). */
    fun stop() {
        try {
            handler.post {
                handler.removeCallbacksAndMessages(PLANNED)
                busyUntil = 0L
                current?.let { t -> try { t.pause(); t.flush() } catch (_: Exception) {} }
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
            current = t
            //let go once it has played, with room for a late start
            handler.postDelayed({
                if (current === t) current = null
                try { t.release() } catch (_: Exception) {}
            }, cue.lengthMs + 1500L)
        } catch (_: Exception) {
            //no audio now (another app holds it, the track could not be made): nothing to play, try again next time
            try { track?.release() } catch (_: Exception) {}
        }
    }
}
