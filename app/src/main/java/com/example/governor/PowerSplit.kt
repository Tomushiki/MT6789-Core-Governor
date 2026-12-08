/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

package com.example.governor

/**
 * v5.3.3 power-aware CPU/GPU split (pure, no Android dependencies).
 *
 * Before: the CPU/GPU split was a proxy, activity = load x (freq/maxFreq)^2 with the GPU weighted x1.3.
 * Now the split comes from the power model's own estimates (mW) for every CPU cluster and the GPU at their
 * CURRENT frequency and load, scaled to the measured discharge watts:
 *
 *  1. Each part's estimate comes from the model when its confidence reaches the smooth-limit minimum. A part below
 *     that uses the old proxy instead, converted to mW with a factor taken from the parts that are trusted.
 *  2. The estimates are scaled so that they add up to the measured watts minus a rest-of-phone allowance
 *     (screen, radios). The allowance is learned slowly from measured minus the model sum and clamped.
 *  3. The watt limit (minus the same allowance) is split between the parts with the same shares, so the parts
 *     together are held to the user's limit. [Splitter.allowMw] hands each part its allowance in the model's
 *     own units, ready for [SmoothPowerLimiter.planBudget].
 *
 * No allocation after construction: every array is sized once, [Splitter.update] only reads and writes them.
 */
object PowerSplit {
    /** Rest of phone (screen, radios, memory) before anything has been learned. */
    const val REST_DEFAULT_W = 1.0f
    const val REST_MIN_W = 0.3f
    const val REST_MAX_W = 2.5f
    /** The allowance moves slowly: time constant of its running average. */
    const val REST_TAU_MS = 60_000f
    /** Scale between model and measurement is kept in a sane band. A model further off than this is not trusted to that degree. */
    const val SCALE_MIN = 0.4f
    const val SCALE_MAX = 2.5f
    const val SCALE_TAU_MS = 1_500f
    /** Same smoothing the proxy share used (per control tick). */
    const val SHARE_ALPHA = 0.2f
    /** The old proxy weighted the GPU by this; it is only used for a part whose model confidence is too low. */
    const val GPU_PROXY_WEIGHT = 1.3f
    /** The part budget never falls below this share of the limit, however large the rest allowance is. */
    const val MIN_BUDGET_FRAC = 0.25f
    /** Model sums below this are noise (idle): no split is made. */
    const val MIN_SUM_MW = 50f
    /** Measured watts must exceed the rest allowance by at least this for the scale to be updated. */
    const val MIN_AVAIL_W = 0.3f

