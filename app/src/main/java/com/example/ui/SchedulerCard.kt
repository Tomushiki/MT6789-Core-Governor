package com.example.ui

import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.CoreGovernorApp
import com.example.R
import com.example.governor.SchedTunables
import com.example.ui.components.EcuCard
import kotlinx.coroutines.launch

@Composable
fun SchedulerCard() {
    val app = LocalContext.current.applicationContext as? CoreGovernorApp ?: return
    val prefs = remember { app.getSharedPreferences(SchedTunables.PREF, Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(SchedTunables.State()) }
    var boost by remember { mutableStateOf(prefs.getInt(SchedTunables.BOOST, 0)) }

    suspend fun reload() {
        state = SchedTunables.parse(app.engine.rootShell.exec(SchedTunables.READ_SCRIPT).stdout)
    }

    fun run(script: String) = scope.launch {
        app.engine.rootShell.exec(script)
        reload()
    }

    fun setBoost(value: Int) {
        if (boost == 0 && state.boost.isNotEmpty()) prefs.edit().putString("orig_boost", state.boost).apply()
        boost = value
        prefs.edit().putInt(SchedTunables.BOOST, value).apply()
        run(SchedTunables.boostScript(if (value > 0) value.toString() else prefs.getString("orig_boost", "0") ?: "0"))
    }

    LaunchedEffect(Unit) { reload() }

    EcuCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.sched_title), style = MaterialTheme.typography.titleMedium)

            val cass = state.cass
            if (cass == null) {
                Text(stringResource(R.string.sched_no_cass), style = MaterialTheme.typography.bodySmall)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.sched_cass), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(if (state.vendorHooks == true) R.string.sched_hooks_yes else R.string.sched_hooks_no),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(checked = cass, onCheckedChange = {
                        prefs.edit().putBoolean(SchedTunables.CASS, it).apply()
                        run(SchedTunables.cassScript(it))
                    })
                }
            }

            if (state.boost.isNotEmpty()) {
                Text(stringResource(R.string.sched_boost, state.boost), style = MaterialTheme.typography.bodyLarge)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SchedTunables.BOOSTS.forEach { v ->
                        FilterChip(
                            selected = boost == v,
                            onClick = { setBoost(v) },
                            label = { Text(if (v == 0) stringResource(R.string.sched_off) else "$v%") }
                        )
                    }
                }
            }
            TextButton(onClick = { scope.launch { reload() } }) { Text(stringResource(R.string.sched_refresh)) }
        }
    }
}
