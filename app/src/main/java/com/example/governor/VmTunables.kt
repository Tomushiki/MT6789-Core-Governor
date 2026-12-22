package com.example.governor

/** v8.2.0: every other /proc/sys/vm tunable. Pure logic: scripts, parsing and checks. */
object VmTunables {
    // v2: 8.2.0-8.3.0 read only the first character of each value, so what they saved is not trusted.
    const val PREF = "vm_tunables_v2"
    const val SAVED = "set."
    const val ORIGINAL = "orig."

    /** Owned by the VM card (or they override it), one-shot triggers, or able to reboot the phone. */
    val HIDDEN = setOf(
        "swappiness", "vfs_cache_pressure", "min_free_kbytes", "dirty_ratio", "dirty_background_ratio",
        "dirty_bytes", "dirty_background_bytes", "drop_caches", "compact_memory", "panic_on_oom"
    )
    private val NAME = Regex("^[a-z0-9_]{1,64}$")
    private val VALUE = Regex("^-?\\d{1,19}( -?\\d{1,19}){0,15}$")

    fun normalize(v: String): String = v.trim().replace(Regex("\\s+"), " ")
    fun valid(name: String, value: String): Boolean =
        NAME.matches(name) && name !in HIDDEN && VALUE.matches(normalize(value))

    const val READ_SCRIPT =
        "for f in /proc/sys/vm/*; do v=\$(cat \"\$f\" 2>/dev/null); [ -n \"\$v\" ] && echo \"\${f##*/}=\$v\"; done; true"

    fun parse(out: String): Map<String, String> = out.lineSequence().mapNotNull {
        val name = it.substringBefore('=', "")
        val value = normalize(it.substringAfter('=', ""))
        if (valid(name, value)) name to value else null
    }.toMap().toSortedMap()

    /** Writes then prints what the kernel actually holds, so a refused or clamped value is visible. */
    fun writeScript(name: String, value: String): String? {
        if (!valid(name, value)) return null
        return "{ echo '${normalize(value)}' > /proc/sys/vm/$name; } 2>/dev/null; cat /proc/sys/vm/$name"
    }

    fun bootScript(saved: Map<String, String>): String =
        saved.entries.mapNotNull { writeScript(it.key, it.value) }.joinToString("\n")
}
