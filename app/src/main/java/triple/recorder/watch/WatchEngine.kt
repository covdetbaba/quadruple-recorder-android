package triple.recorder.watch

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.NodeClient
import com.google.android.gms.wearable.Wearable
import triple.recorder.AppSettings
import triple.recorder.DeviceEngine
import triple.recorder.DeviceStatus
import triple.recorder.EngineEvents
import triple.recorder.EngineReport
import triple.recorder.Kind
import triple.recorder.LiveSource
import triple.recorder.SessionContext
import triple.recorder.StartCountdown
import triple.recorder.Tone
import triple.recorder.link.FetchHeader
import triple.recorder.link.FetchResult
import triple.recorder.link.Live
import triple.recorder.link.Ping
import triple.recorder.link.Pong
import triple.recorder.link.Preview
import triple.recorder.link.Start
import triple.recorder.link.Status
import triple.recorder.link.StreamRequest
import triple.recorder.link.WatchLink
import triple.recorder.link.readFetch
import triple.recorder.phone.G
import triple.recorder.phone.PhoneText
import triple.recorder.phone.Rotation
import triple.recorder.phone.Trace
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The Galaxy Watch, through the watch app (Quadruple Recorder on Wear OS) and the Wearable Data Layer of Google Play
 * services.
 *
 * Why it is built this way: the watch records into its own file (lossless whatever the Bluetooth link does), and
 * the phone only starts it, watches its status, and fetches the file after Stop ([WatchLink]). So the link carries
 * light traffic during a recording: a status a second and a few chart messages. The file is turned into the same
 * CSV files as the phone's own sensors ([WatchConverter]), with every watch timestamp mapped to the phone clock
 * from ping bursts after the start and after the stop ([WatchClock]).
 *
 * Threads: Data Layer messages arrive on "watch-link" (decode, store, return). Discovery and the idle polling run on
 * "watch-work", where waiting for a Task is allowed. Start, stop and the clock bursts each get a short thread of
 * their own. finish() runs on the Hub's thread. Nothing here blocks the main thread.
 *
 * Nothing is held between recordings (connected is always false). While the screen is visible the engine asks the
 * watch for its status every 2 s and for chart points of one stream (a light preview on the watch).
 */
class WatchEngine(private val ctx: Context, private val events: EngineEvents) : DeviceEngine {
    override val kind = Kind.WATCH

    companion object {
        /** Discovery again after this long while the screen is visible or a recording runs. */
        private const val DISCOVER_MS = 5_000L
        private const val STATUS_GET_MS = 2_000L
        private const val PREVIEW_MS = 5_000L
        private const val PREVIEW_SECONDS = 10
        private const val CHART_HZ = 25f
        /** Max report latency asked of watch sensors that have a FIFO: the watch wakes less often, no sample is lost. */
        private const val MAX_LATENCY_US = 100_000
        private const val RECORDING_WAIT_NS = 10_000_000_000L
        private const val QUIET_AFTER_NS = 15_000_000_000L
        /** A stream whose count did not grow over this much watch time is silent. */
        private const val SILENT_NS = 2_000_000_000L
        private const val STOP_RESEND_MS = 3_000L
        private const val STOP_WAIT_MS = 20_000L
        private const val FETCH_TRIES = 3
        private const val FETCH_IDLE_MS = 30_000L
        /** Longest wait for one Data Layer call (discovery, a message, a channel). */
        private const val TASK_S = 5L
        private const val CHANNEL_S = 20L
        /** The watch's chart preview listener samples at 50 Hz (PREVIEW_PERIOD_US of the watch app). */
        private const val PREVIEW_HZ = 50.0
        private const val KEPT_BUSY = "The phone is fetching recordings kept on the watch. Try again when the fetch is complete."
    }

    private val linkThread = HandlerThread("watch-link").apply { start() }
    private val workThread = HandlerThread("watch-work").apply { start() }
    private val work = Handler(workThread.looper)
    private val tickTask = Runnable { tick() }

    //------------------------------------------------------------------ Data Layer clients (made on a worker thread)
    private class Clients(val msg: MessageClient, val cap: CapabilityClient, val nodes: NodeClient, val channels: ChannelClient)
    @Volatile private var clients: Clients? = null
    /** Why the Data Layer gave nothing (Play services missing or failing), or null. */
    @Volatile private var apiProblem: String? = null
    private val listener = MessageClient.OnMessageReceivedListener { e -> onMessage(e) }

    private fun clients(): Clients? {
        clients?.let { return it }
        synchronized(this) {
            clients?.let { return it }
            return try {
                val opts = Wearable.WearableOptions.Builder().setLooper(linkThread.looper).build()
                val c = Clients(Wearable.getMessageClient(ctx, opts), Wearable.getCapabilityClient(ctx),
                    Wearable.getNodeClient(ctx), Wearable.getChannelClient(ctx))
                c.msg.addListener(listener)
                clients = c
                c
            } catch (e: Exception) {
                apiProblem = why(e)
                null
            }
        }
    }

    private fun why(e: Throwable): String {
        val c = e.cause ?: e
        return c.message?.takeIf { it.isNotBlank() } ?: c.javaClass.simpleName
    }

    /** Send without waiting (any thread). False when the call could not even be made. */
    private fun send(nodeId: String, path: String, data: ByteArray): Boolean = try {
        clients()?.msg?.sendMessage(nodeId, path, data) != null
    } catch (_: Exception) { false }

    @Volatile private var lastSendError: String? = null

    /** Send and wait until the Data Layer took the message (worker threads only). */
    private fun sendWait(nodeId: String, path: String, data: ByteArray): Boolean {
        val c = clients() ?: run { lastSendError = apiProblem ?: "no Wearable API"; return false }
        return try {
            val t: Task<Int> = c.msg.sendMessage(nodeId, path, data)
            Tasks.await(t, TASK_S, TimeUnit.SECONDS)
            true
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            lastSendError = why(e)
            false
        }
    }

    //------------------------------------------------------------------ the watch as discovery last saw it
    /**
     * One watch: [hasApp] = it declares the watch app's capability. [foundMs] = elapsedRealtime when it was found so.
     * [reachable] = false: a watch with the app that was found before and whose link to the phone is down now. It stays
     * known (and takes part), so Record says why it cannot start instead of leaving a chosen watch out without a word.
     * Measured on the Galaxy A26: the Bluetooth link to the watch drops while the 13 Yost sensors reconnect and download
     * after Stop, and it comes back about half a minute after their links are released.
     */
    private class NodeInfo(val id: String, val name: String, val hasApp: Boolean, val foundMs: Long, val reachable: Boolean = true)

    @Volatile private var node: NodeInfo? = null
    @Volatile private var lastDiscoveryMs = 0L
    @Volatile private var discoverSoon = false
    @Volatile private var oneShot = false

    /** The last status of the chosen watch, and elapsedRealtime when the last status message (readable or not) arrived. */
    @Volatile private var status: Status? = null
    @Volatile private var statusAtMs = 0L
    /** The watch speaks another protocol ("watch protocol 2, phone protocol 1"), or null. */
    @Volatile private var protocolProblem: String? = null

    @Volatile private var chosen = true
    @Volatile private var previewWanted = false
    /**
     * elapsedRealtime when the screen became visible again (the polling restarts then). No status is asked while the
     * screen is off, so an old status then does not mean that the watch app is closed.
     */
    @Volatile private var pollStartMs = 0L
    @Volatile private var rec: Rec? = null

    /** Records of watch recordings the phone may still fetch ([WatchPending]), outside every session folder. */
    private val pendingDir = File(ctx.filesDir, "watch_pending")
    private val pendingLock = Any()
    /** [fetchKept] runs: Record waits, and the card says what it does ([keptPhase]). */
    private val keptBusy = AtomicBoolean(false)
    @Volatile private var keptPhase: String? = null
    /** The session the last finish() was for: a later orphan stop of that name is a stop that never reached the watch. */
    @Volatile private var lastFinished: String? = null

    //idle polling state (worker thread only)
    private var lastStatusGetMs = 0L
    private var lastPreviewMs = 0L
    private var previewStream = -2
    private var previewSent = false
    private var lastOrphanStopMs = 0L

