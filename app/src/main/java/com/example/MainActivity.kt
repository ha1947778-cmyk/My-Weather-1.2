package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LockClock
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.data.PetrolPriceRepository
import com.example.data.WidgetPreferences
import com.example.location.DeviceLocationHelper
import com.example.ui.theme.MyApplicationTheme
import com.example.updater.UpdateManifest
import com.example.updater.UpdaterDialog
import com.example.util.WindowInsetsUtil
import com.example.util.rememberSafeClick
import com.example.widget.WeatherFuelWidgetProvider
import com.example.worker.DailyFuelSyncWorker
import com.example.worker.FuelMidnightSyncWorker
import com.example.worker.WeatherSyncWorker
import java.lang.ref.WeakReference
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        // Schedule 15-min weather auto-check & 24h daily fuel check silently in the background
        WeatherSyncWorker.schedulePeriodicSync(applicationContext)
        DailyFuelSyncWorker.scheduleDailySync(applicationContext)
        FuelMidnightSyncWorker.scheduleNextMidnightPkt(applicationContext)

        setContent {
            MyApplicationTheme {
                WidgetHostScreen(
                    hostActivity = this,
                    onPinWidgetClick = { requestPinHomeWidget(this) },
                    onOpenLockScreenClick = {
                        if (!isFinishing && !isDestroyed) {
                            startActivity(Intent(this, LockScreenActivity::class.java))
                        }
                    },
                    onSyncWidgetClick = {
                        WeatherSyncWorker.enqueueImmediateSync(applicationContext)
                        DailyFuelSyncWorker.enqueueImmediateSync(applicationContext)
                        Toast.makeText(
                            this,
                            "Checking live weather & AQI...",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }
        }
    }

    private fun requestPinHomeWidget(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val appWidgetManager = AppWidgetManager.getInstance(context)
                val provider = ComponentName(context, WeatherFuelWidgetProvider::class.java)
                if (appWidgetManager != null && appWidgetManager.isRequestPinAppWidgetSupported) {
                    appWidgetManager.requestPinAppWidget(provider, null, null)
                    Toast.makeText(
                        context,
                        getString(R.string.widget_pinned_toast),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        getString(R.string.widget_pin_unsupported),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                Toast.makeText(
                    context,
                    getString(R.string.widget_pin_unsupported),
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (_: Exception) {
        }
    }
}

class AndroidWidgetBridge(
    private val context: Context,
    hostActivity: ComponentActivity?,
    private val webViewProvider: () -> WebView?,
    private val onRequestDetectGps: () -> Unit,
    private val onOpenAppUpdater: () -> Unit,
    private val onModalStateChanged: (Boolean) -> Unit
) {
    private val activityRef = WeakReference(hostActivity)
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridgeExecutor: ExecutorService = Executors.newCachedThreadPool()
    private val fuelRepo = PetrolPriceRepository(context.applicationContext)

    /**
     * Called from WebView ONLY when "My Home" weather is updated so world city searches
     * never overwrite the fixed "My Home" Home Screen Widget.
     */
    @JavascriptInterface
    fun syncHomeWeather(jsonPayload: String) {
        bridgeExecutor.execute {
            try {
                val obj = JSONObject(jsonPayload)
                val current = WidgetPreferences.load(context)
                val updated = current.copy(
                    cityName = obj.optString("cityName", current.cityName),
                    latitude = obj.optDouble("lat", current.latitude),
                    longitude = obj.optDouble("lon", current.longitude),
                    homeLocationInitialized = true,
                    tempC = obj.optInt("temp", current.tempC),
                    highC = obj.optInt("hi", current.highC),
                    lowC = obj.optInt("lo", current.lowC),
                    humidity = obj.optInt("humidity", current.humidity),
                    windKmh = obj.optInt("wind", current.windKmh),
                    condition = obj.optString("cond", current.condition),
                    weatherTheme = obj.optString("theme", current.weatherTheme),
                    isNight = obj.optBoolean("isNight", current.isNight),
                    isCalibrated = obj.optBoolean("calibrated", current.isCalibrated),
                    aqi = obj.optInt("aqi", current.aqi),
                    pm25 = obj.optInt("pm25", current.pm25),
                    visibilityKm = obj.optString("visKm", current.visibilityKm.toString())
                        .toDoubleOrNull() ?: current.visibilityKm,
                    fuelCountryCode = obj.optString("countryCode", current.fuelCountryCode)
                        .ifBlank { current.fuelCountryCode },
                    lastUpdatedMillis = System.currentTimeMillis(),
                    isSyncing = false
                )
                WidgetPreferences.saveHomeSnapshot(context, updated)
                WeatherFuelWidgetProvider.updateAllWidgets(context)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Syncs verified daily Fuel Rates & 12h/24h Clock format from the app to WidgetPreferences.
     */
    @JavascriptInterface
    fun syncFuelAndClock(jsonPayload: String) {
        bridgeExecutor.execute {
            try {
                val obj = JSONObject(jsonPayload)
                val current = WidgetPreferences.load(context)
                val is24h = obj.optBoolean("is24h", current.is24Hour)
                WidgetPreferences.saveClockFormat(context, is24h)

                val petrol = obj.optDouble("petrol", 0.0)
                val fetchedAt = obj.optLong("fetchedAtMillis", 0L)
                if (petrol > 0.0 && fetchedAt > 0L) {
                    val diesel = obj.optDouble("diesel", 0.0)
                    val fuelDate = obj.optString("fuelDate", current.fuelDate)
                    val currencyCode = obj.optString("currencyCode", current.fuelCurrencyCode)
                    val currencySymbol = obj.optString("currencySymbol", current.fuelCurrencySymbol)
                    val countryCode = obj.optString("countryCode", current.fuelCountryCode)
                    WidgetPreferences.saveFuelSettings(
                        context = context,
                        petrolPrice = petrol,
                        dieselPrice = diesel,
                        fuelDate = fuelDate,
                        pktCheckDate = fuelDate,
                        currencyCode = currencyCode,
                        currencySymbol = currencySymbol,
                        countryCode = countryCode,
                        fetchedAtMillis = fetchedAt
                    )
                }
                WeatherFuelWidgetProvider.updateAllWidgets(context)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Asynchronously fetches daily petrol rate for any Weather or World Clock city on Dispatchers.IO.
     * Delivers JSON (or null when unavailable / timed out / >48h stale) cleanly to WebView.
     */
    @JavascriptInterface
    fun requestFuelPriceForLocation(requestId: String, countryCode: String?, cityName: String?) {
        bridgeScope.launch {
            val quote = try {
                fuelRepo.getFuelPriceForLocation(countryCode, cityName)
            } catch (_: Exception) {
                null
            }
            val payloadJson = if (quote != null && !quote.isExpired()) {
                if (requestId == "home_sync") {
                    WidgetPreferences.saveFuelQuote(context, quote)
                    WeatherFuelWidgetProvider.updateAllWidgets(context)
                }
                quote.toJson().toString()
            } else {
                "null"
            }

            val activity = activityRef.get()
            if (activity != null && (activity.isFinishing || activity.isDestroyed)) {
                return@launch
            }
            val wv = webViewProvider() ?: return@launch
            val safeReqId = JSONObject.quote(requestId)
            wv.post {
                try {
                    wv.evaluateJavascript(
                        "if(window.onAndroidFuelPriceLoaded){window.onAndroidFuelPriceLoaded($safeReqId,$payloadJson);}",
                        null
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    @JavascriptInterface
    fun getHomeSeedJson(): String {
        val s = WidgetPreferences.load(context)
        val fuelValid = s.isFuelRateValid()
        return JSONObject().apply {
            put("cityName", s.cityName)
            put("lat", s.latitude)
            put("lon", s.longitude)
            put("initialized", s.homeLocationInitialized)
            put("temp", s.tempC)
            put("hi", s.highC)
            put("lo", s.lowC)
            put("humidity", s.humidity)
            put("wind", s.windKmh)
            put("cond", s.condition)
            put("aqi", s.aqi)
            put("pm25", s.pm25)
            put("visKm", s.visibilityKm)
            put("fuelValid", fuelValid)
            put("petrol", if (fuelValid) s.petrolPrice else 0.0)
            put("diesel", if (fuelValid) s.dieselPrice else 0.0)
            put("fuelDate", if (fuelValid) s.fuelDate else "")
            put("currencyCode", s.fuelCurrencyCode)
            put("currencySymbol", s.fuelCurrencySymbol)
            put("countryCode", s.fuelCountryCode)
            put("fetchedAtMillis", if (fuelValid) s.fuelFetchedAtMillis else 0L)
            put("pktCheckDate", if (fuelValid) s.lastFuelPktCheckDate else "")
            put("is24h", s.is24Hour)
        }.toString()
    }

    @JavascriptInterface
    fun getAppVersionInfo(): String {
        return JSONObject().apply {
            put("versionName", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE)
            put("packageId", BuildConfig.APPLICATION_ID)
        }.toString()
    }

    @JavascriptInterface
    fun requestDetectHomeGps() {
        onRequestDetectGps()
    }

    @JavascriptInterface
    fun openAppUpdater() {
        onOpenAppUpdater()
    }

    @JavascriptInterface
    fun setModalOpen(open: Boolean) {
        onModalStateChanged(open)
    }
}

@Composable
fun WidgetHostScreen(
    hostActivity: ComponentActivity? = null,
    onPinWidgetClick: () -> Unit,
    onOpenLockScreenClick: () -> Unit,
    onSyncWidgetClick: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val webViewHolder = remember { AtomicReference<WebView?>(null) }
    var showUpdaterDialog by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<UpdateManifest?>(null) }
    var hasOpenWebModal by remember { mutableStateOf(false) }
    var isBusyLoading by remember { mutableStateOf(false) }

    val isActivityAlive: () -> Boolean = {
        hostActivity == null || (!hostActivity.isFinishing && !hostActivity.isDestroyed)
    }

    val runGpsDetection: (Boolean) -> Unit = { userInitiated ->
        if (!isBusyLoading) {
            isBusyLoading = true
            scope.launch {
                try {
                    val detected = withContext(Dispatchers.IO) {
                        DeviceLocationHelper.detectCurrentLocation(context)
                    }
                    if (!isActivityAlive()) return@launch
                    if (detected != null) {
                        withContext(Dispatchers.IO) {
                            WidgetPreferences.saveHomeCoordinates(
                                context = context,
                                cityName = detected.label,
                                lat = detected.latitude,
                                lon = detected.longitude,
                                countryCode = detected.countryCode
                            )
                            WeatherSyncWorker.enqueueImmediateSync(context)
                            DailyFuelSyncWorker.enqueueImmediateSync(context)
                            WeatherFuelWidgetProvider.updateAllWidgets(context)
                        }
                        val safeName = JSONObject.quote(detected.label)
                        val safeCountry = JSONObject.quote(detected.countryCode)
                        webViewHolder.get()?.let { wv ->
                            wv.post {
                                wv.evaluateJavascript(
                                    "if(window.onAndroidHomeLocationDetected){window.onAndroidHomeLocationDetected($safeName,${detected.latitude},${detected.longitude},$safeCountry);}",
                                    null
                                )
                            }
                        }
                        if (userInitiated && isActivityAlive()) {
                            Toast.makeText(
                                context,
                                "${detected.label} (${detected.source})",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else if (userInitiated && isActivityAlive()) {
                        Toast.makeText(
                            context,
                            "Turn on Location or Internet to detect GPS",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } catch (_: Exception) {
                } finally {
                    isBusyLoading = false
                }
            }
        }
    }

    var pendingUserInitiatedGps by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val wasUserInitiated = pendingUserInitiatedGps
        pendingUserInitiatedGps = false
        runGpsDetection(wasUserInitiated)
    }

    val triggerGpsOrAskPermission: (Boolean) -> Unit = { userInitiated ->
        if (DeviceLocationHelper.hasLocationPermission(context)) {
            runGpsDetection(userInitiated)
        } else {
            pendingUserInitiatedGps = userInitiated
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            )
        }
    }

    var webViewEpoch by remember { mutableIntStateOf(0) }
    var crashRecoveryCount by remember { mutableIntStateOf(0) }

    val webView = remember(webViewEpoch) {
        createConfiguredWebView(
            context = context,
            hostActivity = hostActivity,
            webViewProvider = { webViewHolder.get() },
            onRequestDetectGps = {
                ContextCompat.getMainExecutor(context).execute {
                    if (isActivityAlive()) triggerGpsOrAskPermission(true)
                }
            },
            onOpenAppUpdater = {
                ContextCompat.getMainExecutor(context).execute {
                    if (isActivityAlive()) showUpdaterDialog = true
                }
            },
            onModalStateChanged = { isOpen ->
                ContextCompat.getMainExecutor(context).execute {
                    if (isActivityAlive()) hasOpenWebModal = isOpen
                }
            },
            onRendererGone = { crashedView ->
                ContextCompat.getMainExecutor(context).execute {
                    hasOpenWebModal = false
                    (crashedView.parent as? ViewGroup)?.removeView(crashedView)
                    webViewHolder.compareAndSet(crashedView, null)
                    try {
                        crashedView.destroy()
                    } catch (_: Exception) {
                    }
                    if (crashRecoveryCount < 3) {
                        crashRecoveryCount += 1
                        webViewEpoch += 1
                    }
                }
            }
        ).also { webViewHolder.set(it) }
    }

    BackHandler(enabled = hasOpenWebModal) {
        webView.evaluateJavascript(
            "if(window.closeTopModal){window.closeTopModal();}",
            null
        )
    }

    LaunchedEffect(Unit) {
        val prefs = withContext(Dispatchers.IO) { WidgetPreferences.load(context) }
        if (!prefs.homeLocationInitialized) {
            triggerGpsOrAskPermission(false)
        } else if (DeviceLocationHelper.hasLocationPermission(context) && prefs.lastUpdatedMillis == 0L) {
            runGpsDetection(false)
        }
    }

    DisposableEffect(webViewEpoch) {
        onDispose {
            webViewHolder.compareAndSet(webView, null)
            try {
                webView.destroy()
            } catch (_: Exception) {
            }
        }
    }

    if (showUpdaterDialog) {
        UpdaterDialog(
            initialAvailableUpdate = availableUpdate,
            onDismiss = { showUpdaterDialog = false },
            onUpdateAvailableDiscovered = { discovered -> availableUpdate = discovered }
        )
    }

    val safeGpsClick = rememberSafeClick { triggerGpsOrAskPermission(true) }
    val safeSyncClick = rememberSafeClick {
        webView.evaluateJavascript(
            "var b=document.getElementById('refreshBtn');if(b){b.click();}",
            null
        )
        onSyncWidgetClick()
    }
    val safePinWidgetClick = rememberSafeClick(onClick = onPinWidgetClick)
    val safeLockScreenClick = rememberSafeClick(onClick = onOpenLockScreenClick)

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!hasOpenWebModal) {
                Surface(
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.96f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .displayCutoutPadding()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.app_name),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(R.string.app_subtitle),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = safeGpsClick,
                                    enabled = !isBusyLoading,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("detect_gps_button")
                                ) {
                                    if (isBusyLoading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.MyLocation,
                                            contentDescription = stringResource(R.string.detect_location_cd),
                                            tint = MaterialTheme.colorScheme.secondary
                                        )
                                    }
                                }

                                IconButton(
                                    onClick = safeSyncClick,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("sync_now_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.sync_now_cd),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        if (isBusyLoading) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.dp)
                                    .testTag("gps_loading_bar"),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        },
        bottomBar = {
            if (!hasOpenWebModal) {
                Surface(
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.96f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .displayCutoutPadding()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier
                                .widthIn(max = 480.dp)
                                .fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier.weight(1f)
                            ) {
                                Button(
                                    onClick = safePinWidgetClick,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("pin_widget_button"),
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                        contentColor = MaterialTheme.colorScheme.onBackground
                                    )
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Widgets,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.pin_widget_button),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                modifier = Modifier.weight(1f)
                            ) {
                                Button(
                                    onClick = safeLockScreenClick,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("lockscreen_view_button"),
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f),
                                        contentColor = MaterialTheme.colorScheme.onBackground
                                    )
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.LockClock,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.lockscreen_button),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.made_by_hamza),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        val contentModifier = if (hasOpenWebModal) {
            Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .displayCutoutPadding()
        } else {
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .displayCutoutPadding()
        }

        Box(
            modifier = contentModifier
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.background,
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.3f),
                            MaterialTheme.colorScheme.background
                        )
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            key(webViewEpoch) {
                AndroidView(
                    factory = { hostContext ->
                        FrameLayout(hostContext).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            (webView.parent as? ViewGroup)?.removeView(webView)
                            addView(webView)
                        }
                    },
                    update = { container ->
                        // Native ViewCompat WindowInsets safeguard: apply status-bar top inset only
                        // when full-screen WebView modal hides the Compose topBar (zero double-padding).
                        if (hasOpenWebModal) {
                            WindowInsetsUtil.applyStatusBarTopPadding(container, consumeTopInset = true)
                        } else {
                            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(container, null)
                            container.setPadding(0, 0, 0, 0)
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("widget_webview")
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createConfiguredWebView(
    context: Context,
    hostActivity: ComponentActivity?,
    webViewProvider: () -> WebView?,
    onRequestDetectGps: () -> Unit,
    onOpenAppUpdater: () -> Unit,
    onModalStateChanged: (Boolean) -> Unit,
    onRendererGone: (WebView) -> Unit
): WebView {
    return WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(android.graphics.Color.parseColor("#070b14"))
        setLayerType(View.LAYER_TYPE_NONE, null)
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = WebView.OVER_SCROLL_NEVER
        webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                if (view != null) {
                    onRendererGone(view)
                }
                return true
            }
        }
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = false
            loadWithOverviewMode = false
            textZoom = 100
        }
        addJavascriptInterface(
            AndroidWidgetBridge(
                context = context.applicationContext,
                hostActivity = hostActivity,
                webViewProvider = webViewProvider,
                onRequestDetectGps = onRequestDetectGps,
                onOpenAppUpdater = onOpenAppUpdater,
                onModalStateChanged = onModalStateChanged
            ),
            "AndroidBridge"
        )
        loadUrl("file:///android_asset/android_widget.html")
    }
}
