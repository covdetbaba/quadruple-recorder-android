package triple.recorder.yost

/** One logged channel: a streamable command and, for the "by id" commands, the sensor id it reads. */
data class Slot(val cmd: Int, val param: Int? = null) {
    /** The form the sensor's log_slots setting takes, as the desktop suite writes it. */
    val text: String get() = if (param == null) "$cmd" else "$cmd:$param"

    companion object {
        fun parse(s: String): Slot? {
            val t = s.trim()
            if (t.isEmpty()) return null
            val parts = t.split(':')
            val cmd = parts[0].toIntOrNull() ?: return null
            return Slot(cmd, parts.getOrNull(1)?.toIntOrNull())
        }
        fun parseList(s: String): List<Slot> = s.split(',').mapNotNull { parse(it) }
        fun listText(slots: List<Slot>) = slots.joinToString(",") { it.text }
    }
}

/**
 * The channels that can be recorded on the sensor, named as the desktop suite names them
 * (the StreamableCommands names without "Get"). Only fixed-size outputs can go into a binary
 * log, so the date-time string and step-tracking records are not offered.
 */
object Channels {
    class Channel(val cmd: Int, val name: String, val idKind: String? = null)

    val TIMESTAMP = Slot(94)

    val ALL: List<Channel> = listOf(
        Channel(0, "Tared Orientation"),
        Channel(1, "Tared Orientation As Euler"),
        Channel(2, "Tared Orientation As Matrix"),
        Channel(3, "Tared Orientation As Axis Angle"),
        Channel(4, "Tared Orientation As Two Vector"),
        Channel(5, "Difference Quaternion"),
        Channel(6, "Untared Orientation"),
        Channel(7, "Untared Orientation As Euler"),
        Channel(8, "Untared Orientation As Matrix"),
        Channel(9, "Untared Orientation As Axis Angle"),
        Channel(10, "Untared Orientation As Two Vector"),
        Channel(11, "Tared Orientation As Two Vector Sensor Frame"),
        Channel(12, "Untared Orientation As Two Vector Sensor Frame"),
        Channel(13, "Primary Barometer Pressure"),
        Channel(14, "Primary Barometer Altitude"),
        Channel(15, "Barometer Altitude By Id", "baro"),
        Channel(16, "Barometer Pressure By Id", "baro"),
        Channel(17, "Heading"),
        Channel(32, "All Primary Normalized Data"),
        Channel(33, "Primary Normalized Gyro Rate"),
        Channel(34, "Primary Normalized Accel Vec"),
        Channel(35, "Primary Normalized Mag Vec"),
        Channel(37, "All Primary Corrected Data"),
        Channel(38, "Primary Corrected Gyro Rate"),
        Channel(39, "Primary Corrected Accel Vec"),
        Channel(40, "Primary Corrected Mag Vec"),
        Channel(41, "Primary Global Linear Accel"),
        Channel(42, "Primary Local Linear Accel"),
        Channel(43, "Temperature Celsius"),
        Channel(44, "Temperature Fahrenheit"),
        Channel(45, "Motionless Confidence Factor"),
        Channel(46, "Temperature Celsius By Id", "temperature sensor"),
        Channel(47, "Temperature Fahrenheit By Id", "temperature sensor"),
        Channel(51, "Normalized Gyro Rate", "gyro"),
        Channel(52, "Normalized Accel Vec", "accel"),
        Channel(53, "Normalized Mag Vec", "mag"),
        Channel(54, "Corrected Gyro Rate", "gyro"),
        Channel(55, "Corrected Accel Vec", "accel"),
        Channel(56, "Corrected Mag Vec", "mag"),
        Channel(63, "Date Time"),
        Channel(65, "Raw Gyro Rate", "gyro"),
        Channel(66, "Raw Accel Vec", "accel"),
        Channel(67, "Raw Mag Vec", "mag"),
        Channel(200, "Battery Current"),
        Channel(201, "Battery Voltage"),
        Channel(202, "Battery Percent"),
        Channel(203, "Battery Status"),
        Channel(214, "Gps Active State"),
        Channel(215, "Gps Coord"),
        Channel(216, "Gps Altitude"),
        Channel(217, "Gps Fix State"),
        Channel(218, "Gps Hdop"),
        Channel(219, "Gps Satellites"),
        Channel(238, "Led Color"),
        Channel(250, "Button State"),
    )

    /** The desktop suite allows 16 slots. The timestamp always takes the first. */
    const val MAX_SLOTS = 16

    fun byCmd(cmd: Int): Channel? = ALL.firstOrNull { it.cmd == cmd }
    fun name(slot: Slot): String {
        val c = byCmd(slot.cmd) ?: return if (slot.cmd == 94) "Timestamp" else "Command ${slot.cmd}"
        return if (c.idKind != null) "${c.name} (${c.idKind} ${slot.param ?: "?"})" else c.name
    }
    /** Problems that would make the sensor refuse the list, in words, or an empty list if the list is fine. */
    fun problems(slots: List<Slot>): List<String> {
        val out = ArrayList<String>()
        if (slots.none { it.cmd != 94 }) out.add("Choose at least one channel besides the timestamp.")
        if (slots.size > MAX_SLOTS) out.add("At most ${MAX_SLOTS - 1} channels are allowed besides the timestamp.")
        for (s in slots) {
            val c = byCmd(s.cmd)
            if (s.cmd != 94 && c == null) out.add("Command ${s.cmd} cannot be recorded.")
            if (c?.idKind != null && s.param == null) out.add("${c.name} requires a component id (${c.idKind}).")
        }
        return out
    }
}
