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

import java.text.SimpleDateFormat
import java.util.Date
import java.util.HashMap
import java.util.Locale

private data class UiDateFormatEntry(val locale: Locale, val formatter: SimpleDateFormat)

/** v6.1.8: one SimpleDateFormat per pattern per thread, rebuilt only when the locale changes. */
private val uiDateFormats = ThreadLocal<HashMap<String, UiDateFormatEntry>>()

internal fun formatUiDate(pattern: String, timeMs: Long, locale: Locale = Locale.getDefault()): String {
    var cache = uiDateFormats.get()
    if (cache == null) {
        cache = HashMap(8)
        uiDateFormats.set(cache)
    }
    val entry = cache[pattern]
    val formatter = if (entry != null && entry.locale == locale) {
        entry.formatter
    } else {
        SimpleDateFormat(pattern, locale).also { cache[pattern] = UiDateFormatEntry(locale, it) }
    }
    return formatter.format(Date(timeMs))
}
