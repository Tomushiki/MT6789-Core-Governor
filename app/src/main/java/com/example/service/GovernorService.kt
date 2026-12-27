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

package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.CoreGovernorApp
import com.example.MainActivity
import com.example.R
import com.example.data.LocaleHelper
import com.example.governor.GovernorEngine
import com.example.governor.StutterHunterRunner
import com.example.model.BatteryState
import com.example.model.GovernorMode
import com.example.model.TelemetryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class GovernorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var telemetryJob: Job? = null
    private var overlayNotifyJob: Job? = null
    private var protectionJob: Job? = null
    private var appControlJob: Job? = null
    private var afterburnToastJob: Job? = null
    private var stutterHunterJob: Job? = null
    private var stutterHunterRunner: StutterHunterRunner? = null
    @Volatile
    private var screenInteractiveFlag: Boolean = true
    private lateinit var engine: GovernorEngine
    private lateinit var overlayController: OverlayController
    private lateinit var minimalOverlay: MinimalOverlayController
    private lateinit var fpsPill: FpsPillController
    private lateinit var gameHudController: GameHudController
    private lateinit var quickPanelController: QuickPanelController
    private lateinit var colorMatrixController: ColorMatrixController
    private lateinit var gameExtrasController: GameExtrasController
    private lateinit var gamePingMonitor: GamePingMonitor
    private lateinit var afterburnToastController: AfterburnToastController
    private var screenReceiverRegistered = false
    private var lastNotificationKey: String? = null
    @Volatile
    private var localizedCtx: Context = this
    private var lastFormattedSignature: Long? = null
    private var cachedContent: NotificationContent? = null
    private var cachedActionLabels: ActionLabels? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    private val notificationManager: NotificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
    private val openIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private val stopIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            1,
            Intent(this, GovernorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private val modeIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            2,
            Intent(this, GovernorService::class.java).apply { action = ACTION_CYCLE_MODE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private val hudIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            4,
            Intent(this, GovernorService::class.java).apply { action = ACTION_OPEN_HUD },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
    private val unlockIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            3,
            Intent(this, GovernorService::class.java).apply { action = ACTION_UNLOCK_OVERLAY },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractiveFlag = false
                    engine.onScreenOff()
                    overlayController.setScreenInteractive(false)
                    minimalOverlay.setScreenInteractive(false)
                    fpsPill.setScreenInteractive(false)
                    gameHudController.setScreenInteractive(false)
                    quickPanelController.setScreenInteractive(false)
                    colorMatrixController.setScreenInteractive(false)
                    gameExtrasController.setScreenInteractive(false)
                    gamePingMonitor.setScreenInteractive(false)
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractiveFlag = true
                    engine.onScreenOn()
                    overlayController.setScreenInteractive(true)
                    minimalOverlay.setScreenInteractive(true)
                    fpsPill.setScreenInteractive(true)
                    gameHudController.setScreenInteractive(true)
                    quickPanelController.setScreenInteractive(true)
                    colorMatrixController.setScreenInteractive(true)
                    gameExtrasController.setScreenInteractive(true)
                    gamePingMonitor.setScreenInteractive(true)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunningFlag = true
        localizedCtx = LocaleHelper.wrap(this)
        engine = (application as CoreGovernorApp).engine
        ensureNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val interactive = pm.isInteractive
        screenInteractiveFlag = interactive
        engine.setInitialScreenInteractive(interactive)
        gamePingMonitor = GamePingMonitor(this, engine, serviceScope)
        gamePingMonitor.setScreenInteractive(interactive)
        gamePingMonitor.start()
        gameExtrasController = GameExtrasController(this, engine, serviceScope)
        gameExtrasController.setScreenInteractive(interactive)
        gameExtrasController.start()
        overlayController = OverlayController(this, engine, serviceScope, pingMonitor = gamePingMonitor)
        overlayController.setScreenInteractive(interactive)
        overlayController.start()
        minimalOverlay = MinimalOverlayController(this, engine, serviceScope)
        minimalOverlay.setScreenInteractive(interactive)
        minimalOverlay.start()
        fpsPill = FpsPillController(this, engine, serviceScope)
        fpsPill.setScreenInteractive(interactive)
        fpsPill.start()
        gameHudController = GameHudController(this, engine, serviceScope)
        gameHudController.setScreenInteractive(interactive)
        gameHudController.start()
        quickPanelController = QuickPanelController(
            this,
            engine,
            serviceScope,
            pingMonitor = gamePingMonitor,
            gameExtrasController = gameExtrasController
        )
        quickPanelController.setScreenInteractive(interactive)
        quickPanelController.start()
        colorMatrixController = ColorMatrixController(this, engine, serviceScope)
        colorMatrixController.setScreenInteractive(interactive)
        colorMatrixController.start()
        afterburnToastController = AfterburnToastController(
            this,
            serviceScope,
            contextWrapper = { LocaleHelper.wrap(it) }
        )
        afterburnToastJob = serviceScope.launch {
            engine.afterburnEvents.collect { evt ->
                afterburnToastController.onEvent(evt)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
    }

    private var stableJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // An explicit stop: do not bring the governor back after the next reboot.
                BootState.setRunning(this, false)
                stableJob?.cancel()
                protectionJob?.cancel()
                protectionJob = null
                appControlJob?.cancel()
                appControlJob = null
                stutterHunterJob?.cancel()
                stutterHunterJob = null
                stutterHunterRunner?.onStop()
                engine.stopProtectionWatchdogAsync()
                BootState.clearGuard(this)
                gamePingMonitor.stop()
                gameExtrasController.stop()
                engine.stopAndRestore()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CYCLE_MODE -> {
                engine.cycleModeOverride()
                return START_STICKY
            }
            ACTION_UNLOCK_OVERLAY -> {
                engine.updateConfig { it.copy(overlayClickThrough = false) }
                notifyIfChanged(engine.telemetry.value)
                return START_STICKY
            }
            ACTION_OPEN_HUD -> {
                quickPanelController.toggleHudFromExternal()
                return START_STICKY
            }
            ACTION_REFRESH_LOCALE -> {
                resetLocalizedNotificationState()
                ensureNotificationChannel()
                notifyIfChanged(engine.telemetry.value)
                overlayController.refreshLocale()
                return START_STICKY
            }
            else -> {
                // Remember that it should be running, so it is restored after a reboot.
                BootState.setRunning(this, true)
                BootState.recordStartedInstall(this)
                // A start by hand (not from the boot receiver) clears the boot guard right away.
                if (intent != null && !intent.getBooleanExtra(EXTRA_FROM_BOOT, false)) BootState.clearGuard(this)
                stableJob?.cancel()
                stableJob = serviceScope.launch {
                    kotlinx.coroutines.delay(BootGuard.STABLE_MS)
                    BootState.clearGuard(this@GovernorService)
                }
                startForegroundCompat(buildNotification(engine.telemetry.value))
                engine.startGovernor()
                observeTelemetry()
                startProtectionLoop()
                startAppControlLoop()
                startStutterHunterLoop()
                return START_STICKY
            }
        }
    }

    private fun startStutterHunterLoop() {
        if (stutterHunterJob?.isActive == true) return
        serviceScope.launch(Dispatchers.IO) {
            KswapdKeeper.run(
                context = applicationContext,
                exec = { script -> engine.rootShell.exec(script).exitCode },
                screenOn = { screenInteractiveFlag },
                log = { engine.log(com.example.model.LogLevel.INFO, "Memory", it) }
            )
        }
        serviceScope.launch(Dispatchers.IO) {
            ZramWritebackKeeper.run(
                context = applicationContext,
                exec = { script -> engine.rootShell.exec(script).exitCode },
                screenOn = { screenInteractiveFlag },
                log = { engine.log(com.example.model.LogLevel.INFO, "Memory", it) },
                read = { script -> engine.rootShell.exec(script).stdout }
            )
        }
        serviceScope.launch(Dispatchers.IO) {
            ArtWatcher.run(
                context = applicationContext,
                exec = { script -> engine.rootShell.exec(script).exitCode },
                screenOn = { screenInteractiveFlag },
                log = { engine.log(com.example.model.LogLevel.INFO, "Memory", it) }
            )
        }
        val runner = stutterHunterRunner ?: StutterHunterRunner(
            context = applicationContext,
            engine = engine,
            isScreenInteractive = { screenInteractiveFlag }
        ).also { stutterHunterRunner = it }
        stutterHunterJob = serviceScope.launch(Dispatchers.IO) {
            runner.run(this)
        }
    }

    private fun startAppControlLoop() {
        engine.appControl.start()
        if (appControlJob?.isActive == true) return
        appControlJob = serviceScope.launch {
            engine.telemetry
                .map { it.foregroundPackage }
                .distinctUntilChanged()
                .collect { engine.appControl.onForeground(it) }
        }
    }

    private fun startProtectionLoop() {
        if (protectionJob?.isActive == true) return
        if (engine.config.value.protectFromKillEnabled) {
            engine.processProtection.touchStopFlag()
        }
        protectionJob = serviceScope.launch(Dispatchers.IO) {
            val initialEnabled = engine.config.value.protectFromKillEnabled
            engine.processProtection.applyAndVerify(
                enabled = initialEnabled,
                watchServiceAlive = initialEnabled
            )
            while (isActive) {
                kotlinx.coroutines.delay(30_000L)
                engine.processProtection.periodicMaintain(engine.config.value.protectFromKillEnabled)
            }
        }
    }

    private fun observeTelemetry() {
        if (overlayNotifyJob?.isActive != true) {
            overlayNotifyJob = serviceScope.launch(Dispatchers.Default) {
                engine.config
                    .map { it.overlayEnabled to it.overlayClickThrough }
                    .distinctUntilChanged()
                    .collectLatest {
                        notifyIfChanged(engine.telemetry.value)
                    }
            }
        }
        if (telemetryJob?.isActive == true) return
        telemetryJob = serviceScope.launch(Dispatchers.Default) {
            var lastNotifyMs = 0L
            engine.telemetry.collectLatest { state ->
                val now = System.currentTimeMillis()
                if (now - lastNotifyMs >= 900L) {
                    lastNotifyMs = now
                    notifyIfChanged(state)
                }
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private data class NotificationContent(
        val key: String,
        val statusTitle: String,
        val telemetryLine: String,
        val showUnlock: Boolean
    )

    private data class ActionLabels(
        val hud: String,
        val mode: String,
        val stop: String,
        val unlock: String
    )

    @Synchronized
    private fun resetLocalizedNotificationState() {
        localizedCtx = LocaleHelper.wrap(this)
        lastNotificationKey = null
        lastNotifyStructKey = -1
        lastFormattedSignature = null
        cachedContent = null
        cachedActionLabels = null
    }

    private fun actionLabels(): ActionLabels {
        cachedActionLabels?.let { return it }
        val c = localizedCtx
        return ActionLabels(
            hud = c.getString(R.string.action_toggle_hud),
            mode = c.getString(R.string.action_toggle_mode),
            stop = c.getString(R.string.action_stop_governor),
            unlock = c.getString(R.string.action_unlock_overlay)
        ).also { cachedActionLabels = it }
    }

    private fun signatureMix(h: Long, v: Int): Long = (h xor v.toLong()) * 1_099_511_628_211L

    /** v6.1.8: cheap primitive fingerprint of everything [buildNotificationContent] renders. */
    private fun notificationSignature(state: TelemetryState, showUnlock: Boolean): Long {
        var h = -3_750_763_034_362_895_579L
        val clusters = state.clusters
        val capShown = state.effectiveCpuCapPct < 99.5f || state.effectiveGpuCapPct < 99.5f
        h = signatureMix(h, if (state.isRunning) 1 else 0)
        h = signatureMix(h, state.activeMode.ordinal)
        h = signatureMix(h, if (capShown) 1 else 0)
        h = signatureMix(h, state.effectiveCpuCapPct.toInt())
        h = signatureMix(h, state.effectiveGpuCapPct.toInt())
        h = signatureMix(h, clusters.size)
        for (c in clusters) {
            h = signatureMix(h, c.policyId)
            h = signatureMix(h, (c.targetFreqKhz / 1000L).toInt())
        }
        h = signatureMix(h, if (state.gpu.available) 1 else 0)
        h = signatureMix(h, (state.gpu.targetFreqKhz / 1000L).toInt())
        h = signatureMix(h, state.batteryState.ordinal)
        when (state.batteryState) {
            BatteryState.CHARGING -> h = signatureMix(h, Math.round(state.chargeWatts * 100f))
            BatteryState.DISCHARGING -> h = signatureMix(h, Math.round(state.watts * 100f))
            else -> {}
        }
        h = signatureMix(h, Math.round(state.temperatureC * 10f))
        h = signatureMix(h, if (showUnlock) 1 else 0)
        return h
    }

    private fun buildNotificationContent(state: TelemetryState, showUnlock: Boolean): NotificationContent {
        val statusTitle = if (state.isRunning) {
            val modeLabel = localizedCtx.getString(
                if (state.activeMode == GovernorMode.GAME) R.string.mode_game else R.string.mode_normal
            )
            val capText = if (state.effectiveCpuCapPct < 99.5f || state.effectiveGpuCapPct < 99.5f) {
                localizedCtx.getString(
                    R.string.notif_cap_suffix,
                    state.effectiveCpuCapPct.toInt(),
                    state.effectiveGpuCapPct.toInt()
                )
            } else ""
            localizedCtx.getString(R.string.notif_title_running, modeLabel, capText)
        } else {
            localizedCtx.getString(R.string.notif_title_initializing)
        }

        val clustersSummary = state.clusters.joinToString(" | ") { c ->
            "P${c.policyId}:${c.targetFreqKhz / 1000}M"
        }
        val gpuText = if (state.gpu.available) "GPU:${state.gpu.targetFreqKhz / 1000}M" else ""
        val powerText = when (state.batteryState) {
            BatteryState.CHARGING -> localizedCtx.getString(
                R.string.notif_power_charging,
                String.format(Locale.US, "%.2f", state.chargeWatts)
            )
            BatteryState.FULL_PLUGGED -> localizedCtx.getString(R.string.notif_power_plugged)
            BatteryState.DISCHARGING -> localizedCtx.getString(
                R.string.notif_power_discharging,
                String.format(Locale.US, "%.2f", state.watts)
            )
            BatteryState.UNKNOWN -> localizedCtx.getString(R.string.notif_power_unknown)
        }
        val telemetryLine = localizedCtx.getString(
            R.string.notif_telemetry_line,
            String.format(Locale.US, "%.1f", state.temperatureC),
            powerText,
            clustersSummary,
            gpuText
        ).trim()
        val key = "$statusTitle\u0000$telemetryLine\u0000$showUnlock"
        return NotificationContent(key, statusTitle, telemetryLine, showUnlock)
    }

    @Synchronized
    private fun buildNotification(state: TelemetryState): Notification {
        val cfg = engine.config.value
        val showUnlock = cfg.overlayEnabled && cfg.overlayClickThrough
        val content = buildNotificationContent(state, showUnlock)
        lastNotificationKey = content.key
        cachedContent = content
        lastFormattedSignature = notificationSignature(state, showUnlock)
        return buildNotification(content)
    }

    @Synchronized
    private fun buildNotification(content: NotificationContent): Notification {
        val labels = actionLabels()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(content.statusTitle)
            .setContentText(content.telemetryLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, labels.hud, hudIntent)
            .addAction(0, labels.mode, modeIntent)
            .addAction(0, labels.stop, stopIntent)

        if (content.showUnlock) {
            builder.addAction(0, labels.unlock, unlockIntent)
        }
        return builder.build()
    }

    private var lastNotifyPostMs = 0L
    private var lastNotifyStructKey = -1

    /**
     * v5.3.5: the notification text carries live watts, temperature, clock targets and the throttle cap percentages, which change
     * almost every tick. Each repost makes system_server and SystemUI rebuild it, which can hitch a game on throttled clocks
     * (a hitch about every second). A change of run state, mode or the unlock button is posted at once; plain number changes
     * at most once every [NOTIFY_MIN_INTERVAL_MS].
     * v6.1.8: a primitive signature gates localized formatting so unchanged ticks only compare one Long.
     */
    @Synchronized
    private fun notifyIfChanged(state: TelemetryState) {
        val cfg = engine.config.value
        val showUnlock = cfg.overlayEnabled && cfg.overlayClickThrough
        val signature = notificationSignature(state, showUnlock)
        val cached = cachedContent
        val content = if (cached != null && lastFormattedSignature == signature) {
            cached
        } else {
            buildNotificationContent(state, showUnlock).also {
                cachedContent = it
                lastFormattedSignature = signature
            }
        }
        if (content.key == lastNotificationKey) return
        val now = android.os.SystemClock.elapsedRealtime()
        val structKey = (if (state.isRunning) 1 else 0) or
            (state.activeMode.ordinal shl 1) or
            (if (showUnlock) 1 shl 8 else 0)
        if (structKey == lastNotifyStructKey && now - lastNotifyPostMs < NOTIFY_MIN_INTERVAL_MS) return
        lastNotifyStructKey = structKey
        lastNotifyPostMs = now
        lastNotificationKey = content.key
        notificationManager.notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                localizedCtx.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = localizedCtx.getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        isRunningFlag = false
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: IllegalArgumentException) {
            }
            screenReceiverRegistered = false
        }
        overlayController.stop()
        minimalOverlay.stop()
        fpsPill.stop()
        gameHudController.stop()
        quickPanelController.stop()
        colorMatrixController.stop()
        gameExtrasController.stop()
        gamePingMonitor.stop()
        afterburnToastController.dismissNow()
        engine.stopAndRestore()
        engine.storage.flush()
        engine.powerModel.flush()
        engine.appDemand.flush()
        engine.batteryEstimator.flush()
        engine.batteryWear.flush()
        engine.rating.flush()
        stableJob?.cancel()
        protectionJob?.cancel()
        appControlJob?.cancel()
        stutterHunterJob?.cancel()
        stutterHunterJob = null
        stutterHunterRunner?.onStop()
        afterburnToastJob?.cancel()
        overlayNotifyJob?.cancel()
        telemetryJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFY_MIN_INTERVAL_MS = 10_000L
        const val CHANNEL_ID = "core_governor_service"
        const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.example.action.START_GOVERNOR"
        const val ACTION_STOP = "com.example.action.STOP_GOVERNOR"
        const val ACTION_CYCLE_MODE = "com.example.action.CYCLE_MODE"
        const val ACTION_UNLOCK_OVERLAY = "com.example.action.UNLOCK_OVERLAY"
        const val ACTION_OPEN_HUD = "com.example.action.OPEN_HUD"
        const val ACTION_REFRESH_LOCALE = "com.example.action.REFRESH_LOCALE"
        const val EXTRA_FROM_BOOT = "com.example.extra.FROM_BOOT"

        @Volatile
        private var isRunningFlag: Boolean = false

        fun start(context: Context, fromBoot: Boolean = false) {
            val intent = Intent(context, GovernorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FROM_BOOT, fromBoot)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** v3.8.1: true while the service is alive (used by the Quick Settings tile). */
        fun isRunning(): Boolean = isRunningFlag

        fun stop(context: Context) {
            val intent = Intent(context, GovernorService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun refreshLocale(context: Context) {
            if (!isRunningFlag) return
            val intent = Intent(context, GovernorService::class.java).apply { action = ACTION_REFRESH_LOCALE }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }
    }
}
