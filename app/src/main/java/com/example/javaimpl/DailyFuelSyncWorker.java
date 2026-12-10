package com.example.javaimpl;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.example.data.WidgetPreferences;
import com.example.data.WidgetSnapshot;
import com.example.widget.WeatherFuelWidgetProvider;
import java.util.concurrent.TimeUnit;

/**
 * Self-contained Java WorkManager Worker scheduling a silent 24-hour periodic fuel price sync
 * using ExecutorService / CompletableFuture without blocking the Android main thread.
 */
public final class DailyFuelSyncWorker extends Worker {

    private static final String UNIQUE_WORK_NAME = "java_daily_petrol_price_24h_sync";

    public DailyFuelSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        try {
            Context appContext = getApplicationContext();
            WidgetSnapshot snapshot = WidgetPreferences.INSTANCE.load(appContext);
            PetrolPriceRepository repo = new PetrolPriceRepository(appContext);

            PetrolPriceRepository.FuelPriceResult quote = repo
                    .getFuelPriceForLocationAsync(snapshot.getFuelCountryCode(), snapshot.getCityName(), true)
                    .get(16, TimeUnit.SECONDS);

            if (quote != null && !quote.isExpired(System.currentTimeMillis())) {
                WidgetPreferences.INSTANCE.saveFuelSettings(
                        appContext,
                        quote.petrolPricePerLiter,
                        quote.dieselPricePerLiter != null ? quote.dieselPricePerLiter : 0.0,
                        quote.effectiveDate,
                        quote.effectiveDate,
                        quote.currencyCode,
                        quote.currencySymbol,
                        quote.countryCode,
                        quote.fetchedAtMillis
                );
                WeatherFuelWidgetProvider.Companion.updateAllWidgets(appContext);
                return Result.success();
            }
            return Result.retry();
        } catch (Throwable t) {
            return Result.retry();
        }
    }

    public static void scheduleDailySync(@NonNull Context context) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                DailyFuelSyncWorker.class,
                24,
                TimeUnit.HOURS
        )
                .setConstraints(constraints)
                .build();

        WorkManager.getInstance(context.getApplicationContext()).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
        );
    }
}
