package triple.recorder.yost

/**
 * Checked download of one onboard data file (port of the desktop build's onboard_files.py).
 *
 * The file is read with fileReadBytes in chunks. A chunk is accepted only if every record's
 * 64-bit microsecond clock follows the previous one by one sample interval (within 20 %), and
 * each request re-reads the last record of the previous chunk, which must match byte for byte.
 * Short or damaged replies are read again with a smaller chunk. After a run of good chunks the
 * chunk grows again. A dropped link is re-established through recover() and the file reopened at
 * the same byte. Bytes that read back the same twice are what the file holds (e.g. a sample the
 * sensor itself skipped) and are kept as recorded.
 */
class DownloadError(msg: String) : Exception(msg)

class DownloadStats {
    var requests = 0; var short = 0; var damaged = 0; var errors = 0; var reconnects = 0
    var smallestChunk = Int.MAX_VALUE
    val retried get() = short + damaged + errors
}

object Download {
    const val DEFAULT_CHUNK_RECORDS = 40
    const val MIN_CHUNK_RECORDS = 2
    const val MAX_CHUNK_RECORDS = 80
    const val GROW_AFTER = 8
    var stallMs = 60_000L

    fun recordsLookValid(chunk: ByteArray, recSize: Int, intervalUs: Long, prevTs: Long?): Pair<Boolean, Long?> {
        if (chunk.isEmpty() || chunk.size % recSize != 0) return false to null
        val lo = intervalUs * 0.8
        val hi = intervalUs * 1.2
        var prev = prevTs
        var off = 0
        while (off < chunk.size) {
            val ts = Tss3.readU64(chunk, off)
            if (prev != null) {
                val step = (ts - prev).toDouble()
                if (step < lo || step > hi) return false to null
            }
            prev = ts
            off += recSize
        }
        return true to prev
    }

