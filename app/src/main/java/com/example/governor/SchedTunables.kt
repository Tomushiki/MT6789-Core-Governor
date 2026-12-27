package com.example.governor

/** Scheduler knobs: CASS switch (needs the cass_force kernel patch) and foreground boost. */
object SchedTunables {
    const val PREF = "sched_tunables_v1"
    const val CASS = "cass"      // Boolean: force CASS
    const val BOOST = "boost"    // Int: top-app uclamp.min percent, 0 = untouched
    const val PENDING = "boot_pending"

    const val CASS_FORCE = "/sys/module/kernel/parameters/cass_force"
    const val CASS_HOOKS = "/sys/module/fair/parameters/cass_vendor_hooks"
    const val TOP_APP_MIN = "/dev/cpuctl/top-app/cpu.uclamp.min"

    val BOOSTS = listOf(0, 10, 25, 50, 75)

    const val READ_SCRIPT =
        "echo \"cass=\$(cat $CASS_FORCE 2>/dev/null)\"; " +
        "echo \"hooks=\$(cat $CASS_HOOKS 2>/dev/null)\"; " +
        "echo \"boost=\$(cat $TOP_APP_MIN 2>/dev/null)\"; true"

    data class State(
        val cass: Boolean? = null,
        val vendorHooks: Boolean? = null,
        val boost: String = ""
    )

    private fun flag(v: String): Boolean? = when (v.trim()) { "Y" -> true; "N" -> false; else -> null }

    fun parse(out: String): State {
        var s = State()
        out.lineSequence().forEach { line ->
            val v = line.substringAfter('=', "").trim()
            when (line.substringBefore('=', "")) {
                "cass" -> s = s.copy(cass = flag(v))
                "hooks" -> s = s.copy(vendorHooks = flag(v))
                "boost" -> s = s.copy(boost = v)
            }
        }
        return s
    }

    fun cassScript(on: Boolean): String = "[ -e $CASS_FORCE ] && echo ${if (on) 1 else 0} > $CASS_FORCE; true"

    fun boostScript(value: String): String {
        val safe = value.takeIf { it == "max" || it.toDoubleOrNull() != null } ?: return "true"
        return "[ -e $TOP_APP_MIN ] && echo $safe > $TOP_APP_MIN; true"
    }

    fun bootScript(cass: Boolean, boost: Int): String = buildList {
        if (cass) add(cassScript(true))
        if (boost > 0) add(boostScript(boost.toString()))
    }.joinToString("\n")
}
