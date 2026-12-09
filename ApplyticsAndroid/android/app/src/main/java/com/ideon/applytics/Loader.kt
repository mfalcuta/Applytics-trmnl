package com.ideon.applytics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Loads sales (all apps) and analytics, same rules as the Mac app and the TRMNL script. */
object Loader {

    // Downloads exclude in-app purchases (IA*), updates (7*) and re-downloads (3*),
    // matching "Units" in App Store Connect.
    private fun isIap(pt: String) = pt.trim().uppercase().startsWith("IA")
    private fun isDownload(pt: String): Boolean {
        val p = pt.trim().uppercase()
        return !(p.startsWith("IA") || p.startsWith("7") || p.startsWith("3"))
    }
    private fun isRedownload(pt: String) = !isIap(pt) && pt.trim().startsWith("3")

    suspend fun loadSales(creds: Credentials, daysBack: Int = 35): Dataset = withContext(Dispatchers.IO) {
        val api = AppStoreConnect(creds)
        val token = api.token()
        val today = Day.today()
        val dates = (1..daysBack).map { Day.add(-it, today) }

        // Fetch the daily reports in parallel (a few at a time).
        val gate = Semaphore(6)
        val reports: Map<String, List<Map<String, String>>> = coroutineScope {
            dates.map { d -> async { gate.withPermit { d to api.dailySalesReport(d, token) } } }
                .awaitAll()
                .mapNotNull { (d, rows) -> rows?.let { d to it } }
                .toMap()
        }

        val target = creds.currency.ifBlank { "USD" }.uppercase()
        val rates = AppStoreConnect.exchangeRates()
        fun convert(amount: Double, cur: String): Double {
            if (cur == target) return amount
            val from = rates[cur] ?: return 0.0
            val to = rates[target] ?: return 0.0
            return amount / from * to
        }

        // In-app purchase rows name their app in "Parent Identifier" (the app's SKU).
        val skuToApp = mutableMapOf<String, String>()
        val names = mutableMapOf<String, String>()
        for (rows in reports.values) for (row in rows) {
            if (isIap(row["Product Type Identifier"].orEmpty())) continue
            val id = row["Apple Identifier"].orEmpty().trim()
            if (id.isEmpty()) continue
            row["SKU"]?.trim()?.takeIf { it.isNotEmpty() }?.let { skuToApp[it] = id }
            row["Title"]?.trim()?.takeIf { it.isNotEmpty() }?.let { names[id] = it }
        }

        val perApp = mutableMapOf<String, MutableMap<String, DayTotals>>()
        val products = mutableMapOf<String, MutableMap<String, MutableMap<String, DayTotals>>>()
        val productNames = mutableMapOf<String, String>()
        for ((date, rows) in reports) for (row in rows) {
            val pt = row["Product Type Identifier"].orEmpty()
            val iap = isIap(pt)
            val sku = row["SKU"].orEmpty().trim()
            val appId = if (iap) {
                val parent = row["Parent Identifier"].orEmpty().trim()
                skuToApp[parent] ?: "sku:$parent"
            } else row["Apple Identifier"].orEmpty().trim()
            val units = row["Units"].orEmpty().trim().toDoubleOrNull()?.toInt() ?: 0
            val proceeds = (row["Developer Proceeds"].orEmpty().trim().toDoubleOrNull() ?: 0.0) * units
            val cur = row["Currency of Proceeds"].orEmpty().trim().uppercase().ifEmpty { "USD" }

            val t = perApp.getOrPut(appId) { mutableMapOf() }.getOrPut(date) { DayTotals() }
            val value = if (proceeds != 0.0) convert(proceeds, cur) else 0.0
            t.proceeds += value
            if (iap) {
                t.sold += units
                val p = products.getOrPut(appId) { mutableMapOf() }.getOrPut(sku) { mutableMapOf() }
                    .getOrPut(date) { DayTotals() }
                p.sold += units
                p.proceeds += value
                row["Title"]?.trim()?.takeIf { it.isNotEmpty() }?.let { productNames[sku] = it }
            } else {
                if (isDownload(pt)) t.downloads += units
                if (isRedownload(pt)) t.redownloads += units
            }
        }
        for (id in perApp.keys) if (id.startsWith("sku:") && id !in names) names[id] = id.removePrefix("sku:")

        val latest = reports.keys.maxOrNull() ?: Day.add(-1, today)
        val partial = Dataset(latest, target, emptyList(), perApp, products, productNames)
        val apps = names.map { (id, name) -> AppInfo(id, name, partial.window(id, 30).downloads) }
            .sortedWith(compareByDescending<AppInfo> { it.downloads30 }.thenBy { it.name })
        partial.copy(apps = apps)
    }

    // ------------------------------------------------------------- analytics

    private const val ENGAGEMENT = "App Store Discovery and Engagement Standard"
    private const val DOWNLOADS = "App Store Downloads Standard"
    private const val SESSIONS = "App Sessions Standard"

