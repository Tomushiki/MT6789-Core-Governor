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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 */

package com.example.governor

import java.util.concurrent.ConcurrentHashMap

/**
 * Coordination between FramePacer and the existing priority / affinity controllers.
 *
 * - Threads whose nice is owned by FramePacer are skipped by ForegroundPriority/HWC priority.
 * - TIDs or whole PIDs whose affinity is owned by GameThreadController or LauncherPinner are
 *   never re-pinned by FramePacer's optional affinity sub-feature.
 * - PIDs pinned by HogPinner are excluded from FramePacer candidates.
 *
 * All maps are concurrent: the four controllers run on different coroutines and the crash hook
 * may query ownership from any thread.
 */
object FramePacerOwnership {
    private val priorityTids: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val affinityByTid = ConcurrentHashMap<Int, String>()
    private val pinnedPidsByOwner = ConcurrentHashMap<String, Set<Int>>()

    fun claimPriority(tid: Int) {
        if (tid > 0) priorityTids.add(tid)
    }

    fun releasePriority(tid: Int) {
        if (tid > 0) priorityTids.remove(tid)
    }

    fun isPriorityOwned(tid: Int): Boolean = tid > 0 && priorityTids.contains(tid)

    fun clearPriorityOwner() {
        priorityTids.clear()
    }

    fun claimAffinity(tid: Int, owner: String) {
        if (tid > 0 && owner.isNotBlank()) affinityByTid[tid] = owner
    }

    fun releaseAffinity(tid: Int, owner: String) {
        if (tid <= 0) return
        if (affinityByTid[tid] == owner) affinityByTid.remove(tid)
    }

    fun clearAffinityOwner(owner: String) {
        val it = affinityByTid.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value == owner) it.remove()
        }
    }

    fun setPinnedPids(owner: String, pids: Set<Int>) {
        if (pids.isEmpty()) pinnedPidsByOwner.remove(owner)
        else pinnedPidsByOwner[owner] = pids.toSet()
    }

    fun clearPinnedPids(owner: String) {
        pinnedPidsByOwner.remove(owner)
    }

    fun isAffinityOwnedByOther(pid: Int, tid: Int): Boolean {
        if (tid > 0 && affinityByTid.containsKey(tid)) return true
        if (pid <= 0) return false
        for (pids in pinnedPidsByOwner.values) if (pid in pids) return true
        return false
    }

    fun isAnyPriorityOwned(): Boolean = priorityTids.isNotEmpty()
}
