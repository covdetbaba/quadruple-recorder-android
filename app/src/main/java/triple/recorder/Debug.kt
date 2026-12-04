package triple.recorder

import android.content.Context
import android.content.Intent
import android.util.Log
import triple.recorder.phone.PhoneSettings
import triple.recorder.ring.RingSettings
import triple.recorder.watch.WatchSettings
import triple.recorder.yost.YostSettings

/**
 * Debug-build test hooks (MainActivity calls [handle] only when BuildConfig.DEBUG):
 *
 *   adb shell am start -n triple.recorder/.MainActivity --es cmd scan [--es seconds 8]
 *   ... --es cmd connect | disconnect | stop | status
 *   ... --es cmd record [--es duration 30]          (duration for this run only)
 *   ... --es cmd mark [--es label tap]
 *   ... --es cmd recover                            (copy out a session left in the app's storage now)
 *   ... --es cmd choose --es id AA:BB:.. --es on 0|1
 *   ... --es cmd set --es values "app.duration=0;yost.hz=100;phone.rate=500;ring.rate=100"
 *       (the watch: app.watch=0|1, watch.rate, watch.accel, watch.gyro, watch.orientation, watch.acceluncal,
 *       watch.gyrouncal, watch.orient=game|rotation, watch.chart=accel|gyro|orientation)
 *   ... --es cmd cue --es name tick | count_end | go | stop | alert   (play one start/stop cue, or an alert)
 *
 * The commands and the app's own log lines go to the logcat tag TRIPLE. The Bluetooth layers that the commands
 * drive log under their own tags: RING (ring/Ble.kt) and TSS3 (yost/Ble.kt).
 */
object Debug {
    fun handle(ctx: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd") ?: return
        intent.removeExtra("cmd")
        Hub.init(ctx)
        Log.i(TAG, "[DEBUG] cmd=$cmd")
        when (cmd) {
            "scan" -> Hub.scan(ctx, intent.getStringExtra("seconds")?.toIntOrNull() ?: 8)?.let { Hub.warning(it) }
            "connect" -> Hub.connect(ctx)
            "disconnect" -> Hub.disconnect(ctx)
            "record" -> {
                val d = intent.getStringExtra("duration")?.toDoubleOrNull()
                val app = ctx.applicationContext
                kotlin.concurrent.thread(name = "record") {
                    Hub.durationOverrideS = d
                    Hub.record(app)?.let { Hub.warning("Record refused: $it") }
                    Hub.durationOverrideS = null
                }
            }
            "stop" -> Hub.stop(ctx)
            "mark" -> Hub.mark(intent.getStringExtra("label") ?: "mark") ?: Hub.warning("Mark: no recording is running")
            "recover" -> Hub.recoverNow()
            "choose" -> {
                val id = intent.getStringExtra("id") ?: return
                val on = intent.getStringExtra("on") != "0"
                Hub.engines.forEach { it.choose(id, on) }
            }
            "set" -> set(ctx, intent.getStringExtra("values") ?: "")
            "status" -> status()
            "cue" -> when (val n = intent.getStringExtra("name") ?: "go") {
                "alert" -> Hub.alert("Test alert (debug)")
                else -> Cue.values().firstOrNull { it.name.equals(n, ignoreCase = true) }?.let { CuePlayer.play(it) }
                    ?: Hub.warning("Unknown cue $n (tick, count_end, go, stop, alert)")
            }
            else -> Hub.warning("Unknown debug command $cmd")
        }
    }

