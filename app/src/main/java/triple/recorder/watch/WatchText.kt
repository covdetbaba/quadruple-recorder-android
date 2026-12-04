package triple.recorder.watch

import triple.recorder.SessionContext
import triple.recorder.Tone
import triple.recorder.link.FetchResult
import triple.recorder.link.SensorInfo
import triple.recorder.link.Start
import triple.recorder.link.Status
import triple.recorder.link.StreamCount
import triple.recorder.link.WatchLink
import triple.recorder.phone.G
import triple.recorder.phone.IntervalStats
import triple.recorder.phone.PhoneStream
import triple.recorder.phone.PhoneText
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Words and numbers of the watch for the device card, Settings and info.txt. No Android, so it can be tested. */
object WatchText {
    /** Record refused: a watch found before is out of reach now. */
    fun outOfReach(name: String): String =
        "$name is out of reach of the phone: its Bluetooth link is disconnected. Heavy Bluetooth traffic, for example 13 Yost " +
        "sensors downloading after Stop, can interrupt this link for one to two minutes. Wait until its card shows ready, or tap " +
        "Disconnect and then Connect, or tap the watch to leave it out."

    /** The name of the watch app in texts that tell the user to open or install it. */
    const val APP = "Quadruple Recorder"
    const val OPEN_APP = "Open $APP on the watch."
    const val DEFAULT_NAME = "Galaxy Watch"
    /** The Settings action that fetches the recordings the watch kept ([WatchEngine.fetchKept]). Settings names it the same. */
    const val FETCH_KEPT = "Fetch recordings kept on the watch"
    /** How the user gets a recording the watch kept. */
    const val KEPT_HINT = "To retrieve it, open $APP on the watch and use $FETCH_KEPT in Settings."

    /** The watch app answers with this hint when it is closed (its listener service answers, its recorder does not run). */
    fun saysOpenApp(s: Status?): Boolean = s != null && s.message.contains("Open $APP", ignoreCase = true)

    /** "accelerometer", "uncalibrated gyroscope", "game rotation vector sensor". */
    fun what(type: Int): String = when (type) {
        WatchLink.TYPE_ACCELEROMETER -> "accelerometer"
        WatchLink.TYPE_ACCELEROMETER_UNCALIBRATED -> "uncalibrated accelerometer"
        WatchLink.TYPE_GYROSCOPE -> "gyroscope"
        WatchLink.TYPE_GYROSCOPE_UNCALIBRATED -> "uncalibrated gyroscope"
        WatchLink.TYPE_GAME_ROTATION_VECTOR -> "game rotation vector sensor"
        WatchLink.TYPE_ROTATION_VECTOR -> "rotation vector sensor"
        else -> "sensor type $type"
    }

    /** The label of a sensor type in Settings. */
    fun label(type: Int): String = when (type) {
        WatchLink.TYPE_ACCELEROMETER -> "Accelerometer"
        WatchLink.TYPE_ACCELEROMETER_UNCALIBRATED -> "Accelerometer, uncalibrated"
        WatchLink.TYPE_GYROSCOPE -> "Gyroscope"
        WatchLink.TYPE_GYROSCOPE_UNCALIBRATED -> "Gyroscope, uncalibrated"
        WatchLink.TYPE_GAME_ROTATION_VECTOR -> "Orientation, no compass (game rotation vector)"
        WatchLink.TYPE_ROTATION_VECTOR -> "Orientation with compass (rotation vector)"
        else -> "Sensor type $type"
    }

    /** The word of a stream on the device card: accel, gyro, orient. */
    fun short(stream: Int): String = phoneStreamOf(stream)?.short ?: "stream $stream"
    fun key(stream: Int): String = phoneStreamOf(stream)?.key ?: "stream$stream"

    /** One stream the settings ask for, with the rate the watch is asked for. */
    class Choice(val stream: Int, val extra: Boolean, val type: Int, val settingHz: Double, val info: SensorInfo?) {
        /** The sensor's top rate (0 = not known). */
        val topHz: Double get() = info?.topHz ?: 0.0
        /** Rate asked of the watch: the setting, or the sensor's top rate when that is lower. */
        val hz: Double get() = if (topHz > 0) minOf(settingHz, topHz) else settingHz
        /** Sampling period for the watch: round(1e6 / rate), never 0..3 (those mean Android's named delays). */
        val periodUs: Int get() = maxOf(Math.round(1e6 / hz).toInt(), 4)
        /** The watch says it has no sensor of this type (null info: not known yet). */
        val missing: Boolean get() = info != null && !info.present
        val what: String get() = what(type)
    }

