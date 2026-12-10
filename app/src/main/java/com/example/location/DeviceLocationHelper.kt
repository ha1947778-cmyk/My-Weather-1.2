package com.example.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class DetectedLocation(
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val source: String,
    val countryCode: String = "PK"
)

object DeviceLocationHelper {

    private val locationCallbackExecutor = Executors.newSingleThreadExecutor()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /**
     * 3-tier non-blocking location detection running strictly on Dispatchers.IO:
     * 1) Google Play Services FusedLocationProviderClient (Wi-Fi/Cell/GPS)
     * 2) Native Android LocationManager (Network/GPS/Fused/LastKnown) on background thread
     * 3) HTTPS IP geolocation fallback (if device GPS toggle is off or indoors with no fix)
     */
    @SuppressLint("MissingPermission")
    suspend fun detectCurrentLocation(context: Context): DetectedLocation? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (hasLocationPermission(appContext)) {
            val fused = withTimeoutOrNull(7500L) { getFusedLocation(appContext) }
            if (fused != null) {
                val (label, iso) = resolveCityAndCountry(appContext, fused.latitude, fused.longitude)
                return@withContext DetectedLocation(label, fused.latitude, fused.longitude, "GPS", iso)
            }

            val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager != null) {
                val fresh = withTimeoutOrNull(6500L) { requestManagerLocation(manager) }
                val chosen = fresh ?: bestLastKnownLocation(manager)
                if (chosen != null) {
                    val (label, iso) = resolveCityAndCountry(appContext, chosen.latitude, chosen.longitude)
                    return@withContext DetectedLocation(label, chosen.latitude, chosen.longitude, "GPS", iso)
                }
            }
        }

        fetchIpFallbackLocation()
    }

    @SuppressLint("MissingPermission")
    private suspend fun getFusedLocation(context: Context): Location? {
        return try {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val current = suspendCancellableCoroutine<Location?> { cont ->
                val cts = CancellationTokenSource()
                cont.invokeOnCancellation { cts.cancel() }
                client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
                    .addOnSuccessListener(locationCallbackExecutor) { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                    .addOnFailureListener(locationCallbackExecutor) {
                        if (cont.isActive) cont.resume(null)
                    }
                    .addOnCanceledListener(locationCallbackExecutor) {
                        if (cont.isActive) cont.resume(null)
                    }
            }
            if (current != null) return current

            suspendCancellableCoroutine { cont ->
                client.lastLocation
                    .addOnSuccessListener(locationCallbackExecutor) { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                    .addOnFailureListener(locationCallbackExecutor) {
                        if (cont.isActive) cont.resume(null)
                    }
                    .addOnCanceledListener(locationCallbackExecutor) {
                        if (cont.isActive) cont.resume(null)
                    }
            }
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnownLocation(manager: LocationManager): Location? {
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        for (provider in providers) {
            try {
                val loc = manager.getLastKnownLocation(provider) ?: continue
                if (best == null || loc.time > best.time) {
                    best = loc
                }
            } catch (_: Exception) {
            }
        }
        return best
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestManagerLocation(
        manager: LocationManager
    ): Location? {
        val provider = when {
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                manager.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> return null
        }

        return suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    manager.getCurrentLocation(
                        provider,
                        signal,
                        locationCallbackExecutor
                    ) { location ->
                        if (cont.isActive) cont.resume(location)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            } else {
                val handlerThread = HandlerThread("LocWorkerThread").apply { start() }
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        try { manager.removeUpdates(this) } catch (_: Exception) {}
                        handlerThread.quitSafely()
                        if (cont.isActive) cont.resume(location)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                }
                cont.invokeOnCancellation {
                    try { manager.removeUpdates(listener) } catch (_: Exception) {}
                    handlerThread.quitSafely()
                }
                try {
                    @Suppress("DEPRECATION")
                    manager.requestSingleUpdate(provider, listener, handlerThread.looper)
                } catch (_: Exception) {
                    handlerThread.quitSafely()
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private suspend fun fetchIpFallbackLocation(): DetectedLocation? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("https://ipwho.is/").get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val json = JSONObject(body)
                if (!json.optBoolean("success", false)) return@use null
                val lat = json.optDouble("latitude", Double.NaN)
                val lon = json.optDouble("longitude", Double.NaN)
                if (lat.isNaN() || lon.isNaN()) return@use null
                val city = json.optString("city", "").ifBlank { json.optString("region", "") }
                val iso = json.optString("country_code", "PK").ifBlank { "PK" }
                val label = if (city.isNotBlank()) "My Home ($city)" else "My Home"
                DetectedLocation(label, lat, lon, "Network", iso)
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveCityAndCountry(
        context: Context,
        lat: Double,
        lon: Double
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        if (Geocoder.isPresent()) {
            try {
                val geocoder = Geocoder(context, Locale.getDefault())
                val address: Address? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    withTimeoutOrNull(3000L) {
                        suspendCancellableCoroutine { cont ->
                            geocoder.getFromLocation(lat, lon, 1) { list ->
                                if (cont.isActive) cont.resume(list.firstOrNull())
                            }
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
                }
                val city = address?.locality
                    ?: address?.subAdminArea
                    ?: address?.adminArea
                val iso = address?.countryCode?.takeIf { it.isNotBlank() } ?: "PK"
                if (!city.isNullOrBlank()) {
                    return@withContext ("My Home ($city)" to iso)
                }
            } catch (_: Exception) {
            }
        }

        try {
            val url = String.format(
                Locale.US,
                "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=%.5f&longitude=%.5f&localityLanguage=en",
                lat,
                lon
            )
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) {
                        val json = JSONObject(body)
                        val place = json.optString("city", "")
                            .ifBlank { json.optString("locality", "") }
                            .ifBlank { json.optString("principalSubdivision", "") }
                        val iso = json.optString("countryCode", "PK").ifBlank { "PK" }
                        if (place.isNotBlank()) {
                            return@withContext ("My Home ($place)" to iso)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        "My Home" to "PK"
    }
}
