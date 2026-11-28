package triple.recorder

/**
 * Puts every device of a session on ONE grid: sample k at t = k / hz seconds, sample 0 at the moment every device
 * was recording (the same instant for all), from the files as recorded (raw/). Writes synced/. (Implementation follows.)
 */
object Synchronizer {
    /** What was written: grid start on the session clock, rows, rate, files, and lines for session.txt. */
    class Result(val startS: Double, val rows: Int, val hz: Double, val files: List<String>, val lines: String)

    fun run(sc: SessionContext, reports: List<EngineReport>, marks: List<Pair<Double, String>>, hz: Double, log: (String) -> Unit): Result? = null
}
