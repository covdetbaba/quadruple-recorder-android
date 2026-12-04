package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

/** The saving progress lines: several finish threads write at once and no line may be lost. */
class ProgressLinesTest {
    @Test fun parallelFinishThreadsKeepEveryLastLine() {
        //the watch reports about every 1 % while the phone and the ring finish next to it
        val p = ProgressLines()
        val n = 20_000
        val kinds = listOf(Kind.YOST, Kind.WATCH, Kind.RING, Kind.PHONE)
        val gate = CyclicBarrier(kinds.size)
        val workers = kinds.map { k ->
            thread(name = "finish-${k.folder}") {
                gate.await()
                for (i in 0 until n) p.set(k, "step $i")
                p.set(k, "done")
            }
        }
        workers.forEach { it.join() }
        //a lost update would leave a kind on an old step, or drop it from the map
        for (k in kinds) assertEquals("$k", "done", p.map[k])
        assertEquals(kinds.size, p.map.size)
    }

    @Test fun clearEmptiesTheLines() {
        val p = ProgressLines()
        assertTrue(p.map.isEmpty())
        p.set(Kind.WATCH, "fetching 37 %")
        assertEquals("fetching 37 %", p.map[Kind.WATCH])
        p.set(Kind.WATCH, "done")
        assertEquals(mapOf(Kind.WATCH to "done"), p.map)
        p.clear()
        assertTrue(p.map.isEmpty())
    }
}
