package com.example

import android.app.Activity
import android.content.Context
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.example.data.FuelPriceQuote
import com.example.data.PetrolPriceRepository
import com.example.data.WidgetPreferences
import com.example.javaimpl.SafeClickListener as JavaSafeClickListener
import com.example.javaimpl.WindowInsetsUtil as JavaWindowInsetsUtil
import com.example.util.SafeClickListener
import com.example.util.WindowInsetsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WeatherFixesAndFuelTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("petrol_price_cache_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun kotlinAndJavaSafeClickListenerDebounceDoubleTapsWithin450ms() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(1_000))
        val clicksKt = AtomicInteger(0)
        val view = View(context)
        val listenerKt = SafeClickListener(debounceIntervalMs = 450L) {
            clicksKt.incrementAndGet()
        }

        listenerKt.onClick(view)
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        listenerKt.onClick(view) // debounced (< 450ms)
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        listenerKt.onClick(view) // allowed (>= 450ms)
        assertEquals(2, clicksKt.get())

        val clicksJava = AtomicInteger(0)
        val listenerJava = JavaSafeClickListener(450L, null, null) {
            clicksJava.incrementAndGet()
        }
        listenerJava.onClick(view)
        ShadowSystemClock.advanceBy(Duration.ofMillis(150))
        listenerJava.onClick(view) // debounced
        ShadowSystemClock.advanceBy(Duration.ofMillis(350))
        listenerJava.onClick(view) // allowed
        assertEquals(2, clicksJava.get())
    }

    @Test
    fun lifecycleAndWindowInsetsUtilGuardFinishingActivitiesAndAttachInsets() {
        val controller = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val activity = controller.get()

        assertTrue(SafeClickListener.isContextAlive(activity, null))
        assertTrue(JavaSafeClickListener.isUiAlive(activity, null))

        val headerView = View(activity)
        WindowInsetsUtil.applyStatusBarTopPadding(headerView)
        JavaWindowInsetsUtil.applyStatusBarTopPadding(headerView)

        controller.pause().stop().destroy()
        assertFalse(SafeClickListener.isContextAlive(activity, null))
        assertFalse(JavaSafeClickListener.isUiAlive(activity, null))
    }

    @Test
    fun petrolRepositoryParsesPakistanRateCaches24hAndExpiresAfter48h() = runBlocking {
        var fakeClock = 1_700_000_000_000L
        val hitCount = AtomicInteger(0)

        val mockClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .addInterceptor(Interceptor { chain ->
                hitCount.incrementAndGet()
                val json = """
                    [
                      {"product":"Petrol (Motor Spirit)","pricePkr":252.63,"effectiveDate":"01 Dec 2026"},
                      {"product":"Diesel (HSD)","pricePkr":258.34,"effectiveDate":"01 Dec 2026"}
                    ]
                """.trimIndent()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val repo = PetrolPriceRepository(
            context = context,
            httpClient = mockClient,
            clockMillis = { fakeClock }
        )

        val first = repo.getFuelPriceForLocation("PK", "Lahore")
        assertNotNull(first)
        assertEquals("PKR", first!!.currencyCode)
        assertEquals("Rs.", first.currencySymbol)
        assertEquals(252.63, first.petrolPricePerLiter, 0.01)
        assertEquals("Petrol: Rs. 252.63/L", first.formatPetrolPill())
        assertEquals(1, hitCount.get())

        // 12 hours later -> served from 24h cache without hitting network
        fakeClock += 12L * 60L * 60L * 1000L
        val cached = repo.getFuelPriceForLocation("PK", "Lahore")
        assertNotNull(cached)
        assertEquals(1, hitCount.get())

        // 50 hours later + failing network -> strictly hidden (null), NEVER stale data
        fakeClock += 38L * 60L * 60L * 1000L
        val failingRepo = PetrolPriceRepository(
            context = context,
            httpClient = OkHttpClient.Builder()
                .addInterceptor { throw IOException("Simulated timeout") }
                .build(),
            clockMillis = { fakeClock }
        )
        val expired = failingRepo.getFuelPriceForLocation("PK", "Lahore")
        assertNull(expired)
    }

    @Test
    fun petrolQuoteFormatsInternationalCurrenciesAndWidgetPreferencesAutoHideWhenExpired() {
        val now = System.currentTimeMillis()
        val uae = FuelPriceQuote("AE", "Dubai", "AED", "AED", 2.61, null, "10 Dec 2026", "test", now)
        val uk = FuelPriceQuote("GB", "London", "GBP", "£", 1.38, null, "10 Dec 2026", "test", now)
        val us = FuelPriceQuote("US", "New York", "USD", "$", 0.89, null, "10 Dec 2026", "test", now)

        assertEquals("Petrol: AED 2.61/L", uae.formatPetrolPill())
        assertEquals("Petrol: £1.38/L", uk.formatPetrolPill())
        assertEquals("Petrol: $0.89/L", us.formatPetrolPill())

        WidgetPreferences.saveFuelQuote(context, uae)
        val validSnapshot = WidgetPreferences.load(context)
        assertTrue(validSnapshot.isFuelRateValid(now))
        assertEquals("AED 2.61/L", validSnapshot.formatPetrolLabel())

        val tooOldTime = now + (49L * 60L * 60L * 1000L)
        assertFalse(validSnapshot.isFuelRateValid(tooOldTime))
    }

    @Test
    fun webAssetRemovesInternalPromptAndIntervalDebugText() {
        val html = context.assets.open("android_widget.html").bufferedReader().use { it.readText() }
        assertFalse("Internal 15m Check label must be hidden from UI", html.contains("15m Check"))
        assertFalse("Internal interval debug copy must be removed", html.contains("checks weather every 15 minutes"))
        assertTrue(
            "Clean Settings sync description must be present",
            html.contains("Your Home Screen Widget stays synced with your pinned location.")
        )
    }
}
