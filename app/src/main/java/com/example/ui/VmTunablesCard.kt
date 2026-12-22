package com.example.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.CoreGovernorApp
import com.example.R
import com.example.governor.VmTunables
import com.example.ui.components.EcuCard
import kotlinx.coroutines.launch

@Composable
fun VmTunablesCard() {
    val context = LocalContext.current
    val app = context.applicationContext as? CoreGovernorApp ?: return
    val prefs = remember { app.getSharedPreferences(VmTunables.PREF, Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf(false) }
    var values by remember { mutableStateOf(emptyMap<String, String>()) }
    var editing by rememberSaveable { mutableStateOf("") }
    var text by rememberSaveable { mutableStateOf("") }
    var refused by remember { mutableStateOf("") }
    var version by remember { mutableStateOf(0) }

    suspend fun reload() {
        values = VmTunables.parse(app.engine.rootShell.exec(VmTunables.READ_SCRIPT).stdout)
    }

    suspend fun write(name: String, value: String): Boolean {
        val script = VmTunables.writeScript(name, value) ?: return false
        val got = app.engine.rootShell.exec(script).stdout
        return VmTunables.normalize(got) == VmTunables.normalize(value)
    }

    LaunchedEffect(Unit) { reload() }

    EcuCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.fillMaxWidth().clickable { open = !open }) {
                val count = if (values.isEmpty()) "" else " (${values.size})"
                Text(stringResource(R.string.vmt_title) + count, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.vmt_desc), style = MaterialTheme.typography.bodySmall)
            }
            if (open) {
                TextButton(onClick = { scope.launch { reload() } }) { Text(stringResource(R.string.vmt_refresh)) }
                values.forEach { (name, live) ->
                    val saved = remember(name, version) { prefs.getString(VmTunables.SAVED + name, null) }

                    fun keep(value: String) = scope.launch {
                        val before = values[name] ?: return@launch
                        if (write(name, value)) {
                            val edit = prefs.edit().putString(VmTunables.SAVED + name, VmTunables.normalize(value))
                            if (!prefs.contains(VmTunables.ORIGINAL + name)) edit.putString(VmTunables.ORIGINAL + name, before)
                            edit.apply()
                            refused = ""
                            editing = ""
                        } else {
                            refused = name
                        }
                        version++
                        reload()
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { editing = name; text = saved ?: live }) {
                            Text(name, style = MaterialTheme.typography.bodyLarge)
                            Text(live, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = saved != null, onCheckedChange = { on ->
                            if (on) {
                                keep(live)
                            } else {
                                scope.launch {
                                    val original = prefs.getString(VmTunables.ORIGINAL + name, null)
                                    if (original == null || write(name, original)) {
                                        prefs.edit().remove(VmTunables.SAVED + name).remove(VmTunables.ORIGINAL + name).apply()
                                        refused = ""
                                    } else {
                                        refused = name
                                    }
                                    version++
                                    reload()
                                }
                            }
                        })
                    }
                    if (editing == name) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = text,
                                onValueChange = { text = it },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(enabled = VmTunables.valid(name, text), onClick = { keep(text) }) {
                                Text(stringResource(R.string.vmt_set))
                            }
                        }
                    }
                    if (refused == name) {
                        Text(stringResource(R.string.vmt_refused), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}
