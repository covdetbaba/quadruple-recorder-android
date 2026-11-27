package modal.field.yost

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
import android.util.Log
import java.util.UUID

/**
 * One sensor's Bluetooth LE link (Nordic UART service, as used by the desktop suite).
 * Android allows one GATT operation at a time per link, so every write waits for its callback.
 */
@SuppressLint("MissingPermission")
class BleLink(private val ctx: Context, private val device: BluetoothDevice, override val name: String) : Transport {
    companion object {
        val SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val RX: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")   //phone -> sensor
        val TX: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")   //sensor -> phone
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val TAG = "TSS3"
        /** Interval asked of a held idle link (see Transport.idle); the Yost engine sets it from the settings. */
        @Volatile var idlePriority = BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
    }

    override val rx = RxBuffer()
    @Volatile override var connected = false
        private set
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var rxChar: BluetoothGattCharacteristic? = null
    @Volatile private var txChar: BluetoothGattCharacteristic? = null
    @Volatile var mtu = 23
        private set
    private val lock = Object()
    @Volatile private var setup = 0            //1 connecting, 2 ready, -1 failed
    @Volatile private var setupError = ""
    @Volatile private var writeDone = false

    private fun failSetup(g: BluetoothGatt, why: String) {
        if (g !== gatt) return
        synchronized(lock) { if (setup == 1) { setup = -1; setupError = why }; lock.notifyAll() }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gatt != null && g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                //Balanced, not high: links are held for minutes next to the ring's 100 Hz stream,
                //which needs the radio time. Downloads ask for high priority themselves (fast()).
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) } catch (_: Exception) {}
                if (!g.discoverServices()) failSetup(g, "service discovery did not start")
            } else {
                connected = false
                failSetup(g, "disconnected (status $status)")
                rx.poke()
                synchronized(lock) { writeDone = true; lock.notifyAll() }
                Log.i(TAG, "$name link down, status $status")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(SERVICE)
            val rxc = svc?.getCharacteristic(RX)
            val txc = svc?.getCharacteristic(TX)
            if (status != BluetoothGatt.GATT_SUCCESS || rxc == null || txc == null) {
                failSetup(g, "sensor service not found (status $status)"); return
            }
            rxChar = rxc; txChar = txc
            if (!g.requestMtu(247)) enableNotifications(g)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this@BleLink.mtu = mtu
            enableNotifications(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connected = true
                synchronized(lock) { setup = 2; lock.notifyAll() }
            } else failSetup(g, "notifications refused (status $status)")
        }

        @Deprecated("Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) c.value?.let { rx.append(it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            rx.append(value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            synchronized(lock) { writeDone = true; lock.notifyAll() }
        }
    }

    private fun enableNotifications(g: BluetoothGatt) {
        val tx = txChar ?: return failSetup(g, "no notify characteristic")
        g.setCharacteristicNotification(tx, true)
        val d = tx.getDescriptor(CCCD) ?: return failSetup(g, "no notification descriptor")
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
        if (!ok) failSetup(g, "could not enable notifications")
    }

    /** Connect and get ready to talk. Throws LinkLostException on failure. */
    fun open(timeoutMs: Long) {
        close()
        rx.clear()
        synchronized(lock) { setup = 1; setupError = "" }
        val t0 = System.currentTimeMillis()
        val g = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw LinkLostException("$name: could not start a connection")
        gatt = g
        synchronized(lock) {
            while (setup == 1) {
                val left = timeoutMs - (System.currentTimeMillis() - t0)
                if (left <= 0) break
                lock.wait(minOf(left, 500L))
            }
        }
        if (setup != 2) {
            val why = if (setup == -1) setupError else "no answer within ${timeoutMs / 1000} s"
            close()
            throw LinkLostException("$name: $why")
        }
        Log.i(TAG, "$name connected in ${System.currentTimeMillis() - t0} ms, mtu $mtu")
    }

    override fun reconnect(timeoutMs: Long) {
        val t0 = System.currentTimeMillis()
        var attempt = 0
        var last: Exception? = null
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            attempt++
            try {
                open(minOf(30_000L, maxOf(5_000L, timeoutMs - (System.currentTimeMillis() - t0))))
                return
            } catch (e: LinkLostException) {
                last = e
                Thread.sleep(minOf(2000L * attempt, 10_000L))
            }
        }
        throw LinkLostException(last?.message ?: "$name: could not reconnect")
    }

    override fun idle() {
        val g = gatt ?: return
        if (!connected) return
        try {
            val ok = g.requestConnectionPriority(idlePriority)
            Log.i(TAG, "$name connection priority ${if (idlePriority == BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER) "low power" else "balanced"} (idle): ${if (ok) "asked" else "refused"}")
        } catch (e: Exception) {
            Log.i(TAG, "$name connection priority change failed: ${e.message}")
        }
    }

    /** High priority only while a download runs; a weak link that misses the change drops and is reconnected. */
    override fun fast(on: Boolean) {
        val g = gatt ?: return
        if (!connected) return
        try {
            val ok = g.requestConnectionPriority(
                if (on) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            Log.i(TAG, "$name connection priority ${if (on) "high" else "balanced"}: ${if (ok) "asked" else "refused"}")
        } catch (e: Exception) {
            Log.i(TAG, "$name connection priority change failed: ${e.message}")
        }
    }

    override fun write(data: ByteArray) {
        val g = gatt
        val c = rxChar
        if (!connected || g == null || c == null) throw LinkLostException("$name is not connected")
        val chunk = maxOf(20, mtu - 3)
        var i = 0
        while (i < data.size) {
            val part = data.copyOfRange(i, minOf(data.size, i + chunk))
            synchronized(lock) { writeDone = false }
            var queued = false
            for (attempt in 0 until 100) {          //the stack can be busy for a moment
                queued = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(c, part, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    @Suppress("DEPRECATION")
                    c.value = part
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(c)
                }
                if (queued || !connected) break
                Thread.sleep(10)
            }
            if (!connected) throw LinkLostException("$name is not connected")
            if (!queued) throw LinkLostException("$name: the phone's Bluetooth would not accept a write")
            synchronized(lock) {
                val until = System.currentTimeMillis() + 3000
                while (!writeDone && System.currentTimeMillis() < until) lock.wait(100)
            }
            if (!connected) throw LinkLostException("$name is not connected")
            i += part.size
        }
    }

    fun close() {
        connected = false
        val g = gatt
        gatt = null
        if (g != null) {
            try { g.disconnect() } catch (_: Exception) {}
            try { g.close() } catch (_: Exception) {}
        }
        rx.poke()
    }
}

@SuppressLint("MissingPermission")
class BleFactory(private val ctx: Context) : LinkFactory {
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    override fun open(id: String, name: String, timeoutMs: Long): Transport {
        val link = BleLink(ctx, adapter.getRemoteDevice(id), name)
        link.open(timeoutMs)
        return link
    }
    override fun close(link: Transport) { (link as BleLink).close() }
}

/** Finds advertising TSS-3 sensors. */
@SuppressLint("MissingPermission")
class SensorScanner(ctx: Context) {
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var cb: ScanCallback? = null
    val running get() = cb != null

    fun start(onFound: (address: String, name: String, rssi: Int) -> Unit) {
        stop()
        val scanner = adapter?.bluetoothLeScanner ?: throw IllegalStateException("Bluetooth is off")
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val n = r.scanRecord?.deviceName ?: r.device.name ?: return
                if (n.startsWith("YL-TSS-")) onFound(r.device.address, n, r.rssi)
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
}
