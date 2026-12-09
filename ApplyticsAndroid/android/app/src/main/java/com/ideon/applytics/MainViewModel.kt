package com.ideon.applytics

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)

    var creds by mutableStateOf(store.load())
        private set
    var dataset by mutableStateOf<Dataset?>(readCache("sales.bin"))
        private set
    var analytics by mutableStateOf<Analytics?>(readCache("analytics.bin"))
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var analyticsNote by mutableStateOf<String?>(null)
        private set
    var lastChecked by mutableStateOf<Long?>(null)
        private set

    var selectedApp by mutableStateOf(store.selectedApp)
        private set
    var chartDays by mutableStateOf(store.chartDays)
        private set

    init { refresh() }

    fun selectApp(id: String) { selectedApp = id; store.selectedApp = id }
    fun setDays(d: Int) { chartDays = d; store.chartDays = d }

    fun saveCredentials(c: Credentials) {
        store.save(c)
        creds = store.load()
        refresh()
    }

    fun setCurrency(code: String) {
        if (code == creds.currency) return
        saveCredentials(creds.copy(currency = code))
    }

    fun refresh() {
        if (!creds.isComplete || loading) return
        loading = true
        error = null
        viewModelScope.launch {
            try {
                val data = Loader.loadSales(creds)
                dataset = data
                if (selectedApp != Dataset.ALL && data.perApp[selectedApp] == null) selectApp(Dataset.ALL)
                writeCache("sales.bin", data)
                lastChecked = System.currentTimeMillis()
            } catch (e: Exception) {
                error = e.message ?: e.toString()
                loading = false
                return@launch
            }
            // Analytics is optional: it must never hide the sales numbers.
            try {
                val a = Loader.loadAnalytics(creds)
                if (a != null) {
                    analytics = a
                    analyticsNote = null
                    writeCache("analytics.bin", a)
                } else if (creds.analyticsRequestId.isNotBlank()) {
                    analyticsNote = "Analytics reports not generated yet (Apple takes 1–2 days)."
                }
            } catch (e: Exception) {
                analyticsNote = "Analytics: ${e.message}"
            }
            loading = false
        }
    }

    // ----------------------------------------------------------- derived

    val stats get() = dataset

    /** Impressions etc. exist only for the app the analytics request belongs to. */
    val visibleAnalytics: Analytics?
        get() = analytics?.takeIf { it.appId.isNotEmpty() && it.appId == selectedApp }

    val analyticsMessage: String
        get() = when {
            creds.analyticsRequestId.isBlank() -> "Add your Analytics request ID in Settings to see impressions, conversion and sessions."
            analytics != null && analytics!!.appId != selectedApp ->
                "Impressions are set up for ${dataset?.name(analytics!!.appId) ?: "one app"} only. Select it to see them."
            else -> analyticsNote ?: "Waiting for Apple's analytics reports (1–2 days after setup)."
        }

    // ----------------------------------------------------------- cache

    private fun <T> readCache(name: String): T? = try {
        @Suppress("UNCHECKED_CAST")
        ObjectInputStream(File(getApplication<Application>().filesDir, name).inputStream()).use { it.readObject() as T }
    } catch (e: Exception) { null }

    private fun writeCache(name: String, value: java.io.Serializable) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                ObjectOutputStream(File(getApplication<Application>().filesDir, name).outputStream()).use { it.writeObject(value) }
            } catch (_: Exception) { }
        }
    }
}
