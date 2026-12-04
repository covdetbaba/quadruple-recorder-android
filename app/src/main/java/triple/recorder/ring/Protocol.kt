package triple.recorder.ring

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Colmi ring command protocol (R02 / COLMI Ring 2), pure Kotlin so it can be tested on the PC.
 *
 * Every packet is 16 bytes: [command, 14 data bytes, checksum], checksum = sum of bytes 0..14 & 0xFF.
 * Raw sensor mode: A1 04 on, A1 02 off. The ring then sends, about once per second,
 * A1 01 (SpO2 raw), A1 02 (PPG), A1 03 (accelerometer) and on RT12 firmware A1 05 (unknown).
 * A1 FF = refused (the ring does this while it is charging). 03 = battery reply.
 */
object Protocol {
    const val CMD_BATTERY = 0x03
    const val CMD_RAW = 0xA1
    /** Size of the ring's accelerometer buffer in samples (492 bytes / 6). */
    const val RING_SLOTS = 82
    /** The accelerometer's output rate inside the ring (LIS2DW12 set to 25 Hz by the firmware). */
    const val ODR_HZ = 25.0
    /** Stage B firmware sets the chip to 100 Hz while streaming. */
    const val STAGE_B_HZ = 100.0

    fun packet(vararg bytes: Int): ByteArray {
        require(bytes.size <= 15)
        val p = ByteArray(16)
        for ((i, b) in bytes.withIndex()) p[i] = b.toByte()
        p[15] = (p.take(15).sumOf { it.toInt() and 0xFF } and 0xFF).toByte()
        return p
    }

    val BATTERY = packet(CMD_BATTERY)
    val RAW_ON = packet(CMD_RAW, 0x04)
    /** Rates the patched firmware 1.00.99 accepts in the start command (CTRL1 codes, high-performance mode). */
    val RATE_CODES = linkedMapOf(12.5 to 0x24, 25.0 to 0x34, 50.0 to 0x44, 100.0 to 0x54)
    /** Start the raw stream asking for [rateHz] (stock and older patched firmware ignore the third byte). */
    fun rawOn(rateHz: Double): ByteArray = packet(CMD_RAW, 0x04, RATE_CODES[rateHz] ?: 0x54)
    /** Firmware that takes the rate from the start command. */
    /** Patched firmware that obeys the rate byte of A1 04: Stage B3 (1.00.99) and Stage C (1.01.01). */
    fun rateSelectable(fw: String?) = fw != null && (fw.contains("_1.00.99_") || readvertises(fw))
    /** Stage C/C2 firmware advertises again after any lost link, so the ring comes back without its charger. */
    fun readvertises(fw: String?) = fw != null && patchedMinor(fw)?.let { it % 2 == 1 } == true

    /**
     * The project's patched images from Stage C on are 1.01.NN with NN odd (1.01.01 .. 1.01.13 = Stage G, 1.01.15 = Stage H,
     * and so on). The even ones are recovery images with the stock code. Null when the version is not 1.01.NN.
     */
    fun patchedMinor(fw: String): Int? = Regex("""_1\.01\.(\d\d)_""").find(fw)?.groupValues?.get(1)?.toIntOrNull()
    /** How long to wait before asking for the charger: the ring reconnects by itself within about a minute. */
    fun silentAlertMs(fw: String?, setting: Long) = if (readvertises(fw)) maxOf(setting, 90_000L) else setting
    val RAW_OFF = packet(CMD_RAW, 0x02)
    /** The firmware's full stop of raw mode: also clears its "raw mode on" byte, which otherwise keeps the ring
     *  from advertising after a later lost link (stock, A2, B, B3 firmware). */
    val RAW_STOP = packet(CMD_RAW, 0x05)

    fun checksumOk(p: ByteArray): Boolean =
        p.size == 16 && (p.take(15).sumOf { it.toInt() and 0xFF } and 0xFF) == (p[15].toInt() and 0xFF)

    /** Accelerometer packing. */
    enum class Layout(val countsPerG: Double, val label: String) {
        /** COLMI Ring 2 (RT12 firmware): signed 16-bit, high byte first. Checked against gravity: 1.005 g at rest. */
        INT16(8192.0, "int16 (RT12)"),
        /** R02 firmware: 12-bit two's complement, high byte then low nibble. */
        R02(512.0, "12-bit (R02)");

        fun axis(hi: Int, lo: Int): Int = when (this) {
            INT16 -> { val v = (hi shl 8) or lo; if (v and 0x8000 != 0) v - 65536 else v }
            R02 -> { val v = (hi shl 4) or (lo and 0x0F); if (v and 0x800 != 0) v - 4096 else v }
        }

        companion object {
            fun forFirmware(fw: String?, hw: String?): Layout =
                if ("${fw ?: ""} ${hw ?: ""}".uppercase().contains("RT12")) INT16 else R02
        }
    }