    /** The old proxy for one part: load x (freq/maxFreq)^2. */
    fun proxyActivity(loadPct: Float, freqKhz: Long, maxFreqKhz: Long): Float {
        val ratio = (freqKhz.toFloat() / maxFreqKhz.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        return (loadPct / 100f).coerceIn(0f, 1f) * ratio * ratio
    }

    /** The old proxy GPU share (GPU weighted x1.3 against the per-core average CPU activity). Used when the model is not trusted. */
    fun proxyGpuShare(cpuAct: Float, gpuAct: Float): Float {
        val weightedGpu = gpuAct * GPU_PROXY_WEIGHT
        val denom = weightedGpu + cpuAct
        return if (denom >= 0.01f) weightedGpu / denom else 0.5f
    }

    /**
     * Holds the state and the arrays for [maxParts] parts (CPU clusters first, then the GPU, in any order the caller keeps).
     * Call [begin], then [set] for every part, then [update], once per control tick.
     */
    class Splitter(val maxParts: Int) {
        private val isGpuPart = BooleanArray(maxParts)
        private val modelMw = FloatArray(maxParts)
        private val confPct = FloatArray(maxParts)
        private val proxyAct = FloatArray(maxParts)
        private val estMwArr = FloatArray(maxParts)
        private val shareArr = FloatArray(maxParts)

        private var count = 0
        private var sharesReady = false
        private var scaleReady = false
        private var lastMs = -1L

        /** True when the last [update] produced a model-backed split. When false, callers keep the old proxy. */
        var modelBacked = false
            private set
        /** Rest-of-phone allowance in watts (learned). */
        var restW = REST_DEFAULT_W
            private set
        /** Measured / model correction factor. 1 = the model reads right. */
        var scale = 1f
            private set
        /** Sum of the unscaled model estimates in mW (what the model says the parts draw). */
        var modelSumMw = 0f
            private set
        /** Sum of the scaled estimates in watts. About measured minus rest once the scale has settled. */
        var totalW = 0f
            private set
        /** How many parts used the model (rest used the converted proxy). */
        var modelParts = 0
            private set

        val partCount: Int get() = count

        /** Forget everything learned (the allowance too). Called when the battery state or the config changes. */
        fun reset() {
            count = 0
            sharesReady = false
            scaleReady = false
            lastMs = -1L
            modelBacked = false
            restW = REST_DEFAULT_W
            scale = 1f
            modelSumMw = 0f
            totalW = 0f
            modelParts = 0
        }

        /** Drop only the short-term state (shares, scale); keeps the learned rest allowance. */
        fun softReset() {
            sharesReady = false
            scaleReady = false
            lastMs = -1L
            modelBacked = false
        }

        fun begin(parts: Int) {
            val n = parts.coerceIn(0, maxParts)
            if (n != count) sharesReady = false
            count = n
        }

        /**
         * @param modelMw  model-predicted draw at the current frequency and load (mW)
         * @param confPct  model confidence for that point, 0..100
         * @param proxyAct old proxy activity for the part ([proxyActivity], times the core count for a CPU cluster)
         */
        fun set(i: Int, isGpu: Boolean, modelMw: Float, confPct: Float, proxyAct: Float) {
            if (i < 0 || i >= count) return
            isGpuPart[i] = isGpu
            this.modelMw[i] = modelMw
            this.confPct[i] = confPct
            this.proxyAct[i] = proxyAct
        }

        /**
         * @param measuredW  measured discharge watts (averaged); <= 0 or NaN = no valid reading (the scale and the allowance keep their values)
         * @param learn      true when the measured watts may teach the rest allowance (screen on, discharging)
         * @param minConfPct the smooth-limit minimum model confidence
         * @return true when the split is model-backed
         */
        fun update(nowMs: Long, measuredW: Float, learn: Boolean, minConfPct: Float): Boolean {
            modelBacked = false
            if (count == 0) return false

            // 1. Which parts the model may speak for.
            var confCount = 0
            var confMwSum = 0f
            var confProxySum = 0f
            for (i in 0 until count) {
                val trusted = modelMw[i] > 0f && modelMw[i].isFinite() && confPct[i] >= minConfPct
                if (trusted) {
                    confCount++
                    confMwSum += modelMw[i]
                    confProxySum += proxyWeighted(i)
                }
            }
            if (confCount == 0) return false
            // mW per unit of proxy activity, from the trusted parts. Needed only when some part is not trusted.
            var mwPerProxy = 0f
            if (confCount < count) {
                if (confProxySum < 1e-4f) return false
                mwPerProxy = confMwSum / confProxySum
            }
            var sum = 0f
            for (i in 0 until count) {
                val trusted = modelMw[i] > 0f && modelMw[i].isFinite() && confPct[i] >= minConfPct
                val e = if (trusted) modelMw[i] else proxyWeighted(i) * mwPerProxy
                estMwArr[i] = e
                sum += e
            }
            if (!(sum >= MIN_SUM_MW)) return false
            modelSumMw = sum
            modelParts = confCount

            // 2. Rest-of-phone allowance and the model-to-measurement scale.
            val dt = if (lastMs < 0L) 0L else (nowMs - lastMs).coerceIn(0L, 1000L)
            lastMs = nowMs
            val validMeasured = measuredW > 0f && measuredW.isFinite()
            if (validMeasured && learn && confCount == count) {
                val target = (measuredW - sum / 1000f).coerceIn(REST_MIN_W, REST_MAX_W)
                restW += (target - restW) * (dt / (REST_TAU_MS + dt))
            }
            if (validMeasured) {
                val avail = measuredW - restW
                if (avail >= MIN_AVAIL_W) {
                    val raw = (avail * 1000f / sum).coerceIn(SCALE_MIN, SCALE_MAX)
                    if (!scaleReady) {
                        scale = raw
                        scaleReady = true
                    } else {
                        scale += (raw - scale) * (dt / (SCALE_TAU_MS + dt))
                    }
                }
            }
            totalW = sum * scale / 1000f

            // 3. Shares (smoothed like the proxy share was), kept normalised.
            if (!sharesReady) {
                for (i in 0 until count) shareArr[i] = estMwArr[i] / sum
                sharesReady = true
            } else {
                var s = 0f
                for (i in 0 until count) {
                    val v = shareArr[i] + (estMwArr[i] / sum - shareArr[i]) * SHARE_ALPHA
                    shareArr[i] = v
                    s += v
                }
                if (s > 1e-6f) for (i in 0 until count) shareArr[i] /= s
            }
            modelBacked = true
            return true
        }

        private fun proxyWeighted(i: Int): Float = if (isGpuPart[i]) proxyAct[i] * GPU_PROXY_WEIGHT else proxyAct[i]

        /** Smoothed share of part [i] in the total draw (0..1). */
        fun share(i: Int): Float = if (modelBacked && i in 0 until count) shareArr[i] else 0f

        /** Unscaled model estimate of part [i] in mW (the converted proxy for a part the model could not speak for). */
        fun estMw(i: Int): Float = if (modelBacked && i in 0 until count) estMwArr[i] else 0f

        /** Estimated real draw of part [i] in watts: its share of the scaled total. */
        fun partW(i: Int): Float = share(i) * totalW

        /** Sum of the smoothed GPU shares (0 when there is no GPU part). */
        fun gpuShare(): Float {
            if (!modelBacked) return 0f
            var s = 0f
            for (i in 0 until count) if (isGpuPart[i]) s += shareArr[i]
            return s
        }

        fun hasGpu(): Boolean {
            for (i in 0 until count) if (isGpuPart[i]) return true
            return false
        }

        /** Real CPU draw in watts (all clusters). */
        fun cpuW(): Float {
            if (!modelBacked) return 0f
            var s = 0f
            for (i in 0 until count) if (!isGpuPart[i]) s += shareArr[i]
            return s * totalW
        }

        /** Real GPU draw in watts. */
        fun gpuW(): Float = gpuShare() * totalW

        /** Sum of the unscaled model estimates of the CPU clusters (mW), for the cluster cut factors. */
        fun cpuEstSumMw(): Float {
            if (!modelBacked) return 0f
            var s = 0f
            for (i in 0 until count) if (!isGpuPart[i]) s += estMwArr[i]
            return s
        }

        /** Watts left for the parts together: the limit minus the rest allowance, never below [MIN_BUDGET_FRAC] of the limit. */
        fun budgetW(limitW: Float): Float {
            if (!(limitW > 0f)) return 0f
            return maxOf(limitW - restW, limitW * MIN_BUDGET_FRAC)
        }

        /**
         * Allowance of part [i] in MODEL units (mW the model would predict), or -1 when there is none.
         * Real budget share divided by the scale, so it compares directly with the model's own power ladder.
         * Over all parts: sum(allowMw x scale) = [budgetW] x 1000, i.e. the parts together sit at the user's limit.
         */
        fun allowMw(i: Int, limitW: Float): Float {
            if (!modelBacked || i !in 0 until count || !(limitW > 0f) || !(scale > 0f)) return -1f
            return shareArr[i] * budgetW(limitW) * 1000f / scale
        }
    }
}
