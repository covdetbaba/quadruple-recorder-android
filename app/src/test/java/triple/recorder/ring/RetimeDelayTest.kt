package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * The arrival delay behind the fitted timeline tells a starved link: the ring's send queue holds about
 * 2.5 s, so a longer delay means it overflowed (seen on the phone with 13 other Bluetooth links held).
 */
class RetimeDelayTest {
    private val header = "time_iso,unix_ms,t_s,x_g,y_g,z_g,mag_g,roll_deg,pitch_deg,still,x_counts,y_counts,z_counts,link,seq,slot,rx_t_s"

    /** 60 s at 100 Hz in 0.104 s ticks. Between [slowFrom] and [slowTo] the link delivers only half the ticks' worth. */
    private fun csv(slowFrom: Double, slowTo: Double): File {
        val sb = StringBuilder(header).append('\n')
        var seq = 0L
        var t = 0.0
        var backlog = 0.0                 //seconds of samples waiting in the ring
        var produced = 0L
        while (t < 60.0) {
            t += 0.104
            val due = (t * 100.0).toLong()
            val fresh = due - produced
            produced = due
            backlog += fresh / 100.0
            //a healthy link sends everything each tick, whereas a starved one sends only half a tick's worth
            val send = if (t in slowFrom..slowTo) minOf(backlog, 0.052) else backlog
            backlog -= send
            val n = Math.round(send * 100.0)
            val rx = t + 0.02
            repeat(n.toInt()) {
                seq++
                sb.append(String.format(Locale.US, "x,%d,%.3f,0.1,0.2,1.0,1.02,0.0,0.0,1,1,2,8192,1,%d,%d,%.3f\n",
                    (rx * 1000).toLong(), rx, seq, seq % 82, rx))
            }
        }
        val f = Files.createTempFile("accel", ".csv").toFile()
        f.writeText(sb.toString())
        return f
    }

    @Test fun aHealthyLinkHasSmallDelays() {
        val f = csv(-1.0, -1.0)
        val d = DoubleArray(1)
        val segs = Retime.run(f, 0L, 100.0, d)
        assertEquals(1, segs.size)
        assertTrue("delay ${d[0]}", d[0] < 0.3)
        assertTrue(verdict(6000, true, 0, 0, segs.size, 0, 1, d[0]).lossless == true)
        f.delete()
    }

    @Test fun aStarvedLinkOverflowsTheQueue() {
        //10 s at half speed: the backlog grows to about 5 s, with no arrival pause over 1.3 s
        val f = csv(20.0, 30.0)
        val d = DoubleArray(1)
        val segs = Retime.run(f, 0L, 100.0, d)
        assertEquals("one segment: no pause, no jump in seq", 1, segs.size)
        assertTrue("delay ${d[0]}", d[0] > QUEUE_S)
        val v = verdict(6000, true, 0, 0, segs.size, 0, 1, d[0])
        assertFalse(v.lossless == true)
        assertTrue(v.problems.any { it.contains("send queue") })
        f.delete()
    }
}
