package triple.recorder

/**
 * Shared by every engine. Android fails Bluetooth connections opened at the same moment
 * (status 133, seen on the Galaxy A26 with 7 Yost sensors), so the Yost sensors and the ring
 * open their links one at a time across the whole app. Once open, the links run side by side.
 */
object Radio {
    val connectLock = Any()
}
