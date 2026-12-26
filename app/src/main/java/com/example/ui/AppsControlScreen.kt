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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.PhoenixSegmentedBar

/**
 * Apps tab: hosts Apps (0), Control (1), and Process monitor (2) behind the Phoenix
 * hairline segmented switcher. Hidden when the full-screen per-game Auto-tune page is open.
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
            PhoenixSegmentedBar(
                labels = listOf(
                    stringResource(R.string.nav_apps),
                    stringResource(R.string.nav_control),
                    stringResource(R.string.nav_process)
                ),
                selectedIndex = page,
                onSelect = { page = it },
                testTags = listOf("apps_sub_apps", "apps_sub_control", "apps_sub_process"),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
        Box(modifier = Modifier.weight(1f).fillMaxSize()) {
            when {
                !showSwitch || page == 0 -> appsContent()
                page == 1 -> controlContent()
                else -> processContent()
            }
        }
    }
}
