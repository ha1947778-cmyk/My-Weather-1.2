package com.example.data

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Snapshot strictly for "My Home" (auto-detected on first install or user-pinned),
 * shared across the fixed-ratio Home Screen Widget and Lockscreen Weather View.
 */
data class WidgetSnapshot(
    val cityName: String = "My Home",
    val latitude: Double = 32.172080,
    val longitude: Double = 72.375561,
    val homeLocationInitialized: Boolean = false,
    val tempC: Int = 17,
    val highC: Int = 23,
    val lowC: Int = 13,
    val humidity: Int = 78,
    val windKmh: Int = 3,
    val condition: String = "Dense Smog & Fog",
    val weatherTheme: String = "smog",
    val isNight: Boolean = false,
    val isCalibrated: Boolean = true,
    val aqi: Int = 264,
    val pm25: Int = 189,
    val visibilityKm: Double = 0.3,
    val petrolPrice: Double = 0.0,
    val dieselPrice: Double = 0.0,
    val fuelDate: String = "",
    val lastFuelPktCheckDate: String = "",
    val fuelEndpointUrl: String = "",
    val fuelCurrencyCode: String = "PKR",
    val fuelCurrencySymbol: String = "Rs.",
    val fuelCountryCode: String = "PK",
    val fuelFetchedAtMillis: Long = 0L,
    val is24Hour: Boolean = false,
    val lastUpdatedMillis: Long = 0L,
    val isSyncing: Boolean = false
) {
    /**
     * Strict 48-hour freshness check: returns true only if a real petrol price was fetched
     * and is less than 48 hours old. Never treats stale or placeholder rates as valid.
     */
    fun isFuelRateValid(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return petrolPrice > 0.0 &&
            fuelFetchedAtMillis > 0L &&
            (nowMillis - fuelFetchedAtMillis) <= PetrolPriceRepository.MAX_STALE_MS
    }

    fun formatPetrolLabel(): String {
        if (petrolPrice <= 0.0) return ""
        val decimals = if (fuelCurrencyCode == "JPY" || fuelCurrencyCode == "KRW") 0 else 2
        val formatted = String.format(Locale.US, "%.${decimals}f", petrolPrice)
        val sep = if (fuelCurrencySymbol == "$" || fuelCurrencySymbol == "£" ||
            fuelCurrencySymbol == "€" || fuelCurrencySymbol == "¥" || fuelCurrencySymbol == "₹"
        ) "" else " "
        return "$fuelCurrencySymbol$sep$formatted/L"
    }

    fun formatDieselLabel(): String {
        if (dieselPrice <= 0.0) return ""
        val decimals = if (fuelCurrencyCode == "JPY" || fuelCurrencyCode == "KRW") 0 else 2
        val formatted = String.format(Locale.US, "%.${decimals}f", dieselPrice)
        val sep = if (fuelCurrencySymbol == "$" || fuelCurrencySymbol == "£" ||
            fuelCurrencySymbol == "€" || fuelCurrencySymbol == "¥" || fuelCurrencySymbol == "₹"
        ) "" else " "
        return "$fuelCurrencySymbol$sep$formatted/L"
    }
}

data class CalibratedVisibility(
    val visibilityKm: Double,
    val isPunjabCalibrated: Boolean,
    val conditionLabel: String,
    val weatherTheme: String
)

data class AqiSeverity(
    val label: String,
    val textColorArgb: Int
)

object PunjabSmogCalibrator {
    fun calibrate(
        rawVisibilityMeters: Double?,
        weatherCode: Int,
        pm25: Double,
        humidity: Int,
        isNight: Boolean
    ): CalibratedVisibility {
        val isFogCode = (weatherCode == 45 || weatherCode == 48)
        val isDenseSmog = (pm25 >= 120.0 && (humidity >= 65 || isNight))

        if (isFogCode || isDenseSmog) {
            val ratio = min(1.0, max(0.0, (pm25 - 100.0) / 140.0))
            var calibrated = 0.6 - (ratio * 0.4)
            if (isFogCode && humidity >= 80) {
                calibrated = min(calibrated, 0.3)
            }
            val clamped = max(0.2, min(0.6, calibrated))
            val rounded = (clamped * 10.0).roundToInt() / 10.0
            return CalibratedVisibility(
                visibilityKm = rounded,
                isPunjabCalibrated = true,
                conditionLabel = "Dense Smog & Fog",
                weatherTheme = "smog"
            )
        }

        val km = if (rawVisibilityMeters != null && rawVisibilityMeters > 0.0) {
            max(0.2, (rawVisibilityMeters / 100.0).roundToInt() / 10.0)
        } else {
            5.0
        }

        val theme = classifyTheme(weatherCode, isNight, pm25, false)
        return CalibratedVisibility(
            visibilityKm = km,
            isPunjabCalibrated = false,
            conditionLabel = describeWeather(weatherCode, isNight, pm25),
            weatherTheme = theme
        )
    }

