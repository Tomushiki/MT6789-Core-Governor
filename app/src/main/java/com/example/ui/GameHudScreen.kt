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

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.Canvas
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.model.CrosshairStyle
import com.example.model.GameHudConfig
import com.example.model.GameHudStyle
import com.example.model.GameNotificationMode
import com.example.service.CrosshairPainter
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import com.example.ui.components.SettingSwitchRow
import kotlin.math.roundToInt

private val CROSSHAIR_COLORS = listOf(
    0xFFFF1744.toInt(), 0xFF00E676.toInt(), 0xFF40C4FF.toInt(), 0xFFFFEA00.toInt(),
    0xFFFFFFFF.toInt(), 0xFFE040FB.toInt(), 0xFFFF9100.toInt()
)
private val TINT_COLORS = listOf(
    0xFFFF9800.toInt(), 0xFFFF3D00.toInt(), 0xFF00E676.toInt(), 0xFF2979FF.toInt(),
    0xFFAA00FF.toInt(), 0xFFFFEA00.toInt()
)

/** Home tab, third page: crosshair and screen colour filter. Changes apply live. */
@Composable
fun GameHudScreen(
    config: GameHudConfig,
    onUpdate: ((GameHudConfig) -> GameHudConfig) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "hud_panel") { QuickPanelCard(config, onUpdate) }
        item(key = "hud_game_extras") { GameExtrasCard(config, onUpdate) }
        item(key = "hud_color") { ColorCard(config, onUpdate) }
        item(key = "hud_crosshair") { CrosshairCard(config, onUpdate) }
        item(key = "hud_filter") { FilterCard(config, onUpdate) }
    }
}

