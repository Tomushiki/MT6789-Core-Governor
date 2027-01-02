package com.example.governor

/** Tells new demand apart from a part Phoenix is already holding down. */
object BurstEligibility {
    /** Peak load from which a part at its ceiling is taken to want more. */
    const val BUSY_PCT = 75f

    const val PIN_HOLD_MS = 1_500L

    /** True when a busy part is under a ceiling below [highKhz], wherever its clock sits under it. */
    fun pinned(ceilKhz: Long?, highKhz: Long, peakPct: Float): Boolean =
        ceilKhz != null && ceilKhz < highKhz && peakPct >= BUSY_PCT

    fun drop(oldKhz: Long?, newKhz: Long): Float =
        if (oldKhz == null || newKhz <= 0L || newKhz >= oldKhz) 1f else oldKhz.toFloat() / newKhz

    /**
     * Lowers the burst parts' clocks, highest share of top first, until [drawW] fits [goalW].
     * No part goes under its floor, so [drawW] can stay over when even the floors do not fit.
     */
    fun fit(clocks: Map<String, Long>, steps: Map<String, List<Long>>, floors: Map<String, Long>,
        goalW: Float, drawW: (Map<String, Long>) -> Float): Map<String, Long> {
        val out = HashMap(clocks)
        while (drawW(out) > goalW) {
            val id = floors.keys.filter { id ->
                steps.getValue(id).any { it < out.getValue(id) && it >= floors.getValue(id) }
            }.maxByOrNull { out.getValue(it).toFloat() / steps.getValue(it).last() } ?: break
            out[id] = steps.getValue(id).last { it < out.getValue(id) }
        }
        return out
    }

    /** Load rise beyond what the lower ceiling alone would cause. */
    fun spike(prevPct: Float, nowPct: Float, drop: Float): Float =
        nowPct - (prevPct * drop).coerceAtMost(100f)
}
