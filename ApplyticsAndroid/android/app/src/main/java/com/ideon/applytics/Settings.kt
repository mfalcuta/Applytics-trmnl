package com.ideon.applytics

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** App Store Connect details. Stored encrypted on the phone (Android Keystore). */
data class Credentials(
    val keyId: String = "",
    val issuerId: String = "",
    val vendorNumber: String = "",
    val privateKey: String = "",          // contents of the .p8 file (Sales role)
    val analyticsRequestId: String = "",  // optional: impressions, conversion, sessions
    val currency: String = "USD",
) {
    val isComplete: Boolean
        get() = listOf(keyId, issuerId, vendorNumber, privateKey).all { it.isNotBlank() }
}

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "applytics_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    // Non-secret choices (selected app, days) live in plain preferences.
    private val plain: SharedPreferences = context.getSharedPreferences("applytics", Context.MODE_PRIVATE)

    fun load() = Credentials(
        keyId = prefs.getString("keyId", "") ?: "",
        issuerId = prefs.getString("issuerId", "") ?: "",
        vendorNumber = prefs.getString("vendorNumber", "") ?: "",
        privateKey = prefs.getString("privateKey", "") ?: "",
        analyticsRequestId = prefs.getString("analyticsRequestId", "") ?: "",
        currency = prefs.getString("currency", "USD") ?: "USD",
    )

    fun save(c: Credentials) {
        prefs.edit()
            .putString("keyId", c.keyId.trim())
            .putString("issuerId", c.issuerId.trim())
            .putString("vendorNumber", c.vendorNumber.trim())
            .putString("privateKey", c.privateKey.trim())
            .putString("analyticsRequestId", c.analyticsRequestId.trim())
            .putString("currency", c.currency.trim().uppercase().ifBlank { "USD" })
            .apply()
    }

    var selectedApp: String
        get() = plain.getString("selectedApp", "") ?: ""
        set(v) = plain.edit().putString("selectedApp", v).apply()

    var chartDays: Int
        get() = plain.getInt("chartDays", 14)
        set(v) = plain.edit().putInt("chartDays", v).apply()
}
