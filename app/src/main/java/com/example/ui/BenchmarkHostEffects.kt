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

package com.example.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.benchmark.AbortReason
import com.example.benchmark.BenchmarkController
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val BENCH_BRIGHTNESS = 0.4f

/**
 * Lives at the root so it works on every tab: fixed brightness, screen kept on and locked rotation
 * while a benchmark runs, and the run is stopped when the app leaves the foreground. All of it is
 * window state, so Android drops it by itself if the app dies.
 */
@Composable
fun BenchmarkHostEffects(controller: BenchmarkController) {
    val context = LocalContext.current
    val runningFlow = remember(controller) { controller.state.map { it.running }.distinctUntilChanged() }
    val running by runningFlow.collectAsStateWithLifecycle(controller.state.value.running)
    val activity = context as? ComponentActivity ?: return
    DisposableEffect(activity, running) {
        // Captured: onDispose must release what THIS effect held, not read the new value.
        val held = running
        if (held) holdScreen(activity)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !activity.isChangingConfigurations) {
                controller.abort(AbortReason.APP_LEFT)
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            if (held) releaseScreen(activity)
        }
    }
}

private fun holdScreen(activity: Activity) {
    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    activity.window.attributes = activity.window.attributes.apply { screenBrightness = BENCH_BRIGHTNESS }
    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
}

private fun releaseScreen(activity: Activity) {
    activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    activity.window.attributes = activity.window.attributes.apply {
        screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    }
    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
}
