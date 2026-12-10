package com.example

import com.example.data.PunjabSmogCalibrator
import com.example.data.WidgetSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PunjabCalibratorTest {

    @Test
    fun fogCodeClampsVisibilityToPunjabRange() {
        val result = PunjabSmogCalibrator.calibrate(
            rawVisibilityMeters = 12000.0,
            weatherCode = 45,
            pm25 = 189.0,
            humidity = 78,
            isNight = false
        )
        assertTrue(result.isPunjabCalibrated)
        assertTrue(result.visibilityKm in 0.2..0.6)
        assertEquals("Dense Smog & Fog", result.conditionLabel)
    }

    @Test
    fun highPm25AndNightClampsVisibility() {
        val result = PunjabSmogCalibrator.calibrate(
            rawVisibilityMeters = 10000.0,
            weatherCode = 2,
            pm25 = 150.0,
            humidity = 55,
            isNight = true
        )
        assertTrue(result.isPunjabCalibrated)
        assertTrue(result.visibilityKm in 0.2..0.6)
    }

    @Test
    fun clearLowPm25PreservesStandardVisibility() {
        val result = PunjabSmogCalibrator.calibrate(
            rawVisibilityMeters = 8500.0,
            weatherCode = 0,
            pm25 = 35.0,
            humidity = 50,
            isNight = false
        )
        assertFalse(result.isPunjabCalibrated)
        assertEquals(8.5, result.visibilityKm, 0.01)
        assertEquals("Sunny", result.conditionLabel)
    }

    @Test
    fun aqiSeverityCoversAllTiers() {
        assertEquals("Good", PunjabSmogCalibrator.aqiSeverity(40).label)
        assertEquals("Moderate", PunjabSmogCalibrator.aqiSeverity(85).label)
        assertEquals("Sensitive", PunjabSmogCalibrator.aqiSeverity(130).label)
        assertEquals("Unhealthy", PunjabSmogCalibrator.aqiSeverity(175).label)
        assertEquals("Very Unhealthy", PunjabSmogCalibrator.aqiSeverity(264).label)
        assertEquals("Hazardous", PunjabSmogCalibrator.aqiSeverity(340).label)
    }

    @Test
    fun offlineFallbackDefaultsMatchMyHomeKhushab() {
        val defaults = WidgetSnapshot()
        assertEquals(32.172080, defaults.latitude, 0.000001)
        assertEquals(72.375561, defaults.longitude, 0.000001)
        assertEquals(17, defaults.tempC)
        assertEquals(264, defaults.aqi)
        assertEquals(189, defaults.pm25)
        assertEquals(0.3, defaults.visibilityKm, 0.01)
        assertEquals(0.0, defaults.petrolPrice, 0.01)
        assertEquals(0.0, defaults.dieselPrice, 0.01)
        assertFalse(defaults.isFuelRateValid())
    }
}
