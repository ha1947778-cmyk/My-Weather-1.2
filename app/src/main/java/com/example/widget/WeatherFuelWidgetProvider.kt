package com.example.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.example.MainActivity
import com.example.R
import com.example.data.PunjabSmogCalibrator
import com.example.data.WidgetPreferences
import com.example.worker.DailyFuelSyncWorker
import com.example.worker.FuelMidnightSyncWorker
import com.example.worker.WeatherSyncWorker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WeatherFuelWidgetProvider : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        widgetExecutor.execute {
            try {
                WeatherSyncWorker.schedulePeriodicSync(appContext)
                DailyFuelSyncWorker.scheduleDailySync(appContext)
                FuelMidnightSyncWorker.scheduleNextMidnightPkt(appContext)
                WeatherSyncWorker.enqueueImmediateSync(appContext)
                DailyFuelSyncWorker.enqueueImmediateSync(appContext)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_WIDGET_REFRESH) {
            val appContext = context.applicationContext
            val pendingResult = goAsync()
            widgetExecutor.execute {
                try {
                    WidgetPreferences.setSyncing(appContext, true)
                    updateAllWidgets(appContext)
                    WeatherSyncWorker.enqueueImmediateSync(appContext)
                    DailyFuelSyncWorker.enqueueImmediateSync(appContext)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val appContext = context.applicationContext
        val idsCopy = appWidgetIds.copyOf()
        val pendingResult = goAsync()
        widgetExecutor.execute {
            try {
                WeatherSyncWorker.schedulePeriodicSync(appContext)
                DailyFuelSyncWorker.scheduleDailySync(appContext)
                FuelMidnightSyncWorker.scheduleNextMidnightPkt(appContext)
                for (appWidgetId in idsCopy) {
                    updateWidget(appContext, appWidgetManager, appWidgetId)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_REFRESH = "com.aistudio.punjabweather.khsbwx.ACTION_WIDGET_REFRESH"
        private val widgetExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

        fun updateAllWidgets(context: Context) {
            try {
                val appContext = context.applicationContext
                val manager = AppWidgetManager.getInstance(appContext) ?: return
                val component = ComponentName(appContext, WeatherFuelWidgetProvider::class.java)
                val ids = manager.getAppWidgetIds(component)
                if (ids.isNotEmpty()) {
                    for (id in ids) {
                        updateWidget(appContext, manager, id)
                    }
                }
            } catch (_: Exception) {
            }
        }

        private fun updateWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val data = WidgetPreferences.load(context)
            val views = RemoteViews(context.packageName, R.layout.widget_home_layout)

            // Dynamic Weather Theme Background strictly from My Home weather
            val bgRes = when (data.weatherTheme) {
                "sunny" -> R.drawable.widget_bg_sunny
                "rainy" -> R.drawable.widget_bg_rainy
                "cloudy", "partly_cloudy" -> R.drawable.widget_bg_cloudy
                "night" -> R.drawable.widget_bg_night
                else -> R.drawable.widget_bg_smog
            }
            views.setImageViewResource(R.id.iv_widget_bg, bgRes)

            // My Home Location & Coords
            views.setTextViewText(R.id.tv_widget_location, data.cityName)
            views.setTextViewText(
                R.id.tv_widget_coords,
                WidgetPreferences.formatCoords(data.latitude, data.longitude)
            )

            // My Home Weather & Metrics
            views.setTextViewText(R.id.tv_widget_temp, "${data.tempC}°C")
            views.setTextViewText(R.id.tv_widget_cond, data.condition)
            views.setTextViewText(
                R.id.tv_widget_wx_meta,
                "${data.highC}°/${data.lowC}° · ${data.humidity}% · ${data.windKmh} km/h"
            )

            // Live Seconds Clock (12h / 24h)
            if (data.is24Hour) {
                views.setCharSequence(R.id.tc_widget_time, "setFormat12Hour", "HH:mm:ss")
                views.setCharSequence(R.id.tc_widget_time, "setFormat24Hour", "HH:mm:ss")
                views.setViewVisibility(R.id.tc_widget_ampm, View.GONE)
                views.setViewVisibility(R.id.tv_widget_24h_badge, View.VISIBLE)
            } else {
                views.setCharSequence(R.id.tc_widget_time, "setFormat12Hour", "hh:mm:ss")
                views.setCharSequence(R.id.tc_widget_time, "setFormat24Hour", "hh:mm:ss")
                views.setViewVisibility(R.id.tc_widget_ampm, View.VISIBLE)
                views.setViewVisibility(R.id.tv_widget_24h_badge, View.GONE)
            }

            // My Home Smog Condition
            val aqiSeverity = PunjabSmogCalibrator.aqiSeverity(data.aqi)
            views.setTextViewText(R.id.tv_widget_aqi, data.aqi.toString())
            views.setTextViewText(R.id.tv_widget_pm25, "${data.pm25} µg")
            views.setTextViewText(
                R.id.tv_widget_vis,
                String.format(Locale.US, "%.1f km", data.visibilityKm)
            )
            views.setTextViewText(R.id.tv_widget_aqi_badge, aqiSeverity.label)
            views.setTextColor(R.id.tv_widget_aqi_badge, aqiSeverity.textColorArgb)

            // Daily Auto-Updated Fuel Rates (strictly hidden with View.GONE if missing or >48h stale)
            if (data.isFuelRateValid()) {
                views.setViewVisibility(R.id.fuel_widget_card, View.VISIBLE)
                views.setTextViewText(R.id.tv_widget_fuel_date, data.fuelDate)
                views.setTextViewText(R.id.tv_widget_petrol, data.formatPetrolLabel())
                if (data.dieselPrice > 0.0) {
                    views.setViewVisibility(R.id.fuel_diesel_container, View.VISIBLE)
                    views.setTextViewText(R.id.tv_widget_diesel, data.formatDieselLabel())
                } else {
                    views.setViewVisibility(R.id.fuel_diesel_container, View.GONE)
                }
            } else {
                views.setViewVisibility(R.id.fuel_widget_card, View.GONE)
            }

            // Sync status label
            val statusLabel = when {
                data.isSyncing -> "Syncing..."
                data.lastUpdatedMillis > 0L -> {
                    val pattern = if (data.is24Hour) "HH:mm" else "hh:mm a"
                    val fmt = SimpleDateFormat(pattern, Locale.getDefault())
                    "Live · ${fmt.format(Date(data.lastUpdatedMillis))}"
                }
                else -> "Cached"
            }
            views.setTextViewText(R.id.tv_widget_sync_status, statusLabel)

            // Tap widget root -> launch MainActivity
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val launchPendingIntent = PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, launchPendingIntent)

            // Tap refresh button -> sync My Home weather & AQI
            val refreshIntent = Intent(context, WeatherFuelWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_REFRESH
            }
            val refreshPendingIntent = PendingIntent.getBroadcast(
                context,
                1,
                refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btn_widget_refresh, refreshPendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