    fun classifyTheme(weatherCode: Int, isNight: Boolean, pm25: Double, calibratedFog: Boolean): String {
        if (calibratedFog || weatherCode == 45 || weatherCode == 48 || pm25 >= 150.0) return "smog"
        if (weatherCode in 51..67 || weatherCode in 80..82 || weatherCode in 95..99) return "rainy"
        if (weatherCode == 1 || weatherCode == 2) return "partly_cloudy"
        if (weatherCode == 3) return "cloudy"
        if (isNight) return "night"
        return "sunny"
    }

    fun describeWeather(weatherCode: Int, isNight: Boolean, pm25: Double): String {
        if (weatherCode == 45 || weatherCode == 48) return "Dense Smog & Fog"
        if (pm25 >= 150.0) return "Heavy Smog Haze"
        if (codeIsThunder(weatherCode)) return "Thunderstorm"
        if (weatherCode in 61..67 || weatherCode in 80..82) return "Rain Showers"
        if (weatherCode in 51..57) return "Light Drizzle"
        if (weatherCode == 3) return "Cloudy"
        if (weatherCode == 1 || weatherCode == 2) return "Cloudy & Sunny"
        if (isNight) return "Clear Night"
        return "Sunny"
    }

    private fun codeIsThunder(code: Int): Boolean = code >= 95

    fun aqiSeverity(aqi: Int): AqiSeverity {
        return when {
            aqi <= 50 -> AqiSeverity("Good", 0xFF6EE7B7.toInt())
            aqi <= 100 -> AqiSeverity("Moderate", 0xFFFDE047.toInt())
            aqi <= 150 -> AqiSeverity("Sensitive", 0xFFFDBA74.toInt())
            aqi <= 200 -> AqiSeverity("Unhealthy", 0xFFFCA5A5.toInt())
            aqi <= 300 -> AqiSeverity("Very Unhealthy", 0xFFE9D5FF.toInt())
            else -> AqiSeverity("Hazardous", 0xFFFECACA.toInt())
        }
    }
}

object WidgetPreferences {
    private const val PREFS_NAME = "punjab_weather_fuel_prefs"
    private const val KEY_HOME_CITY_NAME = "home_city_name"
    private const val KEY_HOME_LAT = "home_lat"
    private const val KEY_HOME_LON = "home_lon"
    private const val KEY_HOME_INIT = "home_location_initialized"
    private const val KEY_TEMP = "home_temp_c"
    private const val KEY_HIGH = "home_high_c"
    private const val KEY_LOW = "home_low_c"
    private const val KEY_HUMIDITY = "home_humidity"
    private const val KEY_WIND = "home_wind_kmh"
    private const val KEY_COND = "home_condition"
    private const val KEY_THEME = "home_weather_theme"
    private const val KEY_NIGHT = "home_is_night"
    private const val KEY_CALIBRATED = "home_is_calibrated"
    private const val KEY_AQI = "home_aqi"
    private const val KEY_PM25 = "home_pm25"
    private const val KEY_VIS_KM = "home_vis_km"
    private const val KEY_PETROL = "petrol_price"
    private const val KEY_DIESEL = "diesel_price"
    private const val KEY_FUEL_DATE = "fuel_date"
    private const val KEY_FUEL_PKT_CHECK = "fuel_pkt_check_date"
    private const val KEY_FUEL_ENDPOINT = "fuel_endpoint_url"
    private const val KEY_FUEL_CURRENCY_CODE = "fuel_currency_code"
    private const val KEY_FUEL_CURRENCY_SYMBOL = "fuel_currency_symbol"
    private const val KEY_FUEL_COUNTRY_CODE = "fuel_country_code"
    private const val KEY_FUEL_FETCHED_AT = "fuel_fetched_at"
    private const val KEY_IS_24H = "is_24h"
    private const val KEY_UPDATED_AT = "home_updated_at"
    private const val KEY_SYNCING = "home_is_syncing"

