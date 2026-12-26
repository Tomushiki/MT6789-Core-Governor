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

package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.TelemetrySample
import com.example.ui.theme.Appearance
import com.example.ui.theme.InstrumentLabelStyle
import com.example.ui.theme.LocalExtendedColors
import com.example.ui.theme.MonoMetricStyle
import kotlin.math.roundToInt

/**
 * Returns a HyperOS 4 / Material 3 Expressive grouped-row shape:
 * large outer corners at the top/bottom of a group and small inner corners between rows.
 */
fun groupedRowShape(
    index: Int,
    count: Int,
    outerRadius: Dp = 24.dp,
    innerRadius: Dp = 6.dp
): Shape {
    if (count <= 1) return RoundedCornerShape(outerRadius)
    return when (index) {
        0 -> RoundedCornerShape(
            topStart = outerRadius,
            topEnd = outerRadius,
            bottomStart = innerRadius,
            bottomEnd = innerRadius
        )
        count - 1 -> RoundedCornerShape(
            topStart = innerRadius,
            topEnd = innerRadius,
            bottomStart = outerRadius,
            bottomEnd = outerRadius
        )
        else -> RoundedCornerShape(innerRadius)
    }
}

/**
 * Material 3 1.5.0 SliderState-backed slider helper with safe external state sync.
 * Renders a thick, rounded expressive track with crisp thumb proportions and zero live blur.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoenixExpressiveSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null
) {
    val safeStart = valueRange.start
    val safeEnd = valueRange.endInclusive.coerceAtLeast(safeStart + 0.0001f)
    val clamped = value.coerceIn(safeStart, safeEnd)
    val sliderState = remember(safeStart, safeEnd, steps) {
        SliderState(
            value = clamped,
            steps = steps,
            trackRange = safeStart..safeEnd
        )
    }
    // Follow external changes (reset, presets), but never fight the finger during a drag.
    val dragging = sliderState.isDragging
    SideEffect {
        if (!dragging && sliderState.value != clamped) sliderState.value = clamped
    }

    val colors = SliderDefaults.colors(
        thumbColor = MaterialTheme.colorScheme.primary,
        activeTrackColor = MaterialTheme.colorScheme.primary,
        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        activeTickColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.45f),
        inactiveTickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    )

    Slider(
        state = sliderState,
        onValueChange = { next ->
            // With a callback supplied, Slider leaves moving the thumb to the caller.
            sliderState.value = next
            onValueChange(next)
        },
        onValueChangeFinished = onValueChangeFinished,
        enabled = enabled,
        colors = colors,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
    )
}

/**
 * Rounded expressive card container with calm graphite depth and full support for
 * Appearance corner radius, transparency, border color, and soft glass (no expensive live blur).
 */
@Composable
fun EcuCard(
    modifier: Modifier = Modifier,
    accentBorder: Color? = null,
    shape: Shape = RoundedCornerShape((Appearance.cornerRadius + 6f).coerceIn(0f, 32f).dp),
    content: @Composable () -> Unit
) {
    val hasBorderOverride = accentBorder != null || Appearance.borderColor != null
    val borderStroke = if (hasBorderOverride || Appearance.liquidGlass) {
        BorderStroke(
            width = 1.dp,
            color = accentBorder ?: MaterialTheme.colorScheme.outline
        )
    } else {
        BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }

    if (Appearance.liquidGlass) {
        val fill = Brush.verticalGradient(
            listOf(
                MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                MaterialTheme.colorScheme.surface.copy(alpha = 0.56f)
            )
        )
        val rim = accentBorder?.let { Brush.linearGradient(listOf(it, it)) } ?: Brush.linearGradient(
            listOf(
                Color.White.copy(alpha = 0.28f),
                Color.White.copy(alpha = 0.06f),
                Color.White.copy(alpha = 0.16f)
            )
        )
        Box(
            modifier = modifier
                .fillMaxWidth()
                .clip(shape)
                .background(fill)
                .border(1.dp, rim, shape)
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                Column(modifier = Modifier.padding(18.dp)) {
                    content()
                }
            }
        }
    } else {
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            border = borderStroke
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                content()
            }
        }
    }
}

