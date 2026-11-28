package triple.recorder.ring

import android.content.SharedPreferences
import triple.recorder.EngineEvents
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** What the Hub would hear from the ring engine. */
class FakeEvents : EngineEvents {
    val lines = CopyOnWriteArrayList<String>()
    val alerts = CopyOnWriteArrayList<String>()
    val changes = AtomicInteger()
    override fun info(text: String) { lines.add("I $text") }
    override fun warning(text: String) { lines.add("W $text") }
    override fun changed() { changes.incrementAndGet() }
    override fun alert(text: String) { alerts.add(text); lines.add("A $text") }
}

/** In-memory SharedPreferences (the real one needs an Android Context). */
class FakePrefs : SharedPreferences {
    val map = ConcurrentHashMap<String, Any>()
    @Volatile var commits = 0

    private fun get(key: String?): Any? = key?.let { map[it] }
    override fun getAll(): MutableMap<String, *> = HashMap(map)
    override fun getString(key: String?, defValue: String?): String? = get(key) as? String ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = get(key) as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = get(key) as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = get(key) as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = get(key) as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = get(key) != null
    override fun edit(): SharedPreferences.Editor = Ed()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    private inner class Ed : SharedPreferences.Editor {
        private val put = HashMap<String, Any>()
        private val del = HashSet<String>()
        private var wipe = false
        private fun set(key: String?, v: Any?): SharedPreferences.Editor {
            if (key != null) { if (v == null) del.add(key) else put[key] = v }
            return this
        }
        override fun putString(key: String?, value: String?) = set(key, value)
        override fun putStringSet(key: String?, values: MutableSet<String>?) = set(key, values)
        override fun putInt(key: String?, value: Int) = set(key, value)
        override fun putLong(key: String?, value: Long) = set(key, value)
        override fun putFloat(key: String?, value: Float) = set(key, value)
        override fun putBoolean(key: String?, value: Boolean) = set(key, value)
        override fun remove(key: String?): SharedPreferences.Editor { if (key != null) del.add(key); return this }
        override fun clear(): SharedPreferences.Editor { wipe = true; return this }
        override fun commit(): Boolean { write(); commits++; return true }
        override fun apply() { write() }
        private fun write() {
            if (wipe) map.clear()
            for (k in del) map.remove(k)
            map.putAll(put)
        }
    }
}

/**
 * Wraps a [FakeRing] with the ring's heart-rate log commands: 16 01 asks for the setting
 * (reply 16 01 <1 on | 2 off> <interval min> <extra>), 16 02 <on/off> <interval> <extra> sets it,
 * 6A 01 00 stops a real-time measurement. Everything else goes to the fake ring.
 */
class HrRing(val ring: FakeRing) : TransportFactory {
    @Volatile var logOn = true
    @Volatile var interval = 30
    @Volatile var extra = 0
    /** Every heart-rate command written, as hex. */
    val writes = CopyOnWriteArrayList<String>()

    override fun connect(ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean,
                         onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit,
                         cancel: () -> Boolean): RingTransport {
        val inner = ring.connect(ref, timeoutMs, waitForAdvert, onPacket, onDown, cancel)
        return object : RingTransport by inner {
            override fun write(packet: ByteArray) {
                val c = packet[0].toInt() and 0xFF
                if (c != 0x16 && c != 0x6A) return inner.write(packet)
                if (!inner.connected) throw LinkLostException("fake: not connected")
                writes.add(Protocol.hex(packet))
                if (c == 0x16 && packet[1].toInt() == 0x01) {
                    onPacket(Protocol.packet(0x16, 0x01, if (logOn) 1 else 2, interval, extra), System.nanoTime())
                } else if (c == 0x16 && packet[1].toInt() == 0x02) {
                    logOn = packet[2].toInt() == 1
                    interval = packet[3].toInt() and 0xFF
                    extra = packet[4].toInt() and 0xFF
                    onPacket(Protocol.packet(0x16, 0x02, packet[2].toInt()), System.nanoTime())
                }
            }
            override fun readText(service: UUID, characteristic: UUID): String? = inner.readText(service, characteristic)
        }
    }
}
