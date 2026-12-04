package triple.recorder.yost

import android.content.Context
import java.util.Locale

/**
 * One sensor setting the app can write before a recording. Values go to the sensor as the ASCII
 * settings command writes them ("!key=value\n", with several numbers comma-separated). An empty value
 * means "keep the sensor's own value": the app never changes what the user did not choose.
 *
 * Keys with "%d" exist once per component of that kind (for example accel 7, accel 9 and gyro 5): the
 * Settings screen shows one row per id the sensors reported, with the key expanded ("range_accel7").
 */
class YostOption(
    val key: String,
    val group: String,
    val label: String,
    val help: String,
    /** value -> label, or null when the value is typed by the user. */
    val choices: List<Pair<String, String>>? = null,
    /** "accel" | "gyro" | "mag" for "%d" keys and for the primary_* choosers. */
    val component: String? = null,
    /** For "%d" keys: the read-only setting listing the valid values for that id (e.g. valid_ranges_accel%d). */
    val validKey: String? = null,
    /** Typed values: "int", "float", "text". */
    val type: String = "text",
) {
    fun expand(id: String) = key.replace("%d", id)
}

object YostOptions {
    private val ON_OFF = listOf("1" to "on", "0" to "off")

    val ALL: List<YostOption> = listOf(
        //----- accelerometer
        YostOption("primary_accel", "Accelerometer", "Primary accelerometer",
            "Selects the accelerometer that the primary (corrected/normalized) accel channels read.", component = "accel"),
        YostOption("range_accel%d", "Accelerometer", "Range (g)", "Sets the measuring range of this accelerometer.",
            component = "accel", validKey = "valid_ranges_accel%d"),
        YostOption("odr_accel%d", "Accelerometer", "Sample rate of the chip (Hz)",
            "Sets the output data rate of this accelerometer. The closest rate the chip supports is used.", component = "accel", type = "int"),
        YostOption("oversample_accel%d", "Accelerometer", "Oversample",
            "Readings update only after this many samples, as their average.", component = "accel", type = "int"),
        YostOption("running_avg_accel%d", "Accelerometer", "Smoothing (0-1)",
            "Sets the running-average factor (0 = none).", component = "accel", type = "float"),
        //----- gyroscope
        YostOption("primary_gyro", "Gyroscope", "Primary gyroscope", "Selects the gyroscope that the primary gyro channels read.", component = "gyro"),
        YostOption("range_gyro%d", "Gyroscope", "Range (deg/s)", "Sets the measuring range of this gyroscope.",
            component = "gyro", validKey = "valid_ranges_gyro%d"),
        YostOption("odr_gyro%d", "Gyroscope", "Sample rate of the chip (Hz)", "Sets the output data rate of this gyroscope.", component = "gyro", type = "int"),
        YostOption("oversample_gyro%d", "Gyroscope", "Oversample", "Readings update only after this many samples, as their average.", component = "gyro", type = "int"),
        YostOption("running_avg_gyro%d", "Gyroscope", "Smoothing (0-1)", "Sets the running-average factor (0 = none).", component = "gyro", type = "float"),
        //----- magnetometer
        YostOption("primary_mag", "Magnetometer", "Primary magnetometer", "Selects the magnetometer that the primary mag channels read.", component = "mag"),
        YostOption("range_mag%d", "Magnetometer", "Range (gauss)", "Sets the measuring range of this magnetometer.",
            component = "mag", validKey = "valid_ranges_mag%d"),
        YostOption("odr_mag%d", "Magnetometer", "Sample rate of the chip (Hz)", "Sets the output data rate of this magnetometer.", component = "mag", type = "int"),
        YostOption("oversample_mag%d", "Magnetometer", "Oversample", "Readings update only after this many samples, as their average.", component = "mag", type = "int"),
        YostOption("running_avg_mag%d", "Magnetometer", "Smoothing (0-1)", "Sets the running-average factor (0 = none).", component = "mag", type = "float"),
        YostOption("mag_bias_mode", "Magnetometer", "Bias calibration",
            "Sets how the magnetometer bias is determined.", listOf("0" to "manual", "1" to "auto once", "2" to "auto continuous")),
        //----- orientation filter
        YostOption("filter_mode", "Orientation", "Filter",
            "Sets how the orientation is computed.", listOf("0" to "IMU", "1" to "QGrad3", "2" to "Kalman (EKF)")),
        YostOption("running_avg_orient", "Orientation", "Orientation smoothing (0-1)", "Sets the running-average factor (0 = none).", type = "float"),
        YostOption("accel_enabled", "Orientation", "Use accelerometer", "Includes the accelerometer in the orientation filter (its data are still recorded).", ON_OFF),
        YostOption("gyro_enabled", "Orientation", "Use gyroscope", "Includes the gyroscope in the orientation filter.", ON_OFF),
        YostOption("mag_enabled", "Orientation", "Use magnetometer", "Includes the magnetometer in the orientation filter. It should be off on steel decks.", ON_OFF),
        YostOption("axis_order", "Orientation", "Axis order",
            "Sets how the data axes map to the sensor, for example XYZ, ZYX or Y-XZ.",
            listOf("XYZ" to "XYZ", "XZY" to "XZY", "YXZ" to "YXZ", "YZX" to "YZX", "ZXY" to "ZXY", "ZYX" to "ZYX")),
        YostOption("euler_order", "Orientation", "Euler order", "Sets the decomposition order for the Euler-angle channels.",
            listOf("YXZ" to "YXZ", "XYZ" to "XYZ", "XZY" to "XZY", "YZX" to "YZX", "ZXY" to "ZXY", "ZYX" to "ZYX")),
        //----- power and light
        YostOption("pm_mode", "Power and LED", "Power mode",
            "Sets the central processing unit (CPU) speed and the maximum sample rate.", listOf("0" to "low power (500 Hz)", "1" to "normal (1000 Hz)",
                "2" to "high performance (1500 Hz)", "3" to "turbo (2000 Hz)")),
        YostOption("led_mode", "Power and LED", "LED", "In dynamic mode, the light-emitting diode (LED) shows the sensor's state. In static mode, it shows one colour.",
            listOf("0" to "dynamic", "1" to "static")),
        YostOption("led_rgb", "Power and LED", "LED colour (r,g,b 0-1)", "Sets the colour used when the LED is static, for example 0,0.3,1.", type = "text"),
    )

