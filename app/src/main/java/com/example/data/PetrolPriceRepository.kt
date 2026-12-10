package com.example.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Currency
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Location-scoped daily retail petrol price record.
 * Never returns stale (>48h) or unverified placeholder rates.
 */
data class FuelPriceQuote(
    val countryCode: String,
    val cityName: String,
    val currencyCode: String,
    val currencySymbol: String,
    val petrolPricePerLiter: Double,
    val dieselPricePerLiter: Double?,
    val effectiveDate: String,
    val source: String,
    val fetchedAtMillis: Long
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return fetchedAtMillis <= 0L || (nowMillis - fetchedAtMillis) > PetrolPriceRepository.MAX_STALE_MS
    }

    fun isCacheWarm(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return fetchedAtMillis > 0L && (nowMillis - fetchedAtMillis) <= PetrolPriceRepository.CACHE_TTL_MS
    }

    fun formatPetrolPill(): String {
        val decimals = if (currencyCode == "JPY" || currencyCode == "KRW") 0 else 2
        val formatted = String.format(Locale.US, "%.${decimals}f", petrolPricePerLiter)
        val sep = if (currencySymbol == "$" || currencySymbol == "£" || currencySymbol == "€" ||
            currencySymbol == "¥" || currencySymbol == "₹"
        ) "" else " "
        return "Petrol: $currencySymbol$sep$formatted/L"
    }

    fun formatPetrolValueOnly(): String {
        val decimals = if (currencyCode == "JPY" || currencyCode == "KRW") 0 else 2
        val formatted = String.format(Locale.US, "%.${decimals}f", petrolPricePerLiter)
        val sep = if (currencySymbol == "$" || currencySymbol == "£" || currencySymbol == "€" ||
            currencySymbol == "¥" || currencySymbol == "₹"
        ) "" else " "
        return "$currencySymbol$sep$formatted/L"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("countryCode", countryCode)
        put("cityName", cityName)
        put("currencyCode", currencyCode)
        put("currencySymbol", currencySymbol)
        put("petrolPrice", petrolPricePerLiter)
        if (dieselPricePerLiter != null && dieselPricePerLiter > 0.0) {
            put("dieselPrice", dieselPricePerLiter)
        } else {
            put("dieselPrice", JSONObject.NULL)
        }
        put("effectiveDate", effectiveDate)
        put("source", source)
        put("fetchedAtMillis", fetchedAtMillis)
        put("formattedPill", formatPetrolPill())
    }

    companion object {
        fun fromJson(raw: String, fallbackCity: String = ""): FuelPriceQuote? {
            return try {
                val obj = JSONObject(raw)
                val price = obj.optDouble("petrolPrice", Double.NaN)
                val fetchedAt = obj.optLong("fetchedAtMillis", 0L)
                if (price.isNaN() || price <= 0.0 || fetchedAt <= 0L) return null
                val dieselRaw = if (obj.has("dieselPrice") && !obj.isNull("dieselPrice")) {
                    obj.optDouble("dieselPrice", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
                } else {
                    null
                }
                FuelPriceQuote(
                    countryCode = obj.optString("countryCode", "PK"),
                    cityName = obj.optString("cityName", fallbackCity).ifBlank { fallbackCity },
                    currencyCode = obj.optString("currencyCode", "PKR"),
                    currencySymbol = obj.optString("currencySymbol", "Rs."),
                    petrolPricePerLiter = price,
                    dieselPricePerLiter = dieselRaw,
                    effectiveDate = obj.optString("effectiveDate", ""),
                    source = obj.optString("source", ""),
                    fetchedAtMillis = fetchedAt
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Self-contained client-side repository for daily auto-updating petrol prices.
 *
 * - Runs all network I/O and SharedPreferences caching strictly on [Dispatchers.IO]
 * - Uses strict 8-second connect and read timeouts
 * - Caches valid quotes per country for 24 hours
 * - Enforces a strict 48-hour expiry cutoff: expired or unfetchable rates return null
 *   so callers can hide the Petrol Price UI (View.GONE / display: none) cleanly.
 */
class PetrolPriceRepository(
    context: Context,
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    suspend fun getFuelPriceForLocation(
        countryCode: String?,
        cityName: String?,
        forceRefresh: Boolean = false
    ): FuelPriceQuote? = withContext(Dispatchers.IO) {
        val now = clockMillis()
        val resolvedIso = resolveCountryCode(countryCode, cityName)
        val safeCity = cityName?.trim().orEmpty()

        val cached = readCachedQuote(resolvedIso, safeCity)
        if (cached != null && cached.isExpired(now)) {
            clearCachedQuote(resolvedIso)
        } else if (!forceRefresh && cached != null && cached.isCacheWarm(now)) {
            return@withContext cached
        }

        val fetched = try {
            if (resolvedIso == "PK") {
                fetchPakistanFuelQuote(safeCity, now)
            } else {
                fetchInternationalFuelQuote(resolvedIso, safeCity, now)
            }
        } catch (_: Exception) {
            null
        }

        if (fetched != null) {
            saveCachedQuote(fetched)
            return@withContext fetched
        }

        // Only return cache as offline tolerance if still strictly within 48 hours.
        if (cached != null && !cached.isExpired(now)) {
            return@withContext cached
        }

        null
    }

    fun observeFuelPrice(
        countryCode: String?,
        cityName: String?
    ): Flow<FuelPriceQuote?> = flow {
        val cached = getFreshCachedQuote(countryCode, cityName)
        if (cached != null) {
            emit(cached)
        }
        val latest = getFuelPriceForLocation(countryCode, cityName, forceRefresh = cached == null)
        emit(latest)
    }.flowOn(Dispatchers.IO)

    suspend fun getFreshCachedQuote(
        countryCode: String?,
        cityName: String?
    ): FuelPriceQuote? = withContext(Dispatchers.IO) {
        val now = clockMillis()
        val resolvedIso = resolveCountryCode(countryCode, cityName)
        val cached = readCachedQuote(resolvedIso, cityName.orEmpty()) ?: return@withContext null
        if (cached.isExpired(now)) {
            clearCachedQuote(resolvedIso)
            null
        } else {
            cached
        }
    }

    private fun fetchPakistanFuelQuote(cityName: String, nowMillis: Long): FuelPriceQuote? {
        // Primary: official OGRA public JSON endpoint
        fetchBody(OILPRICES_PK_URL)?.let { body ->
            parsePakistanJson(body, cityName, "oilprices.pk", nowMillis)?.let { return it }
        }
        // Fallback 1: open public Pakistan fuel endpoint
        fetchBody(KASHIF_PK_FUEL_URL)?.let { body ->
            parsePakistanJson(body, cityName, "fuel.kashifkhan.dev", nowMillis)?.let { return it }
        }
        // Fallback 2: raw public OGRA archive JSON
        fetchBody(GITHUB_PK_FUEL_URL)?.let { body ->
            parsePakistanJson(body, cityName, "pakistan-fuel-prices", nowMillis)?.let { return it }
        }
        return null
    }

    private fun fetchInternationalFuelQuote(
        isoCode: String,
        cityName: String,
        nowMillis: Long
    ): FuelPriceQuote? {
        val meta = COUNTRY_META[isoCode] ?: buildFallbackMeta(isoCode) ?: return null
        val fxRates = fetchUsdExchangeRates(nowMillis)

        val slug = meta.slug ?: return null
        val url = "https://www.globalpetrolprices.com/$slug/gasoline_prices/"
        val html = fetchBody(url) ?: return null

        val parsed = parseGlobalPetrolPricesHtml(html, meta, fxRates) ?: return null
        return FuelPriceQuote(
            countryCode = isoCode,
            cityName = cityName.ifBlank { meta.displayCountry },
            currencyCode = meta.currencyCode,
            currencySymbol = meta.currencySymbol,
            petrolPricePerLiter = parsed.first,
            dieselPricePerLiter = null,
            effectiveDate = parsed.second.ifBlank { currentUtcDateLabel() },
            source = "globalpetrolprices.com",
            fetchedAtMillis = nowMillis
        )
    }

    private fun fetchUsdExchangeRates(nowMillis: Long): Map<String, Double> {
        val cachedRaw = prefs.getString(KEY_FX_JSON, null)
        val cachedAt = prefs.getLong(KEY_FX_FETCHED_AT, 0L)
        if (!cachedRaw.isNullOrBlank() && cachedAt > 0L && (nowMillis - cachedAt) <= CACHE_TTL_MS) {
            parseRatesMap(cachedRaw)?.let { return it }
        }

        val freshRaw = fetchBody(OPEN_ER_API_URL)
        if (!freshRaw.isNullOrBlank()) {
            val parsed = parseRatesMap(freshRaw)
            if (parsed != null && parsed.isNotEmpty()) {
                prefs.edit()
                    .putString(KEY_FX_JSON, freshRaw)
                    .putLong(KEY_FX_FETCHED_AT, nowMillis)
                    .apply()
                return parsed
            }
        }

        if (!cachedRaw.isNullOrBlank() && cachedAt > 0L && (nowMillis - cachedAt) <= MAX_STALE_MS) {
            parseRatesMap(cachedRaw)?.let { return it }
        }
        return emptyMap()
    }

    private fun fetchBody(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json,text/html;q=0.9,*/*;q=0.8")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readCachedQuote(countryCode: String, cityName: String): FuelPriceQuote? {
        val raw = prefs.getString(cacheKey(countryCode), null) ?: return null
        return FuelPriceQuote.fromJson(raw, cityName)
    }

    private fun saveCachedQuote(quote: FuelPriceQuote) {
        prefs.edit()
            .putString(cacheKey(quote.countryCode), quote.toJson().toString())
            .apply()
    }

    private fun clearCachedQuote(countryCode: String) {
        prefs.edit().remove(cacheKey(countryCode)).apply()
    }

    private fun cacheKey(countryCode: String): String = "fuel_quote_${countryCode.uppercase(Locale.US)}"

    private data class CountryMeta(
        val isoCode: String,
        val displayCountry: String,
        val currencyCode: String,
        val currencySymbol: String,
        val slug: String?
    )

    private fun buildFallbackMeta(isoCode: String): CountryMeta? {
        return try {
            val locale = Locale("", isoCode)
            val currency = Currency.getInstance(locale) ?: return null
            val symbol = when (currency.currencyCode) {
                "PKR" -> "Rs."
                "USD" -> "$"
                "GBP" -> "£"
                "EUR" -> "€"
                "INR" -> "₹"
                "JPY" -> "¥"
                else -> currency.currencyCode
            }
            val countryName = locale.getDisplayCountry(Locale.US).replace(' ', '-')
            CountryMeta(
                isoCode = isoCode,
                displayCountry = locale.getDisplayCountry(Locale.US),
                currencyCode = currency.currencyCode,
                currencySymbol = symbol,
                slug = countryName.takeIf { it.isNotBlank() }
            )
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_SEC = 8L
        const val READ_TIMEOUT_SEC = 8L
        const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
        const val MAX_STALE_MS = 48L * 60L * 60L * 1000L

        private const val PREFS_NAME = "petrol_price_cache_prefs"
        private const val KEY_FX_JSON = "usd_fx_rates_json"
        private const val KEY_FX_FETCHED_AT = "usd_fx_rates_fetched_at"

        const val OILPRICES_PK_URL = "https://oilprices.pk/api/latest"
        const val KASHIF_PK_FUEL_URL = "https://fuel.kashifkhan.dev/api/latest"
        const val GITHUB_PK_FUEL_URL =
            "https://raw.githubusercontent.com/quantanow/pakistan-fuel-prices/main/data/latest.json"
        const val OPEN_ER_API_URL = "https://open.er-api.com/v6/latest/USD"
        private const val USER_AGENT = "MyWeatherAndroid/1.0 (okhttp)"

        val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build()
        }

        private val COUNTRY_META = mapOf(
            "PK" to CountryMeta("PK", "Pakistan", "PKR", "Rs.", "Pakistan"),
            "AE" to CountryMeta("AE", "UAE", "AED", "AED", "United-Arab-Emirates"),
            "SA" to CountryMeta("SA", "Saudi Arabia", "SAR", "SAR", "Saudi-Arabia"),
            "GB" to CountryMeta("GB", "United Kingdom", "GBP", "£", "United-Kingdom"),
            "US" to CountryMeta("US", "United States", "USD", "$", "USA"),
            "DE" to CountryMeta("DE", "Germany", "EUR", "€", "Germany"),
            "FR" to CountryMeta("FR", "France", "EUR", "€", "France"),
            "IT" to CountryMeta("IT", "Italy", "EUR", "€", "Italy"),
            "ES" to CountryMeta("ES", "Spain", "EUR", "€", "Spain"),
            "IN" to CountryMeta("IN", "India", "INR", "₹", "India"),
            "JP" to CountryMeta("JP", "Japan", "JPY", "¥", "Japan"),
            "CA" to CountryMeta("CA", "Canada", "CAD", "CA$", "Canada"),
            "AU" to CountryMeta("AU", "Australia", "AUD", "A$", "Australia"),
            "TR" to CountryMeta("TR", "Turkey", "TRY", "₺", "Turkey"),
            "QA" to CountryMeta("QA", "Qatar", "QAR", "QAR", "Qatar"),
            "KW" to CountryMeta("KW", "Kuwait", "KWD", "KWD", "Kuwait"),
            "OM" to CountryMeta("OM", "Oman", "OMR", "OMR", "Oman")
        )

        private val PK_CITY_KEYWORDS = setOf(
            "my home", "lahore", "gujranwala", "islamabad", "karachi", "khushab",
            "faisalabad", "multan", "rawalpindi", "peshawar", "quetta", "sialkot", "pakistan"
        )

        fun resolveCountryCode(countryCode: String?, cityName: String?): String {
            val codeClean = countryCode?.trim()?.uppercase(Locale.US).orEmpty()
            if (codeClean.length == 2) {
                return if (codeClean == "UK") "GB" else codeClean
            }
            val cityLower = cityName?.trim()?.lowercase(Locale.US).orEmpty()
            return when {
                cityLower.contains("dubai") || cityLower.contains("abu dhabi") ||
                    cityLower.contains("sharjah") || cityLower.contains("uae") -> "AE"
                cityLower.contains("makkah") || cityLower.contains("mecca") ||
                    cityLower.contains("riyadh") || cityLower.contains("jeddah") ||
                    cityLower.contains("saudi") -> "SA"
                cityLower.contains("london") || cityLower.contains("manchester") ||
                    cityLower.contains("united kingdom") -> "GB"
                cityLower.contains("new york") || cityLower.contains("los angeles") ||
                    cityLower.contains("chicago") || cityLower.contains("united states") -> "US"
                cityLower.contains("tokyo") || cityLower.contains("osaka") ||
                    cityLower.contains("japan") -> "JP"
                cityLower.contains("delhi") || cityLower.contains("mumbai") ||
                    cityLower.contains("india") -> "IN"
                cityLower.contains("paris") || cityLower.contains("france") -> "FR"
                cityLower.contains("berlin") || cityLower.contains("germany") -> "DE"
                PK_CITY_KEYWORDS.any { cityLower.contains(it) } -> "PK"
                else -> "PK"
            }
        }

        internal fun parsePakistanJson(
            rawBody: String,
            cityName: String,
            source: String,
            nowMillis: Long
        ): FuelPriceQuote? {
            return try {
                val trimmed = rawBody.trim()
                var petrol: Double? = null
                var diesel: Double? = null
                var effectiveDate = ""

                if (trimmed.startsWith("[")) {
                    val arr = JSONArray(trimmed)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val prod = item.optString("product", "").lowercase(Locale.US)
                        val price = extractPositiveDouble(item, "pricePkr", "price", "rate")
                        val date = item.optString("effectiveDate", item.optString("date", ""))
                        if (date.isNotBlank() && effectiveDate.isBlank()) effectiveDate = date
                        if (price != null) {
                            if (prod.contains("petrol") || prod.contains("motor spirit")) {
                                petrol = price
                            } else if (prod.contains("diesel") || prod.contains("hsd")) {
                                diesel = price
                            }
                        }
                    }
                } else if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    effectiveDate = obj.optString("effectiveDate", obj.optString("date", ""))
                    val arr = obj.optJSONArray("data") ?: obj.optJSONArray("prices")
                    if (arr != null) {
                        return parsePakistanJson(arr.toString(), cityName, source, nowMillis)
                    }
                    petrol = extractPositiveDouble(obj, "petrol", "petrolPrice", "motorSpirit", "super")
                    diesel = extractPositiveDouble(obj, "diesel", "dieselPrice", "hsd")
                }

                val resolvedPetrol = petrol ?: return null
                FuelPriceQuote(
                    countryCode = "PK",
                    cityName = cityName.ifBlank { "Pakistan" },
                    currencyCode = "PKR",
                    currencySymbol = "Rs.",
                    petrolPricePerLiter = resolvedPetrol,
                    dieselPricePerLiter = diesel,
                    effectiveDate = effectiveDate.ifBlank { currentUtcDateLabel() },
                    source = source,
                    fetchedAtMillis = nowMillis
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun parseGlobalPetrolPricesHtml(
            html: String,
            meta: CountryMeta,
            fxRates: Map<String, Double>
        ): Pair<Double, String>? {
            // Look for "average value for <Country> ... is <price> <currency>"
            val plain = html.replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ")
            val summaryPattern = Pattern.compile(
                "average value for[^.]{1,60}is\\s+([0-9]+(?:\\.[0-9]+)?)\\s*\\(([^)]+)\\)",
                Pattern.CASE_INSENSITIVE
            )
            val matcher = summaryPattern.matcher(plain)
            var usdOrLocalPrice: Double? = null
            var unitLabel = ""
            if (matcher.find()) {
                usdOrLocalPrice = matcher.group(1)?.toDoubleOrNull()
                unitLabel = matcher.group(2).orEmpty()
            }

            if (usdOrLocalPrice == null || usdOrLocalPrice <= 0.0 || usdOrLocalPrice > 50000.0) {
                return null
            }

            val dateMatcher = Pattern.compile("(\\d{2}-[A-Za-z]{3}-\\d{4})").matcher(plain)
            val dateLabel = if (dateMatcher.find()) dateMatcher.group(1).orEmpty() else ""

            val convertedPrice = if (unitLabel.contains("U.S. Dollar", ignoreCase = true) ||
                unitLabel.contains("USD", ignoreCase = true)
            ) {
                if (meta.currencyCode == "USD") {
                    usdOrLocalPrice
                } else {
                    val fx = fxRates[meta.currencyCode] ?: return null
                    usdOrLocalPrice * fx
                }
            } else {
                usdOrLocalPrice
            }

            return if (convertedPrice > 0.0) convertedPrice to dateLabel else null
        }

        internal fun parseRatesMap(rawJson: String): Map<String, Double>? {
            return try {
                val obj = JSONObject(rawJson)
                val rates = obj.optJSONObject("rates") ?: return null
                val map = HashMap<String, Double>()
                val keys = rates.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = rates.optDouble(k, Double.NaN)
                    if (!v.isNaN() && v > 0.0) {
                        map[k] = v
                    }
                }
                map
            } catch (_: Exception) {
                null
            }
        }

        private fun extractPositiveDouble(obj: JSONObject, vararg keys: String): Double? {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.optDouble(k, Double.NaN)
                    if (!v.isNaN() && v > 0.0) return v
                }
            }
            return null
        }

        private fun currentUtcDateLabel(): String {
            return java.text.SimpleDateFormat("d MMM yyyy", Locale.US).format(java.util.Date())
        }
    }
}
