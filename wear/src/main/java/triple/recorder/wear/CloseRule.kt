package triple.recorder.wear

import triple.recorder.link.WatchLink

/**
 * When the Close button may end the watch app. After Stop the phone still needs the app: for the stop clock
 * burst, the file transfer and DONE. A closed app answers none of them. So Close is off while a recording
 * runs or a file is being sent. While the last recording is still kept on the watch, a first tap only warns,
 * and a second tap within [CONFIRM_MS] closes.
 *
 * A wait based on the phone's last message would not do: the phone asks for the status every 2 s while its
 * screen is on, so that time is always fresh.
 */
object CloseRule {
    /** A second tap within this time after the warning closes the app. */
    const val CONFIRM_MS = 5000L

    /** Close can be tapped: no recording runs ([state]) and no file is being sent ([sending]). */
    fun enabled(state: Int, sending: Boolean): Boolean =
        state != WatchLink.RECORDING && state != WatchLink.STOPPING && !sending

    /** The warning of a first tap at [warnedAtMs] (elapsedRealtime, 0 = none) still holds at [nowMs]. */
    fun warned(warnedAtMs: Long, nowMs: Long): Boolean =
        warnedAtMs != 0L && nowMs >= warnedAtMs && nowMs - warnedAtMs <= CONFIRM_MS

    /** A tap at [nowMs] closes the app. [lastKept]: the file of the last recording is still on the watch. */
    fun closes(lastKept: Boolean, warnedAtMs: Long, nowMs: Long): Boolean = !lastKept || warned(warnedAtMs, nowMs)
}
