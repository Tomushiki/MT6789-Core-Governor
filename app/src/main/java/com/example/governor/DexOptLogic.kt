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
 * v7.6.0: pure logic of the dex opt manager (Memory > Kernel > "Dex optimization"). No Android classes here, so
 * everything in this file is unit tested.
 *
 * "Dex opt" = asking Android to (re)compile an app's code with ART. A *provider* is one way of asking for it
 * (`cmd package compile`, a compile "reason", the background job, ...). A *filter* is how much gets compiled
 * (verify ... speed ... everything) for the providers that take one.
 */

/** Compiler filter passed to `cmd package compile -m`. [sizeFactor] = guessed output size / size of the app's dex files. */
enum class DexFilter(
    val arg: String,
    val minSdk: Int,
    val maxSdk: Int,
    val sizeFactor: Double,
    val hint: String
) {
    ASSUME_VERIFIED("assume-verified", 26, 99, 0.9, "Skips verification, nothing compiled. Fastest, smallest."),
    EXTRACT("extract", 26, 99, 1.0, "Only unpacks the dex code. Nothing compiled."),
    VERIFY("verify", 26, 99, 1.1, "Verifies the code once so it starts faster. Nothing compiled."),
    QUICKEN("quicken", 26, 30, 1.3, "Older light optimisation (Android 11 and older)."),
    SPACE_PROFILE("space-profile", 26, 99, 1.4, "Compiles only what the usage profile marks hot, size-optimised."),
    SPACE("space", 24, 99, 1.8, "Compiles most code, size-optimised."),
    SPEED_PROFILE("speed-profile", 24, 99, 1.6, "Compiles the hot code from the usage profile. Android's usual choice."),
    SPEED("speed", 24, 99, 3.0, "Compiles all code for speed. Big output, slow to make."),
    EVERYTHING_PROFILE("everything-profile", 26, 99, 3.0, "Like speed, driven by the profile."),
    EVERYTHING("everything", 24, 99, 3.6, "Compiles everything, even rarely used code. Biggest output.");

    fun availableOn(sdk: Int): Boolean = sdk in minSdk..maxSdk

    companion object {
        fun fromArg(arg: String?): DexFilter? = entries.firstOrNull { it.arg == arg }
    }
}

enum class DexGroup { FILTER, REASON, JOB, MAINTENANCE }

/**
 * One way to run a dex opt. [usesFilter]: the chosen [DexFilter] is passed on. [helpToken]: text that must appear in
 * `cmd package help` for the provider to count as present on this phone (null = always present for its SDK range).
 */
data class DexProvider(
    val id: String,
    val title: String,
    val desc: String,
    val group: DexGroup,
    val minSdk: Int = 24,
    val maxSdk: Int = 99,
    val usesFilter: Boolean = false,
    val helpToken: String? = null,
    /** Can the "delete old compiled code first" switch be applied before it. */
    val allowsDeleteFirst: Boolean = false,
    /** Does the "force" switch (-f) apply. */
    val allowsForce: Boolean = false
)

object DexOptLogic {

    const val DEFAULT_PROVIDER = "compile"

    /** Reasons Android itself uses; each one maps to its own compiler filter inside the system (properties pm.dexopt.*). */
    private val REASONS: List<Triple<String, String, String>> = listOf(
        Triple("bg-dexopt", "Reason: bg-dexopt", "What the nightly background optimisation uses (normally speed-profile)."),
        Triple("install", "Reason: install", "What a normal install or update uses."),
        Triple("install-fast", "Reason: install-fast", "Quick install-time compile (light filter)."),
        Triple("install-bulk", "Reason: install-bulk", "Bulk install compile (restore, many apps at once)."),
        Triple("first-boot", "Reason: first-boot", "What the first boot after a wipe uses."),
        Triple("boot-after-ota", "Reason: boot-after-ota", "What the first boot after a system update uses."),
        Triple("ab-ota", "Reason: ab-ota", "What an A/B system update uses after install."),
        Triple("inactive", "Reason: inactive", "What apps unused for a long time get (light)."),
        Triple("cmdline", "Reason: cmdline", "Generic command-line reason."),
        Triple("shared", "Reason: shared", "Shared-library reason (speed for shared code).")
    )

