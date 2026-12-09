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
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.Locale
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
    val source: String
)

object DeviceLocationHelper {

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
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
     * 3-tier resilient location detection:
     * 1) Google Play Services FusedLocationProviderClient (Wi-Fi/Cell/GPS)
     * 2) Native Android LocationManager (Network/GPS/Fused/LastKnown)
     * 3) HTTPS IP geolocation fallback (if device GPS toggle is off or indoors with no fix)
     */
    @SuppressLint("MissingPermission")
    suspend fun detectCurrentLocation(context: Context): DetectedLocation? {
        if (hasLocationPermission(context)) {
            val fused = withTimeoutOrNull(7000L) { getFusedLocation(context) }
            if (fused != null) {
                val label = resolveCityLabel(context, fused.latitude, fused.longitude)
                return DetectedLocation(label, fused.latitude, fused.longitude, "GPS")
            }

            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (manager != null) {
                val fresh = withTimeoutOrNull(6500L) { requestManagerLocation(context, manager) }
                val chosen = fresh ?: bestLastKnownLocation(manager)
                if (chosen != null) {
                    val label = resolveCityLabel(context, chosen.latitude, chosen.longitude)
                    return DetectedLocation(label, chosen.latitude, chosen.longitude, "GPS")
                }
            }
        }

        // Tier 3: Network IP geolocation fallback so location never fails silently or shows an error
        return fetchIpFallbackLocation()
    }

    @SuppressLint("MissingPermission")
    private suspend fun getFusedLocation(context: Context): Location? {
        return try {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val current = suspendCancellableCoroutine<Location?> { cont ->
                val cts = CancellationTokenSource()
                cont.invokeOnCancellation { cts.cancel() }
                client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
                    .addOnSuccessListener { loc -> if (cont.isActive) cont.resume(loc) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    .addOnCanceledListener { if (cont.isActive) cont.resume(null) }
            }
            if (current != null) return current

            suspendCancellableCoroutine { cont ->
                client.lastLocation
                    .addOnSuccessListener { loc -> if (cont.isActive) cont.resume(loc) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    .addOnCanceledListener { if (cont.isActive) cont.resume(null) }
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
        context: Context,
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
                        ContextCompat.getMainExecutor(context)
                    ) { location ->
                        if (cont.isActive) cont.resume(location)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        try { manager.removeUpdates(this) } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(location)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                }
                cont.invokeOnCancellation {
                    try { manager.removeUpdates(listener) } catch (_: Exception) {}
                }
                try {
                    @Suppress("DEPRECATION")
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (_: Exception) {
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
                val label = if (city.isNotBlank()) "My Home ($city)" else "My Home"
                DetectedLocation(label, lat, lon, "Network")
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveCityLabel(
        context: Context,
        lat: Double,
        lon: Double
    ): String = withContext(Dispatchers.IO) {
        // 1. Android Geocoder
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
                if (!city.isNullOrBlank()) {
                    return@withContext "My Home ($city)"
                }
            } catch (_: Exception) {
            }
        }

        // 2. HTTPS reverse geocode fallback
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
                        if (place.isNotBlank()) {
                            return@withContext "My Home ($place)"
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        "My Home"
    }
}
