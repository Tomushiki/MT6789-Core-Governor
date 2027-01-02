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

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.NavTab
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.outlined.Memory
import com.example.R
import com.example.ui.components.PhoenixMark
import com.example.ui.components.StatusPill
import com.example.ui.theme.InstrumentLabelStyle

/**
 * Five top-level bottom navigation destinations for CoreGovernor: Phoenix (v10.0.0).
 * Keeps the 7-entry [NavTab] enum untouched so existing HUD/notification deep links keep working.
 */
enum class PhoenixDestination(
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
) {
    HOME(R.string.nav_home, Icons.Filled.Speed, Icons.Outlined.Speed, "nav_home"),
    TUNE(R.string.nav_tuning, Icons.Filled.Tune, Icons.Outlined.Tune, "nav_tuning"),
    ENERGY(R.string.nav_energy, Icons.Filled.Bolt, Icons.Outlined.Bolt, "nav_energy"),
    APPS(R.string.nav_apps, Icons.Filled.Apps, Icons.Outlined.Apps, "nav_apps"),
    RESOURCES(R.string.nav_resources, Icons.Filled.Memory, Icons.Outlined.Memory, "nav_resources"),
    MORE(R.string.nav_more, Icons.Filled.MoreHoriz, Icons.Outlined.MoreHoriz, "nav_more");

    companion object {
        fun fromTab(tab: NavTab): PhoenixDestination = when (tab) {
            NavTab.MONITOR -> HOME
            NavTab.TUNING -> TUNE
            NavTab.ENERGY -> ENERGY
            NavTab.APPS -> APPS
            NavTab.RESOURCES -> RESOURCES
            NavTab.MEMORY, NavTab.SYSTEM, NavTab.LOG, NavTab.BENCHMARK -> MORE
        }
    }
}

/**
 * Large collapsing expressive top header displaying "CoreGovernor", the Phoenix edition badge,
 * clickable update checker line, and restrained mode status pill.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoenixTopHeader(
    versionSummary: String,
    isGameMode: Boolean,
    hasBackground: Boolean,
    onCheckUpdate: () -> Unit,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    modifier: Modifier = Modifier
) {
    val bgColor = if (hasBackground) Color.Transparent else MaterialTheme.colorScheme.background
    val accent = MaterialTheme.colorScheme.primary
    val warnColor = com.example.ui.theme.LocalExtendedColors.current.warning
    val warnBg = com.example.ui.theme.LocalExtendedColors.current.warningContainer

    LargeTopAppBar(
        modifier = modifier,
        scrollBehavior = scrollBehavior,
        colors = TopAppBarDefaults.largeTopAppBarColors(
            containerColor = bgColor,
            scrolledContainerColor = if (hasBackground) {
                MaterialTheme.colorScheme.background.copy(alpha = 0.85f)
            } else {
                MaterialTheme.colorScheme.background
            },
            titleContentColor = MaterialTheme.colorScheme.onSurface
        ),
        title = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(end = 12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        PhoenixMark(color = accent, size = 16.dp)
                    }
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(R.string.phoenix_edition_tag),
                        style = InstrumentLabelStyle.copy(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp
                        ),
                        color = accent,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        maxLines = 1
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = versionSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clickable(onClick = onCheckUpdate)
                        .testTag("version_line")
                )
            }
        },
        actions = {
            Box(modifier = Modifier.padding(end = 12.dp)) {
                StatusPill(
                    label = stringResource(if (isGameMode) R.string.mode_game else R.string.mode_normal),
                    color = if (isGameMode) warnColor else accent,
                    containerColor = if (isGameMode) warnBg else MaterialTheme.colorScheme.primaryContainer
                )
            }
        }
    )
}

/**
 * Soft-glass floating rounded 5-tab navigation bar (HyperOS 4 polish, zero expensive live blur).
 */
@Composable
fun PhoenixBottomBar(
    currentDestination: PhoenixDestination,
    hasBackground: Boolean,
    onSelect: (PhoenixDestination) -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val glassFill = MaterialTheme.colorScheme.surface.copy(
        alpha = if (hasBackground) 0.78f else if (isDark) 0.88f else 0.92f
    )
    val rimColor = if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.07f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = 10.dp,
                    shape = RoundedCornerShape(28.dp),
                    ambientColor = Color.Black.copy(alpha = 0.25f),
                    spotColor = Color.Black.copy(alpha = 0.25f)
                )
                .clip(RoundedCornerShape(28.dp))
                .background(glassFill)
                .border(1.dp, rimColor, RoundedCornerShape(28.dp))
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PhoenixDestination.entries.forEach { dest ->
                val selected = dest == currentDestination
                val label = stringResource(dest.labelRes)
                val pillBg by animateColorAsState(
                    targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                    animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                    label = "navPillBg"
                )
                val tint by animateColorAsState(
                    targetValue = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                    label = "navTint"
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 52.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(pillBg)
                        .clickable { onSelect(dest) }
                        .testTag(dest.tag)
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                        contentDescription = label,
                        tint = tint,
                        modifier = Modifier.size(21.dp)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = label,
                        style = InstrumentLabelStyle.copy(
                            fontSize = 10.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            letterSpacing = 0.1.sp
                        ),
                        color = tint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
