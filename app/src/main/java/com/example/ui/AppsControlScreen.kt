/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R

/**
 * v5.4.5: Apps + Control fused into one tab (same idea as Log + OPPs). Page 0 = Apps, 1 = Control.
 * v5.5.1: page 2 = Process monitor, moved here from the System tab so the device rating page stands
 * alone. The switch is hidden while a full-screen sub page (per-game Auto-tune) is open, so that page
 * keeps the whole screen.
 */
@Composable
fun AppsControlScreen(
    showSwitch: Boolean,
    appsContent: @Composable () -> Unit,
    controlContent: @Composable () -> Unit,
    processContent: @Composable () -> Unit,
    requestedPage: Int? = null,
    requestedPageNonce: Int = 0,
    modifier: Modifier = Modifier
) {
    var page by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(requestedPage, requestedPageNonce) {
        if (requestedPage != null && requestedPage in 0..2 && requestedPageNonce > 0) page = requestedPage
    }
    Column(modifier = modifier.fillMaxSize()) {
        if (showSwitch) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = page == 0,
                    onClick = { page = 0 },
                    label = { Text(stringResource(R.string.nav_apps), maxLines = 1) },
                    modifier = Modifier.weight(1f).testTag("apps_sub_apps")
                )
                FilterChip(
                    selected = page == 1,
                    onClick = { page = 1 },
                    label = { Text(stringResource(R.string.nav_control), maxLines = 1) },
                    modifier = Modifier.weight(1f).testTag("apps_sub_control")
                )
                FilterChip(
                    selected = page == 2,
                    onClick = { page = 2 },
                    label = { Text(stringResource(R.string.nav_process), maxLines = 1) },
                    modifier = Modifier.weight(1.3f).testTag("apps_sub_process")
                )
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            // The Auto-tune sub page belongs to the Apps page, whatever page was showing when it was opened.
            when {
                !showSwitch || page == 0 -> appsContent()
                page == 1 -> controlContent()
                else -> processContent()
            }
        }
    }
}
