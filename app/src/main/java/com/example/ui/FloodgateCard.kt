package com.example.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.service.Floodgate
import com.example.service.FloodgateSettings
import com.example.service.FloodgateState
import com.example.ui.components.EcuCard
import com.example.ui.components.SettingSliderRow
import com.example.ui.components.SettingSwitchRow
import kotlin.math.roundToInt

@Composable
fun FloodgateCard() {
    val ctx = LocalContext.current
    var s by remember { mutableStateOf(Floodgate.load(ctx)) }
    var picking by remember { mutableStateOf(false) }
    val state by Floodgate.state.collectAsStateWithLifecycle()
    fun update(n: FloodgateSettings) { s = n; Floodgate.save(ctx, n) }

    EcuCard {
        Text(stringResource(R.string.fg_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        SettingSwitchRow(
            title = stringResource(R.string.fg_enable), explanation = stringResource(R.string.fg_enable_desc),
            checked = s.enabled, onCheckedChange = { update(s.copy(enabled = it)) }, testTag = "floodgate_switch"
        )
        if (s.enabled) {
            Text(
                stringResource(when (state) {
                    FloodgateState.OFF -> R.string.fg_off
                    FloodgateState.UNSUPPORTED -> R.string.fg_unsupported
                    FloodgateState.IDLE -> R.string.fg_idle
                    FloodgateState.CHARGING -> R.string.fg_charging
                    FloodgateState.HOLDING -> R.string.fg_holding
                    FloodgateState.FAILED -> R.string.fg_failed
                }),
                style = MaterialTheme.typography.labelLarge
            )
            SettingSliderRow(
                title = stringResource(R.string.fg_limit), valueText = "${s.limitPct}%",
                explanation = stringResource(R.string.fg_limit_desc), value = s.limitPct.toFloat(),
                valueRange = 20f..100f, onValueChange = { update(s.copy(limitPct = it.roundToInt())) }, testTag = "floodgate_limit"
            )
            SettingSwitchRow(
                title = stringResource(R.string.fg_path), explanation = stringResource(R.string.fg_path_desc),
                checked = s.powerPath, onCheckedChange = { update(s.copy(powerPath = it)) }, testTag = "floodgate_path"
            )
            OutlinedButton(onClick = { picking = true }) { Text(stringResource(R.string.fg_apps, s.apps.size)) }
            SettingSliderRow(
                title = stringResource(R.string.fg_app_limit), valueText = "${s.appLimitPct}%",
                explanation = stringResource(R.string.fg_app_limit_desc), value = s.appLimitPct.toFloat(),
                valueRange = 20f..100f, onValueChange = { update(s.copy(appLimitPct = it.roundToInt())) }, testTag = "floodgate_app_limit"
            )
        }
    }
    if (picking) {
        AppPickerDialog(
            title = stringResource(R.string.fg_apps, s.apps.size), selected = s.apps, includeSystem = false,
            onDismiss = { picking = false }, onChange = { update(s.copy(apps = it)) }
        )
    }
}
