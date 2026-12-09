package com.example.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.PunjabSmogCalibrator
import com.example.data.WidgetPreferences
import com.example.widget.WeatherFuelWidgetProvider
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

class WeatherSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val current = WidgetPreferences.load(applicationContext)
        WidgetPreferences.setSyncing(applicationContext, true)
        WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)

        return@withContext try {
            val latStr = String.format(Locale.US, "%.6f", current.latitude)
            val lonStr = String.format(Locale.US, "%.6f", current.longitude)

            val weatherUrl =
                "https://api.open-meteo.com/v1/forecast?latitude=$latStr&longitude=$lonStr" +
                    "&current=temperature_2m,relative_humidity_2m,is_day,weather_code,wind_speed_10m,visibility" +
                    "&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1"

            val aqiUrl =
                "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$latStr&longitude=$lonStr" +
                    "&current=us_aqi,pm2_5&timezone=auto"

            val weatherJson = fetchJson(weatherUrl)
            val aqiJson = fetchJson(aqiUrl)

            if (weatherJson == null && aqiJson == null) {
                WidgetPreferences.setSyncing(applicationContext, false)
                WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)
                return@withContext Result.retry()
            }

            val wxCurrent = weatherJson?.optJSONObject("current")
            val wxDaily = weatherJson?.optJSONObject("daily")
            val aqCurrent = aqiJson?.optJSONObject("current")

            val tempC = wxCurrent?.optDouble("temperature_2m", current.tempC.toDouble())?.roundToInt()
                ?: current.tempC
            val humidity = wxCurrent?.optDouble("relative_humidity_2m", current.humidity.toDouble())?.roundToInt()
                ?: current.humidity
            val windKmh = wxCurrent?.optDouble("wind_speed_10m", current.windKmh.toDouble())?.roundToInt()
                ?: current.windKmh
            val weatherCode = wxCurrent?.optInt("weather_code", 45) ?: 45
            val isNight = (wxCurrent?.optInt("is_day", 1) ?: 1) == 0
            val rawVisMeters = if (wxCurrent != null && wxCurrent.has("visibility")) {
                wxCurrent.optDouble("visibility")
            } else {
                current.visibilityKm * 1000.0
            }

            val highC = wxDaily?.optJSONArray("temperature_2m_max")?.optDouble(0, current.highC.toDouble())?.roundToInt()
                ?: current.highC
            val lowC = wxDaily?.optJSONArray("temperature_2m_min")?.optDouble(0, current.lowC.toDouble())?.roundToInt()
                ?: current.lowC

            val aqi = aqCurrent?.optDouble("us_aqi", current.aqi.toDouble())?.roundToInt()
                ?: current.aqi
            val pm25Double = aqCurrent?.optDouble("pm2_5", current.pm25.toDouble())
                ?: current.pm25.toDouble()

            val calibrated = PunjabSmogCalibrator.calibrate(
                rawVisibilityMeters = rawVisMeters,
                weatherCode = weatherCode,
                pm25 = pm25Double,
                humidity = humidity,
                isNight = isNight
            )

            val candidate = current.copy(
                tempC = tempC,
                highC = highC,
                lowC = lowC,
                humidity = humidity,
                windKmh = windKmh,
                condition = calibrated.conditionLabel,
                weatherTheme = calibrated.weatherTheme,
                isNight = isNight,
                isCalibrated = calibrated.isPunjabCalibrated,
                aqi = aqi,
                pm25 = pm25Double.roundToInt(),
                visibilityKm = calibrated.visibilityKm,
                lastUpdatedMillis = System.currentTimeMillis(),
                isSyncing = false
            )

            if (WidgetPreferences.hasWeatherChanged(current, candidate) || current.lastUpdatedMillis == 0L) {
                WidgetPreferences.saveHomeSnapshot(applicationContext, candidate)
            } else {
                WidgetPreferences.saveHomeSnapshot(
                    applicationContext,
                    current.copy(lastUpdatedMillis = System.currentTimeMillis(), isSyncing = false)
                )
            }

            WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)
            Result.success()
        } catch (_: Exception) {
            WidgetPreferences.setSyncing(applicationContext, false)
            WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)
            Result.retry()
        }
    }

    private fun fetchJson(url: String): JSONObject? {
        val request = Request.Builder().url(url).get().build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body?.string() ?: return@use null
            JSONObject(body)
        }
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "punjab_weather_15m_sync"
        private const val IMMEDIATE_WORK_NAME = "punjab_weather_immediate_sync"

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }

        fun schedulePeriodicSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val periodicRequest = PeriodicWorkRequestBuilder<WeatherSyncWorker>(
                15, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodicRequest
            )
        }

        fun enqueueImmediateSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val immediateRequest = OneTimeWorkRequestBuilder<WeatherSyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                immediateRequest
            )
        }
    }
}

/**
 * Runs daily at 12:00 AM Pakistan Standard Time (Asia/Karachi) to check fuel prices
 * (from configured JSON feed if provided, or validates stored rates against PKT date)
 * and reschedules for the next PKT midnight.
 */
class FuelMidnightSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val current = WidgetPreferences.load(applicationContext)
        val pktZone = ZoneId.of("Asia/Karachi")
        val nowPkt = ZonedDateTime.now(pktZone)
        val todayPkt = nowPkt.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))

        var updatedPetrol = current.petrolPrice
        var updatedDiesel = current.dieselPrice
        var updatedDate = current.fuelDate

        // If user configured a JSON feed URL, fetch latest rates from it
        if (current.fuelEndpointUrl.isNotBlank()) {
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder().url(current.fuelEndpointUrl).get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            val json = JSONObject(body)
                            val p = json.optDouble("petrol", updatedPetrol)
                            val d = json.optDouble("diesel", updatedDiesel)
                            val dt = json.optString("effectiveDate", todayPkt)
                            if (p > 0.0 && d > 0.0) {
                                updatedPetrol = p
                                updatedDiesel = d
                                updatedDate = dt
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Keep cached rates if endpoint unreachable
            }
        }

        WidgetPreferences.saveFuelSettings(
            context = applicationContext,
            petrolPrice = updatedPetrol,
            dieselPrice = updatedDiesel,
            fuelDate = updatedDate,
            pktCheckDate = todayPkt
        )
        WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)
        scheduleNextMidnightPkt(applicationContext)
        Result.success()
    }

    companion object {
        private const val MIDNIGHT_PKT_WORK = "pakistan_fuel_midnight_pkt_sync"

        fun scheduleNextMidnightPkt(context: Context) {
            val pktZone = ZoneId.of("Asia/Karachi")
            val nowPkt = ZonedDateTime.now(pktZone)
            val nextMidnightPkt = nowPkt.toLocalDate().plusDays(1).atStartOfDay(pktZone)
            val delayMillis = maxOf(
                60_000L,
                Duration.between(nowPkt, nextMidnightPkt).toMillis()
            )

            val request = OneTimeWorkRequestBuilder<FuelMidnightSyncWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                MIDNIGHT_PKT_WORK,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
