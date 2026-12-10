/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.governor

/**
 * v5.4.1 throttle relief ("leverage") for the cluster kswapd is pinned to.
 *
 * Memory reclaim has to stay responsive, so the cluster that holds the pinned kswapd/kcompactd gets a smaller
 * throttle cut than the others, whatever the source of the throttle (temperature, power limit, smooth limiter).
 * [relieve] removes [reliefPct] percent of the cut: with 50% relief, a cap of 50% (a cut of 50 points) becomes 75%
 * (a cut of 25 points). A cap of 100% stays 100%, and relief never makes a cap tighter. The hard thermal cutoff
 * is not touched by this; it is decided elsewhere and always wins.
 *
 * The engine reads the cached state here once per tick, so the settings are kept in two volatile fields set from
 * the saved Memory-tab choice (see MemoryStore.syncRelief).
 */
object KswapdRelief {
    const val MAX_RELIEF_PCT = 80

    @Volatile private var cores: Set<Int> = emptySet()
    @Volatile var reliefPct: Int = 0
        private set

    fun set(pinnedCores: Set<Int>, pct: Int) {
        cores = pinnedCores
        reliefPct = if (pinnedCores.isEmpty()) 0 else pct.coerceIn(0, MAX_RELIEF_PCT)
    }

    fun clear() = set(emptySet(), 0)

    /** True when this CPU policy (cluster) holds at least one core kswapd is pinned to and relief is on. */
    fun appliesTo(policyCpus: List<Int>): Boolean {
        val c = cores
        return reliefPct > 0 && c.isNotEmpty() && policyCpus.any { it in c }
    }

    /** Removes [pct] percent of the throttle cut from [capPct]. Never tightens, never exceeds 100. */
    fun relieve(capPct: Float, pct: Int): Float {
        if (pct <= 0 || capPct >= 100f) return capPct
        val keep = 1f - pct.coerceIn(0, MAX_RELIEF_PCT) / 100f
        return (100f - (100f - capPct) * keep).coerceIn(capPct, 100f)
    }
}