    /** The settings' streams, with the sensor of each from the watch's last status (if any). */
    fun choices(s: WatchSettings, status: Status?): List<Choice> {
        val hz = if (s.rateHz.isFinite() && s.rateHz > 0) s.rateHz else 100.0
        return s.streams().map { (stream, extra) ->
            val type = WatchLink.sensorType(stream, extra)
            Choice(stream, extra, type, hz, status?.sensor(type))
        }
    }

    /**
     * A status with no session while this phone records: only the closed app's listener and a watch app that has just
     * started send one. Either way the app that recorded is gone (it crashed, the system ended it, or it was closed),
     * and its statuses never name the session again. Returns what the watch reported in words, or null when [st]
     * means nothing of the kind: it names a session, the watch has not recorded yet ([recording] false), the stop was
     * asked, or a failure is known already.
     */
    fun appGone(st: Status, recording: Boolean, stopRequested: Boolean, failedAlready: Boolean): String? = when {
        st.session.isNotEmpty() || !recording || stopRequested || failedAlready -> null
        saysOpenApp(st) -> "the watch app was closed during the recording"
        else -> "the watch app stopped during the recording and started again"
    }

    /**
     * Why the watch keeps its copy after Stop, for "the watch's copy" in info.txt. [noSuch] = the watch had it still open,
     * [tries] = 0: no fetch was tried ([error] says why), [fetchOk] = the whole file arrived, [converted] = it became CSV files,
     * [fileComplete] = the file read to its end record with the counts that record announces (a watch app that stopped
     * while it recorded leaves a file without one).
     */
    fun keptWhy(noSuch: Boolean, tries: Int, error: String?, fetchOk: Boolean, converted: Boolean, fileComplete: Boolean = true): String = when {
        noSuch -> "it was still open there when the phone requested it"
        tries == 0 -> error ?: "the phone could not fetch it"
        fetchOk && !converted -> "the phone has the whole file but could not place it on the session clock"
        fetchOk && !fileComplete -> "the file it sent is incomplete, as reported under RESULT above"
        fetchOk -> "not every sample of it became a row in the CSV files"
        else -> "the phone did not receive the complete file"
    }

    /** "accel 100 Hz · gyro (uncal) 100 Hz · orient 100 Hz", or why there is nothing. */
    fun idleDetail(cs: List<Choice>): String = cs.joinToString(" · ") { c ->
        short(c.stream) + (if (c.extra && c.stream != WatchLink.ORIENTATION) " (uncal)" else "") + " ${PhoneText.hz(c.hz)} Hz"
    }.ifEmpty { "no watch sensor switched on in Settings" }

    /** "accel 99.9 Hz · gyro waiting", measured from the counts of the last status. */
    fun recordingDetail(streams: List<Int>, status: Status?): String = streams.joinToString(" · ") { st ->
        val c: StreamCount? = status?.count(st)
        if (c == null || c.count < 2) "${short(st)} waiting" else "${short(st)} ${PhoneText.hz(c.rateHz)} Hz"
    }

    /**
     * The card between recordings. [statusAgeMs] = time since the last status (Long.MAX_VALUE: none), [sinceFoundMs] =
     * time since the watch was found with the app or the polling started again (the screen became visible), whichever
     * is later. [busyOther] = the watch is still recording or closing another session.
     */
    fun idleState(chosen: Boolean, hasApp: Boolean, protocolProblem: String?, status: Status?, statusAgeMs: Long,
                  sinceFoundMs: Long, choices: List<Choice>, busyOther: Boolean): Pair<Tone, String> {
        val missing = choices.firstOrNull { it.missing }
        return when {
            !chosen -> Tone.OFF to "left out"
            !hasApp -> Tone.ERROR to "watch app not installed"
            protocolProblem != null && statusAgeMs <= ANSWER_MS -> Tone.ERROR to "update the watch app"
            statusAgeMs > ANSWER_MS && sinceFoundMs <= ANSWER_MS -> Tone.BUSY to "checking"
            statusAgeMs > ANSWER_MS || status == null || saysOpenApp(status) -> Tone.WARN to "open the app on the watch"
            choices.isEmpty() -> Tone.OFF to "no sensor chosen"
            missing != null -> Tone.ERROR to "no ${missing.what}"
            busyOther -> Tone.BUSY to "busy"
            else -> Tone.READY to "ready"
        }
    }