    private fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun load(context: Context): WidgetSnapshot {
        val p = prefs(context)
        return WidgetSnapshot(
            cityName = p.getString(KEY_HOME_CITY_NAME, "My Home") ?: "My Home",
            latitude = java.lang.Double.longBitsToDouble(
                p.getLong(KEY_HOME_LAT, java.lang.Double.doubleToRawLongBits(32.172080))
            ),
            longitude = java.lang.Double.longBitsToDouble(
                p.getLong(KEY_HOME_LON, java.lang.Double.doubleToRawLongBits(72.375561))
            ),
            homeLocationInitialized = p.getBoolean(KEY_HOME_INIT, false),
            tempC = p.getInt(KEY_TEMP, 17),
            highC = p.getInt(KEY_HIGH, 23),
            lowC = p.getInt(KEY_LOW, 13),
            humidity = p.getInt(KEY_HUMIDITY, 78),
            windKmh = p.getInt(KEY_WIND, 3),
            condition = p.getString(KEY_COND, "Dense Smog & Fog") ?: "Dense Smog & Fog",
            weatherTheme = p.getString(KEY_THEME, "smog") ?: "smog",
            isNight = p.getBoolean(KEY_NIGHT, false),
            isCalibrated = p.getBoolean(KEY_CALIBRATED, true),
            aqi = p.getInt(KEY_AQI, 264),
            pm25 = p.getInt(KEY_PM25, 189),
            visibilityKm = java.lang.Double.longBitsToDouble(
                p.getLong(KEY_VIS_KM, java.lang.Double.doubleToRawLongBits(0.3))
            ),
            petrolPrice = java.lang.Double.longBitsToDouble(
                p.getLong(KEY_PETROL, java.lang.Double.doubleToRawLongBits(0.0))
            ),
            dieselPrice = java.lang.Double.longBitsToDouble(
                p.getLong(KEY_DIESEL, java.lang.Double.doubleToRawLongBits(0.0))
            ),
            fuelDate = p.getString(KEY_FUEL_DATE, "") ?: "",
            lastFuelPktCheckDate = p.getString(KEY_FUEL_PKT_CHECK, "") ?: "",
            fuelEndpointUrl = p.getString(KEY_FUEL_ENDPOINT, "") ?: "",
            fuelCurrencyCode = p.getString(KEY_FUEL_CURRENCY_CODE, "PKR") ?: "PKR",
            fuelCurrencySymbol = p.getString(KEY_FUEL_CURRENCY_SYMBOL, "Rs.") ?: "Rs.",
            fuelCountryCode = p.getString(KEY_FUEL_COUNTRY_CODE, "PK") ?: "PK",
            fuelFetchedAtMillis = p.getLong(KEY_FUEL_FETCHED_AT, 0L),
            is24Hour = p.getBoolean(KEY_IS_24H, false),
            lastUpdatedMillis = p.getLong(KEY_UPDATED_AT, 0L),
            isSyncing = p.getBoolean(KEY_SYNCING, false)
        )
    }

    fun saveHomeSnapshot(context: Context, snapshot: WidgetSnapshot) {
        prefs(context).edit()
            .putString(KEY_HOME_CITY_NAME, snapshot.cityName)
            .putLong(KEY_HOME_LAT, java.lang.Double.doubleToRawLongBits(snapshot.latitude))
            .putLong(KEY_HOME_LON, java.lang.Double.doubleToRawLongBits(snapshot.longitude))
            .putBoolean(KEY_HOME_INIT, snapshot.homeLocationInitialized)
            .putInt(KEY_TEMP, snapshot.tempC)
            .putInt(KEY_HIGH, snapshot.highC)
            .putInt(KEY_LOW, snapshot.lowC)
            .putInt(KEY_HUMIDITY, snapshot.humidity)
            .putInt(KEY_WIND, snapshot.windKmh)
            .putString(KEY_COND, snapshot.condition)
            .putString(KEY_THEME, snapshot.weatherTheme)
            .putBoolean(KEY_NIGHT, snapshot.isNight)
            .putBoolean(KEY_CALIBRATED, snapshot.isCalibrated)
            .putInt(KEY_AQI, snapshot.aqi)
            .putInt(KEY_PM25, snapshot.pm25)
            .putLong(KEY_VIS_KM, java.lang.Double.doubleToRawLongBits(snapshot.visibilityKm))
            .putLong(KEY_PETROL, java.lang.Double.doubleToRawLongBits(snapshot.petrolPrice))
            .putLong(KEY_DIESEL, java.lang.Double.doubleToRawLongBits(snapshot.dieselPrice))
            .putString(KEY_FUEL_DATE, snapshot.fuelDate)
            .putString(KEY_FUEL_PKT_CHECK, snapshot.lastFuelPktCheckDate)
            .putString(KEY_FUEL_ENDPOINT, snapshot.fuelEndpointUrl)
            .putString(KEY_FUEL_CURRENCY_CODE, snapshot.fuelCurrencyCode)
            .putString(KEY_FUEL_CURRENCY_SYMBOL, snapshot.fuelCurrencySymbol)
            .putString(KEY_FUEL_COUNTRY_CODE, snapshot.fuelCountryCode)
            .putLong(KEY_FUEL_FETCHED_AT, snapshot.fuelFetchedAtMillis)
            .putBoolean(KEY_IS_24H, snapshot.is24Hour)
            .putLong(KEY_UPDATED_AT, snapshot.lastUpdatedMillis)
            .putBoolean(KEY_SYNCING, snapshot.isSyncing)
            .apply()
    }

