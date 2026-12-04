package triple.recorder.wear

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import triple.recorder.link.Ping
import triple.recorder.link.Pong
import triple.recorder.link.Preview
import triple.recorder.link.Start
import triple.recorder.link.Status
import triple.recorder.link.WatchLink
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The watch app while it is open: a foreground service (type "health") that keeps the process alive with
 * the screen off, listens to the phone and records.
 *
 * The phone's messages and channels arrive on the service's own "link" thread (the Data Layer clients are
 * made with that thread's looper), never on the main thread, so a busy screen cannot delay a Pong. Answers go
 * back to the node that asked. The pushes (STATUS once a second while recording, LIVE chart points about
 * every 200 ms) go to the node that sent the last START or PREVIEW.
 */
class RecorderService : Service() {
    companion object {
        @Volatile var instance: RecorderService? = null; private set
        val running: Boolean get() = instance != null
        /** Why the screen could not start the service, or null. */
        @Volatile var startProblem: String? = null; private set
        /** Why the service could not run in the foreground, or null. */
        @Volatile var foregroundProblem: String? = null; private set
        /**
         * The user pressed Close: the closed-app listener does not start the service again until the app is
         * opened. Android lets an app start a service from the background for a few seconds after its screen
         * left, and the phone asks every 2 s, so without this Close would undo itself.
         */
        @Volatile var closedByUser = false; private set

        fun start(ctx: Context) {
            closedByUser = false
            if (instance != null) return
            try {
                ctx.startForegroundService(Intent(ctx, RecorderService::class.java))
                startProblem = null
            } catch (e: Exception) {
                startProblem = e.message ?: e.javaClass.simpleName
            }
        }

        /** The user closed the app (the Close button). */
        fun stop(ctx: Context) {
            closedByUser = true
            try { ctx.stopService(Intent(ctx, RecorderService::class.java)) } catch (_: Exception) {}
        }

        /** After sending a file the watch waits at most this long for the phone to close the channel, then closes it itself. */
        private const val CHANNEL_CLOSE_WAIT_S = 30L
        /** A fetch that arrives while the watch still closes that file waits at most this long for it. */
        private const val STOPPING_WAIT_MS = 3000L
        private const val TICK_MS = 200L
    }

    private lateinit var linkThread: HandlerThread
    private lateinit var link: Handler
    private lateinit var messages: MessageClient
    private lateinit var channels: ChannelClient
    lateinit var recorder: SensorRecorder; private set

    /** False from onDestroy on: no more pushes, and above all no notification that would outlive the service. */
    @Volatile private var alive = true
    /** The node of the last START or PREVIEW: where pushes go. */
    @Volatile private var pushNode: String? = null
    /** elapsedRealtime() of the phone's last message or channel (0 = none yet). */
    @Volatile var lastPhoneMs = 0L; private set

    /** FETCH channels being served now. */
    private val serving = AtomicInteger()
    /** A recording is being sent to the phone: the screen keeps Close off meanwhile. */
    val sending: Boolean get() = serving.get() > 0

    //link thread only
    private var ticking = false
    private var tickN = 0
    private var lastKey = ""
    private var notifiedRecording: Boolean? = null

    /**
     * Channels being served: counted down when the phone closes its side. The key is the channel itself
     * (Play services compares channels by token, node and path), so a repeated fetch of the same file
     * never takes the wait of an older one.
     */
    private val channelWaits = ConcurrentHashMap<ChannelClient.Channel, CountDownLatch>()

    private val messageListener = MessageClient.OnMessageReceivedListener { e -> onMessage(e) }

    private val channelCallback = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(channel: ChannelClient.Channel) = onChannel(channel)
        //the phone closed the channel after reading (or the link dropped): the worker may close its side
        override fun onChannelClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) = released(channel)
    }

    override fun onCreate() {
        super.onCreate()
        Notify.channels(this)
        val n = Notify.service(this, false)
        foregroundProblem = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) startForeground(Notify.SERVICE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
            else startForeground(Notify.SERVICE_ID, n)
            null
        } catch (_: Exception) {
            //the typed start was refused: try the type of the manifest
            try { startForeground(Notify.SERVICE_ID, n); null } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
        }
        Notify.cancelOpen(this)
        linkThread = HandlerThread("link").apply { start() }
        link = Handler(linkThread.looper)
        val opts = Wearable.WearableOptions.Builder().setLooper(linkThread.looper).build()
        messages = Wearable.getMessageClient(this, opts)
        channels = Wearable.getChannelClient(this, opts)
        recorder = SensorRecorder(this) { link.post(stateTask) }
        messages.addListener(messageListener)
        channels.registerChannelCallback(channelCallback)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        //first: from now on the listener service answers the phone ("open the app")
        instance = null
        alive = false
        try { messages.removeListener(messageListener) } catch (_: Exception) {}
        try { channels.unregisterChannelCallback(channelCallback) } catch (_: Exception) {}
        recorder.shutdown()
        linkThread.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    //------------------------------------------------------------------ status
    private fun stored(): List<String> = Recordings.names(Recordings.stored(this, recorder.openFile))

    fun status(): Status = WatchInfo.status(this, recorder.state, recorder.session, recorder.message, recorder.counts(),
        recorder.sensorInfos, stored())

    /** The answer to a refused Start: FAILED for [session] with [why], whatever runs. */
    private fun refusal(session: String, why: String): Status =
        WatchInfo.status(this, WatchLink.FAILED, session, why, emptyList(), recorder.sensorInfos, stored())

    private fun send(node: String, path: String, data: ByteArray) {
        try { messages.sendMessage(node, path, data) } catch (_: Exception) {}
    }

    /** Link thread. */
    private fun sendStatus(node: String, st: Status) {
        lastKey = "${st.state}|${st.session}|${st.message}"
        send(node, WatchLink.STATUS, st.encode())
    }

    /** Link thread, after every change of the recorder's state: tell the phone if the status differs from the last one sent. */
    private val stateTask = Runnable {
        if (!alive) return@Runnable
        val st = status()
        val key = "${st.state}|${st.session}|${st.message}"
        val node = pushNode
        if (key != lastKey && node != null) sendStatus(node, st)
        val rec = recorder.busy
        if (notifiedRecording != rec) { notifiedRecording = rec; Notify.updateService(this, rec) }
        ensureTick()
    }

    //------------------------------------------------------------------ messages (link thread)
    private fun onMessage(e: MessageEvent) {
        //first thing: the arrival time for the Pong
        val rxNs = SystemClock.elapsedRealtimeNanos()
        lastPhoneMs = SystemClock.elapsedRealtime()
        val node = e.sourceNodeId
        val data = e.data
        try {
            when (e.path) {
                WatchLink.PING -> {
                    val p = Ping.decode(data)
                    val txNs = SystemClock.elapsedRealtimeNanos()
                    send(node, WatchLink.PONG, Pong(WatchLink.VERSION, p.token, rxNs, txNs).encode())
                }
                WatchLink.STATUS_GET -> sendStatus(node, status())
                WatchLink.START -> onStart(node, data)
                WatchLink.STOP -> {
                    recorder.stop(WatchLink.nameOf(data), rxNs)
                    sendStatus(node, status())
                    ensureTick()
                }
                WatchLink.PREVIEW -> {
                    pushNode = node
                    val p = Preview.decode(data)
                    if (p.version == WatchLink.VERSION) recorder.preview(p)
                    ensureTick()
                }
                WatchLink.DONE -> {
                    Recordings.delete(this, WatchLink.nameOf(data), recorder.openFile)
                    sendStatus(node, status())
                }
            }
        } catch (_: Exception) {
            //a message this app cannot read: no answer, the phone asks again or reports the silence
        }
    }

    private fun onStart(node: String, data: ByteArray) {
        pushNode = node
        //the version comes first in every message: read it alone, a Start of another version may not decode
        val version = try { DataInputStream(ByteArrayInputStream(data)).readInt() } catch (_: Exception) { -1 }
        if (version != WatchLink.VERSION) {
            val name = try { DataInputStream(ByteArrayInputStream(data)).run { readInt(); readUTF() } } catch (_: Exception) { "" }
            val why = "Phone protocol $version, watch protocol ${WatchLink.VERSION}. Install the same app version on the phone and the watch."
            recorder.refuse(name, why)
            sendStatus(node, refusal(name, why))
            return
        }
        val st = try { Start.decode(data) } catch (e: Exception) {
            val why = "The watch could not read the Start message (${e.message ?: e.javaClass.simpleName})."
            recorder.refuse("", why)
            sendStatus(node, refusal("", why))
            return
        }
        val why = recorder.start(st)
        sendStatus(node, if (why == null) status() else refusal(st.session, why))
        ensureTick()
    }

    //------------------------------------------------------------------ pushes (link thread)
    /** About every 200 ms while recording or while a preview is wanted: LIVE points, and STATUS once a second while recording. */
    private val tick = object : Runnable {
        override fun run() {
            if (!alive) { ticking = false; return }
            val node = pushNode
            val pts = recorder.live.take()
            if (pts != null && node != null) send(node, WatchLink.LIVE, pts.encode())
            val busy = recorder.busy
            tickN++
            if (busy && tickN % 5 == 0 && node != null) sendStatus(node, status())
            if (busy || recorder.previewWanted || pts != null) link.postDelayed(this, TICK_MS) else ticking = false
        }
    }

    private fun ensureTick() {
        if (ticking) return
        ticking = true
        tickN = 0
        link.postDelayed(tick, TICK_MS)
    }

    //------------------------------------------------------------------ the file transfer
    private fun released(ch: ChannelClient.Channel) {
        channelWaits[ch]?.countDown()
    }

    /** Link thread: the phone opened a channel. FETCH + session: send that recording on a worker thread. */
    private fun onChannel(ch: ChannelClient.Channel) {
        lastPhoneMs = SystemClock.elapsedRealtime()
        val path = ch.path
        if (!path.startsWith(WatchLink.FETCH)) {
            try { channels.close(ch) } catch (_: Exception) {}
            return
        }
        val name = path.substring(WatchLink.FETCH.length)
        val closed = CountDownLatch(1)
        channelWaits[ch] = closed
        serving.incrementAndGet()
        val t = Thread({ serve(ch, name, closed) }, "fetch")
        t.isDaemon = true
        t.start()
    }

    /** Worker thread: write the recording [name] to the channel ([Recordings.answerFetch]), then close the channel. */
    private fun serve(ch: ChannelClient.Channel, name: String, closed: CountDownLatch) {
        try {
            val out = Tasks.await(channels.getOutputStream(ch), 10, TimeUnit.SECONDS)
            val f = Recordings.file(this, name)
            //the phone opens FETCH only after its Stop. A fetch of the file still being recorded means that STOP
            //never arrived (the watch was out of reach then): stop now, as the phone asked.
            if (recorder.openFile == f && recorder.state == WatchLink.RECORDING) recorder.stop(name, SystemClock.elapsedRealtimeNanos())
            //a fetch right after Stop may come while the FIFOs are still drained: give the file time to close
            val until = SystemClock.elapsedRealtime() + STOPPING_WAIT_MS
            while (recorder.openFile == f && recorder.state == WatchLink.STOPPING && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            //still open: ERROR, so the phone tries again
            Recordings.answerFetch(out, f, recorder.openFile == f)
            //answerFetch closed the output, so the phone sees the end of the data. Closing the channel at once
            //could cut what is still on its way: the phone closes it after reading, or the wait ends.
            closed.await(CHANNEL_CLOSE_WAIT_S, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            channelWaits.remove(ch, closed)
            try { Tasks.await(channels.close(ch), 10, TimeUnit.SECONDS) } catch (_: Exception) {}
            serving.decrementAndGet()
        }
    }
}