    /** A status this old or older means the watch app does not answer (it is closed, or the watch is out of reach). */
    const val ANSWER_MS = 6_000L

    /** Why Record cannot start, between recordings (null: it can). Same order as [idleState]. */
    fun notReady(hasApp: Boolean, protocolProblem: String?, status: Status?, statusAgeMs: Long, choices: List<Choice>,
                 busyOther: String?): String? {
        val missing = choices.firstOrNull { it.missing }
        return when {
            choices.isEmpty() -> "No watch sensor is switched on in Settings."
            !hasApp -> "$APP is not installed on the watch. Install it there, then open it."
            protocolProblem != null && statusAgeMs <= ANSWER_MS ->
                "The watch app does not match this app ($protocolProblem). Install the same version on the phone and the watch."
            statusAgeMs > ANSWER_MS || status == null || saysOpenApp(status) -> OPEN_APP
            missing != null -> "The watch has no ${missing.what}."
            busyOther != null -> busyOther
            else -> null
        }
    }

    /** "LSM6DSO Accelerometer · STMicro · top 200 Hz · FIFO 450 events · non-wake-up". */
    fun describe(s: SensorInfo): String {
        val top = if (s.minDelayUs > 0) "top ${PhoneText.hz(s.topHz)} Hz" else "on change"
        val fifo = if (s.fifoMax > 0) "FIFO ${s.fifoMax} events" else "no FIFO (no batching)"
        return "${s.name} · ${s.vendor} · $top · $fifo · " + (if (s.wakeUp) "wake-up" else "non-wake-up")
    }

    /** For Settings: the watch, its app and its sensors, from the last status. */
    fun sensorInfo(name: String, s: Status): String = buildString {
        appendLine("$name (model ${s.model.ifEmpty { "not given" }}), Android ${s.android.ifEmpty { "not given" }}, watch app ${s.appVersion.ifEmpty { "not given" }}" +
            (if (s.battery in 0..100) ", battery ${s.battery} %" + (if (s.charging) " (charging)" else "") else ""))
        for (type in WatchLink.TYPES_OF_INTEREST) {
            val info = s.sensor(type)
            appendLine("${label(type)}: " + when {
                info == null -> "not reported"
                !info.present -> "none"
                else -> describe(info)
            })
        }
        if (saysOpenApp(s)) append(OPEN_APP) else append("The watch records into its own file. The phone fetches it after Stop.")
    }

    //------------------------------------------------------------------ info.txt

    /** Everything info.txt says about one recording. */
    class Info(
        val session: SessionContext,
        val watchName: String,
        /** From the file header, or from the last status when the file is missing. */
        val model: String,
        val android: String,
        val appVersion: String,
        /** Phone elapsedRealtimeNanos when the stop was asked (0 = not known). */
        val stopNs: Long,
        val start: Start,
        val settingHz: Double,
        val conversion: WatchConversion?,
        val fetch: FetchResult?,
        /** Why the fetch gave no result (an exception), or null. */
        val fetchError: String?,
        val tries: Int,
        /** Bytes that came over the link (compressed) and how long the last try took. */
        val linkBytes: Long,
        val fetchSeconds: Double,
        val startSync: ClockSync?,
        val endSync: ClockSync?,
        /** The mapping used. [roughClock] = from status messages, no ping answered. */
        val fit: ClockFit,
        val roughClock: Boolean,
        val lossless: Boolean,
        /** What became of the watch's own copy, for example "deleted on the watch (the phone confirmed that it has every sample).". */
        val copyNote: String,
        /** The watch.trw this phone kept (null: deleted or never written). */
        val keptFile: String?,
        val warnings: List<String>,
        /** Recordings still kept on the watch, other than this one. */
        val stored: List<String>,
        /** The machine-readable clock file written next to info.txt ([WatchClockFile.NAME]), or null. */
        val clockFile: String? = null,
        /** System.currentTimeMillis() when the phone fetched the file later with [FETCH_KEPT] (0 = at Stop). */
        val fetchedLaterMs: Long = 0L,
        /** What info.txt said at Stop, kept when a later fetch replaces it (null: none). */
        val earlierInfo: String? = null,
    )