    /** The whole file in memory (tests, short files). */
    fun file(sensor: Tss3Sensor, path: String, recSize: Int, intervalUs: Long,
             progress: (Long, Long) -> Unit = { _, _ -> }, log: (String) -> Unit = {},
             recover: (Exception) -> Boolean = { false }, stats: DownloadStats = DownloadStats()): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fileTo(sensor, path, recSize, intervalUs, out, progress, log, recover, stats)
        return out.toByteArray()
    }

    /**
     * Download into [sink] and return the number of bytes written. The last accepted record is
     * held back until the next chunk (or the final check) confirms it, because that is the only
     * record a later read can still correct. Everything before it goes to the sink at once, so a
     * long recording never has to fit in memory.
     *
     * @param recover called when a request fails. It returns true if it re-established a dropped
     *                link and false if the link is fine. It throws if the sensor cannot be reached again.
     */
    fun fileTo(sensor: Tss3Sensor, path: String, recSize: Int, intervalUs: Long, sink: java.io.OutputStream,
               progress: (Long, Long) -> Unit = { _, _ -> }, log: (String) -> Unit = {},
               recover: (Exception) -> Boolean = { false }, stats: DownloadStats = DownloadStats()): Long {
        var perRequest = DEFAULT_CHUNK_RECORDS
        var goodStreak = 0
        stats.smallestChunk = minOf(stats.smallestChunk, perRequest)
        fun shrink() {
            perRequest = maxOf(MIN_CHUNK_RECORDS, perRequest / 2)
            stats.smallestChunk = minOf(stats.smallestChunk, perRequest)
            goodStreak = 0
        }
        fun reopen() {
            try { sensor.closeFile() } catch (e: LinkLostException) { throw e } catch (_: Exception) {}
            sensor.openFile(path)
        }
        fun afterFailure(e: Exception): Boolean {
            if (!recover(e)) return false
            stats.reconnects++
            while (true) {
                try { reopen(); return true }
                catch (e2: Exception) { if (!recover(e2)) throw e2; stats.reconnects++ }
            }
        }
        fun readExact(offset: Long, n: Int, first: Boolean): ByteArray {
            if (!first) sensor.drain(sensor.retryQuietMs, 3000)
            sensor.setCursor(offset)
            return sensor.fileReadBytes(n)
        }

        //Open and size the file
        var size: Long
        var openDeadline = System.currentTimeMillis() + stallMs
        while (true) {
            try { reopen(); size = sensor.fileRemaining(); break }
            catch (e: Exception) {
                if (afterFailure(e)) { openDeadline = System.currentTimeMillis() + stallMs; continue }
                if (System.currentTimeMillis() >= openDeadline) throw e
                sensor.drain(sensor.retryQuietMs * 2, 3000)
            }
        }
        val whole = size - size % recSize
        if (whole != size) log("$path: ${size % recSize} trailing byte(s) after the last whole record are ignored")
        var stored = ByteArray(0)          //the last record accepted (not yet in the sink), for the overlap check
        var offset = 0L
        var prevTs: Long? = null
        var stallReconnected = false

        while (offset < whole) {
            val overlap = if (offset > 0) recSize else 0
            var accepted: ByteArray? = null
            var acceptedLast: Long? = null
            var lastSeen: ByteArray? = null
            var overlapSeen: ByteArray? = null
            var attempt = -1
            var stallDeadline = System.currentTimeMillis() + stallMs
            while (System.currentTimeMillis() < stallDeadline) {
                attempt++
                val want = minOf(recSize.toLong() * perRequest, whole - offset).toInt()
                stats.requests++
                val data: ByteArray
                try {
                    data = readExact(offset - overlap, want + overlap, attempt == 0)
                } catch (e: Exception) {
                    stats.errors++
                    if (afterFailure(e)) { stallDeadline = System.currentTimeMillis() + stallMs; continue }
                    log("$path: the read at byte $offset failed (${e.javaClass.simpleName}) and is retried")
                    shrink()
                    try { sensor.drain(sensor.retryQuietMs * 2, 3000) } catch (e2: Exception) { if (afterFailure(e2)) stallDeadline = System.currentTimeMillis() + stallMs }
                    continue
                }
                if (data.size != want + overlap) { stats.short++; shrink(); continue }
                if (overlap > 0 && !data.copyOfRange(0, overlap).contentEquals(stored)) {
                    val head = data.copyOfRange(0, overlap)
                    if (overlapSeen != null && head.contentEquals(overlapSeen)) {
                        //Two reads agree with each other but not with the stored copy: it was the
                        //damaged one (it is still held back, so replacing it is enough)
                        stored = head
                        prevTs = Tss3.readU64(head)
                        log("$path: the record ending at byte $offset was re-read and corrected")
                    } else {
                        stats.damaged++
                        overlapSeen = head
                        shrink()
                        continue
                    }
                }
                val body = data.copyOfRange(overlap, data.size)
                val (ok, last) = recordsLookValid(body, recSize, intervalUs, prevTs)
                if (ok) { accepted = body; acceptedLast = last; break }
                if (lastSeen != null && body.contentEquals(lastSeen)) {
                    accepted = body
                    acceptedLast = Tss3.readU64(body, body.size - recSize)
                    log("$path: the irregular sample spacing near byte $offset is in the file itself and is kept as recorded")
                    break
                }
                stats.damaged++
                lastSeen = body
                shrink()
            }
            if (accepted == null) {
                if (!stallReconnected && afterFailure(LinkLostException("no usable reply for ${stallMs / 1000}s"))) {
                    stallReconnected = true
                    continue
                }
                throw DownloadError("$path: no usable reply for ${stallMs / 1000}s at byte $offset (${stats.requests} requests so far)")
            }
            stallReconnected = false
            if (stored.isNotEmpty()) sink.write(stored)
            sink.write(accepted, 0, accepted.size - recSize)
            stored = accepted.copyOfRange(accepted.size - recSize, accepted.size)
            prevTs = acceptedLast
            offset += accepted.size
            goodStreak++
            if (goodStreak >= GROW_AFTER) { perRequest = minOf(MAX_CHUNK_RECORDS, perRequest + 8); goodStreak = 0 }
            progress(offset, whole)
        }

        //The final record has no successor in the file: confirm it with a second read
        if (whole > 0) {
            var lastAgain: ByteArray? = null
            var attempt = -1
            var deadline = System.currentTimeMillis() + stallMs
            while (true) {
                attempt++
                if (System.currentTimeMillis() >= deadline) {
                    if (!stallReconnected && afterFailure(LinkLostException("no usable reply"))) {
                        stallReconnected = true; deadline = System.currentTimeMillis() + stallMs; continue
                    }
                    throw DownloadError("$path: could not confirm the last record")
                }
                val again = try { readExact(whole - recSize, recSize, attempt == 0) }
                            catch (e: Exception) { if (afterFailure(e)) deadline = System.currentTimeMillis() + stallMs; continue }
                if (again.contentEquals(stored)) break
                if (again.size == recSize && lastAgain != null && again.contentEquals(lastAgain)) {
                    stored = again
                    break
                }
                lastAgain = if (again.size == recSize) again else null
            }
            sink.write(stored)
        }
        sink.flush()
        try { sensor.closeFile() } catch (_: Exception) {}
        return whole
    }
}
