package triple.recorder

import java.io.File

/**
 * What every device type (Yost IMUs, the Colmi ring, the phone's own sensors, the Galaxy Watch) offers the Hub and
 * the screen. The Hub communicates only with [DeviceEngine]. Each engine hides its own protocol.
 *
 * One clock for everything: SystemClock.elapsedRealtimeNanos(). Time zero of a recording is
 * [SessionContext.t0Nanos] (the start of the recording, after the countdown when one is set). Every t_s column
 * in raw/ counts from it. The synchronized files (synced/) count from their own sample 0.
 */
enum class Kind(val label: String, val folder: String) {
    YOST("Yost IMUs", "yost"),
    RING("Ring", "ring"),
    PHONE("Phone", "phone"),
    WATCH("Watch", "watch"),
}

/** How a device is doing, as a colour on the screen. */
enum class Tone { OFF, BUSY, READY, WARN, ERROR, RECORDING }

/** One line on a device card. */
data class DeviceStatus(
    val kind: Kind,
    /** Bluetooth address, or "phone". */
    val id: String,
    /** "YL-TSS-0716", "COLMI Ring 2", "Galaxy A26". */
    val name: String,
    val tone: Tone,
    /** A few words: "ready", "on charger", "recording", "downloading 45 %", "left out". */
    val state: String,
    val battery: Int? = null,
    val charging: Boolean? = null,
    val rssi: Int? = null,
    /** Second line, small: for example firmware, rate and samples so far. */
    val detail: String = "",
    /** False when the user left this device out of the recording (tap on its chip). */
    val chosen: Boolean = true,
)

/** The newest samples for one live chart. */
interface LiveSource {
    /** "YL-TSS-0716 · accel", "Ring · accel", "Phone · gyro". */
    val title: String
    /** "g", "rad/s", "deg". */
    val unit: String
    /** One name per trace, e.g. x, y, z. At most 4. */
    val channels: List<String>
    /** Copy up to [max] newest samples, oldest first, one array per channel. Returns how many were copied. */
    fun snapshot(max: Int, out: Array<FloatArray>): Int
    /** Chart points per second arriving now (0 when unknown): chartSeconds x rateHz points span the chart. */
    val rateHz: Double
    /** The device's own sample rate, for the label (the phone thins its chart points, while the others show every point). */
    val sampleHz: Double get() = rateHz
    /** Milliseconds since the newest sample (Long.MAX_VALUE when none yet). */
    val ageMs: Long
}

interface EngineEvents {
    fun info(text: String)
    fun warning(text: String)
    /** A device's status changed: the screen redraws its card. */
    fun changed()
    /**
     * Needs the user now (for example a ring on its charger or out of reach, or a Yost sensor that stopped recording):
     * a warning, plus a beep and vibration when Beep and vibrate is on. A lost link alone is only a warning. A ring
     * alerts only after it has been out of reach for longer than Charger alert after.
     */
    fun alert(text: String)
}

class SessionContext(
    /** Folder name of the session, e.g. "2026-11-27_16-05-12_bridge1_run03". */
    val name: String,
    /** App-private folder of this session. An engine writes only into folder(kind) (raw/<kind>). */
    val dir: File,
    /** SystemClock.elapsedRealtimeNanos() at the start of the recording: time zero of every t_s column in raw/. */
    val t0Nanos: Long,
    /** System.currentTimeMillis() at the same moment. */
    val wallMsAtT0: Long,
    val events: EngineEvents,
) {
    /** Where an engine writes its files as recorded: raw/<kind>. The synchronized files go to synced/. */
    fun folder(kind: Kind): File = File(dir, "raw/" + kind.folder).also { it.mkdirs() }
}

/** How the synchronizer treats one column of a recorded CSV. */
enum class ColMode {
    /** A continuous signal: band-limited resampling. */
    SIGNAL,
    /** An angle in degrees or radians: unwrapped, resampled, wrapped back. */
    ANGLE_DEG, ANGLE_RAD,
    /** One of four quaternion parts (w, x, y, z in any order, grouped by [ColSpec.group]): sign-continuous, resampled, normalized. */
    QUAT,
    /** A count or state: the nearest sample. */
    NEAREST,
}

/** One column to carry into the synchronized file: its header name, how to resample it, and the name it gets there. */
class ColSpec(val name: String, val mode: ColMode, val outName: String = name, val group: Int = 0, val accel: Boolean = false,
              /** The column's position in the CSV (0 = first). -1 = find it by [name]. */
              val index: Int = -1)

/**
 * One recorded CSV the synchronizer puts on the common grid: [file] (under the session folder), the column with
 * the session time in seconds ([timeColumn]), the columns to carry, and the [label] of the synchronized file.
 */
class SyncSource(val kind: Kind, val label: String, val file: java.io.File, val timeColumn: String, val columns: List<ColSpec>)

/** What an engine reports after a recording. */
class EngineReport(
    val kind: Kind,
    /** Files were written. */
    val ok: Boolean,
    /** true = every device of this kind kept every sample. false = something was lost. null = not known. */
    val lossless: Boolean?,
    /** One line for the screen: "3 sensors · 6003 rows each · no gaps". */
    val summary: String,
    /** Lines for session.txt (for example the settings used, per-device results and clock synchronization). */
    val details: String,
    /** The recorded files the synchronizer puts on the common grid (empty: none). */
    val sources: List<SyncSource> = emptyList(),
)

interface DeviceEngine {
    val kind: Kind
    /** Enabled in Settings and at least one chosen device known: takes part in Record. */
    val active: Boolean
    fun statuses(): List<DeviceStatus>

    /** A Bluetooth scan result (Hub runs one scan for all kinds). True if this engine took it. */
    fun offer(address: String, name: String, rssi: Int): Boolean = false
    /** Called when a scan starts (the ring engine adds bonded rings here, they do not advertise). */
    fun scanStarted() {}
    /** Leave a device out of recordings, or take it back in. */
    fun choose(id: String, chosen: Boolean) {}

    /** Connect or hold the chosen devices. Returns at once, and the work runs on the engine's threads. */
    fun connect() {}
    /** Let every device go (restoring anything the app changed on it). Returns at once. */
    fun disconnect() {}
    /** True while connected or connecting. */
    val connected: Boolean get() = false

    /** Why Record cannot start now, or null. Only asked when [active]. */
    fun notReadyReason(): String?
    /**
     * Begin recording. Returns within ~0.3 s: slow work (Yost batches) goes on the engine's threads.
     * Returns a problem (nothing started) or null.
     */
    fun start(s: SessionContext): String?
    /** Every chosen device of this kind is recording now. */
    val allRecording: Boolean
    /**
     * This engine's Bluetooth start-up is over: from now on it uses only light traffic (at most one
     * link with a few requests a second). Measured on the Galaxy A26: a streaming ring loses samples
     * while other links are busy or many links are held, so the Hub starts the ring stream only once
     * every other taking-part engine is quiet, and stops the ring before the others reconnect at Stop.
     */
    val radioQuiet: Boolean get() = true
    /** Seconds of data so far: the smallest over this kind's recording devices (for auto-stop). */
    val dataSeconds: Double
    /** Ask every device to stop. Returns at once. */
    fun requestStop()
    /** Blocking: stop, download, write the files under s.folder(kind), and report. */
    fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport

    /** What the live chart of this kind shows now (null: nothing to show). */
    fun live(): LiveSource?
    /** Which device's data the chart shows (Yost has several). */
    fun showLive(id: String) {}
    /** The screen is visible (true) or not: engines may run a light preview only while it is. */
    fun setPreview(on: Boolean) {}
}
