package com.sanepo.download.engine

/** Shared token-bucket byte rate limiter adjustable live across parallel segment threads. */
class SpeedLimiter {
    @Volatile
    private var bytesPerSecLimit: Long = 0L

    private var windowStartNs: Long = System.nanoTime()
    private var bytesInWindow: Long = 0L
    private val lock = Object()

    fun setLimitKbps(kbps: Int) {
        synchronized(lock) {
            bytesPerSecLimit = if (kbps <= 0) 0L else kbps.toLong() * 1024L
            bytesInWindow = 0L
            windowStartNs = System.nanoTime()
            lock.notifyAll()
        }
    }

    fun consume(bytesCount: Int) {
        val limit = bytesPerSecLimit
        if (limit <= 0L || bytesCount <= 0) return
        val windowDurationNs = 200_000_000L // 200ms slices for smooth pacing without jitter
        val sliceBudget = maxOf(2048L, limit / 5L)

        synchronized(lock) {
            var remainingWaitLoop = 0
            while (bytesPerSecLimit > 0L && remainingWaitLoop < 20) {
                val now = System.nanoTime()
                if (now - windowStartNs >= windowDurationNs) {
                    windowStartNs = now
                    bytesInWindow = 0L
                }
                if (bytesInWindow < sliceBudget) {
                    bytesInWindow += bytesCount
                    return
                }
                val sleepNs = windowDurationNs - (now - windowStartNs)
                if (sleepNs > 1_000_000L) {
                    try {
                        lock.wait(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                remainingWaitLoop++
            }
        }
    }
}
