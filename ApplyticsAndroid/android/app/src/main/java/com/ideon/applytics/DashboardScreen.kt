package com.ideon.applytics

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Blue = Color(0xFF2F7DF6)
private val BlueLight = Color(0x882F7DF6)
private val Green = Color(0xFF34C759)
private val Purple = Color(0xFFAF52DE)
private val Orange = Color(0xFFFF9F0A)
private val Teal = Color(0xFF30B0C7)
private val TealLight = Color(0x8830B0C7)

private fun deviceColor(d: String) = when (d) {
    "iPad" -> Blue; "iPhone" -> Green; "Desktop", "Mac" -> Purple; else -> Orange
}

private fun money(cur: String, v: Double) = "$cur ${String.format(Locale.US, "%.2f", v)}"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(vm: MainViewModel, onSettings: () -> Unit) {
    // One selected day shared by all charts (an ISO date), like the Mac app.
    var selectedDate by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { AppPicker(vm) },
                actions = {
                    CurrencyMenu(vm)
                    IconButton(onClick = { vm.refresh() }, enabled = !vm.loading) { Icon(Icons.Default.Refresh, "Refresh") }
                    IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (vm.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(7, 14, 30).forEachIndexed { i, d ->
                    SegmentedButton(
                        selected = vm.chartDays == d,
                        onClick = { vm.setDays(d); selectedDate = null },
                        shape = SegmentedButtonDefaults.itemShape(i, 3),
                    ) { Text("$d days") }
                }
            }

            val data = vm.dataset
            if (data == null) {
                Text(if (vm.loading) "Loading from App Store Connect…" else "No data yet.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            val app = vm.selectedApp
            val n = vm.chartDays
            val d1 = data.window(app, 1); val d7 = data.window(app, 7); val d30 = data.window(app, 30)
            val an = vm.visibleAnalytics

            // ---- numbers: 4 rows × 3 columns, like the Mac app's panel
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row {
                    Stat("${d1.downloads}", "Downloads · ${Day.pretty(data.latestDate)}", big = true)
                    Stat("${d7.downloads}", "Last 7 days")
                    Stat("${d30.downloads}", "Last 30 days")
                }
                Row {
                    Stat("${d1.redownloads}", "Re-downloads · ${Day.pretty(data.latestDate)}")
                    Stat("${d7.redownloads}", "Re-downloads · 7 days")
                    Stat("${d30.redownloads}", "Re-downloads · 30 days")
                }
                if (an != null) Row {
                    Stat("${an.impressions30}", "Impressions · 30d")
                    Stat("${an.pageViews30}", "Page views · 30d")
                    Stat(String.format(Locale.US, "%.1f%%", an.conversion30), "Conversion · to ${Day.pretty(an.until)}")
                }
                Row {
                    Stat(money(data.currency, d1.proceeds), "Proceeds · day" + sold(d1.sold), small = true)
                    Stat(money(data.currency, d7.proceeds), "Proceeds · 7d" + sold(d7.sold), small = true)
                    Stat(money(data.currency, d30.proceeds), "Proceeds · 30d" + sold(d30.sold), small = true)
                }
            }

            // ---- downloads chart
            val daily = data.daily(app, n)
            val dates = daily.map { it.first }
            fun sel(list: List<String>) = selectedDate?.let { list.indexOf(it) }?.takeIf { it >= 0 }
            val pick: (List<String>) -> (Int?) -> Unit = { list -> { i -> selectedDate = i?.let { list[it] } } }

            ChartCard(
                "Downloads per day · last $n days",
                sel(dates)?.let { i -> daily[i].second.let { "${Day.pretty(dates[i], "EEE, MMM d")}: ${it.downloads} first-time + ${it.redownloads} re-downloads" } },
                listOf("First-time" to Blue, "Re-downloads" to BlueLight),
            ) {
                DayChart(dates, areas = listOf(
                    BarPart("First-time", Blue, daily.map { it.second.downloads.toDouble() }),
                    BarPart("Re-downloads", BlueLight, daily.map { it.second.redownloads.toDouble() }),
                ), selected = sel(dates), onSelect = pick(dates))
            }

            // ---- proceeds + purchases
            ChartCard(
                "Proceeds · ${data.currency}" + daily.sumOf { it.second.sold }.let { if (it != 0) " · $it sold" else "" },
                sel(dates)?.let { i -> daily[i].second.let { "${Day.pretty(dates[i], "EEE, MMM d")}: ${money(data.currency, it.proceeds)} · ${it.sold} sold" } },
                emptyList(),
            ) {
                DayChart(dates, groups = listOf(listOf(BarPart("Proceeds", Green, daily.map { it.second.proceeds }))),
                    selected = sel(dates), onSelect = pick(dates))
                val products = data.productBreakdown(app, n)
                if (products.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    for (p in products.take(9)) Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (app == Dataset.ALL) Text(p.appName, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        Text("${p.sold} sold", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(12.dp))
                        Text(money(data.currency, p.proceeds), fontSize = 13.sp)
                    }
                }
            }

            // ---- analytics charts
            if (an == null) {
                Text(vm.analyticsMessage, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                val pts = an.last(n)
                val adates = pts.map { it.date }
                ChartCard(
                    "Impressions and page views",
                    sel(adates)?.let { i -> "${Day.pretty(adates[i], "EEE, MMM d")}: ${pts[i].impressions} impressions · ${pts[i].pageViews} page views" },
                    listOf("Impressions" to Purple, "Page views (right axis)" to Orange),
                ) {
                    DayChart(adates, lines = listOf(
                        LineSeries("Impressions", Purple, pts.map { it.impressions.toDouble() }, fill = true, smooth = true),
                        LineSeries("Page views", Orange, pts.map { it.pageViews.toDouble() }, rightAxis = true, dashed = true, smooth = true),
                    ), selected = sel(adates), onSelect = pick(adates))
                }

                ChartCard(
                    "Conversion (downloads ÷ unique impressions)",
                    sel(adates)?.let { i -> pts[i].let { p ->
                        "${Day.pretty(adates[i], "EEE, MMM d")}: " + String.format(Locale.US, "%.1f%% first-time + %.1f%% re-downloads", p.conversion, p.redownloadConversion)
                    } },
                    listOf("First-time" to Teal, "Re-downloads" to TealLight),
                ) {
                    DayChart(adates, groups = listOf(listOf(
                        BarPart("First-time", Teal, pts.map { it.conversion }),
                        BarPart("Re-downloads", TealLight, pts.map { it.redownloadConversion }),
                    )), selected = sel(adates), onSelect = pick(adates), leftSuffix = "%")
                }

                val sessions = an.sessionsLast(n)
                if (sessions.isNotEmpty()) {
                    val sdates = sessions.map { it.date }.distinct().sorted()
                    val devices = sessions.groupBy { it.device }.toList().sortedByDescending { (_, v) -> v.sumOf { it.sessions } }
                    ChartCard(
                        "Sessions by device · opt-in only",
                        sel(sdates)?.let { i ->
                            val day = sessions.filter { it.date == sdates[i] }.sortedByDescending { it.sessions }
                            "${Day.pretty(sdates[i], "EEE, MMM d")}: " + day.joinToString(" · ") { "${it.device} ${it.sessions}" }
                        },
                        devices.map { (d, _) -> d to deviceColor(d) },
                    ) {
                        DayChart(sdates, lines = devices.map { (device, list) ->
                            val byDate = list.associateBy { it.date }
                            LineSeries(device, deviceColor(device), sdates.map { byDate[it]?.sessions?.toDouble() })
                        }, selected = sel(sdates), onSelect = pick(sdates))
                        Spacer(Modifier.height(8.dp))
                        SessionsTable(sessions, sdates.size, n)
                    }
                }
            }

            Text(
                "Data through ${Day.pretty(data.latestDate, "MMM d, yyyy")} (Apple publishes 1–2 days late)" +
                    (vm.lastChecked?.let { " · checked " + SimpleDateFormat("HH:mm", Locale.US).format(Date(it)) } ?: ""),
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun sold(n: Int) = if (n != 0) " · $n sold" else ""

/** A number with a small label under it; three share a row equally. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.Stat(
    value: String, label: String, big: Boolean = false, small: Boolean = false,
) {
    Column(Modifier.weight(1f).padding(end = 6.dp)) {
        Text(
            value,
            fontSize = when { big -> 30.sp; small -> 18.sp; else -> 26.sp },
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, lineHeight = 13.sp)
    }
}

@Composable
private fun Tile(value: String, label: String, modifier: Modifier = Modifier, big: Boolean = false) {
    Column(
        modifier
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(value, fontSize = if (big) 24.sp else 19.sp, fontWeight = FontWeight.SemiBold,
            color = if (big) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, maxLines = 1)
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
    }
}

@Composable
private fun SessionsTable(points: List<SessionPoint>, days: Int, selectedDays: Int) {
    val rows = points.groupBy { it.device }.map { (device, list) ->
        Triple(device, list.sumOf { it.sessions }, list.sumOf { it.devices }) to list.sumOf { it.seconds }
    }.sortedByDescending { it.first.second }
    val dd = maxOf(days, 1)
    Row {
        Text("Device", Modifier.weight(1f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text("Per day", Modifier.width(60.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text("Per device", Modifier.width(70.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text("Avg length", Modifier.width(72.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
    for ((t, seconds) in rows) {
        val (device, sessions, devices) = t
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(deviceColor(device)))
                Spacer(Modifier.width(6.dp))
                Text(device, fontSize = 13.sp)
            }
            Text("${sessions / dd}", Modifier.width(60.dp), fontSize = 13.sp)
            Text(if (devices > 0) String.format(Locale.US, "%.2f", sessions.toDouble() / devices) else "–", Modifier.width(70.dp), fontSize = 13.sp)
            Text(if (sessions > 0) (seconds / sessions).let { if (it >= 60) "${it / 60}m ${it % 60}s" else "${it}s" } else "–",
                Modifier.width(72.dp), fontSize = 13.sp)
        }
    }
    Text(
        if (days < selectedDays) "Sessions data covers $days of the last $selectedDays days so far. Opt-in users only."
        else "Daily averages over $days days. Opt-in users only.",
        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AppPicker(vm: MainViewModel) {
    var open by remember { mutableStateOf(false) }
    val data = vm.dataset
    Box {
        TextButton(onClick = { open = true }) {
            Text(data?.name(vm.selectedApp) ?: "Applytics", fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
            Icon(Icons.Default.ArrowDropDown, null, tint = MaterialTheme.colorScheme.onSurface)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("All apps") }, onClick = { vm.selectApp(Dataset.ALL); open = false })
            data?.apps?.forEach { a ->
                DropdownMenuItem(text = { Text("${a.name}  (${a.downloads30})") }, onClick = { vm.selectApp(a.id); open = false })
            }
        }
    }
}

@Composable
private fun CurrencyMenu(vm: MainViewModel) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text(vm.creds.currency) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf("USD", "EUR", "GBP", "RON", "CHF", "CAD", "AUD", "JPY").forEach { c ->
                DropdownMenuItem(text = { Text(c) }, onClick = { vm.setCurrency(c); open = false })
            }
        }
    }
}