    /** Settings the app reads at Check to show what the sensors have now. */
    fun readableKeys(validIds: Map<String, String>): List<String> = ALL.flatMap { o ->
        if ("%d" in o.key) ids(validIds, o.component).flatMap { id -> listOfNotNull(o.expand(id), o.validKey?.replace("%d", id)) }
        else if (o.key == "pm_mode") emptyList()      //write-only on the sensor
        else listOf(o.key)
    }

    fun ids(validIds: Map<String, String>, component: String?): List<String> =
        component?.let { validIds[it] }?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
}

/**
 * Yost recording settings, kept between uses (SharedPreferences "yost_settings"): the desktop
 * suite's Log Config (rate, channels) plus the sensor settings written before a recording.
 */
class YostSettings {
    var hz = 100.0
    /**
     * Sensors held connected between recordings (13 are held on the Galaxy A26: Connect checks and
     * sets them up in ~20 s, and Record starts them in ~2.5 s. Their links are closed while recording,
     * except the chart's.) More sensors than this are started in batches at Record, and so are all of
     * them while a Galaxy Watch takes part (only the chart's sensor is held then, see YostEngine).
     */
    var maxLinks = 16
    var general: List<Slot> = Recorder.DEFAULT_SLOTS.drop(1)
    val perSensor = linkedMapOf<String, List<Slot>>()        //sensor name -> its own channel list
    /** Component ids the sensors reported ("accel" -> "7,9"). */
    val validIds = linkedMapOf<String, String>()
    /** Values read from the sensors at Check (current settings and valid_ranges_*), for the Settings screen. */
    val known = linkedMapOf<String, String>()
    /** Settings to write before recording: key (expanded, e.g. range_accel7) -> value. Missing/empty = keep. */
    val options = linkedMapOf<String, String>()
    /** Anything else, typed as the sensor takes it: "key=value;key=value". */
    var extra = ""
    /** Tare (zero the orientation) with the current orientation at Record. */
    var tareAtStart = false
    /** Put the sensor's own settings back after the recording (they are never committed to flash either way). */
    var restoreAfter = true
    /** Keep reading the shown sensor for the live chart while it records (onboard data is not affected). */
    var liveDuringRecording = true
    /** Channel read for the live chart: 39 corrected accel, 38 corrected gyro, 7 untared Euler angles. */
    var liveChannel = 39
    /** Live chart reads per second (one Bluetooth round trip each). */
    var livePollHz = 5.0
    /**
     * Held idle links at Android's low-power interval (true) or the balanced one (false). An
     * experiment, off by default: measured on the Galaxy A26 it did not keep the ring lossless and
     * made a clock round trip ~240 ms.
     */
    var idleLowPower = false

    fun slotsFor(name: String): List<Slot> = perSensor[name] ?: general

    /** Every sensor setting to write, in order: chosen options, then the typed extras. */
    fun writes(): List<Pair<String, String>> {
        val out = options.filter { it.value.isNotBlank() }.map { it.key to it.value.trim() }.toMutableList()
        for (kv in extra.split(';')) {
            val eq = kv.indexOf('=')
            if (eq > 0) out.add(kv.substring(0, eq).trim() to kv.substring(eq + 1).trim())
        }
        return out
    }

    /**
     * The settings the app really writes, and the keys it refuses to write for the user: the reply
     * header, the clock and the log_* set-up belong to the app, commit/default would change the
     * sensor for good, and streaming would flood the link.
     */
    fun checkedWrites(): Pair<List<Pair<String, String>>, List<String>> {
        val ok = ArrayList<Pair<String, String>>()
        val blocked = ArrayList<String>()
        for ((k, v) in writes()) if (isBlocked(k)) blocked.add(k) else ok.add(k to v)
        return ok to blocked
    }

