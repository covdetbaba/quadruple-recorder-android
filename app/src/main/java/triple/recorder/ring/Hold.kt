package triple.recorder.ring

import java.util.UUID
import kotlin.concurrent.thread

/**
 * A ring link whose packet and drop handlers can move to a new owner. The link that keeps a ring
 * connected between recordings ([RingKeeper]) is handed to the recording at Record and back at Stop,
 * so the ring never loses its connection: a ring that loses it stops advertising until it touches
 * its charger.
 */
class Relay private constructor() : RingTransport {
    @Volatile private var inner: RingTransport? = null
    @Volatile private var packetTo: (ByteArray, Long) -> Unit = { _, _ -> }
    @Volatile private var downTo: () -> Unit = {}

    override val connected get() = inner?.connected == true
    private fun link() = inner ?: throw LinkLostException("not connected")
    override fun write(packet: ByteArray) = link().write(packet)
    override fun readText(service: UUID, characteristic: UUID) = link().readText(service, characteristic)
    override fun rssi() = inner?.rssi()
    override fun fastLink(on: Boolean) { inner?.fastLink(on) }
    override val intervalMs get() = inner?.intervalMs
    override val slowEvents get() = inner?.slowEvents ?: 0
    override fun close() { inner?.close() }

    /** From now on packets and a drop go to these handlers. */
    fun moveTo(onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit) { packetTo = onPacket; downTo = onDown }

    companion object {
        fun open(base: TransportFactory, ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean,
                 onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit, cancel: () -> Boolean): Relay {
            val r = Relay()
            r.moveTo(onPacket, onDown)
            r.inner = base.connect(ref, timeoutMs, waitForAdvert, { p, t -> r.packetTo(p, t) }, { r.downTo() }, cancel)
            return r
        }
    }
}

/** Gives a recording the link held for it (its first connect), then connects as usual (reconnects). */
class HandoverFactory(private val base: TransportFactory, held: Relay?) : TransportFactory {
    @Volatile private var held: Relay? = held

    /** A live link is waiting to be handed over: no new connection, so no need to queue for the connect lock. */
    val hasHeld: Boolean get() = held?.connected == true

    /** The held link if the recording never took it (stopped first), so it can go back to the keeper. */
    fun takeBack(): Relay? { val h = held; held = null; return h }

    override fun connect(ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean,
                         onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit,
                         cancel: () -> Boolean): RingTransport {
        val h = held
        held = null
        if (h != null) {
            if (h.connected) { h.moveTo(onPacket, onDown); return h }
            h.close()
        }
        return Relay.open(base, ref, timeoutMs, waitForAdvert, onPacket, onDown, cancel)
    }
}

interface KeeperEvents {
    fun info(text: String)
    fun warning(text: String)
    fun keeperChanged(k: RingKeeper) {}
    /** Unreachable while held: after a lost link the ring stops advertising until it touches its charger. */
    fun keeperSilent(k: RingKeeper) {}
}

/**
 * Keeps one ring connected between recordings, so Record can start the stream at once. Asks for the
 * battery every few seconds: that keeps the link in use and tells the screen whether the ring is on
 * its charger (a charging ring will not stream). Reconnects by itself if the link drops. While held,
 * the link runs at the power-saving connection interval. The recording asks for the fast one.
 */