    private fun statusAgeMs(): Long {
        val at = statusAtMs
        return if (at == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - at
    }

    /** Settings read at most once a second (statuses() and live() are asked often). */
    private class Cached(val watch: WatchSettings, val on: Boolean, val atMs: Long)
    @Volatile private var cached: Cached? = null

    private fun settings(fresh: Boolean = false): Cached {
        val now = SystemClock.elapsedRealtime()
        val c = cached
        if (!fresh && c != null && now - c.atMs < 1000) return c
        val n = try { Cached(WatchSettings.load(ctx), AppSettings.load(ctx).watchOn, now) }
                catch (_: Exception) { Cached(WatchSettings(), true, now) }
        cached = n
        return n
    }

    //------------------------------------------------------------------ chart
    private val clock: () -> Long = { SystemClock.elapsedRealtimeNanos() }
    private val accelTrace = Trace("Watch · accel", "g", listOf("x", "y", "z"), nowNs = clock)
    private val gyroTrace = Trace("Watch · gyro", "rad/s", listOf("x", "y", "z"), nowNs = clock)
    private val orientTrace = Trace("Watch · orientation", "deg", listOf("yaw", "pitch", "roll"), nowNs = clock)
    private val liveOffset = LiveOffset()
    //scratch for the chart's Euler angles (link thread only)
    private val chartR = DoubleArray(9)
    private val chartE = DoubleArray(3)

    private fun traceOf(stream: Int): Trace? = when (stream) {
        WatchLink.ACCEL -> accelTrace
        WatchLink.GYRO -> gyroTrace
        WatchLink.ORIENTATION -> orientTrace
        else -> null
    }

    //------------------------------------------------------------------ messages (link thread)
    private val pongs = PongBox()

    private fun onMessage(e: MessageEvent) {
        val rx = SystemClock.elapsedRealtimeNanos()
        try {
            if (e.sourceNodeId != node?.id) return          //only the chosen watch
            when (e.path) {
                WatchLink.PONG -> {
                    val p = Pong.decode(e.data)
                    if (p.version == WatchLink.VERSION) pongs.offer(p, rx)
                }
                WatchLink.STATUS -> onStatus(e.data, rx)
                WatchLink.LIVE -> onLive(e.data, rx)
            }
        } catch (_: Throwable) {}
    }

    private fun onStatus(data: ByteArray, rx: Long) {
        statusAtMs = SystemClock.elapsedRealtime()
        val st = try { Status.decode(data) } catch (e: Exception) {
            val v = try { DataInputStream(ByteArrayInputStream(data)).readInt() } catch (_: Exception) { null }
            protocolProblem = if (v != null && v != WatchLink.VERSION) "watch protocol $v, phone protocol ${WatchLink.VERSION}"
                              else "its status could not be read: ${e.message ?: e.javaClass.simpleName}"
            events.changed()
            return
        }
        protocolProblem = null
        status = st
        val r = rec
        if (r != null && st.session == r.name) onRecStatus(r, st, rx)
        //no session at all: the watch app that recorded this session is gone, the monitor alerts (see appGone)
        else if (r != null) WatchText.appGone(st, r.recordingAtNs != 0L, r.stopRequested, r.failed != null)?.let { r.failed = it }
        events.changed()
    }

    /** A status of the running recording: what start, finish, allRecording and the card need. */
    private fun onRecStatus(r: Rec, st: Status, rx: Long) {
        r.status = st
        r.statusRxNs = rx
        synchronized(r) {
            r.statusCount++
            val d = rx - st.watchNs
            if (d < r.minDelayNs) { r.minDelayNs = d; r.minRxNs = rx; r.minWatchNs = st.watchNs }
        }
        when (st.state) {
            WatchLink.RECORDING -> {
                if (r.recordingAtNs == 0L) {
                    for ((i, s) in r.streams.withIndex()) { r.lastCount[i] = st.count(s)?.count ?: 0L; r.lastGrowWatchNs[i] = st.watchNs }
                    r.recordingAtNs = rx
                    startClockBurst(r)
                } else {
                    var mask = 0
                    for ((i, s) in r.streams.withIndex()) {
                        val n = st.count(s)?.count ?: 0L
                        if (n > r.lastCount[i]) { r.lastCount[i] = n; r.lastGrowWatchNs[i] = st.watchNs }
                        else if (st.watchNs - r.lastGrowWatchNs[i] > SILENT_NS) mask = mask or (1 shl i)
                    }
                    r.silentMask = mask
                }
            }
            WatchLink.FAILED -> if (r.failed == null) r.failed = st.message.ifBlank { "no reason given" }
            //the watch closed this session although the phone did not ask (a stop on the watch itself): the card must
            //not go on saying "recording", and the monitor alerts. requestStop() sets stopRequested before its STOP goes out.
            WatchLink.IDLE, WatchLink.STOPPING ->
                if (!r.stopRequested && r.recordingAtNs != 0L && r.failed == null) r.failed = st.message.ifBlank { "it ended the recording before Stop" }
        }
    }

    private fun onLive(data: ByteArray, rx: Long) {
        val l = Live.decode(data)
        if (l.version != WatchLink.VERSION || l.size == 0) return
        liveOffset.add(rx, l.t[l.size - 1])
        val off = liveOffset.offsetNs() ?: return
        val tr = traceOf(l.stream) ?: return
        val w = l.width
        if (w < 3) return
        val v = l.v
        for (k in 0 until l.size) {
            if (!tr.tick(l.t[k] + off)) continue
            val b = k * w
            when (l.stream) {
                WatchLink.ACCEL -> tr.push((v[b] / G).toFloat(), (v[b + 1] / G).toFloat(), (v[b + 2] / G).toFloat())
                WatchLink.GYRO -> tr.push(v[b], v[b + 1], v[b + 2])
                WatchLink.ORIENTATION -> {
                    val x = v[b].toDouble(); val y = v[b + 1].toDouble(); val z = v[b + 2].toDouble()
                    val q = if (w >= 4 && !v[b + 3].isNaN()) v[b + 3].toDouble() else Rotation.w(x, y, z)
                    Rotation.eulerDeg(x, y, z, q, chartR, chartE)
                    tr.push(chartE[0].toFloat(), chartE[1].toFloat(), chartE[2].toFloat())
                }
            }
        }
    }

    //------------------------------------------------------------------ discovery and idle polling (worker thread)
    /** Run the worker's tick now (any thread). */
    private fun kick() {
        work.removeCallbacks(tickTask)
        work.post(tickTask)
    }

    private fun tick() {
        work.removeCallbacks(tickTask)
        try { tickOnce() } catch (_: Throwable) {}
        //A start countdown may end with the screen off (no preview wanted): the watch's status must still be fresh
        //when Record asks for it, or the start is refused as "open the app". The count holds a wake lock meanwhile.
        if (previewWanted || rec != null || StartCountdown.running || StartCountdown.firing || keptBusy.get())
            work.postDelayed(tickTask, 1000)
    }

    private fun tickOnce() {
        val nowMs = SystemClock.elapsedRealtime()
        val r = rec
        val c = settings()
        val once = oneShot
        oneShot = false
        if (!c.on && r == null && !once) {
            //switched off in Settings: stop a preview that runs, nothing else
            node?.let { n -> if (previewSent) { previewSent = false; send(n.id, WatchLink.PREVIEW, Preview(WatchLink.VERSION, -1, false, 0f, 0).encode()) } }
            return
        }
        if (discoverSoon || once || nowMs - lastDiscoveryMs >= DISCOVER_MS) { discoverSoon = false; discover() }
        val n = node ?: return
        if (!n.hasApp || r != null) return
        if (nowMs - lastStatusGetMs >= STATUS_GET_MS || once) { lastStatusGetMs = nowMs; send(n.id, WatchLink.STATUS_GET, ByteArray(0)) }
        val ws = c.watch
        val previewNow = previewWanted && chosen && c.on
        val stream = ws.chartStream()
        if (previewNow && (nowMs - lastPreviewMs >= PREVIEW_MS || stream != previewStream)) {
            lastPreviewMs = nowMs
            previewStream = stream
            previewSent = send(n.id, WatchLink.PREVIEW, Preview(WatchLink.VERSION, stream, extraOf(ws, stream), CHART_HZ, PREVIEW_SECONDS).encode())
        } else if (!previewNow && previewSent) {
            previewSent = false
            previewStream = -2
            send(n.id, WatchLink.PREVIEW, Preview(WatchLink.VERSION, -1, false, 0f, 0).encode())
        }
        //a recording this app no longer knows (the app was closed while it ran): ask the watch to close it, so Record
        //works again. The watch keeps the file among its stored recordings, and fetchKept() brings it to the phone
        //later (as CSV files in its session, from the pending record written at Record). rec is read again here:
        //a Record pressed during the discovery above sets it before its START goes out, so its own session is never stopped.
        val st = status
        if (rec == null && previewWanted && st != null && statusAgeMs() < WatchText.ANSWER_MS && st.state == WatchLink.RECORDING &&
            st.session.isNotEmpty() && nowMs - lastOrphanStopMs >= 5_000) {
            lastOrphanStopMs = nowMs
            val why = if (st.session == lastFinished) "after its stop did not reach it" else "from an earlier run of the app"
            if (send(n.id, WatchLink.STOP, WatchLink.nameBytes(st.session)))
                events.info("Watch: it was still recording ${st.session} $why. The phone asked it to stop. The file stays on the watch. ${WatchText.KEPT_HINT}")
        }
    }

    private fun extraOf(ws: WatchSettings, stream: Int): Boolean = when (stream) {
        WatchLink.ACCEL -> ws.accelUncal
        WatchLink.GYRO -> ws.gyroUncal
        else -> ws.orientationType == "rotation"
    }

    /** Find the watch: one with the app (nearby first), else any connected one. Worker thread. */
    private fun discover() {
        lastDiscoveryMs = SystemClock.elapsedRealtime()
        val c = clients() ?: run { if (rec == null && node != null) { node = null; events.changed() }; return }
        val withApp: List<Node>
        val connected: List<Node>
        try {
            withApp = Tasks.await(c.cap.getCapability(WatchLink.CAPABILITY, CapabilityClient.FILTER_REACHABLE), TASK_S, TimeUnit.SECONDS).nodes.toList()
            connected = Tasks.await(c.nodes.connectedNodes, TASK_S, TimeUnit.SECONDS)
            apiProblem = null
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            //a slow answer is no reason to forget the watch
            apiProblem = why(e)
            return
        }
        val old = node
        val r = rec
        val now = SystemClock.elapsedRealtime()
        fun nameOf(x: Node) = x.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: WatchText.DEFAULT_NAME
        val keep = old?.let { o -> withApp.firstOrNull { it.id == o.id } }
        val pick = keep ?: withApp.sortedByDescending { it.isNearby }.firstOrNull()
        val next = when {
            r != null -> r.node                 //a recording keeps its watch, reachable or not
            pick != null -> NodeInfo(pick.id, nameOf(pick), true, if (old != null && old.id == pick.id && old.hasApp) old.foundMs else now)
            connected.isNotEmpty() -> connected.sortedByDescending { it.isNearby }.first().let { x ->
                NodeInfo(x.id, nameOf(x), false, if (old != null && old.id == x.id && !old.hasApp) old.foundMs else now) }
            //a watch with the app went out of reach: keep it, so the user hears about it at Record
            old != null && old.hasApp -> if (old.reachable) NodeInfo(old.id, old.name, true, old.foundMs, reachable = false) else old
            else -> null
        }
        if (next?.id != old?.id) {
            status = null
            statusAtMs = 0L
            protocolProblem = null
        }
        val changed = next?.id != old?.id || next?.hasApp != old?.hasApp || next?.name != old?.name || next?.reachable != old?.reachable
        node = next
        if (changed) {
            when {
                next == null -> if (old != null) events.info("Watch: ${old.name} is no longer connected.")
                !next.reachable -> events.warning("Watch: ${next.name} is out of reach of the phone: its Bluetooth link is disconnected.")
                next.hasApp && old != null && old.id == next.id && !old.reachable -> events.info("Watch: ${next.name} is in reach again.")
                next.hasApp -> events.info("Watch: found ${next.name} with ${WatchText.APP}.")
                else -> events.info("Watch: ${next.name} is connected, but ${WatchText.APP} is not installed on it.")
            }
            events.changed()
        }
    }

    //------------------------------------------------------------------ DeviceEngine: state
    override val active: Boolean get() = chosen && node?.hasApp == true

    override fun scanStarted() { discoverSoon = true; kick() }
    override fun connect() { discoverSoon = true; kick() }

    override fun choose(id: String, chosen: Boolean) {
        val n = node ?: return
        if (id != n.id) return
        this.chosen = chosen
        kick()
        events.changed()
    }

    override fun setPreview(on: Boolean) {
        if (on && !previewWanted) pollStartMs = SystemClock.elapsedRealtime()
        previewWanted = on
        if (on) discoverSoon = true
        kick()
    }

    /** The watch is recording or closing a session this engine did not start, in words (or null). */
    private fun busyOther(): String? {
        val st = status ?: return null
        if (statusAgeMs() > WatchText.ANSWER_MS) return null
        return when (st.state) {
            WatchLink.RECORDING -> "The watch is still recording an earlier session (${st.session}). The phone asks it to stop. Try again in a moment."
            WatchLink.STOPPING -> "The watch is still closing its last recording. Try again in a moment."
            else -> null
        }
    }

    override fun notReadyReason(): String? {
        if (rec != null) return "The watch is still saving the last recording."
        if (keptBusy.get()) return KEPT_BUSY
        val n = node ?: return "No watch with ${WatchText.APP} was found."
        if (!n.reachable) return WatchText.outOfReach(n.name)
        val st = status
        val why = WatchText.notReady(n.hasApp, protocolProblem, st, statusAgeMs(), WatchText.choices(settings().watch, st), busyOther())
        //just found, or the screen just became visible: the first answer may still be on its way (the card says "checking")
        if (why == WatchText.OPEN_APP && statusAgeMs() > WatchText.ANSWER_MS &&
            SystemClock.elapsedRealtime() - maxOf(n.foundMs, pollStartMs) <= WatchText.ANSWER_MS)
            return "The watch app has not answered yet. Try again in a moment."
        return why
    }

    override fun statuses(): List<DeviceStatus> {
        val n = node ?: return emptyList()
        val st = status
        val bat = st?.battery?.takeIf { it in 0..100 }
        val chg = st?.charging
        val r = rec
        val tone: Tone
        val state: String
        val detail: String
        if (r != null && r.node.id == n.id) {
            val rs = r.status
            detail = WatchText.recordingDetail(r.streams, rs)
            val now = SystemClock.elapsedRealtimeNanos()
            val silent = r.silentMask
            when {
                r.failed != null || r.sendFailed != null -> { tone = Tone.ERROR; state = "failed" }
                r.phase != null -> { tone = Tone.BUSY; state = r.phase ?: "saving" }
                r.stopRequested -> { tone = Tone.BUSY; state = "saving" }
                r.recordingAtNs == 0L -> { tone = Tone.BUSY; state = "starting" }
                now - r.statusRxNs > WatchText.ANSWER_MS * 1_000_000L -> { tone = Tone.WARN; state = "not answering" }
                silent != 0 -> { tone = Tone.WARN; state = "${WatchText.short(r.streams[Integer.numberOfTrailingZeros(silent)])} silent" }
                else -> { tone = Tone.RECORDING; state = "recording" }
            }
        } else if (keptBusy.get()) {
            detail = "fetching recordings kept on the watch"
            tone = Tone.BUSY
            state = keptPhase ?: "fetching"
        } else if (!n.reachable) {
            detail = "the watch's link to the phone is disconnected"
            tone = if (chosen) Tone.WARN else Tone.OFF
            state = if (chosen) "out of reach" else "left out"
        } else {
            val cs = WatchText.choices(settings().watch, st)
            detail = WatchText.idleDetail(cs)
            val (t, s) = WatchText.idleState(chosen, n.hasApp, protocolProblem, st, statusAgeMs(),
                SystemClock.elapsedRealtime() - maxOf(n.foundMs, pollStartMs), cs, busyOther() != null)
            tone = t
            state = s
        }
        return listOf(DeviceStatus(Kind.WATCH, n.id, n.name, tone, state, bat, chg, null, detail, chosen))
    }

    /**
     * The watch records, or its start is settled as failed: it refused or stopped (failed), the start command did not
     * reach it (sendFailed), or it gave no answer for 10 s (lateAlerted). The monitor has alerted in each case, and the
     * other devices must not wait for the watch: the Hub reads this only while it waits for every device (its GO and
     * the stop by duration count from that moment), as a Yost sensor left out counts as resolved.
     */
    override val allRecording: Boolean
        get() {
            val r = rec ?: return false
            return WatchVerdict.startSettled(r.status, r.streams, r.failed != null, r.sendFailed != null, r.lateAlerted)
        }

    override val radioQuiet: Boolean
        get() {
            val r = rec ?: return true
            //a start that failed before the watch recorded runs no clock burst: the ring need not wait for one
            return r.burstDone || (r.recordingAtNs == 0L && (r.failed != null || r.sendFailed != null)) ||
                SystemClock.elapsedRealtimeNanos() - r.startNs > QUIET_AFTER_NS
        }

    override val dataSeconds: Double
        get() {
            val r = rec ?: return 0.0
            val st = r.status ?: return 0.0
            var m = Double.MAX_VALUE
            for (s in r.streams) {
                val c = st.count(s)
                val sec = if (c == null || c.count < 1) 0.0 else (c.lastNs - c.firstNs) / 1e9
                m = minOf(m, sec)
            }
            return if (m == Double.MAX_VALUE) 0.0 else maxOf(0.0, m)
        }

    //------------------------------------------------------------------ recording
    /** One recording on the phone side. Fields written by the link thread are volatile or guarded by the object. */
    private inner class Rec(val s: SessionContext, val start: Start, val node: NodeInfo, val choices: List<WatchText.Choice>, val settingHz: Double,
                            /** The Documents folder set at Record, for a later fetch ([WatchPending.folder]). */
                            val folder: String) {
        val name: String get() = s.name
        val streams: List<Int> = start.streams.map { it.stream }
        val startNs = SystemClock.elapsedRealtimeNanos()
        /** The last status of this session, and the phone time it arrived. */
        @Volatile var status: Status? = null
        @Volatile var statusRxNs = 0L
        /** Phone time of the first RECORDING status (0 = not yet). */
        @Volatile var recordingAtNs = 0L
        /** What the watch said when it refused or stopped (FAILED), or null. */
        @Volatile var failed: String? = null
        /** Why the start command did not reach the watch, or null. */
        @Volatile var sendFailed: String? = null
        @Volatile var stopRequested = false
        @Volatile var stopNs = 0L
        @Volatile var stopSentMs = 0L
        /** What finish() is doing, for the card ("saving", "fetching 45 %"), or null. */
        @Volatile var phase: String? = null
        @Volatile var finished = false
        @Volatile var startSync: ClockSync? = null
        @Volatile var burstStarted = false
        @Volatile var burstDone = false
        val burstEnded = CountDownLatch(1)
        //silence per requested stream: the link thread writes, the monitor reads the mask
        val lastCount = LongArray(streams.size)
        val lastGrowWatchNs = LongArray(streams.size)
        @Volatile var silentMask = 0
        //rough clock from status messages (guarded by this)
        var statusCount = 0
        var minDelayNs = Long.MAX_VALUE
        var minRxNs = 0L
        var minWatchNs = 0L
        //monitor thread only
        var reportedMask = 0
        val stalls = IntArray(streams.size)
        var lastGetNs = 0L
        var failAlerted = false
        /** No answer 10 s after Record (set by the monitor, read by [allRecording]). */
        @Volatile var lateAlerted = false
        /** The pending record has its final state (written or deleted by finish()): no earlier write may replace it. Guarded by pendingLock. */
        var pendingFinal = false

        fun roughSync(): ClockSync? = synchronized(this) {
            if (statusCount == 0) null else WatchClock.rough(minRxNs, minWatchNs, s.t0Nanos, statusCount)
        }
    }

    override fun start(s: SessionContext): String? {
        if (rec != null) return "The watch is still saving the last recording."
        if (keptBusy.get()) return KEPT_BUSY
        val n = node ?: return "No watch with ${WatchText.APP} was found."
        val ws = settings(fresh = true).watch
        val st = status
        val cs = WatchText.choices(ws, st)
        WatchText.notReady(n.hasApp, protocolProblem, st, statusAgeMs(), cs, busyOther())?.let { return it }
        val chart = ws.chartStream().takeIf { c -> cs.any { it.stream == c } } ?: cs.first().stream
        val start = Start(WatchLink.VERSION, s.name, cs.map { StreamRequest(it.stream, it.extra, it.type, it.periodUs) },
            MAX_LATENCY_US, chart, CHART_HZ)
        //the Documents folder as the Hub fixes it at Record (it reads the same setting just before)
        val folder = try { AppSettings.cleanFolder(AppSettings.load(ctx).folder) } catch (_: Exception) { AppSettings.cleanFolder("") }
        val r = Rec(s, start, n, cs, ws.rateHz, folder)
        rec = r                             //the watch stops its preview by itself when it starts recording
        thread(name = "watch-start") { sendStart(r) }
        startMonitor(r)
        kick()
        events.info("Watch: " + cs.joinToString(", ") { "${it.what} ${PhoneText.hz(it.hz)} Hz" } + ", requested from ${n.name}.")
        events.changed()
        return null
    }

    /** Send START, once more after a failure. First the pending record: the app may not live to finish this recording. */
    private fun sendStart(r: Rec) {
        savePending(r, WatchClockFile.Inputs(null, null, null), 0L, final = false)
        val data = r.start.encode()
        var ok = sendWait(r.node.id, WatchLink.START, data)
        if (!ok && !r.stopRequested) {
            try { Thread.sleep(300) } catch (_: InterruptedException) {}
            ok = sendWait(r.node.id, WatchLink.START, data)
        }
        if (!ok && !r.stopRequested) {
            r.sendFailed = lastSendError ?: "no reason given"
            events.alert("Watch: the start command did not reach the watch (${r.sendFailed}). Stop, check the watch, and record again.")
            events.changed()
        }
    }

    /** The start clock burst, once the watch records (its own thread). */
    private fun startClockBurst(r: Rec) {
        if (r.burstStarted) return
        r.burstStarted = true
        thread(name = "watch-clock") {
            try {
                val tries = runBurst(r) { r.stopRequested }
                r.startSync = WatchClock.best(tries)
                val sync = r.startSync
                //the start measurement places the file on the session clock even if the app stops before Stop
                if (sync != null && !r.stopRequested) savePending(r, WatchClockFile.Inputs(sync, null, null), 0L, final = false)
                if (sync != null) events.info("Watch clock after the start: ${sync.text()}.")
                else if (!r.stopRequested) events.warning("Watch: no ping was answered after the start. Only the stop measurement remains for the clock mapping.")
            } finally {
                r.burstDone = true
                r.burstEnded.countDown()
                events.changed()
            }
        }
    }

    private fun runBurst(r: Rec, cancel: () -> Boolean): List<WatchClock.Try> =
        ClockBurst().run(pongs, r.s.t0Nanos, clock,
            send = { token -> send(r.node.id, WatchLink.PING, Ping(WatchLink.VERSION, token).encode()) }, cancel = cancel)

    /** Twice a second while a recording runs: status requests, alerts, silent streams (never on the link thread). */
    private fun startMonitor(r: Rec) {
        val t = Thread({
            try {
                while (rec === r && !r.finished) {
                    Thread.sleep(500)
                    if (rec !== r || r.finished) break
                    try { check(r) } catch (_: Exception) {}
                }
            } catch (_: InterruptedException) {}
        }, "watch-monitor")
        t.isDaemon = true
        t.start()
    }

    private fun check(r: Rec) {
        if (r.stopRequested) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (now - maxOf(r.statusRxNs, r.startNs) > 2_000_000_000L && now - r.lastGetNs > 2_000_000_000L) {
            r.lastGetNs = now
            send(r.node.id, WatchLink.STATUS_GET, ByteArray(0))
        }
        val failed = r.failed
        if (failed != null && !r.failAlerted) {
            r.failAlerted = true
            events.alert("Watch: " + (if (r.recordingAtNs == 0L) "the watch did not start" else "the watch stopped recording") + " ($failed).")
            events.changed()
        }
        if (r.recordingAtNs == 0L && failed == null && r.sendFailed == null && !r.lateAlerted && now - r.startNs > RECORDING_WAIT_NS) {
            r.lateAlerted = true
            val st = status
            val hint = if (WatchText.saysOpenApp(st) || statusAgeMs() > WatchText.ANSWER_MS) " ${WatchText.OPEN_APP}"
                       else " Keep the watch near the phone."
            events.alert("Watch: not recording 10 s after Record.$hint")
            events.changed()
        }
        val m = r.silentMask
        if (m != r.reportedMask) {
            for ((i, s) in r.streams.withIndex()) {
                val bit = 1 shl i
                val what = r.choices.getOrNull(i)?.what ?: WatchText.key(s)
                if (m and bit != 0 && r.reportedMask and bit == 0) {
                    r.stalls[i]++
                    events.warning("Watch $what: no new samples for 2 s (from the watch's status).")
                } else if (m and bit == 0 && r.reportedMask and bit != 0) events.info("Watch $what: new samples arrive again.")
            }
            r.reportedMask = m
            events.changed()
        }
    }

    override fun requestStop() {
        val r = rec ?: return
        synchronized(r) {
            if (r.stopRequested) return
            r.stopRequested = true
            r.stopNs = SystemClock.elapsedRealtimeNanos()
        }
        thread(name = "watch-stop") {
            r.stopSentMs = SystemClock.elapsedRealtime()
            sendWait(r.node.id, WatchLink.STOP, WatchLink.nameBytes(r.name))
        }
        events.changed()
    }

    /**
     * Wait until the watch says this session is closed (IDLE, or FAILED), sending STOP again every 3 s, at most 20 s.
     * Returns true when closed, false otherwise. [neverStarted] is set when the watch answers with another session
     * after the stop and never reported this one: it did not record at all. A watch app that answers with no session
     * after this one recorded has lost the recording's app (see onStatus): nothing will confirm the stop, and its
     * file is as closed as it will ever be, so the wait ends there too.
     */
    private fun waitStopped(r: Rec, neverStarted: AtomicBoolean): Boolean {
        val begin = SystemClock.elapsedRealtime()
        var lastSend = if (r.stopSentMs != 0L) r.stopSentMs else begin
        var lastGet = 0L
        while (true) {
            val st = r.status
            if (st != null && (st.state == WatchLink.IDLE || st.state == WatchLink.FAILED)) return true
            val now = SystemClock.elapsedRealtime()
            val any = status
            if (st == null && r.recordingAtNs == 0L && any != null && any.session != r.name &&
                any.state != WatchLink.RECORDING && statusAtMs > begin) {
                neverStarted.set(true)
                return false
            }
            if (r.recordingAtNs != 0L && any != null && any.session.isEmpty() && any.state == WatchLink.IDLE && statusAtMs > begin) return true
            if (now - begin > STOP_WAIT_MS) return false
            if (now - lastSend >= STOP_RESEND_MS) { lastSend = now; send(r.node.id, WatchLink.STOP, WatchLink.nameBytes(r.name)) }
            if (now - lastGet >= 1000) { lastGet = now; send(r.node.id, WatchLink.STATUS_GET, ByteArray(0)) }
            try { Thread.sleep(100) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
    }

    /** What fetching gave. */
    private class Fetched(val result: FetchResult?, val error: String?, val tries: Int, val linkBytes: Long, val seconds: Double)

    /** Fetch the watch's recording [name] from [nodeId] into [dest], up to [FETCH_TRIES] tries (worker threads only). */
    private fun fetch(nodeId: String, name: String, dest: File, onPct: (Int) -> Unit): Fetched {
        val c = clients() ?: return Fetched(null, apiProblem ?: "the Wearable Data Layer is not available", 0, 0, 0.0)
        var result: FetchResult? = null
        var error: String? = null
        var tries = 0
        var bytes = 0L
        var secs = 0.0
        while (tries < FETCH_TRIES) {
            tries++
            val began = SystemClock.elapsedRealtime()
            val counter = AtomicLong()
            var got: FetchResult? = null
            try {
                got = fetchOnce(c, nodeId, name, dest, counter, onPct)
                result = got
                error = if (got.ok) null else got.text()
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                error = why(e)
            }
            bytes = counter.get()
            secs = (SystemClock.elapsedRealtime() - began) / 1000.0
            //done: the file arrived whole, or the watch has no such recording (trying again changes nothing)
            if (got != null && (got.ok || got.result == FetchHeader.NO_SUCH)) break
            if (Thread.currentThread().isInterrupted) break
            if (tries < FETCH_TRIES) {
                events.info("Watch: fetching the file failed ($error). The phone tries again.")
                try { Thread.sleep(1000) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
        }
        return Fetched(result, error, tries, bytes, secs)
    }

    /** One attempt: open the channel and read the file. A watchdog closes the channel when no byte has arrived for 30 s. */
    private fun fetchOnce(c: Clients, nodeId: String, name: String, dest: File, counter: AtomicLong, onPct: (Int) -> Unit): FetchResult {
        val channel = Tasks.await(c.channels.openChannel(nodeId, WatchLink.FETCH + name), CHANNEL_S, TimeUnit.SECONDS)
        val done = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val lastMove = AtomicLong(SystemClock.elapsedRealtime())
        val input = AtomicReference<InputStream?>(null)
        val dog = thread(name = "watch-fetch-watchdog", isDaemon = true) {
            try {
                while (!done.get()) {
                    Thread.sleep(1000)
                    if (done.get()) break
                    if (SystemClock.elapsedRealtime() - lastMove.get() > FETCH_IDLE_MS) {
                        timedOut.set(true)
                        try { c.channels.close(channel) } catch (_: Exception) {}
                        try { input.get()?.close() } catch (_: Exception) {}
                        break
                    }
                }
            } catch (_: InterruptedException) {}
        }
        try {
            val raw = Tasks.await(c.channels.getInputStream(channel), CHANNEL_S, TimeUnit.SECONDS)
            input.set(raw)
            lastMove.set(SystemClock.elapsedRealtime())
            val counting = object : FilterInputStream(raw) {
                override fun read(): Int = super.read().also { if (it >= 0) { counter.incrementAndGet(); lastMove.set(SystemClock.elapsedRealtime()) } }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                    if (it > 0) { counter.addAndGet(it.toLong()); lastMove.set(SystemClock.elapsedRealtime()) }
                }
            }
            var lastPct = -1
            return readFetch(counting, dest) { got, len ->
                val pct = if (len > 0) (got * 100 / len).toInt().coerceIn(0, 100) else 0
                if (pct != lastPct) { lastPct = pct; onPct(pct) }
            }
        } catch (e: IOException) {
            if (timedOut.get()) throw IOException("no byte arrived for ${FETCH_IDLE_MS / 1000} s, so the channel was closed")
            throw e
        } finally {
            done.set(true)
            dog.interrupt()
            try { Tasks.await(c.channels.close(channel), TASK_S, TimeUnit.SECONDS) } catch (_: Exception) {}
        }
    }

    /** [fetch] for the running recording, with its progress on the card. */
    private fun fetchRec(r: Rec, dest: File, progress: (String) -> Unit): Fetched {
        r.phase = "fetching 0 %"
        events.changed()
        progress("fetching 0 %")
        val f = fetch(r.node.id, r.name, dest) { pct ->
            r.phase = "fetching $pct %"
            progress("fetching $pct %")
            events.changed()
        }
        r.phase = "saving"
        events.changed()
        return f
    }

    override fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport {
        val r = rec ?: return EngineReport(kind, false, null, "not recording", "The watch was not recording.")
        lastFinished = r.name
        try {
            requestStop()
            val stopNs = if (r.stopNs != 0L) r.stopNs else SystemClock.elapsedRealtimeNanos()
            r.phase = "saving"
            events.changed()
            progress("stopping the watch")
            val neverStarted = AtomicBoolean(false)
            var stopped = waitStopped(r, neverStarted)
            //the start burst ends early once the stop is asked: let it finish before the stop burst uses the pong box
            if (r.burstStarted) try { r.burstEnded.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
            val warnings = ArrayList<String>()
            r.failed?.let { warnings.add("the watch reported: $it") }
            r.sendFailed?.let { warnings.add("the start command did not reach the watch ($it).") }
            //the watch did not record (it never named this session, or it refused the START): no file to measure or fetch
            if (neverStarted.get() || WatchVerdict.refusedStart(r.recordingAtNs, r.status)) {
                if (neverStarted.get()) warnings.add("the watch did not record this session (it answered with another session after the stop).")
                return report(r, s, stopNs, null, Fetched(null, "not fetched because the watch did not record", 0, 0, 0.0),
                    WatchClockFile.Inputs(null, null, null), false, stopped, warnings, progress)
            }
            progress("measuring the watch clock")
            val endSync = WatchClock.best(runBurst(r) { false })
            endSync?.let { events.info("Watch clock after the stop: ${it.text()}.") }
            val rough = if (r.startSync == null && endSync == null) r.roughSync() else null
            val clock = WatchClockFile.Inputs(r.startSync, endSync, rough)
            val fit = clock.fit()
            if (r.startSync == null) warnings.add("no ping was answered after the start.")
            if (endSync == null) warnings.add("no ping was answered after the stop.")
            fit.endIgnored?.takeIf { r.startSync != null && endSync != null }?.let { warnings.add("the stop clock measurement was not used: $it.") }

            val dir = s.folder(Kind.WATCH)
            val dest = File(dir, "watch.trw")
            var fetched: Fetched
            var askedAgain = false
            if (endSync == null && WatchText.saysOpenApp(status) && statusAgeMs() <= WatchText.ANSWER_MS) {
                //only the closed app's listener answers: nothing on the watch serves the file now
                warnings.add("the watch app was closed, so the phone could not fetch the file.")
                fetched = Fetched(null, "the watch app was closed", 0, 0, 0.0)
            } else {
                fetched = fetchRec(r, dest, progress)
                //No such file while the stop is not confirmed: the watch still has it open (no STOP reached it). Ask
                //again now that it answers, and fetch once more when it confirms.
                if (!stopped && fetched.result?.result == FetchHeader.NO_SUCH) {
                    askedAgain = true
                    events.info("Watch: the file is still open on the watch. The phone asks it to stop again.")
                    r.phase = "saving"
                    progress("stopping the watch")
                    val never2 = AtomicBoolean(false)
                    stopped = waitStopped(r, never2)
                    if (never2.get()) {
                        warnings.add("the watch did not record this session (it has no such file and answered with another session).")
                        return report(r, s, stopNs, null, Fetched(null, "not fetched because the watch did not record", 0, 0, 0.0),
                            WatchClockFile.Inputs(null, null, null), false, false, warnings, progress)
                    }
                    if (stopped) fetched = fetchRec(r, dest, progress)
                }
            }
            if (!stopped) warnings.add("the watch did not confirm the stop within ${STOP_WAIT_MS / 1000} s.")
            else if (askedAgain) warnings.add("the watch confirmed the stop only when the phone asked again before the fetch (the first requests did not reach it).")
            val res = fetched.result
            if (fetched.tries > 0 && (res == null || !res.ok)) warnings.add("the watch file did not arrive complete: " + (res?.text() ?: fetched.error ?: "no answer") + ".")
            var conv: WatchConversion? = null
            if (fit.start == null) {
                warnings.add("the watch clock could not be measured (no ping and no status answered), so the watch file was not converted into CSV files.")
            } else if (fetched.tries > 0 && dest.isFile && dest.length() > 0 && res?.result != FetchHeader.NO_SUCH) {
                progress("writing files")
                conv = WatchConverter(dir, s.t0Nanos, fit).convert(FileInputStream(dest), dest.length(), progress)
            }
            return report(r, s, stopNs, conv, fetched, clock, true, stopped, warnings, progress)
        } catch (e: Exception) {
            events.warning("Watch: finishing failed (${e.message ?: e.javaClass.simpleName}).")
            return EngineReport(kind, false, null, "failed: ${e.message}", "Galaxy Watch: finishing failed (${e.message ?: e.javaClass.simpleName}).")
        } finally {
            r.finished = true
            r.phase = null
            if (rec === r) rec = null
            kick()
            events.changed()
        }
    }

    /**
     * Checks, DONE, info.txt, clock.txt, the pending record and the report. [fetchTried] = false: the watch made no
     * file. [stopConfirmed] = the watch said this session is closed.
     */
    private fun report(r: Rec, s: SessionContext, stopNs: Long, conv: WatchConversion?, fetched: Fetched,
                       clock: WatchClockFile.Inputs, fetchTried: Boolean, stopConfirmed: Boolean,
                       warningsIn: List<String>, progress: (String) -> Unit): EngineReport {
        val warnings = ArrayList(warningsIn)
        val dir = s.folder(Kind.WATCH)
        val dest = File(dir, "watch.trw")
        val fit = clock.fit()
        val fetchOk = fetched.result?.ok == true
        val inFile = conv?.streams?.map { it.stream }.orEmpty()
        val missing = r.streams.filter { it !in inFile }
        if (conv != null) warnings.addAll(WatchText.conversionWarnings(conv, r.streams, s.t0Nanos))
        for ((i, n) in r.stalls.withIndex()) if (n > 0) {
            val what = r.choices.getOrNull(i)?.what ?: WatchText.key(r.streams[i])
            warnings.add("the watch's status showed no new $what samples for more than 2 s, $n time(s).")
        }
        val lossless = WatchVerdict.lossless(fetchOk, conv, missing.size)
        val delivered = WatchVerdict.delivered(fetchOk, conv)
        val noSuch = fetched.result?.result == FetchHeader.NO_SUCH
        var confirmed = false
        var copy: String
        if (delivered) {
            progress("confirming to the watch")
            confirmed = sendWait(r.node.id, WatchLink.DONE, WatchLink.nameBytes(r.name))
            copy = if (confirmed) "deleted on the watch (the phone confirmed that it has every sample)."
                   else "kept on the watch as ${r.name} (the confirmation did not reach the watch)."
            if (!confirmed) warnings.add("the phone could not tell the watch to delete its copy (${lastSendError ?: "no reason given"}). It stays on the watch.")
            try { dest.delete() } catch (_: Exception) {}
        } else if (!fetchTried) {
            copy = "none (the watch did not record this session)."
        } else if (noSuch && stopConfirmed) {
            copy = "none (the watch has no recording of this session)."
        } else {
            val why = WatchText.keptWhy(noSuch, fetched.tries, fetched.error, fetchOk, conv != null,
                conv?.summary?.let { it.complete && it.countsMatch && it.badTag == null } ?: true)
            copy = "kept on the watch as ${r.name} ($why). ${WatchText.KEPT_HINT}"
            warnings.add((if (dest.isFile && !noSuch) "raw/watch/watch.trw is kept, and the recording stays on the watch as ${r.name}."
                          else "the recording stays on the watch as ${r.name}.") + " " + WatchText.KEPT_HINT)
        }
        //The watch keeps its copy: keep what a later fetch needs to turn it into CSV files (Fetch recordings kept on
        //the watch). The clock goes next to info.txt for every recording the watch made, in a form a program reads.
        if (WatchVerdict.keptOnWatch(delivered, confirmed, fetchTried, noSuch, stopConfirmed)) savePending(r, clock, stopNs, final = true) else dropPending(r)
        val clockFile = if (!fetchTried) null else try {
            File(dir, WatchClockFile.NAME).writeText(WatchClockFile.text(r.name, clock))
            WatchClockFile.NAME
        } catch (e: Exception) {
            events.warning("Watch: could not write ${WatchClockFile.NAME} (${e.message}).")
            null
        }
        val st = r.status ?: status
        val header = conv?.summary?.header
        val info = WatchText.Info(
            session = s,
            watchName = r.node.name,
            model = header?.model ?: st?.model.orEmpty(),
            android = header?.android ?: st?.android.orEmpty(),
            appVersion = header?.appVersion ?: st?.appVersion.orEmpty(),
            stopNs = stopNs,
            start = r.start,
            settingHz = r.settingHz,
            conversion = conv,
            fetch = fetched.result,
            fetchError = fetched.error,
            tries = fetched.tries,
            linkBytes = fetched.linkBytes,
            fetchSeconds = fetched.seconds,
            startSync = clock.startSync,
            endSync = clock.endSync,
            fit = fit,
            roughClock = clock.roughClock,
            lossless = lossless,
            copyNote = copy,
            keptFile = if (!delivered && dest.isFile) dest.name else null,
            warnings = warnings,
            stored = (status?.stored ?: st?.stored).orEmpty().filter { it != r.name },
            clockFile = clockFile,
        )
        val text = WatchText.info(info)
        val infoOk = try { File(dir, "info.txt").writeText(text); true } catch (e: Exception) {
            events.warning("Watch: could not write info.txt (${e.message}).")
            false
        }
        for (w in warnings) events.warning("Watch: $w")
        val ok = infoOk && conv != null && conv.failure == null && conv.results.isNotEmpty() && conv.results.none { it.error != null }
        val sources = conv?.results.orEmpty().filter { it.rows > 1 }.map { watchSyncSource(dir, it.spec) }
        return EngineReport(kind, ok, lossless, WatchText.summary(info), text, sources)
    }

    //------------------------------------------------------------------ the pending record of a recording
    private fun pendingOf(r: Rec, clock: WatchClockFile.Inputs, stopNs: Long) = WatchPending(r.name, r.folder, r.s.dir.path,
        r.s.t0Nanos, r.s.wallMsAtT0, stopNs, r.node.name, r.settingHz, r.start, clock)

    /** Write the pending record of [r] ([final]: finish() has the last word, no earlier write may replace it). */
    private fun savePending(r: Rec, clock: WatchClockFile.Inputs, stopNs: Long, final: Boolean) {
        synchronized(pendingLock) {
            if (r.pendingFinal) return
            if (final) r.pendingFinal = true
            try { WatchPending.save(pendingDir, pendingOf(r, clock, stopNs)) } catch (e: Exception) {
                events.warning("Watch: could not keep the clock record of ${r.name} for a later fetch (${e.message ?: e.javaClass.simpleName}).")
            }
        }
    }

    /** The phone holds the recording, or the watch made none: no record is needed. */
    private fun dropPending(r: Rec) {
        synchronized(pendingLock) {
            r.pendingFinal = true
            WatchPending.delete(pendingDir, r.name)
        }
    }

    //------------------------------------------------------------------ recordings kept on the watch
    /** The names of the recordings the watch keeps (its last status), empty when unknown. */
    fun keptOnWatch(): List<String> = status?.stored ?: emptyList()

    /**
     * [fetchKept] runs. The watch's own Record waits for it ([notReadyReason]), but a watch left out of the recording is
     * not asked: the caller must also keep Record waiting, because the transfer uses the Bluetooth a streaming ring needs.
     */
    val fetchingKept: Boolean get() = keptBusy.get()

    /**
     * Fetch every recording the watch keeps (blocking: a worker thread only, never the main thread). Each file is
     * fetched with the code finish() uses and checked (length and CRC-32). When the phone has the pending record of
     * its session, it becomes the CSV files and info.txt in raw/watch/ of that session in Documents, else the file
     * itself and a short info.txt go into Documents/<folder>/<name>_watch/. Every file is read back from Documents
     * and checked. Only then the watch gets DONE and deletes its copy. The synchronized files of the session are not
     * rebuilt. Returns what happened, in a few lines of plain words. [progress] gets short texts. Call it only between
     * recordings (the Hub idle): it refuses only while this engine records, not while other devices do.
     */
    fun fetchKept(progress: (String) -> Unit): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return "Fetching runs on a worker thread, not on the main thread."
        if (!keptBusy.compareAndSet(false, true)) return "The phone is already fetching recordings kept on the watch."
        try {
            if (rec != null) return "Kept recordings cannot be fetched while the watch records or saves a recording. Try again after that recording is saved."
            val n = node ?: return "No watch with ${WatchText.APP} was found."
            if (!n.hasApp) return "${WatchText.APP} is not installed on ${n.name}."
            if (!n.reachable) return WatchText.outOfReach(n.name)
            keptPhase = "asking the watch"
            events.changed()
            progress("asking the watch")
            val st = freshStatus(n)
                ?: return protocolProblem?.let { "The watch app does not match this app ($it). Install the same version on the phone and the watch." }
                    ?: "${n.name} did not answer. ${WatchText.OPEN_APP}"
            if (WatchText.saysOpenApp(st)) return "${WatchText.OPEN_APP} Then try again."
            if (st.state == WatchLink.STOPPING) return "The watch is still closing ${st.session}. Try again in a moment."
            //no recording of this app runs (rec is null): only the main screen asks such a recording to stop (tickOnce)
            if (st.state == WatchLink.RECORDING)
                return "The watch is still recording ${st.session}. Open the main screen, which asks the watch to stop it, then try again."
            val names = st.stored
            //records of recordings the watch no longer has (delivered, or deleted to make room) can never be used
            for (p in WatchPending.names(pendingDir)) if (p !in names) WatchPending.delete(pendingDir, p)
            if (names.isEmpty()) return "${n.name} keeps no recording that the phone has not fetched."
            val lines = ArrayList<String>()
            var done = 0
            for ((k, name) in names.withIndex()) {
                val tag = "${k + 1} of ${names.size}"
                val (line, ok) = try {
                    fetchOneKept(n, name) { p ->
                        keptPhase = "$tag: $p"
                        events.changed()
                        progress("$name ($tag): $p")
                    }
                } catch (e: Exception) {
                    "$name: failed (${e.message ?: e.javaClass.simpleName}). It stays on the watch." to false
                }
                if (ok) done++
                lines.add(line)
                events.info("Watch: $line")
            }
            return "Fetched $done of ${names.size} recordings kept on ${n.name}.\n" + lines.joinToString("\n")
        } finally {
            keptPhase = null
            keptBusy.set(false)
            kick()
            events.changed()
        }
    }

    /** Ask the watch for its status and wait for the answer, at most [waitMs] (worker thread). Null when none came. */
    private fun freshStatus(n: NodeInfo, waitMs: Long = 4_000L): Status? {
        val before = status
        val asked = SystemClock.elapsedRealtime()
        if (!sendWait(n.id, WatchLink.STATUS_GET, ByteArray(0))) return null
        while (SystemClock.elapsedRealtime() - asked < waitMs) {
            val st = status
            if (st != null && st !== before && statusAtMs >= asked) return st
            try { Thread.sleep(100) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
        }
        return null
    }

    /** One recording kept on the watch: fetch, check, write, DONE. Its line for the summary, and whether the phone now holds it. */
    private fun fetchOneKept(n: NodeInfo, name: String, progress: (String) -> Unit): Pair<String, Boolean> {
        val work = File(ctx.filesDir, "watch_kept/" + WatchPending.safeName(name))
        work.deleteRecursively()
        work.mkdirs()
        try {
            val dest = File(work, "watch.trw")
            progress("fetching 0 %")
            val fetched = fetch(n.id, name, dest) { pct -> progress("fetching $pct %") }
            val res = fetched.result
            if (res?.result == FetchHeader.NO_SUCH) {
                WatchPending.delete(pendingDir, name)
                return "$name: the watch no longer has it." to false
            }
            if (res == null || !res.ok) return "$name: it did not arrive complete (${res?.text() ?: fetched.error ?: "no answer"}). It stays on the watch." to false
            val p = WatchPending.load(pendingDir, name)
            return if (p != null && p.fit().start != null) keptIntoSession(n, name, p, dest, fetched, work, progress)
                   else keptAsFile(n, name, p, dest, res, work, progress)
        } finally {
            try { work.deleteRecursively() } catch (_: Exception) {}
        }
    }

    /** DONE for [name], once its files are in Documents and checked. The pending record goes when the watch took it. */
    private fun confirmKept(n: NodeInfo, name: String, progress: (String) -> Unit): String {
        progress("confirming to the watch")
        val confirmed = sendWait(n.id, WatchLink.DONE, WatchLink.nameBytes(name))
        if (confirmed) WatchPending.delete(pendingDir, name)
        return if (confirmed) "The recording was deleted on the watch."
               else "The confirmation did not reach the watch (${lastSendError ?: "no reason given"}), so the watch keeps its copy."
    }

    /** The CSV files and info.txt of [name] into raw/watch/ of its session in Documents, with the clock of [p]. */
    private fun keptIntoSession(n: NodeInfo, name: String, p: WatchPending, dest: File, fetched: Fetched, work: File,
                                progress: (String) -> Unit): Pair<String, Boolean> {
        val t = WatchDocuments.target(ctx, p)
            ?: return ("$name: its session is still in the app's storage, waiting for its copy to Documents. Open the main " +
                "screen so the app copies it, then try again. It stays on the watch.") to false
        val out = File(work, "out")
        val wdir = File(out, "raw/${Kind.WATCH.folder}").apply { mkdirs() }
        progress("writing files")
        val fit = p.fit()
        val conv = WatchConverter(wdir, p.t0Nanos, fit).convert(FileInputStream(dest), dest.length(), progress)
        val asked = p.start.streams.map { it.stream }
        val warnings = WatchText.conversionWarnings(conv, asked, p.t0Nanos)
        val missing = asked.filter { a -> conv.streams.none { it.stream == a } }
        val lossless = WatchVerdict.lossless(true, conv, missing.size)
        if (!WatchVerdict.allRead(true, conv))
            return ("$name: not every sample became a row in the CSV files (${conv.failure ?: warnings.firstOrNull() ?: "no reason given"}). " +
                "Nothing was written to Documents. It stays on the watch.") to false
        //info.txt replaces the one written at Stop and keeps what that one said
        val existing = WatchDocuments.existingWatchFiles(ctx, t)
        val oldInfo = existing["raw/${Kind.WATCH.folder}/info.txt"]?.let { WatchDocuments.readText(ctx, it) }?.let { WatchText.earlierPart(it) }
        if (!existing.containsKey("raw/${Kind.WATCH.folder}/${WatchClockFile.NAME}"))
            File(wdir, WatchClockFile.NAME).writeText(WatchClockFile.text(p.session, p.clock))
        val header = conv.summary?.header
        val info = WatchText.Info(
            session = SessionContext(p.session, out, p.t0Nanos, p.wallMsAtT0, events),
            watchName = p.watchName.ifBlank { n.name },
            model = header?.model.orEmpty(),
            android = header?.android.orEmpty(),
            appVersion = header?.appVersion.orEmpty(),
            stopNs = p.stopNs,
            start = p.start,
            settingHz = p.settingHz,
            conversion = conv,
            fetch = fetched.result,
            fetchError = fetched.error,
            tries = fetched.tries,
            linkBytes = fetched.linkBytes,
            fetchSeconds = fetched.seconds,
            startSync = p.clock.startSync,
            endSync = p.clock.endSync,
            fit = fit,
            roughClock = p.clock.roughClock,
            lossless = lossless,
            copyNote = "deleted on the watch once the phone has written and checked these files (it then sends the confirmation).",
            keptFile = null,
            warnings = warnings,
            stored = status?.stored.orEmpty().filter { it != name },
            clockFile = WatchClockFile.NAME,
            fetchedLaterMs = System.currentTimeMillis(),
            earlierInfo = oldInfo,
        )
        File(wdir, "info.txt").writeText(WatchText.info(info))
        progress("copying to Documents")
        val w = WatchDocuments.put(ctx, out, t, existing, work)
        WatchDocuments.updateHistory(ctx, t, w.newUris, if (w.error == null) lossless to "fetched later: " + WatchText.summary(info) else null)
        if (w.error != null) return "$name: copying to Documents failed (${w.error}). It stays on the watch." to false
        val verdict = if (lossless) "lossless" else "not lossless, see its info.txt"
        return "$name: ${conv.results.size} CSV files were written into ${t.path}/raw/${Kind.WATCH.folder}/ ($verdict). " +
            "The synchronized files of the session are not rebuilt. " + confirmKept(n, name, progress) to true
    }

    /** No clock record (or no clock measured): the checked file itself and a short info.txt into Documents/<folder>/<name>_watch/. */
    private fun keptAsFile(n: NodeInfo, name: String, p: WatchPending?, dest: File, res: FetchResult, work: File,
                           progress: (String) -> Unit): Pair<String, Boolean> {
        val folder = p?.folder ?: try { AppSettings.cleanFolder(AppSettings.load(ctx).folder) } catch (_: Exception) { AppSettings.cleanFolder("") }
        val why = if (p == null) "the phone has no clock record of this recording (it was made with an older version of the app, " +
                "with another phone, or the record was lost), so its times cannot be placed on the session clock."
            else "the watch clock was not measured during this recording (no ping and no status was answered), so its " +
                "times cannot be placed on the session clock."
        val out = File(work, "out").apply { mkdirs() }
        val trw = File(out, "watch.trw")
        if (!dest.renameTo(trw)) dest.copyTo(trw, overwrite = true)
        File(out, "info.txt").writeText(WatchText.keptInfo(name, p?.watchName?.ifBlank { null } ?: n.name, System.currentTimeMillis(), res, why, folder))
        val t = WatchDocuments.Target(folder, name + "_watch", null)
        progress("copying to Documents")
        val w = WatchDocuments.put(ctx, out, t, emptyMap(), work)
        if (w.error != null) return "$name: copying to Documents failed (${w.error}). It stays on the watch." to false
        val short = if (p == null) "the phone has no clock record of it" else "its clock was not measured"
        return "$name: saved as ${t.path}/watch.trw with an info.txt. No CSV files were written because $short. " +
            confirmKept(n, name, progress) to true
    }

    //------------------------------------------------------------------ chart and Settings
    /**
     * The chart of one stream. Its points are thinned on the watch (25 a second), so [Trace] measures the rate of the
     * points. The label shows the watch's own sample rate instead: while recording the rate from the watch's status
     * (the rate asked until it has one), and the preview listener's 50 Hz otherwise. Everything else is the trace's.
     */
    private inner class WatchLive(private val stream: Int, private val tr: Trace) : LiveSource by tr {
        override val sampleHz: Double
            get() {
                if (tr.ageMs > 2000) return 0.0
                val r = rec ?: return PREVIEW_HZ
                if (r.start.chartStream != stream) return PREVIEW_HZ
                val measured = r.status?.count(stream)?.rateHz ?: 0.0
                return if (measured > 0) measured else r.choices.firstOrNull { it.stream == stream }?.hz ?: 0.0
            }
    }

    private val lives = mapOf(WatchLink.ACCEL to WatchLive(WatchLink.ACCEL, accelTrace),
        WatchLink.GYRO to WatchLive(WatchLink.GYRO, gyroTrace), WatchLink.ORIENTATION to WatchLive(WatchLink.ORIENTATION, orientTrace))

    override fun live(): LiveSource? {
        val r = rec
        if (r != null) return lives[r.start.chartStream]
        if (node?.hasApp != true) return null
        return lives[settings().watch.chartStream()]
    }

    /** For Settings: the watch's model, its sensors with their top rates, and the state of the watch app (or why none is known). */
    fun sensorInfo(): String {
        oneShot = true
        kick()
        val n = node
        val st = status
        val app = WatchText.APP
        return when {
            n == null && apiProblem != null -> "No watch was found. The Wearable Data Layer of Google Play services did not answer (${apiProblem})."
            n == null -> "No watch is connected to this phone. Check that the watch is paired in Galaxy Wearable, that its Bluetooth is on and that it is in reach. $app must also be installed on the watch."
            !n.hasApp -> "${n.name} is connected, but $app is not installed on it. Install it on the watch, then open it there."
            protocolProblem != null && statusAgeMs() <= WatchText.ANSWER_MS ->
                "${n.name}: the watch app does not match this app (${protocolProblem}). Install the same version on the phone and the watch."
            st == null || statusAgeMs() > WatchText.ANSWER_MS -> "${n.name} has $app, but the app does not answer. ${WatchText.OPEN_APP}"
            else -> WatchText.sensorInfo(n.name, st)
        }
    }

    init {
        //the first discovery, on the worker (never on the caller's thread, which is the main thread)
        kick()
    }
}
