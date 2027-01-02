package com.example.ui

import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.CoreGovernorApp
import com.example.R
import com.example.governor.CoreCluster
import com.example.governor.CpuTickSnapshot
import com.example.governor.GpuReading
import com.example.governor.HardwareIdentity
import com.example.governor.HardwareIdentityResolver
import com.example.governor.ProcessMonitor
import com.example.governor.ResourceHistoryStore
import com.example.governor.ResourceLiveDetail
import com.example.governor.ResourceLogPoint
import com.example.governor.ResourceStats
import com.example.governor.SysfsParsers
import com.example.ui.components.EcuCard
import com.example.ui.components.PhoenixSegmentedBar
import com.example.ui.components.TelemetryHistoryGraph
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Live sparkline tiles always show the most recent samples regardless of the long window. */
private const val TILE_POINTS = 60

private val CpuCyan = Color(0xFF35C7F0)
private val MemPurple = Color(0xFFB388FF)
private val DiskGreen = Color(0xFF7ED957)
private val NetOrange = Color(0xFFFF9F45)
private val GpuBlue = Color(0xFF5AA9FF)
private val GpuClockColor = Color(0xFF4DD0E1)
private val SwapAmber = Color(0xFFFFB340)

/** Task Manager style: a Performance page (CPU, memory, disk, network, GPU) and a Processes page. */
@Composable
fun ResourceMonitorScreen(
    memoryDetail: @Composable () -> Unit,
    processes: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    val app = LocalContext.current.applicationContext as? CoreGovernorApp
    val store = app?.resourceHistory
    var page by rememberSaveable { mutableStateOf(0) }

    // Keep sampling while the Resources tab is open, on either sub-page, so the retained log is
    // continuous. The store is process-scoped, so leaving and returning does not empty the graphs.
    if (app != null && store != null) {
        ResourceSampler(app, store)
        HardwareInfoProbe(app, store)
    }
    DisposableEffect(store) { onDispose { store?.flushNow() } }

    Column(modifier.fillMaxSize()) {
        PhoenixSegmentedBar(
            labels = listOf(stringResource(R.string.res_performance), stringResource(R.string.res_processes)),
            selectedIndex = page,
            onSelect = { page = it },
            testTags = listOf("res_performance", "res_processes"),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        )
        Box(Modifier.weight(1f)) {
            if (page == 0) Performance(memoryDetail, store) else processes()
        }
    }
}

/**
 * Single 1.5 s sampler for the Resources page. Produces rate samples + instantaneous core/GPU
 * detail and hands them to the [ResourceHistoryStore]; all parsing stays off the composition.
 */