class RingKeeper(
    val ref: RingRef,
    private val factory: TransportFactory,
    private val events: KeeperEvents,
    private val connectLock: Any,
    private val timing: Timing = Timing(),
) {
    enum class State { CONNECTING, READY, ON_CHARGER, UNREACHABLE, RECORDING, RELEASED }

    @Volatile var state = State.CONNECTING; private set
    @Volatile var battery: Int? = null; private set
    @Volatile var charging: Boolean? = null; private set
    @Volatile var firmware: String? = null; private set
    @Volatile var hardware: String? = null; private set
    @Volatile var rssi: Int? = null; private set
    /** Connections the keeper had to make (a link handed back by a recording is not counted). */
    @Volatile var connects = 0; private set
    @Volatile private var link: Relay? = null
    @Volatile private var quit = false
    @Volatile private var batteryAt = 0L
    private val sleeper = Object()
    private var worker: Thread? = null

    /** Connected and off the charger: Record can start at once. */
    val ready get() = state == State.READY

    /** Start holding the ring. [given] = a live link handed back by a recording. */
    @Synchronized fun start(given: Relay? = null) {
        if (worker != null) return
        quit = false
        link = given
        given?.moveTo(::onPacket, ::onDown)
        given?.fastLink(false)
        if (given == null) setState(State.CONNECTING)
        worker = thread(name = "keep-${ref.name}") { run() }
    }

    /** Stop holding and give the live link to a recording (null when it is not connected). */
    @Synchronized fun handOver(): Relay? {
        halt()
        val l = link
        link = null
        setState(State.RECORDING)
        return if (l != null && l.connected) l else { l?.close(); null }
    }

    /** Let the ring go (Disconnect). */
    @Synchronized fun release() {
        halt()
        link?.close()
        link = null
        setState(State.RELEASED)
    }

    /**
     * Ask the ring now whether it is charging (the last poll can be a few seconds old), so Record on a
     * ring just put on its charger is refused rather than left waiting for a lift. True = ready.
     */
    fun confirmReady(): Boolean {
        if (state != State.READY) return false
        val l = link ?: return false
        val answered = try { askBattery(l) } catch (e: LinkLostException) { return false }
        if (answered && charging == true) { setState(State.ON_CHARGER); return false }
        return l.connected
    }

    /** Why Record cannot start now, or null when it can. */
    fun notReadyReason(): String? = when (state) {
        State.READY -> null
        State.ON_CHARGER -> "${ref.name} is on its charger. Lift it off, then press Record."
        State.UNREACHABLE -> "${ref.name} cannot be reached. Touch it to its charger for a moment. The app reconnects automatically."
        State.CONNECTING -> "${ref.name} is still connecting. Wait until it shows \"ready\"."
        State.RECORDING -> "${ref.name} is recording."
        State.RELEASED -> "${ref.name} is not connected. Press Connect."
    }

    /** One line for the screen. [signal] adds the dBm (left out of the notification because it changes all the time). */
    fun describe(signal: Boolean = true): String {
        val what = when (state) {
            State.READY -> "ready"
            State.ON_CHARGER -> "on charger: lift it off to record"
            State.CONNECTING -> "connecting"
            State.UNREACHABLE -> "not reachable: touch it to its charger"
            State.RECORDING -> "recording"
            State.RELEASED -> "not connected"
        }
        val extra = listOfNotNull(battery?.let { "battery $it%" }, rssi?.takeIf { signal }?.let { "$it dBm" })
        return (listOf(what) + extra).joinToString("   ")
    }

    private fun setState(s: State) { state = s; events.keeperChanged(this) }

    private fun halt() {
        synchronized(sleeper) { quit = true; sleeper.notifyAll() }
        worker?.join(10_000)
        worker = null
    }

    private fun nap(ms: Long) { synchronized(sleeper) { if (!quit) sleeper.wait(ms) } }

    private fun onDown() { synchronized(sleeper) { sleeper.notifyAll() } }

    private fun onPacket(p: ByteArray, t: Long) {
        val w = waitPrefix
        if (w != null && p.size >= w.size && (w.indices).all { p[it] == w[it] }) {
            synchronized(replyLock) { waitReply = p; waitPrefix = null; replyLock.notifyAll() }
        }
        val r = Protocol.parse(p, Protocol.Layout.R02)
        if (r is Protocol.Reply.Battery) { battery = r.percent; charging = r.charging; batteryAt = System.nanoTime() }
        else if (System.currentTimeMillis() < echoUntil) events.info("${ref.name} replied ${Protocol.hex(p)}")
    }

    @Volatile private var waitPrefix: ByteArray? = null
    @Volatile private var waitReply: ByteArray? = null
    private val replyLock = Object()

    /** Send [p] and wait for the first reply starting with [prefix]. Returns null on no answer. */
    private fun ask(l: RingTransport, p: ByteArray, prefix: ByteArray, ms: Long = 1500): ByteArray? {
        synchronized(replyLock) { waitReply = null; waitPrefix = prefix }
        try { l.write(p) } catch (e: LinkLostException) { waitPrefix = null; return null }
        val until = System.currentTimeMillis() + ms
        synchronized(replyLock) {
            while (waitReply == null && System.currentTimeMillis() < until) replyLock.wait(50)
            waitPrefix = null
            return waitReply
        }
    }

    /** Heart-rate log setting (interval, extra byte) to put back after a recording. It is restored when connected. */
    @Volatile var hrRestore: ByteArray? = null

    /**
     * Pause the ring's automatic heart-rate log for a recording. Its measurements (every 30 min by
     * default, 15-30 s each) share the ring's processor and sensor bus with the stream: at 100 Hz they cost
     * samples. Also stops a real-time measurement still running. Returns the setting to restore later, or
     * null when the log was off or the ring did not answer.
     */
    fun pauseHeartRateLog(): ByteArray? {
        val l = link ?: return null
        try { l.write(Protocol.packet(0x6A, 0x01, 0x00)) } catch (e: LinkLostException) { return null }   //real-time HR stop
        val r = ask(l, Protocol.packet(0x16, 0x01), byteArrayOf(0x16, 0x01)) ?: return null
        if (r[2].toInt() != 1) return null                                   //1 = on, 2 = off
        val iv = r[3].toInt() and 0xFF
        val extra = r[4].toInt() and 0xFF
        ask(l, Protocol.packet(0x16, 0x02, 0x02, iv, extra), byteArrayOf(0x16, 0x02)) ?: return null
        events.info("${ref.name}: heart-rate log paused for the recording (it measures every $iv min).")
        return byteArrayOf(r[3], r[4])
    }

    private fun restoreHeartRateLog(l: RingTransport) {
        val s = hrRestore ?: return
        val ok = ask(l, Protocol.packet(0x16, 0x02, 0x01, s[0].toInt() and 0xFF, s[1].toInt() and 0xFF), byteArrayOf(0x16, 0x02)) != null
        if (ok) {
            hrRestore = null
            events.info("${ref.name}: heart-rate log restored (every ${s[0].toInt() and 0xFF} min).")
            events.keeperChanged(this)
        }
    }

    @Volatile private var echoUntil = 0L

    /** Send one command on the held link and log the ring's replies for 3 s (debug and settings). */
    fun send(packet: ByteArray): Boolean {
        val l = link ?: return false
        echoUntil = System.currentTimeMillis() + 3000
        return try { l.write(packet); true } catch (e: LinkLostException) { false }
    }

    private fun askBattery(l: Relay): Boolean {
        val asked = System.nanoTime()
        l.write(Protocol.BATTERY)
        val until = System.currentTimeMillis() + timing.batteryWaitMs
        while (batteryAt < asked && System.currentTimeMillis() < until && !quit) {
            if (!l.connected) throw LinkLostException("${ref.name}: link lost")
            nap(50)
        }
        return batteryAt >= asked
    }

    private fun run() {
        var attempt = 0
        var lostSince = 0L          //when the ring stopped being reachable (0 = it is)
        var alerted = false
        var announce = link == null //log the battery after a fresh connect
        try {
            while (!quit) {
                var l = link
                if (l == null || !l.connected) {
                    if (l != null) {
                        events.warning("${ref.name}: link lost while waiting to record. Reconnecting.")
                        l.close()
                        link = null
                    }
                    if (lostSince == 0L) lostSince = System.currentTimeMillis()
                    if (state != State.UNREACHABLE) setState(State.CONNECTING)
                    attempt++
                    //checked while a connect waits, so the alert comes on time even during a long wait
                    val cancel = {
                        if (!alerted && System.currentTimeMillis() - lostSince > Protocol.silentAlertMs(firmware, timing.silentAlertMs)) {
                            alerted = true
                            setState(State.UNREACHABLE)
                            events.keeperSilent(this)
                        }
                        quit
                    }
                    l = try {
                        //direct first (instant when Android already holds the ring), then wait for an advertisement
                        if (attempt % 2 == 0) Relay.open(factory, ref, timing.reconnectTimeoutMs, true, ::onPacket, ::onDown, cancel)
                        else {
                            val waitFrom = System.currentTimeMillis()
                            synchronized(connectLock) {        //Android fails parallel direct connects
                                //waiting for another device's connect is not time the ring was unreachable
                                if (lostSince != 0L) lostSince += System.currentTimeMillis() - waitFrom
                                if (quit) null else Relay.open(factory, ref, timing.connectTimeoutMs, false, ::onPacket, ::onDown, cancel)
                            }
                        }
                    } catch (e: LinkLostException) {
                        val until = System.currentTimeMillis() + minOf(timing.retryPauseMs * attempt, 10_000L)
                        while (!quit && System.currentTimeMillis() < until) { cancel(); nap(100) }
                        null
                    }
                    if (l == null) continue
                    link = l                 //kept even when quitting now: handOver takes it, release closes it
                    if (quit) break
                    connects++
                    attempt = 0
                    lostSince = 0L
                    if (alerted) events.info("${ref.name}: reachable again.")
                    alerted = false
                    l.fastLink(false)
                    if (firmware == null) {
                        firmware = l.readText(Uuids.DEVICE_INFO, Uuids.FIRMWARE)
                        hardware = l.readText(Uuids.DEVICE_INFO, Uuids.HARDWARE)
                    }
                    events.info("${ref.name}: connected, firmware $firmware. It stays connected until Disconnect.")
                    announce = true
                }
                val answered = try {
                    val a = askBattery(l)
                    if (quit) break
                    rssi = l.rssi() ?: rssi
                    a
                } catch (e: LinkLostException) { nap(500); continue }   //a refused write with the link still up: not in a tight loop
                if (quit) break
                if (hrRestore != null) restoreHeartRateLog(l)
                val next = if (charging == true) State.ON_CHARGER else State.READY
                if (announce && answered) {
                    announce = false
                    events.info("${ref.name}: battery $battery%, " + (if (charging == true) "on the charger." else "off the charger: ready to record."))
                } else if (state != next && (state == State.READY || state == State.ON_CHARGER))
                    events.info("${ref.name}: " + (if (next == State.ON_CHARGER) "on the charger." else "off the charger: ready to record."))
                setState(next)
                nap(if (charging == true) timing.chargerPollMs else timing.keepAliveMs)
            }
        } catch (e: Exception) {
            events.warning("${ref.name}: holding the link was stopped by an error: ${e.javaClass.simpleName} ${e.message}")
        }
    }
}