@Composable
private fun GameExtrasCard(c: GameHudConfig, onUpdate: ((GameHudConfig) -> GameHudConfig) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val nm = remember(context) { context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager }

    var dndGranted by remember { mutableStateOf(nm?.isNotificationPolicyAccessGranted == true) }
    var writeSettingsGranted by remember { mutableStateOf(Settings.System.canWrite(context)) }

    DisposableEffect(lifecycleOwner, context, nm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                dndGranted = nm?.isNotificationPolicyAccessGranted == true
                writeSettingsGranted = Settings.System.canWrite(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    EcuCard {
        Text(
            text = stringResource(R.string.hud_extras_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.hud_extras_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.hud_extras_notif_title),
            style = MaterialTheme.typography.titleSmall
        )
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            GameNotificationMode.entries.forEach { mode ->
                FilterChip(
                    selected = c.notifSuppressMode == mode,
                    onClick = { onUpdate { it.copy(notifSuppressMode = mode) } },
                    label = { Text(stringResource(mode.labelRes)) },
                    modifier = Modifier.testTag("hud_extras_notif_${mode.name.lowercase()}")
                )
            }
        }
        when (c.notifSuppressMode) {
            GameNotificationMode.DND -> {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        if (dndGranted) R.string.hud_extras_dnd_granted else R.string.hud_extras_dnd_missing
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dndGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
                if (!dndGranted) {
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            try {
                                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                            } catch (_: Throwable) {
                            }
                        },
                        modifier = Modifier.testTag("hud_extras_dnd_grant")
                    ) {
                        Text(stringResource(R.string.hud_extras_dnd_grant_btn))
                    }
                }
            }
            GameNotificationMode.HEADS_UP_ONLY -> {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.hud_extras_notif_headsup_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            GameNotificationMode.OFF -> Unit
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Spacer(Modifier.height(12.dp))

        SettingSwitchRow(
            title = stringResource(R.string.hud_extras_brightness_title),
            explanation = stringResource(R.string.hud_extras_brightness_desc),
            checked = c.brightnessLockEnabled,
            onCheckedChange = { v -> onUpdate { it.copy(brightnessLockEnabled = v) } },
            testTag = "hud_extras_brightness_switch"
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_extras_brightness_keep),
            explanation = stringResource(R.string.hud_extras_brightness_keep_desc),
            checked = c.brightnessKeepCurrent,
            enabled = c.brightnessLockEnabled,
            onCheckedChange = { v -> onUpdate { it.copy(brightnessKeepCurrent = v) } },
            testTag = "hud_extras_brightness_keep_switch"
        )
        Spacer(Modifier.height(8.dp))
        SettingSliderRow(
            title = stringResource(R.string.hud_extras_brightness_level),
            valueText = "${c.brightnessLockPct}%",
            explanation = stringResource(R.string.hud_extras_brightness_level_desc),
            value = c.brightnessLockPct.toFloat(),
            valueRange = 5f..100f,
            enabled = c.brightnessLockEnabled && !c.brightnessKeepCurrent,
            onValueChange = { v -> onUpdate { it.copy(brightnessLockPct = v.roundToInt().coerceIn(5, 100)) } },
            testTag = "hud_extras_brightness_slider"
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(
                if (writeSettingsGranted) R.string.hud_extras_write_settings_granted
                else R.string.hud_extras_write_settings_missing
            ),
            style = MaterialTheme.typography.bodySmall,
            color = if (writeSettingsGranted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!writeSettingsGranted) {
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = {
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (_: Throwable) {
                        try {
                            context.startActivity(
                                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Throwable) {
                        }
                    }
                },
                modifier = Modifier.testTag("hud_extras_write_settings_grant")
            ) {
                Text(stringResource(R.string.hud_extras_write_settings_btn))
            }
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Spacer(Modifier.height(12.dp))

        SettingSwitchRow(
            title = stringResource(R.string.hud_extras_ram_clean_title),
            explanation = stringResource(R.string.hud_extras_ram_clean_desc),
            checked = c.ramCleanOnGameStart,
            onCheckedChange = { v -> onUpdate { it.copy(ramCleanOnGameStart = v) } },
            testTag = "hud_extras_ram_clean_switch"
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_extras_ram_drop_caches),
            explanation = stringResource(R.string.hud_extras_ram_drop_caches_desc),
            checked = c.ramCleanDropCaches,
            enabled = c.ramCleanOnGameStart,
            onCheckedChange = { v -> onUpdate { it.copy(ramCleanDropCaches = v) } },
            testTag = "hud_extras_ram_drop_caches_switch"
        )
    }
}

@Composable
private fun ColorCard(config: GameHudConfig, onUpdate: ((GameHudConfig) -> GameHudConfig) -> Unit) {
    val k = config.color
    val status by com.example.service.ColorMatrixStatus.state.collectAsState()
    val detail by com.example.service.ColorMatrixStatus.detail.collectAsState()
    val pending by com.example.service.ColorMatrixStatus.pending.collectAsState()
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    /** Anything that would turn the matrix on first needs the warning accepted once. */
    fun guarded(action: () -> Unit) { if (k.warned) action() else pendingAction = action }
    fun upd(t: (com.example.model.ColorMatrixConfig) -> com.example.model.ColorMatrixConfig) =
        guarded { onUpdate { it.copy(color = t(it.color).let { n -> n.copy(presetId = if (n == it.color) n.presetId else "custom") }) } }
    pendingAction?.let { act ->
        AlertDialog(
            onDismissRequest = { pendingAction = null },
            title = { Text(stringResource(R.string.hud_color_warn_title)) },
            text = { Text(stringResource(R.string.hud_color_warn_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onUpdate { it.copy(color = it.color.copy(warned = true)) }
                    pendingAction = null
                    act()
                }) { Text(stringResource(R.string.hud_color_warn_ok)) }
            },
            dismissButton = { TextButton(onClick = { pendingAction = null }) { Text(stringResource(R.string.hud_color_warn_cancel)) } }
        )
    }
    EcuCard {
        Text(
            text = stringResource(R.string.hud_color_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_color_enable),
            explanation = stringResource(R.string.hud_color_enable_desc),
            checked = k.enabled,
            onCheckedChange = { v ->
                if (v) guarded { onUpdate { it.copy(color = it.color.copy(enabled = true)) } }
                else onUpdate { it.copy(color = it.color.copy(enabled = false)) }
            },
            testTag = "hud_color_switch"
        )
        SettingSwitchRow(
            title = stringResource(R.string.hud_color_game_only),
            explanation = "",
            checked = k.gameOnly,
            onCheckedChange = { v -> onUpdate { it.copy(color = it.color.copy(gameOnly = v)) } }
        )
        Text(
            text = when (status) {
                com.example.service.ColorMatrixStatus.State.OK -> stringResource(R.string.hud_color_status_ok)
                com.example.service.ColorMatrixStatus.State.OFF -> stringResource(R.string.hud_color_status_off)
                com.example.service.ColorMatrixStatus.State.FAILED -> stringResource(R.string.hud_color_status_failed) +
                    if (detail.isNotEmpty()) "\n$detail" else ""
            },
            style = MaterialTheme.typography.bodySmall
        )
        if (detail.isNotEmpty()) {
            Text(
                text = stringResource(R.string.hud_color_reply, detail),
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (pending) {
            Spacer(Modifier.height(8.dp))
            Text(text = stringResource(R.string.hud_color_trial), style = MaterialTheme.typography.titleSmall)
            OutlinedButton(
                onClick = { com.example.service.ColorMatrixStatus.confirm() },
                modifier = Modifier.testTag("hud_color_keep")
            ) { Text(stringResource(R.string.hud_color_keep)) }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.hud_color_warn_short),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.height(8.dp))
        Text(text = stringResource(R.string.hud_color_method), style = MaterialTheme.typography.titleSmall)
        Text(text = stringResource(R.string.hud_color_method_desc), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (1..3).forEach { m ->
                FilterChip(
                    selected = k.method == m,
                    onClick = { onUpdate { it.copy(color = it.color.copy(method = m)) } },
                    label = { Text("$m") }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(text = stringResource(R.string.hud_color_presets), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            com.example.service.ColorPresets.all.forEach { p ->
                FilterChip(
                    selected = k.presetId == p.id,
                    onClick = { guarded { onUpdate { it.copy(color = com.example.service.ColorPresets.apply(p, it.color)) } } },
                    label = { Text(p.name) }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        SettingSliderRow(
            title = stringResource(R.string.hud_color_contrast), valueText = "${k.contrastPct}%",
            explanation = stringResource(R.string.hud_color_contrast_desc),
            value = k.contrastPct.toFloat(), valueRange = 50f..200f,
            onValueChange = { v -> upd { it.copy(contrastPct = v.roundToInt(), enabled = true) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_color_saturation), valueText = "${k.saturationPct}%",
            explanation = stringResource(R.string.hud_color_saturation_desc),
            value = k.saturationPct.toFloat(), valueRange = 0f..250f,
            onValueChange = { v -> upd { it.copy(saturationPct = v.roundToInt(), enabled = true) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_color_brightness), valueText = "${k.brightnessPct}",
            explanation = stringResource(R.string.hud_color_brightness_desc),
            value = k.brightnessPct.toFloat(), valueRange = -50f..50f,
            onValueChange = { v -> upd { it.copy(brightnessPct = v.roundToInt(), enabled = true) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_color_warmth), valueText = "${k.warmth}",
            explanation = stringResource(R.string.hud_color_warmth_desc),
            value = k.warmth.toFloat(), valueRange = -100f..100f,
            onValueChange = { v -> upd { it.copy(warmth = v.roundToInt(), enabled = true) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_color_red), valueText = "${k.redPct}%",
            explanation = stringResource(R.string.hud_color_channel_desc),
            value = k.redPct.toFloat(), valueRange = 50f..150f,
            onValueChange = { v -> upd { it.copy(redPct = v.roundToInt(), enabled = true) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_color_green), valueText = "${k.greenPct}%",
            explanation = stringResource(R.string.hud_color_channel_desc),
            value = k.greenPct.toFloat(), valueRange = 50f..150f,
            onValueChange = { v -> upd { it.copy(greenPct = v.roundToInt(), enabled = true) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_color_blue), valueText = "${k.bluePct}%",
            explanation = stringResource(R.string.hud_color_channel_desc),
            value = k.bluePct.toFloat(), valueRange = 50f..150f,
            onValueChange = { v -> upd { it.copy(bluePct = v.roundToInt(), enabled = true) } }
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { onUpdate { it.copy(color = com.example.service.ColorPresets.apply(com.example.service.ColorPresets.all.first(), it.color)) } },
            modifier = Modifier.testTag("hud_color_reset")
        ) { Text(stringResource(R.string.hud_color_reset)) }
    }
}

@Composable
private fun QuickPanelCard(c: GameHudConfig, onUpdate: ((GameHudConfig) -> GameHudConfig) -> Unit) {
    EcuCard {
        Text(
            text = stringResource(R.string.hud_panel_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_quick_panel),
            explanation = stringResource(R.string.hud_quick_panel_desc),
            checked = c.quickPanelEnabled,
            onCheckedChange = { v -> onUpdate { it.copy(quickPanelEnabled = v) } },
            testTag = "hud_quick_panel_switch"
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.hud_theme_label),
            style = MaterialTheme.typography.titleSmall
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.hud_theme_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            GameHudStyle.entries.forEach { style ->
                FilterChip(
                    selected = c.hudStyle == style,
                    onClick = { onUpdate { it.copy(hudStyle = style) } },
                    enabled = c.quickPanelEnabled,
                    label = { Text(stringResource(style.labelRes)) },
                    modifier = Modifier.testTag("hud_theme_${style.name.lowercase()}")
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_quick_panel_right),
            explanation = "",
            checked = c.quickPanelRight,
            onCheckedChange = { v -> onUpdate { it.copy(quickPanelRight = v) } }
        )
        SettingSwitchRow(
            title = stringResource(R.string.hud_touch_through),
            explanation = stringResource(R.string.hud_touch_through_desc),
            checked = c.touchThrough,
            onCheckedChange = { v -> onUpdate { it.copy(touchThrough = v) } },
            testTag = "hud_touch_through_switch"
        )
    }
}

@Composable
private fun CrosshairCard(c: GameHudConfig, onUpdate: ((GameHudConfig) -> GameHudConfig) -> Unit) {
    EcuCard {
        Text(
            text = stringResource(R.string.hud_crosshair_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(8.dp))
        CrosshairPreview(c)
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_crosshair_enable),
            explanation = stringResource(R.string.hud_needs_overlay_permission),
            checked = c.crosshairEnabled,
            onCheckedChange = { v -> onUpdate { it.copy(crosshairEnabled = v) } },
            testTag = "hud_crosshair_switch"
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CrosshairStyle.entries.forEach { style ->
                FilterChip(
                    selected = c.crosshairStyle == style,
                    onClick = { onUpdate { it.copy(crosshairStyle = style) } },
                    label = { Text(stringResource(style.labelRes)) },
                    modifier = Modifier.testTag("hud_style_${style.name.lowercase()}")
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        ColorSwatches(CROSSHAIR_COLORS, c.crosshairColor) { col -> onUpdate { it.copy(crosshairColor = col) } }
        Spacer(Modifier.height(8.dp))
        SettingSliderRow(
            title = stringResource(R.string.hud_size),
            valueText = "${c.crosshairSizeDp} dp",
            explanation = stringResource(R.string.hud_size_desc),
            value = c.crosshairSizeDp.toFloat(),
            valueRange = 6f..60f,
            onValueChange = { v -> onUpdate { it.copy(crosshairSizeDp = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_thickness),
            valueText = "${c.crosshairThicknessDp} dp",
            explanation = stringResource(R.string.hud_thickness_desc),
            value = c.crosshairThicknessDp.toFloat(),
            valueRange = 1f..6f,
            steps = 4,
            onValueChange = { v -> onUpdate { it.copy(crosshairThicknessDp = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_gap),
            valueText = "${c.crosshairGapDp} dp",
            explanation = stringResource(R.string.hud_gap_desc),
            value = c.crosshairGapDp.toFloat(),
            valueRange = 0f..16f,
            onValueChange = { v -> onUpdate { it.copy(crosshairGapDp = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_opacity),
            valueText = "${c.crosshairOpacityPct}%",
            explanation = stringResource(R.string.hud_opacity_desc),
            value = c.crosshairOpacityPct.toFloat(),
            valueRange = 20f..100f,
            onValueChange = { v -> onUpdate { it.copy(crosshairOpacityPct = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_offset_x),
            valueText = "${c.crosshairOffsetXDp} dp",
            explanation = stringResource(R.string.hud_offset_desc),
            value = c.crosshairOffsetXDp.toFloat(),
            valueRange = -150f..150f,
            onValueChange = { v -> onUpdate { it.copy(crosshairOffsetXDp = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_offset_y),
            valueText = "${c.crosshairOffsetYDp} dp",
            explanation = stringResource(R.string.hud_offset_desc),
            value = c.crosshairOffsetYDp.toFloat(),
            valueRange = -150f..150f,
            onValueChange = { v -> onUpdate { it.copy(crosshairOffsetYDp = v.roundToInt()) } }
        )
        SettingSwitchRow(
            title = stringResource(R.string.hud_outline),
            explanation = stringResource(R.string.hud_outline_desc),
            checked = c.crosshairOutline,
            onCheckedChange = { v -> onUpdate { it.copy(crosshairOutline = v) } }
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_game_only),
            explanation = stringResource(R.string.hud_game_only_desc),
            checked = c.crosshairGameOnly,
            onCheckedChange = { v -> onUpdate { it.copy(crosshairGameOnly = v) } },
            testTag = "hud_crosshair_game_only"
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                onUpdate { d ->
                    val fresh = GameHudConfig()
                    d.copy(
                        crosshairStyle = fresh.crosshairStyle, crosshairColor = fresh.crosshairColor,
                        crosshairSizeDp = fresh.crosshairSizeDp, crosshairThicknessDp = fresh.crosshairThicknessDp,
                        crosshairGapDp = fresh.crosshairGapDp, crosshairOpacityPct = fresh.crosshairOpacityPct,
                        crosshairOutline = fresh.crosshairOutline, crosshairOffsetXDp = 0, crosshairOffsetYDp = 0
                    )
                }
            },
            modifier = Modifier.testTag("hud_crosshair_reset")
        ) { Text(stringResource(R.string.hud_reset_crosshair)) }
    }
}

@Composable
private fun FilterCard(c: GameHudConfig, onUpdate: ((GameHudConfig) -> GameHudConfig) -> Unit) {
    EcuCard {
        Text(
            text = stringResource(R.string.hud_filter_title),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(8.dp))
        SettingSwitchRow(
            title = stringResource(R.string.hud_filter_enable),
            explanation = stringResource(R.string.hud_filter_desc),
            checked = c.filterEnabled,
            onCheckedChange = { v -> onUpdate { it.copy(filterEnabled = v) } },
            testTag = "hud_filter_switch"
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.hud_looks),
            style = MaterialTheme.typography.titleSmall
        )
        Spacer(Modifier.height(4.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LookChip(R.string.hud_look_off) { onUpdate { it.copy(filterTintPct = 0, filterWarmthPct = 0, filterDimPct = 0) } }
            LookChip(R.string.hud_look_warm) {
                onUpdate { it.copy(filterTintPct = 0, filterWarmthPct = 40, filterDimPct = 0, filterEnabled = true) }
            }
            LookChip(R.string.hud_look_night) {
                onUpdate { it.copy(filterTintPct = 0, filterWarmthPct = 60, filterDimPct = 25, filterEnabled = true) }
            }
            LookChip(R.string.hud_look_cool) {
                onUpdate { it.copy(filterTintColor = 0xFF2979FF.toInt(), filterTintPct = 12, filterWarmthPct = 0, filterDimPct = 0, filterEnabled = true) }
            }
            LookChip(R.string.hud_look_green) {
                onUpdate { it.copy(filterTintColor = 0xFF00E676.toInt(), filterTintPct = 22, filterWarmthPct = 0, filterDimPct = 10, filterEnabled = true) }
            }
        }
        Spacer(Modifier.height(8.dp))
        ColorSwatches(TINT_COLORS, c.filterTintColor) { col -> onUpdate { it.copy(filterTintColor = col) } }
        Spacer(Modifier.height(8.dp))
        SettingSliderRow(
            title = stringResource(R.string.hud_tint),
            valueText = "${c.filterTintPct}%",
            explanation = stringResource(R.string.hud_tint_desc),
            value = c.filterTintPct.toFloat(),
            valueRange = 0f..60f,
            onValueChange = { v -> onUpdate { it.copy(filterTintPct = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_warmth),
            valueText = "${c.filterWarmthPct}%",
            explanation = stringResource(R.string.hud_warmth_desc),
            value = c.filterWarmthPct.toFloat(),
            valueRange = 0f..100f,
            onValueChange = { v -> onUpdate { it.copy(filterWarmthPct = v.roundToInt()) } }
        )
        SettingSliderRow(
            title = stringResource(R.string.hud_dim),
            valueText = "${c.filterDimPct}%",
            explanation = stringResource(R.string.hud_dim_desc),
            value = c.filterDimPct.toFloat(),
            valueRange = 0f..70f,
            onValueChange = { v -> onUpdate { it.copy(filterDimPct = v.roundToInt()) } }
        )
        SettingSwitchRow(
            title = stringResource(R.string.hud_game_only),
            explanation = stringResource(R.string.hud_game_only_desc),
            checked = c.filterGameOnly,
            onCheckedChange = { v -> onUpdate { it.copy(filterGameOnly = v) } },
            testTag = "hud_filter_game_only"
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.hud_filter_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LookChip(labelRes: Int, onClick: () -> Unit) {
    FilterChip(selected = false, onClick = onClick, label = { Text(stringResource(labelRes)) })
}

@Composable
private fun ColorSwatches(colors: List<Int>, selected: Int, onPick: (Int) -> Unit) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        colors.forEach { argb ->
            val isSel = argb == selected
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color(argb))
                    .border(
                        BorderStroke(if (isSel) 3.dp else 1.dp, if (isSel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                        CircleShape
                    )
                    .clickable { onPick(argb) }
            )
        }
    }
}

/** Dark box that draws the crosshair with the same painter as the real overlay. */
@Composable
private fun CrosshairPreview(c: GameHudConfig) {
    val density = LocalDensity.current.density
    val painter = remember { CrosshairPainter() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(120.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF1B2330))
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawIntoCanvas { canvas ->
                painter.draw(
                    canvas.nativeCanvas,
                    size.width / 2f + c.crosshairOffsetXDp * density,
                    size.height / 2f + c.crosshairOffsetYDp * density,
                    c,
                    density,
                    (c.crosshairOpacityPct / 100f * 255f).toInt()
                )
            }
        }
    }
}