@Composable
private fun ResourceSampler(app: CoreGovernorApp, store: ResourceHistoryStore) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val firstOut = app.engine.scanShell.exec(ResourceStats.COMMAND).stdout
            var prev = ResourceStats.parse(firstOut)
            var prevTicks: Map<Int, CpuTickSnapshot>? = SysfsParsers.parseProcStat(firstOut)
            var prevMs = SystemClock.elapsedRealtime()
            while (true) {
                delay(ResourceHistoryStore.SAMPLE_INTERVAL_MS)
                val out = app.engine.scanShell.exec(ResourceStats.COMMAND).stdout
                val now = SystemClock.elapsedRealtime()
                val cur = ResourceStats.parse(out)
                val mem = ProcessMonitor.parseMem(out)

                val ticks = SysfsParsers.parseProcStat(out)
                val oldTicks = prevTicks
                val coreLoads = if (oldTicks != null && ticks.isNotEmpty()) {
                    SysfsParsers.computePerCoreLoadPct(ticks.keys.toList(), oldTicks, ticks)
                } else emptyMap()
                prevTicks = ticks

                val clusters = ResourceStats.parseTopology(out)
                val gpu = ResourceStats.parseGpu(out)
                val swap = ResourceStats.parseSwap(out)
                // MTK gpufreq_status / devfreq cover the live clock; engine telemetry and the OPP
                // table are fallbacks for kernels without those nodes and for the clock graph scale.
                val engineGpu = app.engine.telemetry.value.gpu
                val gpuSpec = app.engine.hardwareSpec.value.gpu
                val gpuFreqKhz = gpu?.freqKhz?.takeIf { it > 0L }
                    ?: engineGpu.currentFreqKhz.takeIf { it > 0L }
                    ?: engineGpu.targetFreqKhz.takeIf { it > 0L }
                    ?: 0L
                val gpuMaxKhz = gpu?.maxFreqKhz?.takeIf { it > 0L }
                    ?: engineGpu.maxAvailableKhz.takeIf { it > 0L }
                    ?: gpuSpec.availableFreqsKhz.lastOrNull()
                    ?: gpuSpec.oppTable.maxOfOrNull { it.freqKhz }
                    ?: 0L

                val last = prev
                if (last != null && cur != null && mem != null) {
                    val used = mem.totalMb - mem.availableMb
                    val rates = ResourceStats.rates(last, cur, now - prevMs)
                    val point = ResourceLogPoint(
                        tMs = System.currentTimeMillis(),
                        cpuPct = rates.cpuPct,
                        memPct = used / mem.totalMb * 100f,
                        usedMb = used,
                        totalMb = mem.totalMb,
                        readBps = rates.readBps,
                        writeBps = rates.writeBps,
                        rxBps = rates.rxBps,
                        txBps = rates.txBps,
                        gpuPct = gpu?.loadPct ?: -1f,
                        gpuFreqKhz = if (gpuFreqKhz > 0L) gpuFreqKhz.toFloat() else -1f,
                        swapUsedMb = swap?.usedMb ?: 0f,
                        swapTotalMb = swap?.totalMb ?: 0f
                    )
                    store.add(point, ResourceLiveDetail(coreLoads, clusters, gpu, gpuMaxKhz))
                }
                prev = cur
                prevMs = now
            }
        }
    }
}

/**
 * One-shot hardware identity lookup (chipset -> GPU / CPU / RAM) from the built-in chipset list.
 * A known SoC resolves instantly from Build fields; the root shell is touched only if that misses.
 */
@Composable
private fun HardwareInfoProbe(app: CoreGovernorApp, store: ResourceHistoryStore) {
    LaunchedEffect(store) {
        val cached = store.hardware.value
        // A database match never changes. A fallback is reused unless a field is still missing
        // (for example root was not granted yet when it was first resolved).
        if (cached != null && (cached.matchedDb || (cached.gpu != "Unknown GPU" && cached.ramType != "Unknown"))) {
            return@LaunchedEffect
        }
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        val socManufacturer =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else Build.MANUFACTURER
        val resolved = HardwareIdentityResolver.probe(
            shell = app.engine.scanShell,
            socModel = socModel,
            hardware = Build.HARDWARE,
            board = Build.BOARD,
            manufacturer = socManufacturer,
            cores = Runtime.getRuntime().availableProcessors()
        )
        store.setHardware(resolved)
    }
}

private enum class CoreRole { EFFICIENCY, PERFORMANCE, PRIME, ALL }

private data class CoreGroup(
    val role: CoreRole,
    val coreIds: List<Int>,
    val curKhz: Long,
    val maxKhz: Long
)

/**
 * Groups discovered cpufreq policies into size blocks (little / big / prime), smallest first.
 * Falls back to one block covering every core seen in /proc/stat, then to the core count.
 */
private fun buildCoreGroups(
    clusters: List<CoreCluster>,
    loads: Map<Int, Float>,
    fallbackCores: Int
): List<CoreGroup> {
    val known = clusters
        .filter { it.coreIds.isNotEmpty() }
        .sortedBy { if (it.maxKhz > 0L) it.maxKhz else it.curKhz }
    val covered = known.flatMap { it.coreIds }.toSet()
    val groups = ArrayList<CoreGroup>()
    if (known.isNotEmpty()) {
        val n = known.size
        known.forEachIndexed { idx, c ->
            val role = when {
                n == 1 -> CoreRole.ALL
                idx == 0 -> CoreRole.EFFICIENCY
                idx == n - 1 -> if (n == 2) CoreRole.PERFORMANCE else CoreRole.PRIME
                else -> CoreRole.PERFORMANCE
            }
            groups.add(CoreGroup(role, c.coreIds.sorted(), c.curKhz, c.maxKhz))
        }
    }
    val extra = loads.keys.filter { it !in covered }.sorted()
    if (extra.isNotEmpty()) groups.add(CoreGroup(CoreRole.ALL, extra, 0L, 0L))
    if (groups.isEmpty()) {
        val count = fallbackCores.coerceAtLeast(1)
        groups.add(CoreGroup(CoreRole.ALL, (0 until count).toList(), 0L, 0L))
    }
    return groups
}

