package triple.recorder.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import triple.recorder.link.SensorInfo
import triple.recorder.link.Status
import triple.recorder.link.StreamCount
import triple.recorder.link.WatchLink
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** Facts about this watch for [Status] and the screen, and the words for its streams. */
object WatchInfo {
    /** The clock check of the phone app (ClockCheck): a first event this close to elapsedRealtimeNanos needs no offset. */
    const val CLOCK_LIMIT_NS = 1_000_000_000L

    /**
     * Offset to add to every timestamp of a stream, from its first event: 0 when the timestamp is within
     * 1 s of elapsedRealtimeNanos() at delivery (the normal case: same clock, a few ms of latency),
     * otherwise the measured difference (a sensor on another clock, the offset includes the latency).
     * The same rule as the phone's own sensors, so both devices treat their timestamps alike.
     */
    fun clockOffset(eventNs: Long, nowNs: Long): Long {
        val d = nowNs - eventNs
        return if (abs(d) <= CLOCK_LIMIT_NS) 0L else d
    }

    /** Battery in % (-1 when Android does not say) and whether the watch charges. */
    fun battery(ctx: Context): Pair<Int, Boolean> = try {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val c = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        (if (c in 0..100) c else -1) to bm.isCharging
    } catch (_: Exception) {
        -1 to false
    }

    /** Free bytes in the app's storage, 0 when Android does not say. */
    fun freeBytes(ctx: Context): Long = try { ctx.filesDir.usableSpace } catch (_: Exception) { 0L }

    fun sensorInfo(type: Int, s: Sensor?): SensorInfo = if (s == null) SensorInfo.absent(type) else
        SensorInfo(type, true, s.name ?: "", s.vendor ?: "", s.version, s.minDelay, s.maxDelay, s.maximumRange,
            s.resolution, s.fifoReservedEventCount, s.fifoMaxEventCount, s.isWakeUpSensor)

    /** Every type of [WatchLink.TYPES_OF_INTEREST], present or not. */
    fun sensors(sm: SensorManager?): List<SensorInfo> = WatchLink.TYPES_OF_INTEREST.map { t ->
        sensorInfo(t, try { sm?.getDefaultSensor(t) } catch (_: Exception) { null })
    }

    /** A [Status] of this watch with the given state. [watchNs] is taken last, just before it is built. */
    fun status(ctx: Context, state: Int, session: String, message: String, counts: List<StreamCount>,
               sensors: List<SensorInfo>, stored: List<String>): Status {
        val (bat, chg) = battery(ctx)
        val free = freeBytes(ctx)
        return Status(WatchLink.VERSION, BuildConfig.VERSION_NAME, Build.MODEL ?: "", Build.VERSION.RELEASE ?: "",
            bat, chg, state, session, message, SystemClock.elapsedRealtimeNanos(), sensors, counts, stored, free)
    }

    /** The sensor of a stream in words, as messages use it ("uncalibrated gyroscope"). */
    fun what(stream: Int, extra: Boolean): String = when (stream) {
        WatchLink.ACCEL -> if (extra) "uncalibrated accelerometer" else "accelerometer"
        WatchLink.GYRO -> if (extra) "uncalibrated gyroscope" else "gyroscope"
        WatchLink.ORIENTATION -> if (extra) "rotation vector sensor" else "game rotation vector sensor"
        else -> "sensor of stream $stream"
    }

    /** The stream as the screen names it. */
    fun label(stream: Int, extra: Boolean): String = when (stream) {
        WatchLink.ACCEL -> if (extra) "Accelerometer, uncalibrated" else "Accelerometer"
        WatchLink.GYRO -> if (extra) "Gyroscope, uncalibrated" else "Gyroscope"
        WatchLink.ORIENTATION -> if (extra) "Orientation with compass" else "Orientation, no compass"
        else -> "Stream $stream"
    }

    /** A rate in Hz: whole numbers without decimals, others with one. */
    fun hz(x: Double): String =
        if (abs(x - x.roundToLong()) < 0.05) String.format(Locale.US, "%.0f", x) else String.format(Locale.US, "%.1f", x)
}