    /** Impressions, page views, conversion and sessions for the app the request belongs to. */
    suspend fun loadAnalytics(creds: Credentials, days: Int = 30): Analytics? = withContext(Dispatchers.IO) {
        val requestId = creds.analyticsRequestId.trim()
        if (requestId.isEmpty()) return@withContext null
        val api = AppStoreConnect(creds)
        val token = api.token()

        val reports = api.getAll(api.url("/v1/analyticsReportRequests/$requestId/reports"), token)
        val byName = reports.associate { (it.optJSONObject("attributes")?.optString("name") ?: "") to it.getString("id") }
        fun pick(wanted: String, contains: String): String? = byName[wanted]
            ?: byName.entries.firstOrNull { it.key.lowercase().contains(contains) && it.key.lowercase().endsWith("standard") }?.value
        val engagementId = pick(ENGAGEMENT, "discovery and engagement") ?: return@withContext null
        val downloadsId = pick(DOWNLOADS, "downloads") ?: return@withContext null
        val sessionsId = pick(SESSIONS, "sessions")

        val since = Day.add(-(days + 5), Day.today())
        val engagement = rowsByDate(api, token, engagementId, since)
        val downloads = rowsByDate(api, token, downloadsId, since)
        val sessionRows = sessionsId?.let { runCatching { rowsByDate(api, token, it, since) }.getOrNull() } ?: emptyMap()

        val last = engagement.keys.intersect(downloads.keys).filter { it.isNotEmpty() }.maxOrNull() ?: return@withContext null
        val appId = engagement.values.flatten().firstNotNullOfOrNull {
            it["App Apple Identifier"]?.trim()?.takeIf { s -> s.isNotEmpty() }
        } ?: ""

        val daily = (days - 1 downTo 0).map { i ->
            val d = Day.add(-i, last)
            var imp = 0; var pv = 0; var unique = 0; var dl = 0; var re = 0
            for (row in engagement[d].orEmpty()) {
                if (row["App Apple Identifier"].orEmpty().trim() != appId) continue
                val event = row["Event"].orEmpty().trim().lowercase()
                if (event != "impression" && event != "page view") continue
                val counts = row["Counts"].orEmpty().trim().toIntOrNull() ?: 0
                imp += counts   // App Store Connect's impressions include page views
                unique += row["Unique Counts"].orEmpty().trim().toIntOrNull() ?: 0
                if (event == "page view" && row["Page Type"].orEmpty().trim().lowercase() == "product page") pv += counts
            }
            for (row in downloads[d].orEmpty()) {
                if (row["App Apple Identifier"].orEmpty().trim() != appId) continue
                val counts = row["Counts"].orEmpty().trim().toIntOrNull() ?: 0
                when (row["Download Type"].orEmpty().trim().lowercase()) {
                    "first-time download" -> dl += counts
                    "redownload" -> re += counts
                }
            }
            AnalyticsPoint(d, imp, pv, unique, dl, re)
        }

        // Sessions per day and device (opt-in users; complete within five days).
        val sessions = mutableListOf<SessionPoint>()
        sessionRows.keys.filter { it.isNotEmpty() }.maxOrNull()?.let { lastSession ->
            for (i in 0 until days) {
                val d = Day.add(-i, lastSession)
                val perDevice = mutableMapOf<String, Triple<Int, Long, Int>>()
                for (row in sessionRows[d].orEmpty()) {
                    if (row["App Apple Identifier"].orEmpty().trim() != appId) continue
                    val device = row["Device"].orEmpty().trim().ifEmpty { "Other" }
                    val (s, sec, dev) = perDevice[device] ?: Triple(0, 0L, 0)
                    perDevice[device] = Triple(
                        s + (row["Sessions"].orEmpty().trim().toIntOrNull() ?: 0),
                        sec + (row["Total Session Duration"].orEmpty().trim().toDoubleOrNull()?.toLong() ?: 0L),
                        dev + (row["Unique Devices"].orEmpty().trim().toIntOrNull() ?: 0),
                    )
                }
                for ((device, v) in perDevice) sessions += SessionPoint(d, device, v.first, v.second, v.third)
            }
        }
        Analytics(appId, last, daily, sessions.sortedWith(compareBy({ it.date }, { it.device })))
    }

    /**
     * Report rows grouped by Date. A newer processing date replaces an older
     * one for the same Date (Apple's rule), so nothing is counted twice.
     */
    private suspend fun rowsByDate(api: AppStoreConnect, token: String, reportId: String, since: String):
        Map<String, List<Map<String, String>>> = coroutineScope {
        val instances = api.getAll(
            api.url("/v1/analyticsReports/$reportId/instances", listOf("filter[granularity]" to "DAILY", "limit" to "200")), token)
            .mapNotNull { inst ->
                val p = inst.optJSONObject("attributes")?.optString("processingDate") ?: return@mapNotNull null
                if (p < since) null else inst.getString("id") to p
            }
        val gate = Semaphore(6)
        val perInstance = instances.map { (id, processing) ->
            async {
                gate.withPermit {
                    val rows = mutableListOf<Map<String, String>>()
                    for (seg in api.getAll(api.url("/v1/analyticsReportInstances/$id/segments"), token)) {
                        val url = seg.optJSONObject("attributes")?.optString("url")?.takeIf { it.isNotBlank() } ?: continue
                        val (code, body) = api.get(url, null)   // pre-signed URL
                        if (code == 200) rows += AppStoreConnect.parseTsv(AppStoreConnect.gunzip(body))
                    }
                    processing to rows
                }
            }
        }.awaitAll()

        val byDate = mutableMapOf<String, List<Map<String, String>>>()
        // Instances with the same processing date belong together; newer ones win.
        val byProcessing = perInstance.groupBy({ it.first }, { it.second })
        for (processing in byProcessing.keys.sorted()) {
            val rows = byProcessing.getValue(processing).flatten()
            byDate.putAll(rows.groupBy { it["Date"].orEmpty().trim() })
        }
        byDate
    }
}
