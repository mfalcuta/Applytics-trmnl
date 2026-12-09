package com.ideon.applytics

import java.io.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// ----------------------------------------------------------------- dates (UTC)

object Day {
    private fun fmt(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    // A new formatter each time: SimpleDateFormat isn't safe to share between threads.
    private val iso get() = fmt("yyyy-MM-dd")

    fun today(): String = iso.format(Date())
    fun add(days: Int, to: String): String = iso.format(Date(iso.parse(to)!!.time + days * 86_400_000L))
    fun pretty(isoDate: String, pattern: String = "MMM d"): String =
        try { fmt(pattern).format(iso.parse(isoDate)!!) } catch (e: Exception) { isoDate }
}

// ----------------------------------------------------------------- sales data

data class DayTotals(
    var downloads: Int = 0,      // first-time
    var redownloads: Int = 0,
    var proceeds: Double = 0.0,  // in the display currency
    var sold: Int = 0,           // in-app purchases
) : Serializable

data class AppInfo(val id: String, val name: String, val downloads30: Int) : Serializable

data class ProductSummary(val id: String, val name: String, val appName: String, val sold: Int, val proceeds: Double)

/** Everything from the sales reports, kept per app so any app (or all) can be shown. */
data class Dataset(
    val latestDate: String,
    val currency: String,
    val apps: List<AppInfo>,
    val perApp: Map<String, Map<String, DayTotals>>,                    // app -> date -> totals
    val products: Map<String, Map<String, Map<String, DayTotals>>>,     // app -> product -> date -> totals
    val productNames: Map<String, String>,
) : Serializable {

    fun name(appId: String) = if (appId == ALL) "All apps" else apps.firstOrNull { it.id == appId }?.name ?: appId

    fun day(appId: String, date: String): DayTotals {
        val ids = if (appId == ALL) perApp.keys else setOf(appId)
        val t = DayTotals()
        for (id in ids) perApp[id]?.get(date)?.let {
            t.downloads += it.downloads; t.redownloads += it.redownloads
            t.proceeds += it.proceeds; t.sold += it.sold
        }
        return t
    }

    fun window(appId: String, days: Int): DayTotals {
        val t = DayTotals()
        for (i in 0 until days) {
            val d = day(appId, Day.add(-i, latestDate))
            t.downloads += d.downloads; t.redownloads += d.redownloads
            t.proceeds += d.proceeds; t.sold += d.sold
        }
        return t
    }

    /** Oldest first. */
    fun daily(appId: String, days: Int): List<Pair<String, DayTotals>> =
        (days - 1 downTo 0).map { i -> Day.add(-i, latestDate).let { it to day(appId, it) } }

    fun productBreakdown(appId: String, days: Int): List<ProductSummary> {
        val window = (0 until days).map { Day.add(-it, latestDate) }.toSet()
        val ids = if (appId == ALL) products.keys else setOf(appId)
        val out = mutableListOf<ProductSummary>()
        for (id in ids) for ((sku, byDate) in products[id].orEmpty()) {
            var sold = 0; var proceeds = 0.0
            for ((d, t) in byDate) if (d in window) { sold += t.sold; proceeds += t.proceeds }
            if (sold != 0 || proceeds != 0.0) out += ProductSummary(sku, productNames[sku] ?: sku, name(id), sold, proceeds)
        }
        return out.sortedByDescending { it.proceeds }
    }

    companion object { const val ALL = "" }
}

// ----------------------------------------------------------------- analytics

data class AnalyticsPoint(
    val date: String,
    val impressions: Int,
    val pageViews: Int,
    val uniqueImpressions: Int,
    val downloads: Int,      // first-time
    val redownloads: Int,
) : Serializable {
    val conversion: Double get() = if (uniqueImpressions > 0) downloads * 100.0 / uniqueImpressions else 0.0
    val redownloadConversion: Double get() = if (uniqueImpressions > 0) redownloads * 100.0 / uniqueImpressions else 0.0
}

data class SessionPoint(val date: String, val device: String, val sessions: Int, val seconds: Long, val devices: Int) : Serializable

data class Analytics(
    val appId: String,
    val until: String,
    val daily: List<AnalyticsPoint>,      // oldest first
    val sessions: List<SessionPoint>,
) : Serializable {
    fun last(days: Int) = daily.takeLast(days)
    val impressions30 get() = daily.takeLast(30).sumOf { it.impressions }
    val pageViews30 get() = daily.takeLast(30).sumOf { it.pageViews }
    val conversion30: Double
        get() {
            val d = daily.takeLast(30)
            val unique = d.sumOf { it.uniqueImpressions }
            return if (unique > 0) d.sumOf { it.downloads } * 100.0 / unique else 0.0
        }

    fun sessionsLast(days: Int): List<SessionPoint> {
        val last = sessions.maxOfOrNull { it.date } ?: return emptyList()
        val first = Day.add(-(days - 1), last)
        return sessions.filter { it.date >= first }
    }
}
