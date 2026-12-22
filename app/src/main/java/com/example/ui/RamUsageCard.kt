package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.CoreGovernorApp
import com.example.R
import com.example.governor.RamBreakdown
import com.example.ui.components.EcuCard
import kotlinx.coroutines.delay

private fun gb(kb: Long): String =
    if (kb >= 1048576L) String.format("%.2f GB", kb / 1048576.0) else "${kb / 1024L} MB"

/** [compressedKb]: zswap pool plus ZRAM memory. Re-reads every 5 s only while on screen. */
@Composable
fun RamUsageCard(compressedKb: Long, onRefresh: () -> Unit) {
    val app = LocalContext.current.applicationContext as? CoreGovernorApp ?: return
    var raw by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(tick) {
        while (true) {
            raw = app.engine.rootShell.exec(RamBreakdown.SCRIPT).stdout
            delay(5000L)
        }
    }
    val r = RamBreakdown.parse(raw, compressedKb)
    val parts = listOf(
        Triple(R.string.ram_apps, r.apps, Color(0xFFFF5C8A)),
        Triple(R.string.ram_cache, r.cache, Color(0xFF38D9F5)),
        Triple(R.string.ram_shared, r.shared, Color(0xFFB388FF)),
        Triple(R.string.ram_compressed, r.compressed, Color(0xFFFFB340)),
        Triple(R.string.ram_kernel, r.kernel, Color(0xFF5B8CFF)),
        Triple(R.string.ram_other, r.other, Color(0xFFFF7A45)),
        Triple(R.string.ram_free, r.free, Color(0xFF4ADE80))
    )
    EcuCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("RAM", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = { tick++; onRefresh() }, modifier = Modifier.testTag("mem_refresh")) { Text(stringResource(R.string.mem_refresh)) }
            }
            listOf(
                Triple(R.string.ram_used, r.used, Color(0xFFFF5C8A)) to Triple(R.string.ram_available, r.available, Color(0xFF38D9F5)),
                Triple(R.string.ram_free, r.free, Color(0xFF4ADE80)) to Triple(R.string.ram_total, r.total, Color(0xFFB388FF))
            ).forEach { (a, b) ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(a, b).forEach { (label, value, color) ->
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(color.copy(alpha = 0.16f)).padding(12.dp)
                        ) {
                            Text(gb(value), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = color)
                            Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().height(18.dp).clip(RoundedCornerShape(9.dp))) {
                parts.filter { it.second > 0L }.forEach { (_, value, color) ->
                    Box(Modifier.weight(value.toFloat()).fillMaxHeight().background(color))
                }
            }
            parts.forEach { (label, value, color) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Text(gb(value), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                }
            }
            Text(stringResource(R.string.ram_explain), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (r.top.isNotEmpty()) {
                Text(stringResource(R.string.ram_top), style = MaterialTheme.typography.titleMedium)
                r.top.forEach { (name, kb) ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Text(gb(kb), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFF5C8A))
                    }
                }
            }
        }
    }
}