    val PROVIDERS: List<DexProvider> = buildList {
        add(DexProvider(
            "compile", "Compile with a filter",
            "cmd package compile -m <filter>. You choose exactly how much is compiled.",
            DexGroup.FILTER, usesFilter = true, allowsDeleteFirst = true, allowsForce = true
        ))
        add(DexProvider(
            "compile_secondary", "Secondary dex only",
            "cmd package compile --secondary-dex. Only the extra dex files an app loads itself (plugins, SDK code).",
            DexGroup.FILTER, minSdk = 27, usesFilter = true, helpToken = "--secondary-dex",
            allowsDeleteFirst = true, allowsForce = true
        ))
        add(DexProvider(
            "profile_guided", "Profile-guided (dump profile, then speed-profile)",
            "Writes the app's current usage profile, then compiles with speed-profile. Best after you have used the app a while.",
            DexGroup.FILTER, helpToken = "dump-profiles", allowsDeleteFirst = true
        ))
        for ((r, title, desc) in REASONS) {
            add(DexProvider(
                "reason_$r", title,
                "cmd package compile -r $r. $desc",
                DexGroup.REASON, allowsDeleteFirst = true, allowsForce = true
            ))
        }
        add(DexProvider(
            "bg_job", "Background optimisation job for this app",
            "cmd package bg-dexopt-job <package>. Runs Android's own nightly job for the app (Android 14 and newer).",
            DexGroup.JOB, minSdk = 34, helpToken = "bg-dexopt-job"
        ))
        add(DexProvider(
            "force_dex_opt", "Force dex opt (older Android)",
            "cmd package force-dex-opt. Android 13 and older only.",
            DexGroup.JOB, maxSdk = 33, helpToken = "force-dex-opt"
        ))
        add(DexProvider(
            "reset", "Reset to the installed state",
            "cmd package compile --reset. Throws away later compiles and goes back to the install-time compile.",
            DexGroup.MAINTENANCE, minSdk = 26, helpToken = "--reset"
        ))
        add(DexProvider(
            "delete_only", "Delete compiled code",
            "cmd package delete-dexopt. Removes the compiled code; the app runs interpreted until it is compiled again. Troubleshooting only.",
            DexGroup.MAINTENANCE, helpToken = "delete-dexopt"
        ))
    }

    fun provider(id: String?): DexProvider = PROVIDERS.firstOrNull { it.id == id } ?: PROVIDERS.first()

    /** Providers that exist on this phone: SDK range, and (when `cmd package help` could be read) the help text. */
    fun availableProviders(sdk: Int, helpText: String?): List<DexProvider> =
        PROVIDERS.filter { p ->
            sdk in p.minSdk..p.maxSdk &&
                (p.helpToken == null || helpText.isNullOrBlank() || helpText.contains(p.helpToken))
        }

    fun filtersFor(sdk: Int): List<DexFilter> = DexFilter.entries.filter { it.availableOn(sdk) }

    // ------------------------------------------------------------------ saved choices

    data class DexOptPrefs(
        val providerId: String = DEFAULT_PROVIDER,
        val filterArg: String = DexFilter.SPEED_PROFILE.arg,
        val force: Boolean = true,
        val deleteFirst: Boolean = false,
        val compileLayouts: Boolean = false,
        val selected: Set<String> = emptySet(),
        val showSystemApps: Boolean = false
    ) {
        val filter: DexFilter get() = DexFilter.fromArg(filterArg) ?: DexFilter.SPEED_PROFILE
    }

    /** Keeps a saved choice valid for this phone: a provider or filter that is gone falls back to the default. */
    fun sanitize(p: DexOptPrefs, sdk: Int, availableIds: Set<String>): DexOptPrefs {
        val prov = if (p.providerId in availableIds) p.providerId else
            if (DEFAULT_PROVIDER in availableIds || availableIds.isEmpty()) DEFAULT_PROVIDER else availableIds.first()
        val filter = if (p.filter.availableOn(sdk)) p.filterArg else
            (filtersFor(sdk).firstOrNull { it == DexFilter.SPEED_PROFILE } ?: filtersFor(sdk).first()).arg
        return p.copy(providerId = prov, filterArg = filter)
    }

    // ------------------------------------------------------------------ commands

    private val PKG_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    /** Package names go straight into a root shell line, so only real package names are ever allowed. */
    fun isValidPackage(pkg: String): Boolean = pkg.length <= 255 && PKG_REGEX.matches(pkg)

    data class DexStep(val command: String, val fatal: Boolean)