    fun saveHomeCoordinates(
        context: Context,
        cityName: String,
        lat: Double,
        lon: Double,
        countryCode: String? = null
    ) {
        val current = load(context)
        saveHomeSnapshot(
            context,
            current.copy(
                cityName = cityName,
                latitude = lat,
                longitude = lon,
                homeLocationInitialized = true,
                fuelCountryCode = countryCode?.takeIf { it.isNotBlank() } ?: current.fuelCountryCode
            )
        )
    }

    @JvmOverloads
    fun saveFuelSettings(
        context: Context,
        petrolPrice: Double,
        dieselPrice: Double,
        fuelDate: String,
        pktCheckDate: String? = null,
        currencyCode: String? = null,
        currencySymbol: String? = null,
        countryCode: String? = null,
        fetchedAtMillis: Long = System.currentTimeMillis()
    ) {
        val editor = prefs(context).edit()
            .putLong(KEY_PETROL, java.lang.Double.doubleToRawLongBits(petrolPrice))
            .putLong(KEY_DIESEL, java.lang.Double.doubleToRawLongBits(dieselPrice))
            .putString(KEY_FUEL_DATE, fuelDate)
            .putLong(KEY_FUEL_FETCHED_AT, fetchedAtMillis)
        if (pktCheckDate != null) editor.putString(KEY_FUEL_PKT_CHECK, pktCheckDate)
        if (!currencyCode.isNullOrBlank()) editor.putString(KEY_FUEL_CURRENCY_CODE, currencyCode)
        if (!currencySymbol.isNullOrBlank()) editor.putString(KEY_FUEL_CURRENCY_SYMBOL, currencySymbol)
        if (!countryCode.isNullOrBlank()) editor.putString(KEY_FUEL_COUNTRY_CODE, countryCode)
        editor.apply()
    }

    fun saveFuelQuote(context: Context, quote: FuelPriceQuote) {
        saveFuelSettings(
            context = context,
            petrolPrice = quote.petrolPricePerLiter,
            dieselPrice = quote.dieselPricePerLiter ?: 0.0,
            fuelDate = quote.effectiveDate,
            pktCheckDate = quote.effectiveDate,
            currencyCode = quote.currencyCode,
            currencySymbol = quote.currencySymbol,
            countryCode = quote.countryCode,
            fetchedAtMillis = quote.fetchedAtMillis
        )
    }

    fun clearFuelQuote(context: Context) {
        prefs(context).edit()
            .putLong(KEY_PETROL, java.lang.Double.doubleToRawLongBits(0.0))
            .putLong(KEY_DIESEL, java.lang.Double.doubleToRawLongBits(0.0))
            .putString(KEY_FUEL_DATE, "")
            .putLong(KEY_FUEL_FETCHED_AT, 0L)
            .apply()
    }

    fun saveClockFormat(context: Context, is24Hour: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_24H, is24Hour).apply()
    }

    fun setSyncing(context: Context, syncing: Boolean) {
        prefs(context).edit().putBoolean(KEY_SYNCING, syncing).apply()
    }

    fun hasWeatherChanged(old: WidgetSnapshot, updated: WidgetSnapshot): Boolean {
        return old.tempC != updated.tempC ||
            old.highC != updated.highC ||
            old.lowC != updated.lowC ||
            old.humidity != updated.humidity ||
            old.windKmh != updated.windKmh ||
            old.condition != updated.condition ||
            old.weatherTheme != updated.weatherTheme ||
            old.isNight != updated.isNight ||
            old.aqi != updated.aqi ||
            old.pm25 != updated.pm25 ||
            old.visibilityKm != updated.visibilityKm ||
            old.cityName != updated.cityName
    }

    fun formatCoords(lat: Double, lon: Double): String {
        return String.format(Locale.US, "%.4f, %.4f", lat, lon)
    }
}
