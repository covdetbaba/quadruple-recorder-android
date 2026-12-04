package triple.recorder.ring

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.UUID

const val TAG = "RING"

/**
 * One ring's Bluetooth LE link. Android allows one GATT operation at a time per link,
 * so every write and read waits for its callback.
 */
@SuppressLint("MissingPermission")
class BleRingLink(
    private val ctx: Context,
    private val device: BluetoothDevice,
    private val name: String,
    private val onPacket: (ByteArray, Long) -> Unit,
    private val onDown: () -> Unit,
) : RingTransport {

    @Volatile override var connected = false
        private set
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var writeChar: BluetoothGattCharacteristic? = null
    private val lock = Object()
    private val opLock = Object()
    @Volatile private var setup = 0            //1 connecting, 2 ready, -1 failed
    @Volatile private var setupError = ""
    @Volatile private var opDone = false
    @Volatile private var opStatus = 0
    @Volatile private var readValue: ByteArray? = null
    @Volatile private var rssiValue: Int? = null
    @Volatile private var downReported = false

    private fun failSetup(g: BluetoothGatt, why: String) {
        if (g !== gatt) return
        synchronized(lock) { if (setup == 1) { setup = -1; setupError = why }; lock.notifyAll() }
    }

    private fun opFinished(status: Int) {
        synchronized(lock) { opStatus = status; opDone = true; lock.notifyAll() }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gatt != null && g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!g.discoverServices()) failSetup(g, "service discovery did not start")
            } else {
                val wasReady = connected
                connected = false
                failSetup(g, "disconnected (status $status)")
                opFinished(-1)
                Log.i(TAG, "$name link down, status $status")
                if (wasReady && !downReported) { downReported = true; onDown() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(Uuids.UART_SERVICE)
            val wc = svc?.getCharacteristic(Uuids.UART_WRITE)
            val nc = svc?.getCharacteristic(Uuids.UART_NOTIFY)
            if (status != BluetoothGatt.GATT_SUCCESS || wc == null || nc == null) {
                failSetup(g, "ring service not found (status $status)"); return
            }
            writeChar = wc
            g.setCharacteristicNotification(nc, true)
            val d = nc.getDescriptor(Uuids.CCCD) ?: return failSetup(g, "no notification descriptor")
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION") d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION") g.writeDescriptor(d)
            }
            if (!ok) failSetup(g, "could not enable notifications")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                //short connection interval: the 100 Hz firmware sends about 50 packets a second
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
                connected = true
                synchronized(lock) { setup = 2; lock.notifyAll() }
            } else failSetup(g, "notifications refused (status $status)")
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) c.value?.let { deliver(c, it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            deliver(c, value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            opFinished(status)
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) { @Suppress("DEPRECATION") readValue = c.value; opFinished(status) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            readValue = value
            opFinished(status)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) rssiValue = rssi
            opFinished(status)
        }

        /**
         * Android calls this (not in the public SDK, so no `override`) whenever the connection parameters
         * change. The ring can ask for a slow interval by itself. At 100 Hz a slow link cannot carry the
         * stream, the ring's tick stalls on sending and its 32-sample FIFO overflows. While streaming,
         * the app asks for the fast interval again.
         */
        @Suppress("unused")
        fun onConnectionUpdated(g: BluetoothGatt, interval: Int, latency: Int, timeout: Int, status: Int) {
            intervalMs = interval * 1.25
            Log.i(TAG, "$name link interval ${interval * 1.25} ms, latency $latency, timeout ${timeout * 10} ms (status $status)")
            val now = SystemClock.elapsedRealtime()
            if (wantFast && interval > 12 && now - lastFastAsk > 1000) {        //slower than 15 ms
                lastFastAsk = now
                slowEvents++
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
            }
        }
    }

    @Volatile private var wantFast = false
    @Volatile private var lastFastAsk = 0L
    /** Current connection interval in ms (null until Android reports one). */
    @Volatile override var intervalMs: Double? = null
        private set
    /** Times the link was found slow while streaming and the fast interval was asked for again. */
    @Volatile override var slowEvents = 0
        private set

    private fun deliver(c: BluetoothGattCharacteristic, value: ByteArray) {
        if (c.uuid != Uuids.UART_NOTIFY) return
        val t = SystemClock.elapsedRealtimeNanos()
        try { onPacket(value.copyOf(), t) } catch (e: Exception) { Log.w(TAG, "$name packet handler: $e") }
    }

    /**
     * Connect and get ready. [autoConnect] = wait for the ring's next advertisement.
     * Gives up early when [cancel] says so or Bluetooth is switched off (a request made around
     * a Bluetooth restart is dead and would otherwise sit there until the timeout).
     */
    fun open(timeoutMs: Long, autoConnect: Boolean, cancel: () -> Boolean) {
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) throw LinkLostException("Bluetooth is off")
        synchronized(lock) { setup = 1; setupError = "" }
        val t0 = System.currentTimeMillis()
        val g = device.connectGatt(ctx, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw LinkLostException("could not start a connection")
        gatt = g
        var abort = ""
        synchronized(lock) {
            while (setup == 1) {
                val left = timeoutMs - (System.currentTimeMillis() - t0)
                if (left <= 0) break
                if (cancel()) { abort = "stopped"; break }
                if (!adapter.isEnabled) { abort = "Bluetooth was switched off"; break }
                lock.wait(minOf(left, 250L))
            }
        }
        if (setup != 2) {
            val why = when {
                setup == -1 -> setupError
                abort.isNotEmpty() -> abort
                else -> "no connection within ${timeoutMs / 1000} s"
            }
            close()
            throw LinkLostException(why)
        }
        Log.i(TAG, "$name connected in ${System.currentTimeMillis() - t0} ms (autoConnect=$autoConnect)")
    }

    /** Run one GATT operation and wait for its callback. */
    private fun op(what: String, start: (BluetoothGatt) -> Boolean): Int {
        synchronized(opLock) {
            val g = gatt
            if (!connected || g == null) throw LinkLostException("$name is not connected")
            synchronized(lock) { opDone = false }
            var queued = false
            for (attempt in 0 until 100) {             //the stack can be busy for a moment
                queued = start(g)
                if (queued || !connected) break
                Thread.sleep(10)
            }
            if (!connected) throw LinkLostException("$name is not connected")
            if (!queued) throw LinkLostException("$name: the phone's Bluetooth did not accept the $what")
            synchronized(lock) {
                val until = System.currentTimeMillis() + 3000
                while (!opDone && System.currentTimeMillis() < until) lock.wait(100)
            }
            if (!connected) throw LinkLostException("$name is not connected")
            return if (opDone) opStatus else -2
        }
    }

    override fun write(packet: ByteArray) {
        val c = writeChar ?: throw LinkLostException("$name is not connected")
        op("write") { g ->
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION") c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION") c.value = packet
                @Suppress("DEPRECATION") g.writeCharacteristic(c)
            }
        }
    }

    override fun readText(service: UUID, characteristic: UUID): String? {
        val c = gatt?.getService(service)?.getCharacteristic(characteristic) ?: return null
        readValue = null
        return try {
            val status = op("read") { g -> g.readCharacteristic(c) }
            if (status == BluetoothGatt.GATT_SUCCESS) readValue?.toString(Charsets.UTF_8)?.trim('\u0000', ' ') else null
        } catch (e: LinkLostException) { throw e } catch (_: Exception) { null }
    }

    override fun rssi(): Int? = try {
        op("signal read") { g -> g.readRemoteRssi() }
        rssiValue
    } catch (e: LinkLostException) { null }

    override fun fastLink(on: Boolean) {
        wantFast = on
        lastFastAsk = SystemClock.elapsedRealtime()
        val g = gatt ?: return
        try {
            //balanced, not low power, while held: a low-power interval made the first bursts after Record late
            g.requestConnectionPriority(if (on) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        } catch (_: Exception) {}
    }

    override fun close() {
        connected = false
        downReported = true          //a close we asked for is not a drop
        val g = gatt
        gatt = null
        if (g != null) {
            try { g.disconnect() } catch (_: Exception) {}
            try { g.close() } catch (_: Exception) {}
        }
        opFinished(-1)
    }
}

