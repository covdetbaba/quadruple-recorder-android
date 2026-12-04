package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * A pause in the arrivals (Bluetooth busy) with the samples queued and sent afterwards is not a gap: one
 * segment, evenly timed. Seen on the phone with Stage H firmware: a 2.1 s pause, then the backlog in a burst.
 * A pause after which the samples sit on a later timeline (lost at the source, seq still stepping by one) is a gap.
 */
class RetimePauseTest {
    private val header = "time_iso,unix_ms,t_s,x_g,y_g,z_g,mag_g,roll_deg,pitch_deg,still,x_counts,y_counts,z_counts,link,seq,slot,rx_t_s"

    /**
     * 60 s at [chipHz], with packets of 2 samples sent as produced, except between [pauseFrom] and [pauseTo] when
     * nothing arrives. Afterwards the backlog comes at [catchUp] packets per second. [lostAtPause] samples are
     * dropped at the source during the pause without a jump in seq.
     */
    private fun csv(chipHz: Double, pauseFrom: Double, pauseTo: Double, catchUp: Double, lostAtPause: Int): File {
        val sb = StringBuilder(header).append('\n')
        var seq = 0L
        val queue = ArrayDeque<Double>()          //production time of each queued sample
        var produced = 0L
        var t = 0.0
        var dropped = 0
        var sendCredit = 0.0
        while (t < 60.0) {
            t += 0.005
            while (produced < (t * chipHz).toLong()) {
                produced++
                val pt = produced / chipHz
                if (pt in pauseFrom..pauseTo && dropped < lostAtPause) { dropped++; continue }
                queue.addLast(pt)
            }
            if (t in pauseFrom..pauseTo) continue
            //normal: everything produced goes out within a few ms. Catching up: catchUp packets per second
            sendCredit += catchUp * 0.005
            while (queue.size >= 2 && (queue.first() > t - 0.02 || sendCredit >= 1.0)) {
                if (queue.first() <= t - 0.02) sendCredit -= 1.0
                repeat(2) {
                    queue.removeFirst()
                    seq++
                    sb.append(String.format(Locale.US, "x,%d,%.3f,0.1,0.2,1.0,1.02,0.0,0.0,1,1,2,8192,1,%d,%d,%.3f\n",
                        (t * 1000).toLong(), t, seq, seq % 82, t))
                }
            }
            if (sendCredit > 2.0) sendCredit = 2.0
        }
        val f = Files.createTempFile("accel", ".csv").toFile()
        f.writeText(sb.toString())
        return f
    }

    private fun times(f: File) = f.readLines().drop(1).map { it.split(',')[2].toDouble() }

    @Test fun aBluetoothPauseWithTheSamplesQueuedIsOneSegment() {
        val f = csv(99.79, 30.0, 32.1, 80.0, 0)
        val d = DoubleArray(1)
        val segs = Retime.run(f, 0L, 100.0, d)
        assertEquals("one segment: nothing was lost", 1, segs.size)
        assertEquals(99.79, segs[0].rateHz, 0.05)
        val t = times(f)
        val steps = t.zipWithNext { a, b -> b - a }
        assertTrue("evenly timed: ${steps.minOrNull()} .. ${steps.maxOrNull()}", steps.all { it in 0.0085..0.0115 })
        assertTrue(verdict(t.size, true, 0, 0, segs.size, 0, 1, d[0]).lossless == true)
        f.delete()
    }

    @Test fun samplesLostAtTheSourceDuringAPauseSplitTheRecording() {
        //half a second of samples lost while the link was paused, seq stepping by one throughout
        val f = csv(99.79, 30.0, 32.1, 80.0, 50)
        val segs = Retime.run(f, 0L, 100.0)
        assertEquals("the timeline after the pause is 0.5 s later: a gap", 2, segs.size)
        f.delete()
    }
}
