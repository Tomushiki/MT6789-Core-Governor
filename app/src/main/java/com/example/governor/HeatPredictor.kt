package com.example.governor

/** Eases clocks off a little before the temperature reaches the throttle band. Pure. */
class HeatPredictor {
    private val times = ArrayDeque<Long>()
    private val temps = ArrayDeque<Float>()
    private var cutPct = 0f

    fun reset() { rateCPerS = 0f; times.clear(); temps.clear(); cutPct = 0f }

    /** Degrees C per second, least squares over the window; 0 until there is enough data. */
    private fun slope(): Float {
        if (times.size < 4 || times.last() - times.first() < MIN_SPAN_MS) return 0f
        val t0 = times.first()
        val x = times.map { (it - t0) / 1000.0 }
        val mx = x.average()
        val my = temps.average()
        var num = 0.0
        var den = 0.0
        for (i in x.indices) { num += (x[i] - mx) * (temps[i] - my); den += (x[i] - mx) * (x[i] - mx) }
        return if (den > 0.0) (num / den).toFloat() else 0f
    }

    /** Latest temperature slope in C per second, 0 until there is enough history. */
    var rateCPerS = 0f
        private set

    /** Returns the cap in percent (100 = no early cut). */
    fun step(nowMs: Long, tempC: Float, startC: Float, fullC: Float, leadS: Float, maxCutPct: Float): Float {
        if (tempC <= 0f || tempC >= 150f) { reset(); return 100f }
        if (times.isNotEmpty() && (nowMs <= times.last() || nowMs - times.last() > WINDOW_MS)) reset()
        times.addLast(nowMs); temps.addLast(tempC)
        while (times.size > 2 && nowMs - times.first() > WINDOW_MS) { times.removeFirst(); temps.removeFirst() }
        val rate = slope()
        rateCPerS = rate
        // Below the start the target is the start; inside the band it is the full-throttle point.
        val limit = if (tempC < startC) startC else fullC
        var target = 0f
        if (rate >= MIN_RATE && tempC < limit) {
            val eta = (limit - tempC) / rate
            if (eta < leadS) target = maxCutPct * (1f - eta / leadS)
        }
        cutPct += (target - cutPct) * 0.2f
        if (cutPct < 0.2f && target == 0f) cutPct = 0f
        return 100f - cutPct
    }

    companion object {
        const val WINDOW_MS = 20_000L
        const val MIN_SPAN_MS = 8_000L
        const val MIN_RATE = 0.03f
    }
}
