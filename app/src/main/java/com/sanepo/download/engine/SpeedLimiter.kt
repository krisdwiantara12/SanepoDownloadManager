package com.sanepo.download.engine

import java.util.concurrent.atomic.AtomicInteger

/** Exact virtual-finish-time rate limiter across parallel segment workers without wakeup loops. */
class SpeedLimiter {
    @Volatile
    private var bytesPerSecLimit: Long = 0L

    private val generation = AtomicInteger(0)
    private var nextFreeTicketNs: Long = System.nanoTime()
    private val lock = Any()

    fun setLimitKbps(kbps: Int) {
        synchronized(lock) {
            bytesPerSecLimit = if (kbps <= 0) 0L else kbps.toLong() * 1024L
            nextFreeTicketNs = System.nanoTime()
            generation.incrementAndGet()
        }
    }

    fun consume(bytesCount: Int) {
        val limit = bytesPerSecLimit
        if (limit <= 0L || bytesCount <= 0) return

        val genSnap: Int
        val waitTotalNs: Long
        synchronized(lock) {
            val activeLimit = bytesPerSecLimit
            if (activeLimit <= 0L) return
            genSnap = generation.get()
            val now = System.nanoTime()
            val maxBurstCreditNs = 40_000_000L
            val baseNs = maxOf(now - maxBurstCreditNs, nextFreeTicketNs)
            val durationNs = (bytesCount.toLong() * 1_000_000_000L) / activeLimit
            val finishNs = baseNs + durationNs
            nextFreeTicketNs = finishNs
            waitTotalNs = finishNs - now
        }

        var remainingNs = waitTotalNs
        while (remainingNs > 1_000_000L && bytesPerSecLimit > 0L && generation.get() == genSnap) {
            val stepNs = minOf(remainingNs, 200_000_000L)
            try {
                Thread.sleep(stepNs / 1_000_000L, (stepNs % 1_000_000L).toInt())
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remainingNs -= stepNs
        }
    }
}
