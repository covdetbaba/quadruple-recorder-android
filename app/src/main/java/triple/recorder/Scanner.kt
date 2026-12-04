package triple.recorder

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context

/**
 * One Bluetooth LE scan for every device type: each advertising device with a name is offered to
 * the engines (for example Yost sensors, whose names start with "YL-TSS-", and Colmi rings), and each
 * engine keeps the devices that belong to it.
 */
@SuppressLint("MissingPermission")
class Scanner(ctx: Context) {
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var cb: ScanCallback? = null

    val bluetoothOn: Boolean get() = try { adapter?.isEnabled == true } catch (_: Exception) { false }

    fun start(onFound: (address: String, name: String, rssi: Int) -> Unit, onFailed: (Int) -> Unit = {}) {
        stop()
        val scanner = adapter?.bluetoothLeScanner ?: throw IllegalStateException("Bluetooth is off")
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val n = r.scanRecord?.deviceName ?: r.device.name ?: return
                onFound(r.device.address, n, r.rssi)
            }
            override fun onScanFailed(errorCode: Int) { onFailed(errorCode) }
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