    /** Everything one sensor's set-up depends on: when it changes, the sensor is set up again before it records. */
    fun fingerprint(name: String): String =
        fmt(hz) + "|" + Slot.listText(Recorder.ordered(slotsFor(name))) + "|" +
        checkedWrites().first.joinToString(";") { "${it.first}=${it.second}" }

    fun summary(): String {
        val chans = general.joinToString(", ") { Channels.name(it).lowercase(Locale.US) }
        val own = if (perSensor.isEmpty()) "" else " · ${perSensor.size} with own channels"
        val w = writes()
        return "${fmt(hz)} Hz · timestamp, $chans$own" + (if (w.isNotEmpty()) " · ${w.size} sensor setting(s)" else "") +
               (if (tareAtStart) " · tare at Record" else "")
    }

    companion object {
        private const val PREFS = "yost_settings"
        val RATES = listOf(50.0, 100.0, 200.0, 250.0, 500.0, 1000.0)

        fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else v.toString()

        private val BLOCKED_EXACT = setOf("timestamp", "commit", "default", "pts_default", "reboot", "restart", "bootloader")
        private val BLOCKED_PREFIX = listOf("header", "log_", "stream_", "debug_")

        /** True for a key the app never writes for the user (see checkedWrites). */
        fun isBlocked(key: String): Boolean {
            val k = key.trim().lowercase(Locale.US)
            return k.isEmpty() || k in BLOCKED_EXACT || BLOCKED_PREFIX.any { k.startsWith(it) }
        }

        private fun mapText(m: Map<String, String>) = m.entries.joinToString("\u001F") { "${it.key}\u001E${it.value}" }
        private fun readMap(s: String?, into: MutableMap<String, String>) {
            s?.split('\u001F')?.filter { '\u001E' in it }?.forEach {
                val (k, v) = it.split('\u001E', limit = 2); into[k] = v
            }
        }

        fun load(ctx: Context): YostSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = YostSettings()
            s.hz = p.getString("hz", null)?.toDoubleOrNull() ?: s.hz
            s.maxLinks = p.getInt("links", s.maxLinks)
            p.getString("general", null)?.let { Slot.parseList(it) }?.takeIf { it.isNotEmpty() }?.let { s.general = it }
            p.getString("per_sensor", "")!!.split(';').filter { '=' in it }.forEach {
                val (name, list) = it.split('=', limit = 2)
                val slots = Slot.parseList(list)
                if (slots.isNotEmpty()) s.perSensor[name] = slots
            }
            readMap(p.getString("valid_ids", null), s.validIds)
            readMap(p.getString("known", null), s.known)
            readMap(p.getString("options", null), s.options)
            s.extra = p.getString("extra", s.extra) ?: s.extra
            s.tareAtStart = p.getBoolean("tare", s.tareAtStart)
            s.restoreAfter = p.getBoolean("restore", s.restoreAfter)
            s.liveDuringRecording = p.getBoolean("live_rec", s.liveDuringRecording)
            s.liveChannel = p.getInt("live_channel", s.liveChannel)
            s.livePollHz = p.getString("live_hz", null)?.toDoubleOrNull() ?: s.livePollHz
            s.idleLowPower = p.getBoolean("idle_low", s.idleLowPower)
            if (p.getInt("version", 1) < VERSION) upgrade(s)
            return s
        }

        /** Settings saved before version 2 hold the old defaults (any save wrote them all). */
        private const val VERSION = 2

        internal fun upgrade(s: YostSettings) {
            //2026-11-27: 13 sensors are held (5 links was the old default), the chart reads 5 times a
            //second (10 was the default), and the low-power idle experiment is off again
            if (s.maxLinks == 5) s.maxLinks = 16
            if (s.livePollHz == 10.0) s.livePollHz = 5.0
            s.idleLowPower = false
        }

        fun save(ctx: Context, s: YostSettings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("hz", s.hz.toString())
                .putInt("links", s.maxLinks)
                .putString("general", Slot.listText(s.general))
                .putString("per_sensor", s.perSensor.entries.joinToString(";") { "${it.key}=${Slot.listText(it.value)}" })
                .putString("valid_ids", mapText(s.validIds))
                .putString("known", mapText(s.known))
                .putString("options", mapText(s.options))
                .putString("extra", s.extra)
                .putBoolean("tare", s.tareAtStart)
                .putBoolean("restore", s.restoreAfter)
                .putBoolean("live_rec", s.liveDuringRecording)
                .putInt("live_channel", s.liveChannel)
                .putString("live_hz", s.livePollHz.toString())
                .putBoolean("idle_low", s.idleLowPower)
                .putInt("version", VERSION)
                .apply()
        }
    }
}