    sealed class Reply {
        data class Battery(val percent: Int, val charging: Boolean) : Reply()
        /**
         * Raw counts. RT12: x, y, z = bytes 2-3, 4-5, 6-7, the accelerometer chip's own axes (read from the
         * firmware: the packet copies the chip's OUT_X, OUT_Y, OUT_Z). R02: x = bytes 6-7, y = 2-3, z = 4-5
         * (the naming used by the open-source R02 tools).
         */
        data class Accel(val x: Int, val y: Int, val z: Int) : Reply()
        /**
         * Stage A firmware (RT12CR2 1.00.91): two consecutive buffered samples. [slot] = position of the first
         * one in the ring's 82-sample buffer. The second is slot + 1 (mod 82). Packets overlap, so they are de-duplicated by slot.
         */
        data class AccelPair(val slot: Int, val a: Accel, val b: Accel,
                             val nominalHz: Double = ODR_HZ, val foreign: Boolean = false) : Reply()
        data class Ppg(val value: Int, val max: Int, val min: Int, val diff: Int) : Reply()
        data class Spo2(val value: Int, val max: Int, val min: Int, val diff: Int) : Reply()
        object Refused : Reply()
        data class Other(val cmd: Int, val sub: Int) : Reply()
        object Bad : Reply()
    }

    fun parse(p: ByteArray, layout: Layout): Reply {
        if (!checksumOk(p)) return Reply.Bad
        val b = IntArray(16) { p[it].toInt() and 0xFF }
        return when (b[0]) {
            CMD_BATTERY -> Reply.Battery(b[1], b[2] != 0)
            CMD_RAW -> when (b[1]) {
                0x03 -> if (layout == Layout.INT16) Reply.Accel(layout.axis(b[2], b[3]), layout.axis(b[4], b[5]), layout.axis(b[6], b[7]))
                        else Reply.Accel(layout.axis(b[6], b[7]), layout.axis(b[2], b[3]), layout.axis(b[4], b[5]))
                //Stage A2 (1.00.93): every new sample once, whole pairs at even slots, little-endian.
                //Stage B (1.00.95): the same at 100 Hz. 0x17 = the firmware had changed the chip setup (drop)
                0x14, 0x16, 0x17 -> if (b[2] % 6 != 0 || b[2] / 3 >= RING_SLOTS) Reply.Bad
                        else Reply.AccelPair(b[2] / 3,
                            Reply.Accel(Layout.INT16.axis(b[4], b[3]), Layout.INT16.axis(b[6], b[5]), Layout.INT16.axis(b[8], b[7])),
                            Reply.Accel(Layout.INT16.axis(b[10], b[9]), Layout.INT16.axis(b[12], b[11]), Layout.INT16.axis(b[14], b[13])),
                            if (b[1] == 0x14) ODR_HZ else STAGE_B_HZ, b[1] == 0x17)
                0x13 -> if (b[2] % 3 != 0 || b[2] / 3 >= RING_SLOTS) Reply.Bad
                        else Reply.AccelPair(b[2] / 3,
                            Reply.Accel(Layout.INT16.axis(b[3], b[4]), Layout.INT16.axis(b[5], b[6]), Layout.INT16.axis(b[7], b[8])),
                            Reply.Accel(Layout.INT16.axis(b[9], b[10]), Layout.INT16.axis(b[11], b[12]), Layout.INT16.axis(b[13], b[14])))
                0x02 -> Reply.Ppg((b[2] shl 8) or b[3], (b[4] shl 8) or b[5], (b[6] shl 8) or b[7], (b[8] shl 8) or b[9])
                0x01 -> Reply.Spo2((b[2] shl 8) or b[3], b[5], b[7], b[9])
                0xFF -> Reply.Refused
                else -> Reply.Other(b[0], b[1])
            }
            else -> Reply.Other(b[0], b[1])
        }
    }

    /** Acceleration in g plus tilt from gravity. Tilt is only right when the ring is nearly still. */
    data class Motion(val xg: Double, val yg: Double, val zg: Double) {
        val mag = sqrt(xg * xg + yg * yg + zg * zg)
        val rollDeg = Math.toDegrees(atan2(yg, zg))
        val pitchDeg = Math.toDegrees(atan2(-xg, hypot(yg, zg)))
        /** |a| within 0.1 g of 1 g: the ring is nearly still, so roll and pitch can be trusted. */
        val still = kotlin.math.abs(mag - 1.0) < 0.1
    }

    fun motion(a: Reply.Accel, layout: Layout, countsPerG: Double = layout.countsPerG) =
        Motion(a.x / countsPerG, a.y / countsPerG, a.z / countsPerG)

    fun hex(p: ByteArray) = p.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    val NAME_PREFIXES = listOf("COLMI", "R02", "R03", "R06", "R09", "R10", "R11", "R12")
    fun looksLikeRing(name: String?) = name != null && NAME_PREFIXES.any { name.uppercase().startsWith(it) }
}
