package com.dyclean.searchmid.hook

/** Main-thread only. This is a soft budget, not a process memory limit. */
internal class ForegroundBudget {
    private var previousHighAt: Long? = null
    private var lastRequestAt: Long? = null
    private var repeatMs = 60_000L

    fun request(nowMs: Long, pssKb: Long): Boolean {
        val previous = previousHighAt
        previousHighAt = if (pssKb >= 1080L * 1024) nowMs else null
        if (pssKb <= 0L) return false
        if (pssKb < 1024L * 1024) repeatMs = 60_000L
        if (pssKb < 1080L * 1024) return false
        if (pssKb <= LIMIT_KB && (previous == null || nowMs - previous !in 1L..32_000L)) return false
        val last = lastRequestAt
        if (last != null && nowMs - last < repeatMs) return false
        repeatMs = if (last != null && nowMs - last <= 180_000L) 120_000L else 60_000L
        lastRequestAt = nowMs
        return true
    }

    companion object {
        const val LIMIT_KB = 1150L * 1024
        // SwapPss is a separate diagnostic. Missing data must not look like a zero reading.
        fun parse(lines: Sequence<String>): Pair<Long, Long>? {
            var pss = -1L
            var swap = -1L
            for (line in lines) {
                if (!line.startsWith("Pss:") && !line.startsWith("SwapPss:")) continue
                val value = line.substringAfter(':').trim().removeSuffix("kB").trim().toLongOrNull() ?: continue
                if (value < 0L) continue
                if (line.startsWith("Pss:")) pss = value else swap = value
            }
            return if (pss > 0L) pss to swap else null
        }
    }
}