@SuppressLint("MissingPermission")
class BleFactory(private val ctx: Context) : TransportFactory {
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    override fun connect(ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean,
                         onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit,
                         cancel: () -> Boolean): RingTransport {
        if (adapter == null || !adapter.isEnabled) throw LinkLostException("Bluetooth is off")
        val link = BleRingLink(ctx, adapter.getRemoteDevice(ref.address), ref.name, onPacket, onDown)
        link.open(timeoutMs, waitForAdvert, cancel)
        return link
    }
}

/** Finds advertising Colmi rings. */
@SuppressLint("MissingPermission")
class RingScanner(ctx: Context) {
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var cb: ScanCallback? = null

    fun start(onFound: (address: String, name: String, rssi: Int) -> Unit) {
        stop()
        val scanner = adapter?.bluetoothLeScanner ?: throw IllegalStateException("Bluetooth is off")
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val n = r.scanRecord?.deviceName ?: r.device.name ?: return
                if (Protocol.looksLikeRing(n)) onFound(r.device.address, n, r.rssi)
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        cb = callback
    }

    fun stop() {
        val c = cb ?: return
        try { adapter?.bluetoothLeScanner?.stopScan(c) } catch (_: Exception) {}
        cb = null
    }

    /**
     * Rings already paired with this phone (the QRing app pairs them). Android keeps such a ring
     * connected, and a connected ring does not advertise, so a scan never sees it. The app can
     * still open its own GATT link to it by address.
     */
    fun paired(): List<RingRef> = try {
        adapter?.bondedDevices.orEmpty().filter { Protocol.looksLikeRing(it.name) }.map { RingRef(it.address, it.name) }
    } catch (_: Exception) { emptyList() }
}