    private fun set(ctx: Context, values: String) {
        val app = AppSettings.load(ctx)
        val yost = YostSettings.load(ctx)
        val phone = PhoneSettings.load(ctx)
        val ring = RingSettings.load(ctx)
        val watch = WatchSettings.load(ctx)
        for (kv in values.split(';')) {
            val eq = kv.indexOf('='); if (eq <= 0) continue
            val k = kv.substring(0, eq).trim(); val v = kv.substring(eq + 1).trim()
            try { when (k) {
                "app.duration" -> app.durationS = (v.toDoubleOrNull() ?: bad(k, v))
                "app.yost" -> app.yostOn = v == "1"
                "app.ring" -> app.ringOn = v == "1"
                "app.phone" -> app.phoneOn = v == "1"
                "app.watch" -> app.watchOn = v == "1"
                "app.test" -> app.testName = v
                "app.run" -> app.runNumber = (v.toIntOrNull() ?: bad(k, v))
                "app.sync" -> app.syncOn = v == "1"
                "app.synchz" -> app.syncHz = (v.toDoubleOrNull() ?: bad(k, v))
                "app.cues" -> app.cues = v == "1"
                "app.note" -> app.note = v
                "yost.hz" -> yost.hz = (v.toDoubleOrNull() ?: bad(k, v))
                "yost.links" -> yost.maxLinks = (v.toIntOrNull() ?: bad(k, v))
                "yost.live" -> yost.liveDuringRecording = v == "1"
                "yost.lowpower" -> yost.idleLowPower = v == "1"
                "yost.livehz" -> yost.livePollHz = (v.toDoubleOrNull() ?: bad(k, v))
                "yost.extra" -> yost.extra = v
                "phone.rate" -> phone.rateHz = (v.toDoubleOrNull() ?: bad(k, v))
                "phone.accel" -> phone.accel = v == "1"
                "phone.gyro" -> phone.gyro = v == "1"
                "phone.orientation" -> phone.orientation = v == "1"
                "phone.mag" -> phone.magnetometer = v == "1"
                "ring.rate" -> ring.rateHz = (v.toDoubleOrNull() ?: bad(k, v))
                "ring.optical" -> ring.saveOptical = v == "1"
                "ring.packets" -> ring.savePackets = v == "1"
                "ring.pausehr" -> ring.pauseHr = v == "1"
                "watch.rate" -> watch.rateHz = (v.toDoubleOrNull()?.takeIf { it > 0 } ?: bad(k, v))
                "watch.accel" -> watch.accel = v == "1"
                "watch.gyro" -> watch.gyro = v == "1"
                "watch.orientation" -> watch.orientation = v == "1"
                "watch.acceluncal" -> watch.accelUncal = v == "1"
                "watch.gyrouncal" -> watch.gyroUncal = v == "1"
                "watch.orient" -> watch.orientationType = (v.takeIf { it == "game" || it == "rotation" } ?: bad(k, v))
                "watch.chart" -> watch.chart = (v.takeIf { it == "accel" || it == "gyro" || it == "orientation" } ?: bad(k, v))
                else -> { Hub.warning("debug set: unknown key $k"); continue }
            } } catch (e: IllegalArgumentException) { Hub.warning(e.message ?: "debug set: invalid value for $k"); continue }
            Log.i(TAG, "[DEBUG] set $k=$v")
        }
        AppSettings.save(ctx, app); YostSettings.save(ctx, yost); PhoneSettings.save(ctx, phone); RingSettings.save(ctx, ring)
        WatchSettings.save(ctx, watch)
        Hub.changed()
    }

    private fun bad(k: String, v: String): Nothing = throw IllegalArgumentException("debug set: invalid value '$v' for $k")

    private fun status() {
        Log.i(TAG, "[STATUS] phase=${Hub.phase} scanning=${Hub.scanning} notReady=${Hub.notReadyReason()}")
        for (e in Hub.engines) {
            Log.i(TAG, "[STATUS] ${e.kind} active=${e.active} connected=${e.connected} allRecording=${e.allRecording} data=${e.dataSeconds}")
            for (d in e.statuses()) Log.i(TAG, "[STATUS]   ${d.name} ${d.id} ${d.tone} '${d.state}' bat=${d.battery} rssi=${d.rssi} chosen=${d.chosen} ${d.detail}")
            e.live()?.let { l -> Log.i(TAG, "[STATUS]   live '${l.title}' ${"%.1f".format(l.rateHz)} Hz age ${l.ageMs} ms") }
        }
        for (r in Hub.lastReports) Log.i(TAG, "[STATUS] last ${Hub.lastSession} ${r.kind} lossless=${r.lossless} ${r.summary}")
        Log.i(TAG, "[STATUS] last ${Hub.lastSession} saved=${Hub.lastSaveOk} files=${Hub.lastFiles.size} marks=${Hub.lastMarkCount} " +
            "synced=${Hub.lastSync?.let { "${it.rows} rows at ${it.hz} Hz" } ?: "none"} syncNote=${Hub.lastSyncNote ?: "-"}")
    }
}
