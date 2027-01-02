package com.example.governor

/**
 * v12.13.0: how much of Phoenix's base clock is still held as the temperature passes the limit (pure).
 * 1 = the whole base clock, 0 = none of it, so the normal temperature cut applies on its own.
 * The measured temperature scales it from the limit to [PhoenixBoost.RELEASE_ABOVE_FULL_C] above it.
 * A rising temperature heading over the limit starts the step early, by [PREDICT_SHARE] at most.
 * It drops as soon as the heat asks for it and comes back slowly.
 */
class FloorHold {
    var hold = 1f
        private set
    private var lastMs = -1L

    fun reset() {
        hold = 1f
        lastMs = -1L
    }

    fun step(nowMs: Long, tempC: Float, fullC: Float, rateCPerS: Float, leadS: Float): Float {
        val measured = 1f - over(tempC, fullC)
        val predicted = if (rateCPerS >= HeatPredictor.MIN_RATE) {
            1f - PREDICT_SHARE * over(tempC + rateCPerS * leadS, fullC)
        } else 1f
        val target = minOf(measured, predicted)
        val gapMs = nowMs - lastMs
        hold = if (lastMs < 0L || gapMs < 0L || gapMs > HeatPredictor.WINDOW_MS || target <= hold) target
        else minOf(target, hold + RISE_PER_S * gapMs / 1000f)
        lastMs = nowMs
        return hold
    }

    private fun over(tempC: Float, fullC: Float) =
        ((tempC - fullC) / PhoenixBoost.RELEASE_ABOVE_FULL_C).coerceIn(0f, 1f)

    companion object {
        const val PREDICT_SHARE = 0.5f
        const val RISE_PER_S = 0.05f

        /** Raises [capPct] towards [floorPct] by [hold]. Never lowers a cap. */
        fun raise(capPct: Float, floorPct: Float, hold: Float): Float =
            if (floorPct <= capPct) capPct else capPct + (floorPct - capPct) * hold
    }
}
