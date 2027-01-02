package com.example.service

import android.content.Context
import android.os.BatteryManager
import com.example.governor.GovernorEngine
import com.example.model.LogLevel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

data class FloodgateSettings(
    val enabled: Boolean = false,
    val limitPct: Int = 80,
    /** True cuts the power input; false keeps the phone on the charger and only stops the battery filling. */
    val powerPath: Boolean = false,
    val apps: Set<String> = emptySet(),
    val appLimitPct: Int = 20
)

enum class FloodgateState { OFF, UNSUPPORTED, IDLE, CHARGING, HOLDING, FAILED }

/** Charge cut-off for MediaTek phones. Charging method based on a community module whose author I couldn't reach. */
object Floodgate {
    val state = MutableStateFlow(FloodgateState.OFF)
    private const val BYPASS = "/proc/mtk_battery_cmd/current_cmd"
    private const val PATH = "/proc/mtk_battery_cmd/en_power_path"
    private const val RESTORE = "echo '0 0' > $BYPASS; echo 1 > $PATH"
    private const val HYSTERESIS = 2
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun load(ctx: Context): FloodgateSettings {
        val p = ctx.getSharedPreferences("floodgate", Context.MODE_PRIVATE)
        return FloodgateSettings(
            p.getBoolean("on", false), p.getInt("limit", 80), p.getBoolean("path", false),
            p.getStringSet("apps", emptySet()).orEmpty().toSet(), p.getInt("appLimit", 20)
        )
    }

    fun save(ctx: Context, s: FloodgateSettings) {
        ctx.getSharedPreferences("floodgate", Context.MODE_PRIVATE).edit()
            .putBoolean("on", s.enabled).putInt("limit", s.limitPct).putBoolean("path", s.powerPath)
            .putStringSet("apps", s.apps).putInt("appLimit", s.appLimitPct).apply()
    }

    fun start(context: Context, engine: GovernorEngine) {
        val app = context.applicationContext
        val shell = engine.rootShell
        scope.launch {
            var cut: Boolean? = null // the mode in force: true power path, false bypass, null none
            var watched = false
            var failed: Boolean? = null
            // A previous run may have died while holding.
            var stale = load(app).enabled
            while (isActive) {
                delay(5_000L)
                try {
                    val s = load(app)
                    if (stale) { shell.exec(RESTORE); stale = false }
                    suspend fun release() { if (cut != null) { shell.exec(RESTORE); cut = null } }
                    if (!s.enabled || !engine.telemetry.value.isRunning) {
                        release(); failed = null; state.value = FloodgateState.OFF; continue
                    }
                    if (shell.exec("[ -w $BYPASS ] && [ -w $PATH ]").exitCode != 0) {
                        state.value = FloodgateState.UNSUPPORTED; continue
                    }
                    val plugged = shell.exec("cat /sys/class/power_supply/*/online 2>/dev/null").stdout.lines().any { it.trim() == "1" }
                    if (!plugged) { release(); failed = null; state.value = FloodgateState.IDLE; continue }
                    if (failed == s.powerPath) { state.value = FloodgateState.FAILED; continue }

                    var limit = s.limitPct
                    if (s.apps.isNotEmpty()) {
                        val open = shell.exec("dumpsys activity activities | grep ActivityRecord").stdout
                        if (s.apps.any { open.contains(" $it/") }) limit = minOf(limit, s.appLimitPct)
                    }
                    val battery = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                    val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    val hold = limit < 100 && (level >= limit) || limit < 100 && (cut != null && level > limit - HYSTERESIS)
                    if (!hold) { release(); state.value = FloodgateState.CHARGING; continue }

                    val fresh = cut != s.powerPath
                    if (!watched) {
                        // Root-side fallback: charging comes back if the app process dies.
                        val pid = android.os.Process.myPid()
                        shell.exec("nohup sh -c \"while [ -d /proc/$pid ]; do sleep 15; done; echo '0 0' > $BYPASS; echo 1 > $PATH\" >/dev/null 2>&1 &")
                        watched = true
                    }
                    shell.exec("echo ${if (s.powerPath) 0 else 1} > $PATH; echo '0 1' > $BYPASS")
                    cut = s.powerPath
                    if (fresh) {
                        delay(8_000L)
                        val ua = shell.readFile("/sys/class/power_supply/battery/current_now")?.trim()?.toLongOrNull() ?: 0L
                        val status = shell.readFile("/sys/class/power_supply/battery/status")?.trim()
                        if (status == "Charging" && ua > 50_000L) {
                            release(); failed = s.powerPath; state.value = FloodgateState.FAILED
                            engine.log(LogLevel.INFO, "Floodgate", "This method did not stop charging; restored.")
                            continue
                        }
                        engine.log(LogLevel.INFO, "Floodgate", "Holding at $level% (limit $limit%).")
                    }
                    state.value = FloodgateState.HOLDING
                } catch (e: CancellationException) { throw e } catch (_: Throwable) {}
            }
        }
    }
}
