package dev.lodestone.companion.rtty

/**
 * The wall-clock and heap cost of one decode, measured in the host test. The brief asks the report to state
 * the figures the test measured, so the timing test records them and the report reads them from here.
 *
 * The measured cost is the heap the decode grows by and the wall time it takes. The heap is read after a
 * reclaim, so a quiet JVM reports a delta that is not negative. Android's jar has no
 * `java.lang.management` and its `Debug.threadCpuTimeNanos` is not mocked on the host, so no CPU figure is
 * claimed; the report says so instead of inventing one.
 */
data class RttyTiming(
    /** Wall clock milliseconds for the decode. */
    val wallMillis: Long,
    /** Heap bytes in use after the decode, above the heap in use before it. */
    val heapBytes: Long? = null,
) {
    companion object {
        /** A measured decode: wall clock and the heap it grew by. */
        fun measure(block: () -> Unit): RttyTiming {
            val runtime = Runtime.getRuntime()
            val heapBefore = heapBytes(runtime)
            val start = System.nanoTime()
            block()
            val wall = (System.nanoTime() - start) / 1_000_000
            val heapAfter = heapBytes(runtime)
            // A collection can finish between the two reads, so a small negative delta is noise, not growth.
            val grown = if (heapBefore == null || heapAfter == null) null else (heapAfter - heapBefore).coerceAtLeast(0)
            return RttyTiming(wall, grown)
        }

        /** The measured figures as one report line, CPU left out because no runtime here exposes it. */
        fun reportLine(t: RttyTiming): String =
            "rtty decode ${t.wallMillis} ms wall, heap ${t.heapBytes ?: "unavailable"} bytes (approximate change after GC), cpu unavailable"

        /**
         * The heap in use after a reclaim. A single `System.gc()` can leave a collector to run later, so the
         * read is repeated until it settles; the caller's delta is then the decode's own growth.
         */
        private fun heapBytes(runtime: Runtime): Long? = runCatching {
            var previous = -1L
            var used = -1L
            repeat(4) {
                System.gc()
                Thread.sleep(5)
                used = runtime.totalMemory() - runtime.freeMemory()
                if (used == previous) return@runCatching used
                previous = used
            }
            used
        }.getOrNull()

        /** The wall-clock figure as it appears in the report. */
        fun wallMillisOf(t: RttyTiming): Long = t.wallMillis

        /** The heap figure as it appears in the report. */
        fun heapBytesOf(t: RttyTiming): Long? = t.heapBytes
    }
}
