package triple.recorder.ring

import java.util.UUID

/** One ring as found by the scanner. */
data class RingRef(val address: String, val name: String)

class LinkLostException(msg: String) : Exception(msg)

/** An open link to one ring. Packets arrive through the callback given to [TransportFactory.connect]. */
interface RingTransport {
    val connected: Boolean
    /** Send one 16-byte command. Throws [LinkLostException] when the link is down. */
    fun write(packet: ByteArray)
    /** Read a text characteristic (firmware, hardware). Returns null if the ring does not have it. */
    fun readText(service: UUID, characteristic: UUID): String?
    /** Signal strength in dBm, or null. */
    fun rssi(): Int?
    /** Short connection interval for streaming (true) or a power-saving one while the link is only held (false). */
    fun fastLink(on: Boolean) {}
    /** Connection interval in ms as last reported by Android, or null. */
    val intervalMs: Double? get() = null
    /** Times the link was found slow while streaming and the fast interval was asked for again. */
    val slowEvents: Int get() = 0
    fun close()
}

interface TransportFactory {
    /**
     * Connect to the ring. [onPacket] gets every notification with the phone's receive time
     * (elapsed-realtime nanoseconds). [onDown] is called once when the link drops by itself.
     * [waitForAdvert] = keep waiting until the ring advertises again (used for reconnects).
     * [cancel] is polled while waiting. True ends the wait at once (Stop pressed).
     */
    fun connect(ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean,
                onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit,
                cancel: () -> Boolean = { false }): RingTransport
}

object Uuids {
    val UART_SERVICE: UUID = UUID.fromString("6e40fff0-b5a3-f393-e0a9-e50e24dcca9e")
    val UART_WRITE: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    val UART_NOTIFY: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    val DEVICE_INFO: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val FIRMWARE: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
    val HARDWARE: UUID = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}
