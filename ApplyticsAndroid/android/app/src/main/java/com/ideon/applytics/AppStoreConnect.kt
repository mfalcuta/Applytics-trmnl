package com.ideon.applytics

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.zip.GZIPInputStream

class ApiException(message: String) : Exception(message)

/** Talks to the App Store Connect API with an ES256-signed token (.p8 key). */
class AppStoreConnect(private val creds: Credentials) {
    private val base = "https://api.appstoreconnect.apple.com"

    // ---------------------------------------------------------------- auth

    fun token(): String {
        val key = parsePrivateKey(creds.privateKey)
        val now = System.currentTimeMillis() / 1000
        val header = JSONObject().put("alg", "ES256").put("kid", creds.keyId.trim()).put("typ", "JWT")
        val payload = JSONObject()
            .put("iss", creds.issuerId.trim())
            .put("iat", now)
            .put("exp", now + 19 * 60)
            .put("aud", "appstoreconnect-v1")
        val input = b64url(header.toString().toByteArray()) + "." + b64url(payload.toString().toByteArray())
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(input.toByteArray())
            sign()
        }
        return input + "." + b64url(derToRaw(sig))
    }

    // ---------------------------------------------------------------- http

    fun get(url: String, token: String?, accept: String? = null): Pair<Int, ByteArray> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 90_000
        if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        if (accept != null) conn.setRequestProperty("Accept", accept)
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            code to (stream?.readBytes() ?: ByteArray(0))
        } finally {
            conn.disconnect()
        }
    }

    fun url(path: String, query: List<Pair<String, String>> = emptyList()): String {
        if (query.isEmpty()) return base + path
        return base + path + "?" + query.joinToString("&") {
            URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8")
        }
    }

    /** GET a paginated JSON:API list, following links.next. */
    fun getAll(firstUrl: String, token: String): List<JSONObject> {
        val items = mutableListOf<JSONObject>()
        var next: String? = firstUrl
        while (next != null) {
            val (code, body) = get(next, token)
            if (code == 401 || code == 403) throw ApiException(
                "App Store Connect refused the key ($code). Check Key ID, Issuer ID and that the key has the Sales role.")
            if (code != 200) throw ApiException("App Store Connect error $code: ${String(body).take(200)}")
            val json = JSONObject(String(body))
            val data = json.optJSONArray("data") ?: JSONArray()
            for (i in 0 until data.length()) items += data.getJSONObject(i)
            next = json.optJSONObject("links")?.optString("next")?.takeIf { it.isNotBlank() }
        }
        return items
    }

    // ---------------------------------------------------------------- sales

    /** One daily SALES/SUMMARY report, or null when Apple has none for that day. */
    fun dailySalesReport(date: String, token: String): List<Map<String, String>>? {
        val u = url("/v1/salesReports", listOf(
            "filter[frequency]" to "DAILY",
            "filter[reportType]" to "SALES",
            "filter[reportSubType]" to "SUMMARY",
            "filter[vendorNumber]" to creds.vendorNumber.trim(),
            "filter[reportDate]" to date,
        ))
        val (code, body) = get(u, token, "application/a-gzip")
        return when (code) {
            200 -> parseTsv(gunzip(body))
            404 -> null
            401, 403 -> throw ApiException(
                "App Store Connect refused the key ($code). Check Key ID, Issuer ID, Vendor Number and that the key has the Sales role.")
            else -> throw ApiException("App Store Connect error $code: ${String(body).take(200)}")
        }
    }

    companion object {
        fun b64url(b: ByteArray): String = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

        /** Reads a PKCS#8 "BEGIN PRIVATE KEY" EC key (App Store Connect .p8 format). */
        fun parsePrivateKey(pem: String): ECPrivateKey {
            val body = pem.lines()
                .filter { !it.startsWith("-----") }
                .joinToString("")
                .replace("\\s".toRegex(), "")
            if (body.isEmpty()) throw ApiException("The private key is empty. Paste the full .p8 contents.")
            return try {
                val der = Base64.decode(body, Base64.DEFAULT)
                KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)) as ECPrivateKey
            } catch (e: Exception) {
                throw ApiException("The private key couldn't be read. Paste the full .p8 contents, including the BEGIN/END lines.")
            }
        }

        /** Java signs ECDSA as DER (SEQUENCE of two INTEGERs); JWT wants raw r||s (64 bytes). */
        fun derToRaw(der: ByteArray): ByteArray {
            var i = 2
            if (der[1].toInt() and 0x80 != 0) i = 2 + (der[1].toInt() and 0x7f)
            fun readInt(): ByteArray {
                i++ // 0x02
                val len = der[i++].toInt() and 0xff
                val v = der.copyOfRange(i, i + len)
                i += len
                // strip a leading zero, left-pad to 32 bytes
                val trimmed = v.dropWhile { it.toInt() == 0 }.toByteArray()
                return ByteArray(32 - trimmed.size) + trimmed
            }
            return readInt() + readInt()
        }

        fun gunzip(b: ByteArray): ByteArray =
            if (b.size > 2 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte())
                GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }
            else b

        fun parseTsv(data: ByteArray): List<Map<String, String>> {
            val lines = String(data).split("\n").map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) return emptyList()
            val delimiter = if (lines[0].contains('\t')) "\t" else ","
            val header = lines[0].split(delimiter)
            return lines.drop(1).map { line ->
                val cells = line.split(delimiter)
                header.indices.associate { idx -> header[idx] to (cells.getOrNull(idx) ?: "") }
            }
        }

        /** Star rating from Apple's public lookup (no key needed). */
        fun rating(appId: String): Pair<Double?, Int> = try {
            val conn = URL("https://itunes.apple.com/lookup?id=$appId&country=us").openConnection() as HttpURLConnection
            val json = JSONObject(conn.inputStream.readBytes().toString(Charsets.UTF_8))
            val r = json.optJSONArray("results")?.optJSONObject(0)
            if (r == null) null to 0
            else (if (r.has("averageUserRating")) r.getDouble("averageUserRating") else null) to r.optInt("userRatingCount", 0)
        } catch (e: Exception) {
            null to 0
        }

        /** 1 EUR = rate units of each currency (European Central Bank). */
        fun exchangeRates(): Map<String, Double> = try {
            val conn = URL("https://api.frankfurter.dev/v1/latest?base=EUR").openConnection() as HttpURLConnection
            val rates = JSONObject(conn.inputStream.readBytes().toString(Charsets.UTF_8)).getJSONObject("rates")
            val out = mutableMapOf("EUR" to 1.0)
            rates.keys().forEach { k -> out[k.uppercase()] = rates.getDouble(k) }
            out
        } catch (e: Exception) {
            mapOf("EUR" to 1.0)
        }
    }
}
