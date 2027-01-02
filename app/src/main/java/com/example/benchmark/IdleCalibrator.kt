package com.example.benchmark

import android.content.Context
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import com.example.governor.GovernorEngine
import com.example.model.LogLevel
import kotlinx.coroutines.*
import java.io.File

/** Calibrates one point at a time while the screen is on and nobody is using the phone. */
class IdleCalibrator(context: Context, private val engine: GovernorEngine, private val bench: BenchmarkController) {
    private val app = context.applicationContext
    private val store = IdleStore(File(app.filesDir, "idle_calibration.json"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var quietSince = 0L
    private var lastRun = 0L

    fun start() {
        scope.launch {
            while (isActive) {
                delay(CHECK_MS)
                try { tick() } catch (e: CancellationException) { throw e } catch (_: Throwable) {}
            }
        }
    }

    /** Screen on, on battery, charged enough, and no sound or call. */
    private fun calm(): Boolean {
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val battery = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return power.isInteractive && !power.isPowerSaveMode && !battery.isCharging &&
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) >= 30 &&
            !audio.isMusicActive && audio.mode == AudioManager.MODE_NORMAL
    }

    private suspend fun cpuTimes(): Pair<Long, Long>? {
        val v = engine.rootShell.readFile("/proc/stat")?.lineSequence()?.firstOrNull()
            ?.split(' ')?.mapNotNull { it.toLongOrNull() } ?: return null
        if (v.size < 5) return null
        return v.take(8).sum() to (v[3] + v[4])
    }

    private suspend fun tick() {
        val now = System.currentTimeMillis()
        if (!engine.telemetry.value.isRunning || !engine.config.value.phoenixBoostEnabled || !calm() || bench.isBusy) {
            quietSince = 0L
            return
        }
        engine.interaction.setActive(true, true)
        if (quietSince == 0L) quietSince = now
        val a = cpuTimes() ?: return
        delay(3_000L)
        val b = cpuTimes() ?: return
        val total = (b.first - a.first).coerceAtLeast(1L)
        if (100f * (total - (b.second - a.second)) / total >= MAX_CPU_PCT) quietSince = now
        val idleFrom = maxOf(quietSince, engine.interaction.lastTouchMs)
        if (now - idleFrom < IDLE_MS || now - lastRun < GAP_MS) return

        val started = System.currentTimeMillis()
        if (!bench.startIdleStep(store)) return
        lastRun = started
        engine.log(LogLevel.INFO, "IdleCal", "Measuring one point while idle.")
        while (bench.isBusy) {
            // Pausing the governor turns the touch signal off, so keep it on here.
            engine.interaction.setActive(true, true)
            if (engine.interaction.lastTouchMs > started || !calm()) {
                bench.cancel()
                quietSince = 0L
            }
            delay(200L)
        }
    }

    private companion object {
        const val CHECK_MS = 15_000L
        const val IDLE_MS = 180_000L
        const val GAP_MS = 600_000L
        const val MAX_CPU_PCT = 40f
    }
}
