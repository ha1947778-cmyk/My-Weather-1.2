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
import com.example.data.PetrolPriceRepository
import com.example.data.WidgetPreferences
import com.example.widget.WeatherFuelWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Self-contained daily periodic WorkManager task updating local petrol rates every 24 hours
 * cleanly off the main thread. If fetching fails or data exceeds 48h, the widget/lockscreen
 * automatically hide the petrol section instead of displaying stale numbers.
 */
class DailyFuelSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        return@withContext try {
            val prefs = WidgetPreferences.load(applicationContext)
            val repo = PetrolPriceRepository(applicationContext)
            val quote = repo.getFuelPriceForLocation(
                countryCode = prefs.fuelCountryCode,
                cityName = prefs.cityName,
                forceRefresh = true
            )

            if (quote != null && !quote.isExpired()) {
                WidgetPreferences.saveFuelQuote(applicationContext, quote)
                WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)
                Result.success()
            } else {
                // Ensure stale >48h cached values are hidden across Widget & Lockscreen
                if (!prefs.isFuelRateValid()) {
                    WidgetPreferences.clearFuelQuote(applicationContext)
                    WeatherFuelWidgetProvider.updateAllWidgets(applicationContext)
                }
                Result.retry()
            }
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val DAILY_FUEL_WORK_NAME = "daily_petrol_price_24h_sync"
        private const val IMMEDIATE_FUEL_WORK_NAME = "daily_petrol_price_immediate_sync"

        fun scheduleDailySync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<DailyFuelSyncWorker>(
                24, TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                DAILY_FUEL_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun enqueueImmediateSync(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<DailyFuelSyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_FUEL_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