    /** The summary line: the phone's, or why there are no files. */
    fun summary(i: Info): String {
        val c = i.conversion
        val res = c?.results.orEmpty()
        if (c == null || res.isEmpty()) {
            val why = i.fetchError ?: i.fetch?.takeIf { !it.ok }?.text() ?: c?.failure ?: "no file"
            return "no watch data: $why"
        }
        var s = PhoneText.summary(res, c.failure)
        val sm = c.summary
        if (i.fetch?.ok != true || sm == null || !sm.complete || !sm.countsMatch) s += " · FILE INCOMPLETE"
        if (i.roughClock) s += " · clock rough"
        return s
    }

    private fun f(v: Double, dec: Int) = PhoneText.f(v, dec)

    fun info(i: Info): String = buildString {
        val s = i.session
        val t0 = s.t0Nanos
        val c = i.conversion
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        appendLine("Quadruple Recorder: Galaxy Watch")
        appendLine("watch: ${i.watchName}, model ${i.model.ifEmpty { "not given" }}, Android ${i.android.ifEmpty { "not given" }}, watch app ${i.appVersion.ifEmpty { "not given" }}")
        appendLine("session: ${s.name}. Recording started ${fmt.format(Date(s.wallMsAtT0))} (phone clock)." +
            (if (i.stopNs != 0L) " The stop was requested at t = ${PhoneText.t(i.stopNs, t0)} s." else ""))
        appendLine("summary: ${summary(i)}")
        if (i.fetchedLaterMs != 0L) {
            appendLine("fetched later: ${fmt.format(Date(i.fetchedLaterMs))} (phone clock), with $FETCH_KEPT. The file had stayed")
            appendLine("  on the watch after Stop. The synchronized files (synced/) and session.txt of this session were made")
            appendLine("  without these watch files and are not rebuilt.")
        }
        appendLine()

        appendLine("RESULT: " + if (i.lossless) "lossless. The whole watch file arrived, and its length and 32-bit cyclic redundancy check (CRC-32) " +
            "were verified. It holds every sample its end " +
            "record announces, and every sample is a row with no gap in the accelerometer or gyroscope timestamps." else "NOT LOSSLESS (see below).")
        for (w in i.warnings) appendLine("  $w")
        appendLine()

        appendLine("TIME")
        appendLine("  t_s = (phone time of the sample - t0) / 1e9, seconds with 9 decimals.")
        appendLine("  t0 = SystemClock.elapsedRealtimeNanos() of the phone at the start of the recording (the moment Record started")
        appendLine("  the devices, after the countdown when one was set). Every device's raw file counts from it. The synchronized")
        appendLine("  files (synced/) count from their own sample 0 instead.")
        appendLine("  The watch stamps each sample with the sensor driver's timestamp on its own clock, the watch's")
        appendLine("  SystemClock.elapsedRealtimeNanos(). The phone measured the offset between the two clocks with a burst of 20 ping")
        appendLine("  messages after the start and another after the stop. From each burst it kept the attempt with the shortest round trip. As")
        appendLine("  in the Network Time Protocol (NTP), the watch is assumed to have read its clock halfway through that round trip.")
        appendLine("  mapping: watch time = session time + o1 + k (session time - m1), so session time = (watch time - o1 + k m1) / (1 + k),")
        appendLine("  in us, with o1 the offset measured at session time m1 and k the drift.")
        appendLine("  start measurement: " + (i.startSync?.text() ?: "none (no ping was answered)"))
        appendLine("  stop measurement: " + (i.endSync?.text() ?: "none (no ping was answered)"))
        val fit = i.fit
        when {
            i.roughClock -> appendLine("  used: a rough offset from status messages (${fit.start?.text() ?: "none"}). Its one-way delay is not measured, " +
                "so t_s may be late by that delay.")
            fit.start == null -> appendLine("  used: no measurement. The watch times could not be placed on the phone clock.")
            fit.end != null -> {
                val ppm = fit.driftPpm ?: 0.0
                val s = fit.start!!
                val e = fit.end!!
                //the two offsets are each known to half their round trip, so the slope between them is known to this much
                val spanUs = (e.atUs - s.atUs).toDouble()
                val plusMinus = if (spanUs > 0) (s.rttUs + e.rttUs) / 2.0 / spanUs * 1e6 else Double.NaN
                appendLine("  drift k: ${f(ppm, 2)} ppm, known to +-${f(plusMinus, 0)} ppm from these two measurements. " +
                    "A quartz clock drifts by some tens of ppm, so a larger value here reflects measurement error rather than the clock rate. " +
                    "In either case, with a constant drift between the two measurements, the mapping stays within the uncertainty below " +
                    "at every moment of the recording.")
            }
            else -> {
                //with the stop measurement alone, ClockFit holds it as its start and says "no measurement at the stop"
                val stopOnly = i.startSync == null && i.endSync != null
                val why = if (stopOnly) "no measurement at the start" else fit.endIgnored ?: "one measurement only"
                appendLine("  drift: not measured ($why). The offset is taken as constant." +
                    (if (stopOnly) " The stop measurement is used for the whole recording." else ""))
            }
        }
        if (!i.roughClock) fit.uncertaintyUs?.let { u ->
            if (fit.end != null) appendLine("  uncertainty: within +-${f(u / 1000.0, 1)} ms of the phone clock (half the larger round trip).")
            else {
                //one measurement: its half round trip holds only at its own moment, the unmeasured drift adds up from there
                val at = fit.start!!.atUs
                val span = sampleSpanUs(c, t0) ?: (0L to (if (i.stopNs != 0L) (i.stopNs - t0) / 1000 else at))
                val far = WatchClock.farthestUs(fit, span.first, span.second)
                val bound = WatchClock.oneMeasurementBoundUs(fit, span.first, span.second) ?: u
                appendLine("  uncertainty: within +-${f(u / 1000.0, 1)} ms of the phone clock at t = ${f(at / 1e6, 3)} s, the moment of the")
                appendLine("  one measurement (half its round trip). The drift is not measured. At up to ${PhoneText.hz(WatchClock.DRIFT_BOUND_PPM)} ppm it adds up to")
                appendLine("  ${f(far * WatchClock.DRIFT_BOUND_PPM * 1e-6 / 1000.0, 1)} ms over the ${f(far / 1e6, 1)} s to the farthest sample, so t_s is within about " +
                    "+-${f(bound / 1000.0, 1)} ms of the phone clock there.")
            }
        }
        if (c != null && c.streams.isNotEmpty()) {
            appendLine("  clock check of each stream on the watch (its first event):")
            for (fs in c.streams) {
                val k = c.clockChecks[fs.stream]
                val line = when {
                    k == null -> "no clock check record (no event)"
                    k.offsetNs == 0L -> "timestamps on elapsedRealtimeNanos (first event delivered ${f((k.nowNs - k.eventNs) / 1e6, 3)} ms after its timestamp)"
                    else -> "timestamps differed by ${f((k.nowNs - k.eventNs) / 1e9, 3)} s from elapsedRealtimeNanos at the first event. " +
                        "The watch added an offset of ${k.offsetNs} ns (measured, includes the delivery delay) to every timestamp."
                }
                appendLine("    ${key(fs.stream)}: $line")
            }
        }
        appendLine("  Rows are in the order the watch recorded them. Every sample of the watch file is one row, including any sample recorded shortly before t = 0.")
        appendLine()

        appendLine("AXES AND UNITS")
        appendLine("  Android device axes of the watch: x along the face towards 3 o'clock, y towards 12 o'clock, z out of the face.")
        appendLine("  Watch face up, at rest: accelerometer z = +1 g (it measures the reaction to gravity).")
        appendLine("  Gyroscope: rad/s, positive counter-clockwise about each axis (right-hand rule).")
        appendLine()

        appendLine("FILES (this folder, raw/watch/ of the session)")
        val results = c?.results.orEmpty()
        for (res in results) {
            val sp = res.spec
            appendLine("  ${sp.stream.fileName}: ${sp.header}")
            when (sp.stream) {
                PhoneStream.ACCEL -> {
                    appendLine("    acceleration including gravity, in g (Android's m/s^2 divided by 9.80665), 7 decimals.")
                    if (sp.extra) appendLine("    uncalibrated: x_g, y_g, z_g without Android's bias removal. bias_x_g, bias_y_g, bias_z_g = Android's bias estimate (calibrated = x_g - bias_x_g).")
                }
                PhoneStream.GYRO -> {
                    appendLine("    angular rate in rad/s, 7 decimals.")
                    if (sp.extra) appendLine("    uncalibrated: x_rad_s, y_rad_s, z_rad_s without drift removal. drift_x_rad_s, drift_y_rad_s, drift_z_rad_s = Android's drift estimate (calibrated = x - drift_x).")
                }
                PhoneStream.ORIENTATION -> {
                    if (sp.extra) appendLine("    rotation vector (accelerometer + gyroscope + compass): world frame x = east, y = magnetic north, z = up.")
                    else appendLine("    game rotation vector (accelerometer + gyroscope, no compass): world z = up, the heading (yaw) zero is arbitrary, no magnetic jumps.")
                    appendLine("    qw, qx, qy, qz: unit quaternion rotating watch axes into world axes (qw from the sensor, computed as sqrt(1 - qx^2 - qy^2 - qz^2) if missing), 7 decimals.")
                    appendLine("    yaw_deg, pitch_deg, roll_deg: SensorManager.getOrientation of the same rotation, 4 decimals.")
                    appendLine("      yaw (azimuth) = rotation about -z, increases clockwise as seen from above, like a compass heading, -180 to 180.")
                    appendLine("      pitch = rotation about -x, positive when the 12 o'clock edge tips down, -90 to 90.")
                    appendLine("      roll = rotation about y, positive when the 3 o'clock edge tips down, -180 to 180.")
                    if (sp.extra) appendLine("    heading_accuracy_deg: Android's estimated heading accuracy (NaN when it reports none), 3 decimals.")
                }
                PhoneStream.MAG -> {}
            }
        }
        if (i.keptFile != null) appendLine("  ${i.keptFile}: the watch's own recording file as fetched (format TRW1 of the app), kept because the check above did not pass.")
        if (i.clockFile != null) appendLine("  ${i.clockFile}: the mapping of watch time to t_s above, in a machine-readable form (its first lines explain how to read it).")
        appendLine("  info.txt: this file.")
        appendLine()

        appendLine("SENSORS")
        if (c == null || c.streams.isEmpty()) appendLine("  no sensor data reached the phone.")
        else for ((idx, fs) in c.streams.withIndex()) {
            val res = c.results.getOrNull(idx)
            val info = fs.info
            appendLine("  ${key(fs.stream)}: ${what(fs.sensorType)}")
            if (info.present) {
                val accel = fs.stream == WatchLink.ACCEL
                val u = when (fs.stream) { WatchLink.ACCEL -> "m/s^2"; WatchLink.GYRO -> "rad/s"; else -> "(unitless)" }
                appendLine("    ${info.name}, ${info.vendor}, version ${info.version}, Android type ${fs.sensorType}")
                appendLine("    resolution ${info.resolution} $u" + (if (accel) " (${f(info.resolution / G, 8)} g)" else "") +
                    ", max range +-${info.maxRange} $u" + (if (accel) " (+-${f(info.maxRange / G, 2)} g)" else ""))
                appendLine("    top rate " + (if (info.minDelayUs > 0) "${f(info.topHz, 1)} Hz (min delay ${info.minDelayUs} us)" else "not given") +
                    (if (info.maxDelayUs > 0) ", slowest ${f(1e6 / info.maxDelayUs, 2)} Hz" else "") +
                    ", first-in-first-out (FIFO) buffer ${info.fifoReserved} reserved / ${info.fifoMax} max events" + (if (info.fifoMax == 0) " (no batching)" else "") +
                    ", " + (if (info.wakeUp) "wake-up" else "non-wake-up"))
            }
            val asked = if (fs.periodUs > 0) 1e6 / fs.periodUs else 0.0
            appendLine("    asked ${f(asked, 1)} Hz (setting ${PhoneText.hz(i.settingHz)} Hz" +
                (if (info.topHz > 0 && info.topHz < i.settingHz) ", sensor top ${PhoneText.hz(info.topHz)} Hz" else "") +
                "): sampling period ${fs.periodUs} us, max report latency " +
                (if (fs.latencyUs > 0) "${f(fs.latencyUs / 1000.0, 0)} ms (events wait in the sensor FIFO and arrive in batches. Their timestamps remain those of the samples)" else "0 (no batching)"))
            if (res != null) for (l in PhoneText.qualityLines(res, t0)) appendLine("    $l")
            val counted = c.summary?.counts?.get(fs.stream)
            val announced = c.summary?.endCounts?.get(fs.stream)
            appendLine("    samples in the watch file ${counted ?: 0}" + (if (announced != null) ", end record says $announced" else ", no end record"))
            c.accuracy[fs.stream]?.takeIf { it.isNotEmpty() }?.let { appendLine("    accuracy reported by Android: " + it.joinToString(", ")) }
        }
        val asked = i.start.streams.map { it.stream }
        val missing = asked.filter { a -> c?.streams?.none { it.stream == a } != false }
        if (missing.isNotEmpty() && c != null && c.summary != null) appendLine("  asked for but not in the watch file: " + missing.joinToString(", ") { key(it) })
        c?.skipped?.forEach { appendLine("  left out: $it") }
        appendLine("  Gap rule: an interval (rounded to 1 us) longer than ${IntervalStats.GAP_FACTOR} x the median interval of that sensor.")
        appendLine()

        appendLine("TRANSFER")
        appendLine("  The watch wrote every sensor event into its own file. After the stop the phone fetched that file over a")
        appendLine("  Data Layer channel (gzip-compressed) and checked its length and CRC-32 before reading it.")
        appendLine("  result: " + (i.fetch?.text() ?: "no answer (${i.fetchError ?: "not tried"})"))
        if (i.fetch != null && i.fetchError != null) appendLine("  last problem: ${i.fetchError}")
        appendLine("  tries: ${i.tries}" + (if (i.linkBytes > 0) ", ${i.linkBytes} bytes over the link in ${f(i.fetchSeconds, 1)} s (last try)" else ""))
        c?.summary?.let { sm ->
            appendLine("  the watch file: " + when {
                sm.complete && sm.countsMatch -> "complete (end record found, every sample it announces was read)"
                sm.complete -> "end record found, but its sample counts differ from what was read"
                sm.truncated -> "NOT complete: it ends inside a record (the last part is missing)"
                sm.badTag != null -> "NOT complete: reading stopped at an unknown record tag ${sm.badTag}"
                else -> "NOT complete: no end record (the watch app stopped before it closed the file)"
            })
        }
        appendLine("  the watch's copy: ${i.copyNote}")
        if (i.stored.isNotEmpty()) {
            appendLine()
            appendLine("OTHER RECORDINGS ON THE WATCH (not yet fetched by the phone)")
            appendLine("  The watch keeps the 20 newest recordings. $FETCH_KEPT in Settings fetches them.")
            for (n in i.stored) appendLine("  $n")
        }
        i.earlierInfo?.takeIf { it.isNotBlank() }?.let { old ->
            appendLine()
            appendLine(EARLIER)
            for (l in old.trimEnd().lines()) appendLine("  $l".trimEnd())
        }
    }

