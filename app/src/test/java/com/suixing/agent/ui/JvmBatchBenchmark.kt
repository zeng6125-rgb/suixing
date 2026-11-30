package com.suixing.agent.ui

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.util.Locale

/** Host JVM measurements. Percentiles are over batch means, in nanoseconds per operation. */
internal fun measureJvmBatches(label: String, iterations: Int, operation: () -> Int): Long {
    val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
    val allocator = bean?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
    val thread = Thread.currentThread().id
    var checksum = 0L
    repeat(8) {
        repeat(iterations) { checksum += operation() }
    }
    val times = LongArray(11)
    val allocated = LongArray(times.size)
    for (round in times.indices) {
        val bytesBefore = allocator?.getThreadAllocatedBytes(thread) ?: 0L
        val start = System.nanoTime()
        repeat(iterations) { checksum += operation() }
        times[round] = (System.nanoTime() - start) / iterations
        if (allocator != null) {
            allocated[round] = (allocator.getThreadAllocatedBytes(thread) - bytesBefore) / iterations
        }
    }
    times.sort()
    allocated.sort()
    val bytes = if (allocator != null) "${allocated[5]}" else "n/a"
    println(String.format(Locale.ROOT, "%s p50_ns=%d p90_ns=%d bytes_per_op=%s", label, times[5], times[9], bytes))
    return checksum
}
