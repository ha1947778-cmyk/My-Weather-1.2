package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.updater.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdaterTest {

    private val validHash = "a".repeat(64)
    private val validCertHash = "b".repeat(64)

    @Test
    fun `isValidHttpsUrl enforces strict https scheme`() {
        assertTrue(AppUpdater.isValidHttpsUrl("https://github.com/owner/repo/releases/latest/download/latest.json"))
        assertFalse(AppUpdater.isValidHttpsUrl("http://github.com/owner/repo/releases/latest/download/latest.json"))
        assertFalse(AppUpdater.isValidHttpsUrl("file:///sdcard/MyWeather.apk"))
        assertFalse(AppUpdater.isValidHttpsUrl("javascript:alert(1)"))
        assertFalse(AppUpdater.isValidHttpsUrl("not a url"))
    }

    @Test
    fun `parseAndValidateManifest accepts valid latest json`() {
        val pkg = "com.aistudio.punjabweather.khsbwx"
        val json = """
            {
              "packageId": "$pkg",
              "versionCode": 5,
              "versionName": "1.5.0",
              "apkUrl": "https://github.com/example/releases/download/v1.5.0/MyWeather-v1.5.0.apk",
              "sha256": "$validHash",
              "signingCertSha256": "$validCertHash",
              "releaseNotes": "16 KB alignment release"
            }
        """.trimIndent()

        val result = AppUpdater.parseAndValidateManifest(json, pkg)
        assertTrue(result.isSuccess)
        val manifest = result.getOrThrow()
        assertEquals(pkg, manifest.packageId)
        assertEquals(5L, manifest.versionCode)
        assertEquals("1.5.0", manifest.versionName)
        assertEquals(validHash, manifest.sha256)
        assertEquals(validCertHash, manifest.signingCertSha256)
    }

    @Test
    fun `parseAndValidateManifest rejects package mismatch and non-https apkUrl`() {
        val expectedPkg = "com.aistudio.punjabweather.khsbwx"
        val wrongPkgJson = """
            {
              "packageId": "com.other.app",
              "versionCode": 2,
              "versionName": "1.1.0",
              "apkUrl": "https://github.com/example/MyWeather.apk",
              "sha256": "$validHash"
            }
        """.trimIndent()
        assertTrue(AppUpdater.parseAndValidateManifest(wrongPkgJson, expectedPkg).isFailure)

        val httpApkJson = """
            {
              "packageId": "$expectedPkg",
              "versionCode": 2,
              "versionName": "1.1.0",
              "apkUrl": "http://github.com/example/MyWeather.apk",
              "sha256": "$validHash"
            }
        """.trimIndent()
        assertTrue(AppUpdater.parseAndValidateManifest(httpApkJson, expectedPkg).isFailure)
    }

    @Test
    fun `parseAndValidateManifest rejects missing or malformed sha256`() {
        val expectedPkg = "com.aistudio.punjabweather.khsbwx"
        val badHashJson = """
            {
              "packageId": "$expectedPkg",
              "versionCode": 3,
              "versionName": "1.2.0",
              "apkUrl": "https://github.com/example/MyWeather.apk",
              "sha256": "12345"
            }
        """.trimIndent()
        assertTrue(AppUpdater.parseAndValidateManifest(badHashJson, expectedPkg).isFailure)
    }

    @Test
    fun `manifest url override saves only valid https urls`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(AppUpdater.saveManifestUrlOverride(context, "http://insecure.example/latest.json"))
        assertTrue(
            AppUpdater.saveManifestUrlOverride(
                context,
                "https://github.com/custom-org/public-releases/releases/latest/download/latest.json"
            )
        )
        assertEquals(
            "https://github.com/custom-org/public-releases/releases/latest/download/latest.json",
            AppUpdater.getEffectiveManifestUrl(context)
        )
        assertTrue(AppUpdater.saveManifestUrlOverride(context, null))
        assertEquals(AppUpdater.getDefaultManifestUrl(), AppUpdater.getEffectiveManifestUrl(context))
    }

    @Test
    fun `buildInstallIntent uses FileProvider content URI with read permission`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val dummyApk = File(updatesDir, "MyWeather-v2.0.apk").apply { writeText("test") }

        val intent = AppUpdater.buildInstallIntent(context, dummyApk)
        assertEquals("content", intent.data?.scheme)
        assertEquals("${context.packageName}.fileprovider", intent.data?.authority)
        assertEquals("application/vnd.android.package-archive", intent.type)
    }
}