    /** The heading above what info.txt said at Stop, in the info.txt of a later fetch. */
    const val EARLIER = "WHAT THIS FILE SAID AT STOP (the file then stayed on the watch)"

    /**
     * What an info.txt about to be replaced by a later fetch says about the Stop: the whole text, or, when it is itself
     * the text of a later fetch, the Stop part it kept (so a second fetch does not nest the texts).
     */
    fun earlierPart(old: String): String {
        val lines = old.replace("\r\n", "\n").lines()
        val at = lines.indexOf(EARLIER)
        if (at < 0) return old.trimEnd()
        return lines.drop(at + 1).joinToString("\n") { it.removePrefix("  ") }.trimEnd()
    }

    /** First and last sample of [c] in session time (us), or null when no stream has a sample. */
    fun sampleSpanUs(c: WatchConversion?, t0Nanos: Long): Pair<Long, Long>? {
        val qs = c?.results.orEmpty().map { it.quality }.filter { it.samples > 0 }
        if (qs.isEmpty()) return null
        return Math.floorDiv(qs.minOf { it.firstNs } - t0Nanos, 1000L) to Math.floorDiv(qs.maxOf { it.lastNs } - t0Nanos, 1000L)
    }

    /**
     * What the phone found in a converted watch file, as warnings for info.txt and the log: an incomplete file, streams
     * missing or left out, and per stream an empty sensor, gaps, a low rate or a write error. [asked] = the streams the
     * phone asked for.
     */
    fun conversionWarnings(conv: WatchConversion, asked: List<Int>, t0Nanos: Long): List<String> {
        val warnings = ArrayList<String>()
        val inFile = conv.streams.map { it.stream }
        val missing = asked.filter { it !in inFile }
        conv.failure?.let { warnings.add(it) }
        conv.summary?.let { sm ->
            when {
                !sm.complete && sm.truncated -> warnings.add("the watch file ends inside a record, so its end is missing.")
                !sm.complete && sm.badTag != null -> warnings.add("the watch file has an unknown record (tag ${sm.badTag}), and reading stopped there.")
                !sm.complete -> warnings.add("the watch file has no end record (the watch app stopped before it closed the file).")
                !sm.countsMatch -> warnings.add("the sample counts in the watch file differ from those its end record announces.")
                else -> {}
            }
        }
        if (missing.isNotEmpty() && conv.summary != null) warnings.add("asked for but not in the watch file: " + missing.joinToString(", ") { key(it) } + ".")
        for (sk in conv.skipped) warnings.add("left out of the watch file: $sk.")
        for ((i, res) in conv.results.withIndex()) {
            val fs = conv.streams[i]
            val what = what(fs.sensorType)
            val q = res.quality
            if (q.samples == 0L) { warnings.add("the $what delivered no data."); continue }
            if (q.gaps > 0 && !res.derived) warnings.add("$what: ${q.gaps} gap(s), about ${q.missing} samples missing, longest " +
                "${f(q.longestNs / 1e6, 1)} ms at t = ${PhoneText.t(q.longestAtNs, t0Nanos)} s.")
            val askedHz = if (fs.periodUs > 0) 1e6 / fs.periodUs else 0.0
            if (q.samples > 20 && askedHz > 0 && q.rateHz < 0.9 * askedHz)
                warnings.add("$what ran at ${f(q.rateHz, 1)} Hz, although ${PhoneText.hz(askedHz)} Hz was requested.")
            res.error?.let { warnings.add("$what: $it") }
        }
        return warnings
    }

    /**
     * info.txt next to a watch file fetched later that could not be turned into CSV files: [name] = the recording on the
     * watch, [why] = why there are no CSV files, [folder] = the Documents folder of the session.
     */
    fun keptInfo(name: String, watchName: String, fetchedMs: Long, fetch: FetchResult, why: String, folder: String): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        appendLine("Quadruple Recorder: Galaxy Watch recording fetched later")
        appendLine("recording on the watch: $name")
        appendLine("fetched: ${fmt.format(Date(fetchedMs))} (phone clock) from $watchName, with $FETCH_KEPT.")
        appendLine("transfer: ${fetch.text()}.")
        appendLine()
        appendLine("watch.trw: the watch's own recording file (format TRW1 of the app), exactly as the watch kept it.")
        appendLine("  Android may show it as watch.trw.txt.")
        appendLine("No CSV files: $why")
        appendLine("The session's other files, if it has any, are in Documents/$folder/$name. Its synchronized files")
        appendLine("(synced/) were made without the watch and are not rebuilt.")
        appendLine("The phone tells the watch to delete its copy only after this folder is written and checked.")
    }
}
