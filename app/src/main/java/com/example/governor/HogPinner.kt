package com.example.governor

import android.content.Context
import com.example.root.RootShell

/**
 * v5.8.0: pins heavy background processes (all threads) to chosen cores. Android rewrites affinity when it
 * moves a process between cpusets, so the pin is re-applied on every sample while the process stays in the
 * background, and lifted as soon as it leaves or calms down.
 */
class HogPinner(context: Context, private val shell: RootShell) {
    private val prefs = context.getSharedPreferences("orchestrator_pins", Context.MODE_PRIVATE)
    private val tracker = HogTracker()
    private var allMask = prefs.getString("all", "ff") ?: "ff"
    private var loaded = false
    private val pinned = HashMap<Int, String>()

    private fun load() {
        if (loaded) return
        loaded = true
        for (e in prefs.getStringSet("pins", emptySet()).orEmpty()) {
            val pid = e.substringBefore(':').toIntOrNull() ?: continue
            pinned[pid] = e.substringAfter(':')
        }
    }

    private fun save() {
        prefs.edit().putString("all", allMask).putStringSet("pins", pinned.map { "${it.key}:${it.value}" }.toSet()).apply()
    }

    /** [usage] is percent of one core per background pid. Returns messages for the log. */
    suspend fun update(
        usage: Map<Int, Float>,
        names: Map<Int, String>,
        hogPct: Float,
        targetCpus: List<Int>,
        allCpus: List<Int>,
        ownPid: Int,
        /** Processes another control already places (ART compile cores, configured games). */
        owned: (String) -> Boolean = { false }
    ): List<String> {
        load()
        if (targetCpus.isEmpty()) return emptyList()
        allMask = mask(allCpus)
        val target = mask(targetCpus)
        val wanted = tracker.step(usage.filterKeys { it != ownPid && names[it] !in PROTECTED && !owned(names[it].orEmpty()) }, hogPct)
        val messages = ArrayList<String>()
        for (pid in pinned.keys.toList()) {
            if (pid !in wanted) release(pid)
        }
        for (pid in wanted) {
            val name = names[pid] ?: continue
            val ok = shell.exec("taskset -ap $target $pid >/dev/null 2>&1").isSuccess
            if (ok && pinned.put(pid, name) == null) {
                messages.add("Pinned $name (pid $pid, ${usage[pid]?.toInt()}% of a core) to CPUs ${targetCpus.joinToString(",")}")
            }
        }
        save()
        return messages
    }

    private suspend fun release(pid: Int) {
        val name = pinned.remove(pid) ?: return
        // Only undo if the pid still belongs to the same process.
        val stat = shell.readFile("/proc/$pid/stat").orEmpty()
        if (stat.substringAfter('(', "").substringBeforeLast(')') == name) {
            shell.exec("taskset -ap $allMask $pid >/dev/null 2>&1")
        }
    }

    suspend fun releaseAll() {
        load()
        tracker.reset()
        if (pinned.isEmpty()) return
        for (pid in pinned.keys.toList()) release(pid)
        save()
    }

    private fun mask(cpus: List<Int>): String = java.lang.Long.toHexString(cpus.fold(0L) { m, c -> m or (1L shl c) })

    private companion object {
        val PROTECTED = setOf("surfaceflinger", "system_server", "audioserver", "init", "lmkd", "zygote", "zygote64")
    }
}

/** A process is a hog after 2 heavy samples, and stops being one after 10 calm samples or when it leaves. */
class HogTracker {
    private val heavy = HashMap<Int, Int>()
    private val calm = HashMap<Int, Int>()
    private val hogs = HashSet<Int>()

    fun step(usage: Map<Int, Float>, hogPct: Float): Set<Int> {
        heavy.keys.retainAll(usage.keys)
        calm.keys.retainAll(usage.keys)
        hogs.retainAll(usage.keys)
        for ((pid, pct) in usage) {
            if (pct >= hogPct) {
                calm.remove(pid)
                val n = (heavy[pid] ?: 0) + 1
                heavy[pid] = n
                if (n >= 2) hogs.add(pid)
            } else {
                heavy.remove(pid)
                // Half the trigger level counts as calm, so a pinned process does not flap.
                if (pid in hogs && pct < hogPct / 2f) {
                    val c = (calm[pid] ?: 0) + 1
                    calm[pid] = c
                    if (c >= 10) { hogs.remove(pid); calm.remove(pid) }
                }
            }
        }
        return HashSet(hogs)
    }

    fun reset() { heavy.clear(); calm.clear(); hogs.clear() }
}