    /** The root commands for one app, in order. A failed non-fatal step never fails the app. */
    fun stepsFor(pkg: String, prefs: DexOptPrefs): List<DexStep> {
        require(isValidPackage(pkg)) { "bad package name" }
        val p = provider(prefs.providerId)
        val f = prefs.filter.arg
        val force = if (prefs.force && p.allowsForce) " -f" else ""
        val steps = ArrayList<DexStep>()
        if (prefs.deleteFirst && p.allowsDeleteFirst) steps += DexStep("cmd package delete-dexopt $pkg", false)
        when (p.id) {
            "compile" -> steps += DexStep("cmd package compile -m $f$force $pkg", true)
            "compile_secondary" -> steps += DexStep("cmd package compile --secondary-dex -m $f$force $pkg", true)
            "profile_guided" -> {
                steps += DexStep("cmd package dump-profiles $pkg", false)
                steps += DexStep("cmd package compile -m ${DexFilter.SPEED_PROFILE.arg} -f $pkg", true)
            }
            "bg_job" -> steps += DexStep("cmd package bg-dexopt-job $pkg", true)
            "force_dex_opt" -> steps += DexStep("cmd package force-dex-opt $pkg", true)
            "reset" -> steps += DexStep("cmd package compile --reset $pkg", true)
            "delete_only" -> steps += DexStep("cmd package delete-dexopt $pkg", true)
            else -> {
                val reason = p.id.removePrefix("reason_")
                steps += DexStep("cmd package compile -r $reason$force $pkg", true)
            }
        }
        if (prefs.compileLayouts && (p.usesFilter || p.id == "profile_guided" || p.group == DexGroup.REASON)) {
            steps += DexStep("cmd package compile-layouts $pkg", false)
        }
        return steps
    }

    /** The commands as one readable line (for the preview under the provider). */
    fun previewCommand(pkgLabel: String, prefs: DexOptPrefs): String {
        // 8.0.0: stepsFor() only accepts real package names, so build the line with a valid stand-in and swap the
        // label in afterwards. (7.6.0 passed "<package>" straight in, which threw and crashed the card on expand.)
        val label = if (isValidPackage(pkgLabel)) pkgLabel else "<package>"
        return stepsFor(PREVIEW_PKG, prefs).joinToString("  &&  ") { it.command.replace(PREVIEW_PKG, label) }
    }

    private const val PREVIEW_PKG = "pkg.placeholder"

    /** Script that kills the compile processes (used by Stop). A bg job is also asked to stop. */
    fun cancelScript(providerId: String): String {
        val kill = "for p in \$(pidof dex2oat64 dex2oat32 dex2oat dex2oatd64 dex2oatd32 2>/dev/null); do kill \$p; done"
        val job = if (providerId == "bg_job") "; cmd package bg-dexopt-job --cancel >/dev/null 2>&1" else ""
        return "$kill$job; true"
    }

    /**
     * The shell script that runs ONE app and streams progress markers on stdout (see [parseLine]).
     * It sizes the app's dex files, starts the real work in the background, and while that runs prints the size of
     * the app's `oat` folder (where the compiled files are written) about 2.5 times a second.
     */
    fun scriptFor(pkg: String, steps: List<DexStep>): String {
        require(isValidPackage(pkg)) { "bad package name" }
        val work = buildString {
            append("work() { rc=0; ")
            for (s in steps) {
                if (s.fatal) append("${s.command}; r=\$?; [ \$r -ne 0 ] && [ \$rc -eq 0 ] && rc=\$r; ")
                else append("${s.command}; ")
            }
            append("return \$rc; }")
        }
        return buildString {
            append("PKG=$pkg; ")
            append("OUT=/data/local/tmp/cg_dexopt_\$\$.out; ")
            append("apk=\$(cmd package path \$PKG 2>/dev/null | sed 's/^package://'); ")
            append("[ -z \"\$apk\" ] && apk=\$(pm path \$PKG 2>/dev/null | sed 's/^package://'); ")
            append("dir=\$(echo \"\$apk\" | head -n1 | sed 's#/[^/]*\$##'); ")
            append("apkb=0; dexb=0; ")
            append("for f in \$apk; do s=\$(stat -c %s \"\$f\" 2>/dev/null); apkb=\$((apkb + \${s:-0})); ")
            append("for n in \$(unzip -l \"\$f\" 2>/dev/null | while read a b c d; do case \"\$d\" in classes*.dex) echo \"\$a\";; esac; done); ")
            append("do dexb=\$((dexb + n)); done; done; ")
            append("base=\$(du -sk \"\$dir/oat\" 2>/dev/null | cut -f1); ")
            append("echo \"@INFO \$apkb \$dexb \${base:-0}\"; ")
            append(work).append("; ")
            append("work > \"\$OUT\" 2>&1 & cpid=\$!; ")
            append("while kill -0 \$cpid 2>/dev/null; do ")
            append("k=\$(du -sk \"\$dir/oat\" 2>/dev/null | cut -f1); ")
            append("d=\$(pidof dex2oat64 dex2oat32 dex2oat dex2oatd64 dex2oatd32 2>/dev/null | cut -d' ' -f1); ")
            append("echo \"@P \${k:-0} \${d:-0}\"; sleep 0.4; done; ")
            append("wait \$cpid; rc=\$?; ")
            append("k=\$(du -sk \"\$dir/oat\" 2>/dev/null | cut -f1); ")
            append("echo \"@END \${k:-0}\"; ")
            append("echo \"@OUT \$(tail -c 300 \"\$OUT\" 2>/dev/null | tr '\\n' ' ')\"; ")
            append("rm -f \"\$OUT\"; ")
            append("echo \"@DONE \$rc\"")
        }
    }