/**
 * Calm rounded status badge used sparingly for governor state, active mode, and thermal warnings.
 */
@Composable
fun StatusPill(
    label: String,
    color: Color,
    containerColor: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(containerColor)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color, RoundedCornerShape(999.dp))
        )
        Text(
            text = label,
            style = InstrumentLabelStyle.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp
            ),
            color = color,
            maxLines = 1
        )
    }
}

/**
 * Thick rounded expressive frequency range bar showing allowed envelope, active clock, and cap.
 */
@Composable
fun FrequencyRangeBar(
    minAvailableKhz: Long,
    maxAvailableKhz: Long,
    allowedMinKhz: Long,
    allowedMaxKhz: Long,
    cappedMaxKhz: Long,
    targetKhz: Long,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val envelopeColor = MaterialTheme.colorScheme.outline
    val capWarningColor = LocalExtendedColors.current.warning
    val span = (maxAvailableKhz - minAvailableKhz).coerceAtLeast(1L).toFloat()

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Canvas(
            modifier = modifier
                .fillMaxWidth()
                .height(10.dp)
        ) {
            val h = size.height
            val r = CornerRadius(h / 2f, h / 2f)
            drawRoundRect(color = trackColor, size = Size(size.width, h), cornerRadius = r)

            val envStart = ((allowedMinKhz - minAvailableKhz) / span).coerceIn(0f, 1f) * size.width
            val envEnd = ((allowedMaxKhz - minAvailableKhz) / span).coerceIn(0f, 1f) * size.width
            if (envEnd > envStart) {
                drawRoundRect(
                    color = envelopeColor,
                    topLeft = Offset(envStart, 0f),
                    size = Size((envEnd - envStart).coerceAtLeast(4f), h),
                    cornerRadius = r
                )
            }

            val targetEnd = ((targetKhz - minAvailableKhz) / span).coerceIn(0f, 1f) * size.width
            if (targetEnd > 0f) {
                drawRoundRect(
                    color = accentColor,
                    topLeft = Offset(0f, 0f),
                    size = Size(targetEnd.coerceAtLeast(6f), h),
                    cornerRadius = r
                )
            }

            if (cappedMaxKhz < allowedMaxKhz) {
                val capX = ((cappedMaxKhz - minAvailableKhz) / span).coerceIn(0f, 1f) * size.width
                drawRoundRect(
                    color = capWarningColor,
                    topLeft = Offset((capX - 2.dp.toPx()).coerceAtLeast(0f), -2.dp.toPx()),
                    size = Size(4.dp.toPx(), h + 4.dp.toPx()),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                )
            }
        }
    }
}

/**
 * Calm rounded multi-series telemetry history chart using ember as the primary CPU series.
 */
