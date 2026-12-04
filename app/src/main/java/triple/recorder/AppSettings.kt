package triple.recorder

import android.content.Context
import java.util.Locale

/** Settings that are not about one device type. Kept between uses (SharedPreferences "app_settings"). */
class AppSettings {
    var yostOn = true                    //take part in Record
    var ringOn = true
    var phoneOn = true
    var watchOn = true                   //the Galaxy Watch (needs the watch app open on the watch)
    var durationS = 0.0                  //0 = until Stop. Otherwise the recording stops by itself this long after every device records
    var folder = "Quadruple_Recorder"           //inside Documents
    var testName = ""                    //added to the session folder name ("bridge1_walk")
    var runNumber = 1                    //next run number, added as _run03 when testName is set
    var autoRun = true                   //count runNumber up after each recording
    var alerts = true                    //beep + vibrate when a device needs the user
    var keepScreenOn = true              //while the main screen is open
    var chartSeconds = 5.0               //width of the live charts
    /** "dark" (the default), "light" or "system" (follow the phone). */
    var theme = "dark"
    /** Show the app over the lock screen while a recording runs (the recording itself never needs the screen). */
    var showOnLock = true
    /** Lock the touch screen while recording (hold the lock to undo): no Stop or chip tap by mistake in a pocket. */
    var touchLock = false
    /** Seconds counted down (with beeps) between pressing Record and the start. 0 = start at once. */
    var countdownS = 0
    /** A beep when every device records, and two at the end (an audible start mark for the field notes). */
    var cues = true
    /** Free text written into session.txt (for example site, set-up and weather). Kept until changed. */
    var note = ""
    /** Write the synchronized files (every device on one grid starting at 0) after each recording (as set at Record). */
    var syncOn = true
    /** Rate of the synchronized grid (Hz): sample k is at t = k / syncHz (as set at Record). */
    var syncHz = 100.0

    fun sessionName(stamp: String): String {
        val t = cleanName(testName)
        return if (t.isEmpty()) stamp else stamp + "_" + t + String.format(Locale.US, "_run%02d", runNumber)
    }

    fun summary(): String {
        val dur = if (durationS > 0) "${fmt(durationS)} s" else "until Stop"
        val parts = listOfNotNull(if (yostOn) "Yost" else null, if (ringOn) "ring" else null, if (phoneOn) "phone" else null, if (watchOn) "watch" else null)
        return "${parts.joinToString(" + ").ifEmpty { "nothing" }} · $dur · Documents/$folder"
    }

    companion object {
        private const val PREFS = "app_settings"

        fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.US, "%s", v)

        fun cleanName(s: String): String = s.trim().replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').take(40)

        fun cleanFolder(s: String): String {
            val t = s.trim().trim('/').replace(Regex("[^A-Za-z0-9 _./-]"), "_").replace("..", "_")
            return t.ifEmpty { "Quadruple_Recorder" }
        }

        fun load(ctx: Context): AppSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = AppSettings()
            s.yostOn = p.getBoolean("yost_on", s.yostOn)
            s.ringOn = p.getBoolean("ring_on", s.ringOn)
            s.phoneOn = p.getBoolean("phone_on", s.phoneOn)
            s.watchOn = p.getBoolean("watch_on", s.watchOn)
            s.durationS = p.getString("duration", null)?.toDoubleOrNull() ?: s.durationS
            s.folder = p.getString("folder", s.folder) ?: s.folder
            s.testName = p.getString("test_name", s.testName) ?: s.testName
            s.runNumber = p.getInt("run", s.runNumber)
            s.autoRun = p.getBoolean("auto_run", s.autoRun)
            s.alerts = p.getBoolean("alerts", s.alerts)
            s.keepScreenOn = p.getBoolean("screen_on", s.keepScreenOn)
            s.chartSeconds = p.getString("chart_s", null)?.toDoubleOrNull() ?: s.chartSeconds
            s.theme = p.getString("theme", s.theme) ?: s.theme
            s.showOnLock = p.getBoolean("show_on_lock", s.showOnLock)
            s.touchLock = p.getBoolean("touch_lock", s.touchLock)
            s.countdownS = p.getInt("countdown", s.countdownS)
            s.cues = p.getBoolean("cues", s.cues)
            s.note = p.getString("note", s.note) ?: s.note
            s.syncOn = p.getBoolean("sync_on", s.syncOn)
            s.syncHz = p.getString("sync_hz", null)?.toDoubleOrNull() ?: s.syncHz
            return s
        }

        fun save(ctx: Context, s: AppSettings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("yost_on", s.yostOn)
                .putBoolean("ring_on", s.ringOn)
                .putBoolean("phone_on", s.phoneOn)
                .putBoolean("watch_on", s.watchOn)
                .putString("duration", s.durationS.toString())
                .putString("folder", s.folder)
                .putString("test_name", s.testName)
                .putInt("run", s.runNumber)
                .putBoolean("auto_run", s.autoRun)
                .putBoolean("alerts", s.alerts)
                .putBoolean("screen_on", s.keepScreenOn)
                .putString("chart_s", s.chartSeconds.toString())
                .putString("theme", s.theme)
                .putBoolean("show_on_lock", s.showOnLock)
                .putBoolean("touch_lock", s.touchLock)
                .putInt("countdown", s.countdownS)
                .putBoolean("cues", s.cues)
                .putString("note", s.note)
                .putBoolean("sync_on", s.syncOn)
                .putString("sync_hz", s.syncHz.toString())
                .apply()
        }
    }
}