    // ------------------------------------------------------------------ marker lines from the script

    sealed class DexLine {
        data class Info(val apkBytes: Long, val dexBytes: Long, val baseKb: Long) : DexLine()
        data class Progress(val oatKb: Long, val dex2oatPid: Int) : DexLine()
        data class End(val oatKb: Long) : DexLine()
        data class Out(val text: String) : DexLine()
        data class Done(val exitCode: Int) : DexLine()
    }

    fun parseLine(raw: String): DexLine? {
        val line = raw.trim()
        if (!line.startsWith("@")) return null
        val tag = line.substringBefore(' ')
        val rest = line.substringAfter(' ', "").trim()
        val n = rest.split(' ').filter { it.isNotEmpty() }
        fun l(i: Int): Long? = n.getOrNull(i)?.toLongOrNull()
        return when (tag) {
            "@INFO" -> DexLine.Info(l(0) ?: 0L, l(1) ?: 0L, l(2) ?: 0L)
            "@P" -> DexLine.Progress(l(0) ?: 0L, (l(1) ?: 0L).toInt())
            "@END" -> DexLine.End(l(0) ?: 0L)
            "@OUT" -> DexLine.Out(rest)
            "@DONE" -> DexLine.Done((l(0) ?: -1L).toInt())
            else -> null
        }
    }

    // ------------------------------------------------------------------ progress math

    /**
     * Android does not report a percentage while it compiles, so this is an ESTIMATE: how much of the expected
     * output has been written to the app's `oat` folder. [learnedRatio] (output / dex size from an earlier compile
     * with the same filter on this phone) replaces the built-in guess when there is one.
     */
    fun expectedOutputBytes(dexBytes: Long, apkBytes: Long, filter: DexFilter, learnedRatio: Double?): Long {
        val base = if (dexBytes > 0) dexBytes.toDouble() else apkBytes * 0.3
        val ratio = if (learnedRatio != null && learnedRatio > 0.05) learnedRatio else filter.sizeFactor
        return (base * ratio).toLong().coerceAtLeast(0L)
    }

    /**
     * 0..1, or -1 for "unknown". Never reports 1 before the command has really finished, and never more than 0.97
     * while it is still running, because the estimate can be off.
     */
    fun progressFraction(grownBytes: Long, expectedBytes: Long, finished: Boolean): Float {
        if (finished) return 1f
        if (expectedBytes <= 0L) return -1f
        val f = grownBytes.coerceAtLeast(0L).toDouble() / expectedBytes.toDouble()
        return (f.coerceIn(0.0, 1.0) * 0.97).toFloat()
    }

    /** Whole queue: finished apps count fully, the current one by its own fraction (unknown counts as 0). */
    fun overallFraction(done: Int, total: Int, currentFraction: Float): Float {
        if (total <= 0) return 0f
        val cur = if (currentFraction < 0f) 0f else currentFraction.coerceIn(0f, 1f)
        return ((done.coerceIn(0, total) + cur) / total.toFloat()).coerceIn(0f, 1f)
    }

    /** What the finished compile teaches: output size / dex size, kept per filter for better estimates next time. */
    fun learnedRatio(finalKb: Long, dexBytes: Long, old: Double?): Double? {
        if (dexBytes < 64L * 1024L || finalKb <= 0L) return old
        val r = (finalKb * 1024.0) / dexBytes
        if (r < 0.05 || r > 20.0) return old
        return if (old == null) r else old * 0.5 + r * 0.5
    }

    fun fmtBytes(b: Long): String = when {
        b >= 1024L * 1024L * 1024L -> String.format("%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
        b >= 1024L * 1024L -> String.format("%.1f MB", b / (1024.0 * 1024.0))
        b >= 1024L -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
    }

    fun fmtDuration(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%d:%02d", s / 60L, s % 60L)
    }
}