@Composable
fun TelemetryHistoryGraph(
    history: List<TelemetrySample>,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val ext = LocalExtendedColors.current
    val gridColor = ext.chartGrid

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.telemetry_history_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LegendTick(label = stringResource(R.string.telemetry_legend_cpu), color = primary)
                LegendTick(label = stringResource(R.string.telemetry_legend_gpu), color = secondary)
                LegendTick(label = stringResource(R.string.telemetry_legend_temp), color = ext.throttle)
                LegendTick(label = stringResource(R.string.telemetry_legend_watts), color = ext.optimal)
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        val chartShape = RoundedCornerShape(16.dp)
        if (history.size < 2) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(chartShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.telemetry_history_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val cpuSeries = remember(history) { history.map { it.avgCpuLoadPct / 100f } }
            val gpuSeries = remember(history) { history.map { it.gpuLoadPct / 100f } }
            val tempSeries = remember(history) { history.map { (it.tempC - 20f) / 60f } }
            val wattSeries = remember(history) { history.map { it.watts / 12f } }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(chartShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(vertical = 10.dp, horizontal = 6.dp)
                ) {
                    for (frac in listOf(0.25f, 0.5f, 0.75f)) {
                        val y = size.height * frac
                        drawLine(
                            color = gridColor.copy(alpha = 0.45f),
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = 1f
                        )
                    }

                    fun drawSeries(values: List<Float>, color: Color, widthPx: Float) {
                        if (values.size < 2) return
                        val path = Path()
                        val stepX = size.width / (values.size - 1).coerceAtLeast(1)
                        values.forEachIndexed { idx, norm ->
                            val x = idx * stepX
                            val y = size.height * (1f - norm.coerceIn(0f, 1f))
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(
                            path = path,
                            color = color,
                            style = Stroke(
                                width = widthPx,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }

                    drawSeries(wattSeries, ext.optimal.copy(alpha = 0.72f), 2.5f)
                    drawSeries(tempSeries, ext.throttle.copy(alpha = 0.85f), 2.5f)
                    drawSeries(gpuSeries, secondary.copy(alpha = 0.82f), 2.5f)
                    drawSeries(cpuSeries, primary, 3.6f)
                }
            }
        }
    }
}

@Composable
private fun LegendTick(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color, RoundedCornerShape(999.dp))
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
fun SettingSliderRow(
    title: String,
    valueText: String,
    explanation: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    enabled: Boolean = true,
    testTag: String = ""
) {
    val contentAlpha = if (enabled) 1f else 0.4f
    Column(modifier = modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
                modifier = Modifier.weight(1f).padding(end = 10.dp)
            )
            Text(
                text = valueText,
                style = MonoMetricStyle.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = contentAlpha)
            )
        }
        PhoenixExpressiveSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled,
            modifier = if (testTag.isNotEmpty()) Modifier.testTag(testTag) else Modifier
        )
        Text(
            text = explanation,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha)
        )
    }
}

@Composable
fun SettingSwitchRow(
    title: String,
    explanation: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    testTag: String = ""
) {
    val contentAlpha = if (enabled) 1f else 0.4f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 58.dp)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha)
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = explanation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha)
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            thumbContent = if (checked) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize)
                    )
                }
            } else null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                checkedIconColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                uncheckedBorderColor = MaterialTheme.colorScheme.outline
            ),
            modifier = if (testTag.isNotEmpty()) Modifier.testTag(testTag) else Modifier
        )
    }
}

@Composable
fun DiscreteFreqSlider(
    title: String,
    freqsKhz: List<Long>,
    selectedKhz: Long,
    onSelectKhz: (Long) -> Unit,
    explanation: String,
    testTag: String = ""
) {
    if (freqsKhz.isEmpty()) return
    val currentIdx = freqsKhz.indexOfFirst { it == selectedKhz }.takeIf { it >= 0 }
        ?: freqsKhz.indices.minByOrNull { kotlin.math.abs(freqsKhz[it] - selectedKhz) } ?: 0
    val maxIdx = (freqsKhz.size - 1).coerceAtLeast(1)
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(end = 10.dp)
            )
            Text(
                text = "${freqsKhz[currentIdx] / 1000} MHz",
                style = MonoMetricStyle.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (freqsKhz.size > 1) {
            PhoenixExpressiveSlider(
                value = currentIdx.toFloat(),
                onValueChange = { raw ->
                    val idx = raw.roundToInt().coerceIn(0, freqsKhz.lastIndex)
                    onSelectKhz(freqsKhz[idx])
                },
                valueRange = 0f..maxIdx.toFloat(),
                steps = (freqsKhz.size - 2).coerceAtLeast(0),
                modifier = if (testTag.isNotEmpty()) Modifier.testTag(testTag) else Modifier
            )
        }
        Text(
            text = explanation,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
