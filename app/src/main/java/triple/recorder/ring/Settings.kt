package triple.recorder.ring

import android.content.Context
import java.util.Locale

/** Recording settings, kept between uses (laid out like TSS-3 Recorder's). */
class RingSettings {
    var rateHz = 100.0                  //asked of the ring at Start (patched firmware 1.00.99): 12.5, 25, 50 or 100
    var durationS = 0.0                 //seconds of data, 0 = until Stop
    var folder = "Ring_logs"            //inside Documents
    var saveOptical = false             //optical.csv (raw PPG / SpO2). Off: Quadruple Recorder records the accelerometer only
    var savePackets = false             //packets.csv (every notification as hex), off unless checking the firmware
    var alerts = true                   //beep + vibrate for "lift it" and "touch it to the charger"
    var pauseHr = true                  //pause the ring's own heart-rate log while recording (lossless 100 Hz)
    var watchdogS = 4.0                 //no data this long: send the start command again
    var silentAlertS = 20.0             //unreachable this long: ask for the charger
    var layout = "auto"                 //accelerometer packing: auto | int16 | r02
    var countsPerG = 0.0                //0 = from the packing (8192 int16, 512 r02)

    fun layoutOverride(): Protocol.Layout? = when (layout) {
        "int16" -> Protocol.Layout.INT16
        "r02" -> Protocol.Layout.R02
        else -> null
    }

    fun timing() = Timing(watchdogMs = (watchdogS * 1000).toLong(), silentAlertMs = (silentAlertS * 1000).toLong())

    fun summary(): String {
        val dur = if (durationS > 0) "${fmt(durationS)} s of data" else "until Stop"
        val files = listOfNotNull("accel", if (saveOptical) "optical" else null, if (savePackets) "packets" else null)
        return "${fmt(rateHz)} Hz · $dur · Documents/$folder\n" +
               "Files: ${files.joinToString(", ")} · alerts ${if (alerts) "on" else "off"}" +
               (if (layout != "auto" || countsPerG > 0) " · decoding $layout" + (if (countsPerG > 0) ", ${fmt(countsPerG)} counts/g" else "") else "")
    }

    companion object {
        private const val PREFS = "ring_settings"

        fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.US, "%s", v)

        fun cleanFolder(s: String): String {
            val t = s.trim().trim('/').replace(Regex("[^A-Za-z0-9 _./-]"), "_").replace("..", "_")
            return t.ifEmpty { "Ring_logs" }
        }

        fun load(ctx: Context): RingSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = RingSettings()
            //the first version kept the duration on the main screen
            val old = ctx.getSharedPreferences("ring_recorder", Context.MODE_PRIVATE).getString("auto_stop_s", null)
            s.durationS = (p.getString("duration", null) ?: old)?.toDoubleOrNull() ?: s.durationS
            s.rateHz = p.getString("rate", null)?.toDoubleOrNull()?.takeIf { it in Protocol.RATE_CODES } ?: s.rateHz
            s.folder = p.getString("folder", s.folder) ?: s.folder
            s.saveOptical = p.getBoolean("optical", s.saveOptical)
            s.savePackets = p.getBoolean("packets", s.savePackets)
            s.alerts = p.getBoolean("alerts", s.alerts)
            s.pauseHr = p.getBoolean("pause_hr", s.pauseHr)
            s.watchdogS = p.getString("watchdog", null)?.toDoubleOrNull() ?: s.watchdogS
            s.silentAlertS = p.getString("silent", null)?.toDoubleOrNull() ?: s.silentAlertS
            s.layout = p.getString("layout", s.layout) ?: s.layout
            s.countsPerG = p.getString("counts_per_g", null)?.toDoubleOrNull() ?: s.countsPerG
            return s
        }

        fun save(ctx: Context, s: RingSettings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("rate", s.rateHz.toString())
                .putString("duration", s.durationS.toString())
                .putString("folder", s.folder)
                .putBoolean("optical", s.saveOptical)
                .putBoolean("packets", s.savePackets)
                .putBoolean("alerts", s.alerts)
                .putBoolean("pause_hr", s.pauseHr)
                .putString("watchdog", s.watchdogS.toString())
                .putString("silent", s.silentAlertS.toString())
                .putString("layout", s.layout)
                .putString("counts_per_g", s.countsPerG.toString())
                .apply()
        }
    }
}