private fun coreRangeLabel(ids: List<Int>): String {
    if (ids.isEmpty()) return ""
    val s = ids.sorted()
    val contiguous = s == (s.first()..s.last()).toList()
    return when {
        s.size == 1 -> "CPU ${s.first()}"
        contiguous -> "CPU ${s.first()}–${s.last()}"
        else -> "CPU " + s.joinToString(",")
    }
}

private fun metricFirst(p: ResourceLogPoint, i: Int): Float = when (i) {
    0 -> p.cpuPct
    1 -> p.memPct
    2 -> p.readBps
    else -> p.rxBps
}

private fun metricSecond(p: ResourceLogPoint, i: Int): Float = when (i) {
    2 -> p.writeBps
    3 -> p.txBps
    else -> 0f
}

@Composable
private fun Performance(memoryDetail: @Composable () -> Unit, store: ResourceHistoryStore?) {
    if (store == null) return
    val app = LocalContext.current.applicationContext as? CoreGovernorApp
    val samples by store.samples.collectAsState()
    val live by store.live.collectAsState()
    val minutes by store.minutes.collectAsState()
    val hardware by store.hardware.collectAsState()
    var selected by rememberSaveable { mutableStateOf(0) }

    val p = samples.lastOrNull()
    val colors = listOf(CpuCyan, MemPurple, DiskGreen, NetOrange)
    val names = listOf("CPU", stringResource(R.string.proc_memory), stringResource(R.string.res_disk), stringResource(R.string.res_network))
    val values = listOf(
        "%.0f%%".format(p?.cpuPct ?: 0f),
        "%.0f%%".format(p?.memPct ?: 0f),
        ResourceStats.speed((p?.readBps ?: 0f) + (p?.writeBps ?: 0f)),
        ResourceStats.speed((p?.rxBps ?: 0f) + (p?.txBps ?: 0f))
    )

    // Mini tiles show the recent window; the big card charts the whole retained log.
    val tile = samples.takeLast(TILE_POINTS)
    val tileFirst = (0..3).map { i -> tile.map { metricFirst(it, i) } }
    val tileSecond = (0..3).map { i -> if (i >= 2) tile.map { metricSecond(it, i) } else emptyList() }
    val tileTops = (0..3).map { i ->
        if (i < 2) 100f else (tileFirst[i] + tileSecond[i]).fold(10_240f) { a, b -> maxOf(a, b) }
    }
    val bigFirst = (0..3).map { i -> samples.map { metricFirst(it, i) } }
    val bigSecond = (0..3).map { i -> if (i >= 2) samples.map { metricSecond(it, i) } else emptyList() }
    val bigTops = (0..3).map { i ->
        if (i < 2) 100f else (bigFirst[i] + bigSecond[i]).fold(10_240f) { a, b -> maxOf(a, b) }
    }

    val fallbackCores = remember { Runtime.getRuntime().availableProcessors().coerceAtLeast(1) }
    val coreGroups = remember(live?.clusters, live?.coreLoads, fallbackCores) {
        buildCoreGroups(live?.clusters ?: emptyList(), live?.coreLoads ?: emptyMap(), fallbackCores)
    }
    val gpuHistory = samples.mapNotNull { if (it.gpuPct >= 0f) it.gpuPct else null }
    val gpuClockHistory = samples.mapNotNull { if (it.gpuFreqKhz > 0f) it.gpuFreqKhz else null }
    val swapUsedMb = p?.swapUsedMb ?: 0f
    val swapTotalMb = p?.swapTotalMb ?: 0f
    val swapPct = if (swapTotalMb > 0f) (swapUsedMb / swapTotalMb * 100f).coerceIn(0f, 100f) else 0f
    val tileSwap = tile.map { s ->
        if (s.swapTotalMb > 0f) (s.swapUsedMb / s.swapTotalMb * 100f).coerceIn(0f, 100f) else 0f
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { HistorySelector(minutes = minutes, onSelect = store::setMinutes) }
        item { HardwareCard(info = hardware, totalMb = p?.totalMb ?: 0f) }
        for (row in listOf(listOf(0, 1), listOf(2, 3))) item {
            Row(
                Modifier.height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                for (i in row) {
                    if (i == 1) {
                        // Split Memory tile: RAM sparkline on top, Swap sparkline below.
                        EcuCard(
                            modifier = Modifier.weight(1f).fillMaxHeight().clickable { selected = i },
                            accentBorder = if (selected == 1) MemPurple else null
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(names[1], style = MaterialTheme.typography.labelMedium)
                                Text(values[1], style = MaterialTheme.typography.titleMedium, color = MemPurple, maxLines = 1)
                            }
                            Chart(tileFirst[1], emptyList(), 100f, MemPurple, 20.dp)
                            Spacer(Modifier.height(4.dp))
                            Box(
                                Modifier.fillMaxWidth().height(1.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            )
                            Spacer(Modifier.height(4.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(R.string.res_swap_label), style = MaterialTheme.typography.labelMedium)
                                if (swapTotalMb > 0f) {
                                    Text(
                                        "%.0f%%".format(swapPct),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = SwapAmber,
                                        maxLines = 1
                                    )
                                } else {
                                    Text(
                                        stringResource(R.string.res_swap_off),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                            Chart(
                                tileSwap,
                                emptyList(),
                                100f,
                                if (swapTotalMb > 0f) SwapAmber else SwapAmber.copy(alpha = 0.35f),
                                20.dp
                            )
                        }
                    } else {
                        EcuCard(
                            modifier = Modifier.weight(1f).fillMaxHeight().clickable { selected = i },
                            accentBorder = if (selected == i) colors[i] else null
                        ) {
                            Column(
                                Modifier.fillMaxHeight(),
                                verticalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(names[i], style = MaterialTheme.typography.labelMedium)
                                Text(values[i], style = MaterialTheme.typography.titleMedium, color = colors[i], maxLines = 1)
                                Chart(tileFirst[i], tileSecond[i], tileTops[i], colors[i], 40.dp)
                            }
                        }
                    }
                }
            }
        }
        item {
            val i = selected
            EcuCard {
                Text("${names[i]}  ${values[i]}", style = MaterialTheme.typography.titleLarge, color = colors[i])
                Chart(bigFirst[i], bigSecond[i], bigTops[i], colors[i], if (i == 0) 118.dp else 160.dp)
                when (i) {
                    0 -> CpuCoreSection(coreGroups, live?.coreLoads ?: emptyMap(), CpuCyan)
                    1 -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "%.1f / %.1f GB".format((p?.usedMb ?: 0f) / 1024f, (p?.totalMb ?: 0f) / 1024f),
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (swapTotalMb > 0f) {
                            Text(
                                stringResource(
                                    R.string.res_swap_summary,
                                    "%.1f / %.1f GB".format(swapUsedMb / 1024f, swapTotalMb / 1024f)
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    2 -> Text(
                        stringResource(R.string.res_read_write,
                            ResourceStats.speed(p?.readBps ?: 0f),
                            ResourceStats.speed(p?.writeBps ?: 0f)),
                        style = MaterialTheme.typography.bodySmall
                    )
                    else -> Text(
                        stringResource(R.string.res_down_up,
                            ResourceStats.speed(p?.rxBps ?: 0f),
                            ResourceStats.speed(p?.txBps ?: 0f)),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (i >= 2) Text(
                    stringResource(R.string.res_scale, ResourceStats.speed(bigTops[i])),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (minutes > 0) Text(
                    stringResource(R.string.res_hist_window, minutes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (selected == 1) item { memoryDetail() }
        item {
            GpuBlock(
                app = app,
                model = hardware?.gpu,
                reading = live?.gpu,
                history = gpuHistory,
                clockHistory = gpuClockHistory,
                clockMaxKhz = live?.gpuMaxFreqKhz ?: 0L,
                color = GpuBlue
            )
        }
        // Moved from the Home/Monitor tab: the longer CPU/GPU/thermal/power telemetry history.
        if (app != null) item { TelemetryHistoryCard(app) }
    }
}

/** Identifies the chipset, GPU, CPU core layout and RAM type the governor is running on. */
@Composable
private fun HardwareCard(info: HardwareIdentity?, totalMb: Float) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    EcuCard(accentBorder = GpuBlue.copy(alpha = 0.28f)) {
        Text(
            stringResource(R.string.res_hw_title),
            style = MaterialTheme.typography.labelMedium,
            color = dim
        )
        if (info == null) {
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.res_hw_detecting),
                style = MaterialTheme.typography.bodySmall,
                color = dim
            )
        } else {
            Spacer(Modifier.height(4.dp))
            val unknown = stringResource(R.string.res_hw_unknown)
            val chipset = buildString {
                append(info.chipset)
                info.process?.takeIf { it.isNotBlank() }?.let {
                    append(" · ")
                    append(it)
                }
            }
            val ram = buildString {
                append(info.ramType.ifBlank { unknown })
                if (totalMb > 0f) {
                    append(" · ")
                    append("%.0f GB".format(totalMb / 1024f))
                }
            }
            HardwareRow(stringResource(R.string.res_hw_chipset), chipset)
            HardwareRow(stringResource(R.string.res_hw_gpu), info.gpu.ifBlank { unknown })
            HardwareRow(stringResource(R.string.res_hw_cpu), info.cpu.ifBlank { unknown })
            HardwareRow(stringResource(R.string.res_hw_ram), ram)
        }
    }
}

@Composable
private fun HardwareRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(54.dp)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

/** Compact optional-window selector: short live graph, or a persistent 5/10 minute log. */
@Composable
private fun HistorySelector(minutes: Int, onSelect: (Int) -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            stringResource(R.string.res_hist_label),
            style = MaterialTheme.typography.labelMedium,
            color = dim,
            maxLines = 1
        )
        listOf(
            ResourceHistoryStore.MODE_LIVE to R.string.res_hist_live,
            ResourceHistoryStore.MODE_5_MIN to R.string.res_hist_5,
            ResourceHistoryStore.MODE_10_MIN to R.string.res_hist_10
        ).forEach { (mode, labelRes) ->
            FilterChip(
                selected = minutes == mode,
                onClick = { onSelect(mode) },
                label = { Text(stringResource(labelRes), style = MaterialTheme.typography.labelSmall, maxLines = 1) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            )
        }
    }
}

/** Collects engine telemetry only for the history graph it renders. */
@Composable
private fun TelemetryHistoryCard(app: CoreGovernorApp) {
    val telemetry by app.engine.telemetry.collectAsState()
    EcuCard { TelemetryHistoryGraph(history = telemetry.history) }
}

/** Windows 11 Task Manager style logical-processor grid, grouped by core size/policy. */
@Composable
private fun CpuCoreSection(groups: List<CoreGroup>, loads: Map<Int, Float>, accent: Color) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Spacer(Modifier.height(12.dp))
    groups.forEach { group ->
        val roleLabel = when (group.role) {
            CoreRole.EFFICIENCY -> stringResource(R.string.res_cluster_efficiency)
            CoreRole.PERFORMANCE -> stringResource(R.string.res_cluster_performance)
            CoreRole.PRIME -> stringResource(R.string.res_cluster_prime)
            CoreRole.ALL -> stringResource(R.string.res_cluster_all)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                Text(roleLabel, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Text(coreRangeLabel(group.coreIds), style = MaterialTheme.typography.labelSmall, color = dim, maxLines = 1)
            }
            val freqText = when {
                group.curKhz > 0L -> ResourceStats.freqLabel(group.curKhz)
                group.maxKhz > 0L -> "max " + ResourceStats.freqLabel(group.maxKhz)
                else -> ""
            }
            if (freqText.isNotEmpty()) {
                Text(freqText, style = MaterialTheme.typography.labelMedium, color = accent, maxLines = 1)
            }
        }
        val rows = group.coreIds.chunked(4)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { ids ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ids.forEach { id ->
                        CoreTile(
                            id = id,
                            load = loads[id] ?: 0f,
                            freqKhz = group.curKhz,
                            accent = accent,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    repeat(4 - ids.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    val totalCores = groups.sumOf { it.coreIds.size }
    if (totalCores > 0) {
        Text(
            stringResource(R.string.res_cores_summary, totalCores, groups.size),
            style = MaterialTheme.typography.labelSmall,
            color = dim
        )
    }
}

@Composable
private fun CoreTile(id: Int, load: Float, freqKhz: Long, accent: Color, modifier: Modifier = Modifier) {
    val level = (load / 100f).coerceIn(0f, 1f)
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().height(48.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
        ) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .fillMaxHeight(level)
                    .background(accent.copy(alpha = 0.30f + 0.60f * level))
            )
            Text(
                "$id",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                color = if (level > 0.55f) Color.White.copy(alpha = 0.85f) else dim,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
            )
            Text(
                "${load.roundToInt()}%",
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                color = if (level > 0.55f) Color.White else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(Alignment.Center)
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            ResourceStats.freqShort(freqKhz),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
            color = accent.copy(alpha = 0.95f),
            maxLines = 1
        )
    }
}

/**
 * Rounds the GPU frequency axis up to a clean step so the clock graph scales with real MHz:
 * known maximum clock (OPP table / devfreq max_freq) or, if absent, the highest clock in view.
 */
private fun gpuClockScaleTop(maxKnownKhz: Long, history: List<Float>): Float {
    val peak = maxOf(maxKnownKhz, history.maxOrNull()?.toLong() ?: 0L)
    if (peak <= 0L) return 1_000_000f
    val step = if (peak > 1_000_000L) 250_000L else 100_000L
    return ((peak + step - 1L) / step * step).toFloat()
}

/**
 * Dedicated GPU block: utilization (fixed 0-100%) and clock speed (scaled to the GPU's frequency
 * range) history graphs, plus current load/clock and window average/peak.
 */
@Composable
private fun GpuBlock(
    app: CoreGovernorApp?,
    model: String?,
    reading: GpuReading?,
    history: List<Float>,
    clockHistory: List<Float>,
    clockMaxKhz: Long,
    color: Color
) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val average = if (history.isNotEmpty()) history.average().toFloat() else 0f
    val peak = history.maxOrNull() ?: 0f
    val current = reading?.loadPct ?: history.lastOrNull()
    val selfFreqKhz = reading?.freqKhz ?: 0L
    val hasLoad = current != null || history.isNotEmpty()
    val clockTop = gpuClockScaleTop(clockMaxKhz, clockHistory)
    val clockAverage = if (clockHistory.isNotEmpty()) clockHistory.average().toFloat() else 0f

    EcuCard(accentBorder = color.copy(alpha = 0.45f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.res_gpu),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = color
                )
                // GPU model from the chipset list (ARM Mali-G57 MC2, Adreno 610, ...).
                Text(
                    model ?: stringResource(R.string.res_hw_detecting),
                    style = MaterialTheme.typography.labelSmall,
                    color = dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                if (current != null) "${current.roundToInt()}%" else "–",
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = color,
                maxLines = 1
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.res_gpu_util), style = MaterialTheme.typography.labelMedium, color = color)
            Text("100%", style = MaterialTheme.typography.labelSmall, color = dim)
        }
        Spacer(Modifier.height(4.dp))
        Chart(history, emptyList(), 100f, color, 100.dp, average = average.takeIf { history.size >= 2 })
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.res_gpu_clock), style = MaterialTheme.typography.labelMedium, color = GpuClockColor)
            Text(
                stringResource(R.string.res_scale, ResourceStats.freqLabel(clockTop.toLong())),
                style = MaterialTheme.typography.labelSmall,
                color = dim
            )
        }
        Spacer(Modifier.height(4.dp))
        if (clockHistory.isNotEmpty()) {
            Chart(
                clockHistory,
                emptyList(),
                clockTop,
                GpuClockColor,
                100.dp,
                average = clockAverage.takeIf { clockHistory.size >= 2 }
            )
        } else {
            Text(
                stringResource(R.string.res_gpu_clock_no_node),
                style = MaterialTheme.typography.labelSmall,
                color = dim
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth()) {
            GpuStat(stringResource(R.string.res_gpu_util),
                if (current != null) "${current.roundToInt()}%" else "–", color)
            GpuStat(stringResource(R.string.res_gpu_avg),
                if (history.isNotEmpty()) "${average.roundToInt()}%" else "–", color)
            GpuStat(stringResource(R.string.res_gpu_peak),
                if (history.isNotEmpty()) "${peak.roundToInt()}%" else "–", color)
            if (app != null) GpuClockStat(app, selfFreqKhz, color)
            else GpuStat(stringResource(R.string.res_gpu_clock),
                if (selfFreqKhz > 0L) ResourceStats.freqShort(selfFreqKhz) else "–", color,
                valueColor = GpuClockColor)
        }
        Spacer(Modifier.height(6.dp))
        if (!hasLoad) {
            Text(
                stringResource(R.string.res_gpu_no_node),
                style = MaterialTheme.typography.labelSmall,
                color = dim
            )
        }
    }
}

/**
 * Clock cell kept as its own subscription scope: it only reads engine telemetry when the vendor
 * GPU node did not provide a frequency, so engine ticks recompose this single cell, not the block.
 */
@Composable
private fun RowScope.GpuClockStat(app: CoreGovernorApp, selfFreqKhz: Long, color: Color) {
    val engine by app.engine.telemetry.collectAsState()
    val freqKhz = selfFreqKhz.takeIf { it > 0L } ?: engine.gpu.currentFreqKhz
    GpuStat(
        label = stringResource(R.string.res_gpu_clock),
        value = if (freqKhz > 0L) ResourceStats.freqShort(freqKhz) else "–",
        color = color,
        valueColor = GpuClockColor
    )
}

@Composable
private fun RowScope.GpuStat(label: String, value: String, color: Color, valueColor: Color? = null) {
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = valueColor ?: MaterialTheme.colorScheme.onSurface,
            maxLines = 1
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
private fun Chart(
    a: List<Float>,
    b: List<Float>,
    top: Float,
    color: Color,
    height: Dp,
    average: Float? = null
) {
    val grid = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.15f)
    // Allocate the dash effect once per chart composition, not on every data update.
    val avgDash = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f) }
    Canvas(Modifier.fillMaxWidth().height(height)) {
        for (k in 0..4) drawLine(grid, Offset(0f, size.height * k / 4f), Offset(size.width, size.height * k / 4f))
        // Map every supplied point across the full width, so a 5/10-minute log is drawn in full.
        fun xp(count: Int, i: Int): Float =
            if (count <= 1) 0f else size.width * i.toFloat() / (count - 1)
        fun y(v: Float) = size.height * (1f - (v / top).coerceIn(0f, 1f))
        fun pathOf(v: List<Float>): Path = Path().apply {
            v.forEachIndexed { i, s ->
                if (i == 0) moveTo(xp(v.size, 0), y(s)) else lineTo(xp(v.size, i), y(s))
            }
        }
        if (a.size > 1) {
            val fill = pathOf(a).apply {
                lineTo(xp(a.size, a.size - 1), size.height)
                lineTo(xp(a.size, 0), size.height)
                close()
            }
            drawPath(fill, color.copy(alpha = 0.18f))
            drawPath(pathOf(a), color, style = Stroke(2.dp.toPx()))
        }
        if (b.size > 1) drawPath(pathOf(b), color.copy(alpha = 0.5f), style = Stroke(1.5.dp.toPx()))
        if (average != null && average in 0f..top) {
            val ay = y(average)
            drawLine(
                color.copy(alpha = 0.75f),
                Offset(0f, ay),
                Offset(size.width, ay),
                strokeWidth = 1.5.dp.toPx(),
                pathEffect = avgDash
            )
        }
    }
}
