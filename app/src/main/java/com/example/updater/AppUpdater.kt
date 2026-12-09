package com.example.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class UpdateManifest(
    val packageId: String,
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val signingCertSha256: String?,
    val releaseNotes: String?
)

sealed class UpdateCheckOutcome {
    data class UpToDate(
        val currentVersionCode: Long,
        val currentVersionName: String,
        val manifestVersionCode: Long,
        val manifestVersionName: String
    ) : UpdateCheckOutcome()

    data class UpdateAvailable(
        val currentVersionCode: Long,
        val currentVersionName: String,
        val manifest: UpdateManifest
    ) : UpdateCheckOutcome()

    data class Error(val message: String) : UpdateCheckOutcome()
}

sealed class UpdateDownloadOutcome {
    data class VerifiedReadyToInstall(val apkFile: File, val manifest: UpdateManifest) : UpdateDownloadOutcome()
    data class Error(val message: String) : UpdateDownloadOutcome()
}

object AppUpdater {

    private const val PREFS_NAME = "my_weather_updater_prefs"
    private const val KEY_MANIFEST_URL_OVERRIDE = "manifest_url_override"
    private const val UPDATES_SUBDIR = "updates"

    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                if (!request.url.isHttps) {
                    throw IOException("Blocked insecure non-HTTPS request: ${request.url}")
                }
                val response = chain.proceed(request)
                if (!response.request.url.isHttps) {
                    response.close()
                    throw IOException("Blocked redirect to non-HTTPS URL: ${response.request.url}")
                }
                response
            }
            .build()
    }

    fun getDefaultManifestUrl(): String = BuildConfig.OMNIKIT_UPDATE_MANIFEST_URL

    fun getEffectiveManifestUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val override = prefs.getString(KEY_MANIFEST_URL_OVERRIDE, null)?.trim()
        return if (!override.isNullOrEmpty() && isValidHttpsUrl(override)) {
            override
        } else {
            getDefaultManifestUrl()
        }
    }

    fun saveManifestUrlOverride(context: Context, url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_MANIFEST_URL_OVERRIDE).apply()
            return true
        }
        if (!isValidHttpsUrl(trimmed)) {
            return false
        }
        prefs.edit().putString(KEY_MANIFEST_URL_OVERRIDE, trimmed).apply()
        return true
    }

    fun isValidHttpsUrl(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun getInstalledVersion(context: Context): Pair<Long, String> {
        return try {
            val info = getInstalledPackageInfo(context)
            val code = PackageInfoCompat.getLongVersionCode(info)
            val name = info.versionName ?: BuildConfig.VERSION_NAME
            code to name
        } catch (_: Exception) {
            BuildConfig.VERSION_CODE.toLong() to BuildConfig.VERSION_NAME
        }
    }

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun parseAndValidateManifest(
        rawJson: String,
        expectedPackageId: String
    ): Result<UpdateManifest> {
        return try {
            val obj = JSONObject(rawJson)
            val packageId = obj.optString("packageId", "").trim()
            if (packageId != expectedPackageId) {
                return Result.failure(
                    IllegalArgumentException(
                        "Package mismatch in latest.json (expected $expectedPackageId, got ${packageId.ifEmpty { "none" }})."
                    )
                )
            }

            val versionCode = obj.optLong("versionCode", -1L)
            if (versionCode <= 0L) {
                return Result.failure(
                    IllegalArgumentException("Invalid versionCode in update manifest.")
                )
            }

            val versionName = obj.optString("versionName", "").trim()
            if (versionName.isEmpty()) {
                return Result.failure(
                    IllegalArgumentException("Missing versionName in update manifest.")
                )
            }

            val apkUrl = obj.optString("apkUrl", "").trim()
            if (!isValidHttpsUrl(apkUrl)) {
                return Result.failure(
                    IllegalArgumentException("Update APK URL must use a valid https:// address.")
                )
            }

            val sha256 = obj.optString("sha256", "").trim().lowercase()
            if (!SHA256_REGEX.matches(sha256)) {
                return Result.failure(
                    IllegalArgumentException("Update manifest is missing a valid SHA-256 checksum.")
                )
            }

            val signingCertRaw = obj.optString("signingCertSha256", "").trim().lowercase()
            val signingCertSha256 = if (signingCertRaw.isNotEmpty()) {
                if (!SHA256_REGEX.matches(signingCertRaw)) {
                    return Result.failure(
                        IllegalArgumentException("Update manifest has an invalid signing certificate SHA-256 digest.")
                    )
                }
                signingCertRaw
            } else {
                null
            }

            val releaseNotes = obj.optString("releaseNotes", "").trim().takeIf { it.isNotEmpty() }

            Result.success(
                UpdateManifest(
                    packageId = packageId,
                    versionCode = versionCode,
                    versionName = versionName,
                    apkUrl = apkUrl,
                    sha256 = sha256,
                    signingCertSha256 = signingCertSha256,
                    releaseNotes = releaseNotes
                )
            )
        } catch (e: Exception) {
            Result.failure(
                IllegalArgumentException("Failed to parse update manifest: ${e.message ?: "invalid JSON"}")
            )
        }
    }

    suspend fun checkForUpdate(
        context: Context,
        manifestUrl: String = getEffectiveManifestUrl(context)
    ): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        if (!isValidHttpsUrl(manifestUrl)) {
            return@withContext UpdateCheckOutcome.Error(
                "Manifest URL must start with https:// and point to latest.json."
            )
        }

        if (!isNetworkAvailable(context)) {
            return@withContext UpdateCheckOutcome.Error(
                "No internet connection detected. Connect to Wi-Fi or mobile data and try again."
            )
        }

        val (currentCode, currentName) = getInstalledVersion(context)

        try {
            val request = Request.Builder()
                .url(manifestUrl)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            val bodyString = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateCheckOutcome.Error(
                        formatHttpError(response.code, isManifest = true)
                    )
                }
                response.body?.string().orEmpty()
            }

            if (bodyString.isBlank()) {
                return@withContext UpdateCheckOutcome.Error("Update manifest response was empty.")
            }

            val parsed = parseAndValidateManifest(bodyString, context.packageName)
            val manifest = parsed.getOrElse { err ->
                return@withContext UpdateCheckOutcome.Error(
                    err.message ?: "Invalid update manifest."
                )
            }

            if (manifest.versionCode <= currentCode) {
                return@withContext UpdateCheckOutcome.UpToDate(
                    currentVersionCode = currentCode,
                    currentVersionName = currentName,
                    manifestVersionCode = manifest.versionCode,
                    manifestVersionName = manifest.versionName
                )
            }

            if (manifest.signingCertSha256 != null) {
                val installedCerts = getInstalledCertSha256Set(context)
                if (installedCerts.isNotEmpty() && manifest.signingCertSha256 !in installedCerts) {
                    return@withContext UpdateCheckOutcome.Error(
                        "Update rejected: signing certificate in latest.json does not match the installed app signature."
                    )
                }
            }

            UpdateCheckOutcome.UpdateAvailable(
                currentVersionCode = currentCode,
                currentVersionName = currentName,
                manifest = manifest
            )
        } catch (e: Exception) {
            UpdateCheckOutcome.Error(formatNetworkException(context, e))
        }
    }

    suspend fun downloadAndVerifyApk(
        context: Context,
        manifest: UpdateManifest,
        onProgress: (Float?) -> Unit = {}
    ): UpdateDownloadOutcome = withContext(Dispatchers.IO) {
        if (!isValidHttpsUrl(manifest.apkUrl)) {
            return@withContext UpdateDownloadOutcome.Error(
                "Blocked APK download: URL is not HTTPS."
            )
        }

        if (!isNetworkAvailable(context)) {
            return@withContext UpdateDownloadOutcome.Error(
                "No internet connection detected. Unable to download the update."
            )
        }

        val (currentCode, _) = getInstalledVersion(context)
        if (manifest.versionCode <= currentCode) {
            return@withContext UpdateDownloadOutcome.Error(
                "Blocked downgrade: manifest versionCode (${manifest.versionCode}) is not newer than installed ($currentCode)."
            )
        }

        val updatesDir = File(context.cacheDir, UPDATES_SUBDIR).apply { mkdirs() }
        // Clean old update files before starting a fresh download
        updatesDir.listFiles()?.forEach { oldFile ->
            if (oldFile.isFile) oldFile.delete()
        }

        val safeVersion = manifest.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val partFile = File(updatesDir, "MyWeather-v$safeVersion.apk.part")
        val finalFile = File(updatesDir, "MyWeather-v$safeVersion.apk")

        try {
            val request = Request.Builder()
                .url(manifest.apkUrl)
                .header("Accept", "application/vnd.android.package-archive,application/octet-stream")
                .get()
                .build()

            val computedSha256 = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateDownloadOutcome.Error(
                        formatHttpError(response.code, isManifest = false)
                    )
                }
                val body = response.body ?: return@withContext UpdateDownloadOutcome.Error(
                    "Empty response while downloading APK."
                )

                val totalBytes = body.contentLength()
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            } else {
                                onProgress(null)
                            }
                        }
                        output.fd.sync()
                    }
                }

                digest.digest().joinToString("") { "%02x".format(it) }
            }

            if (!computedSha256.equals(manifest.sha256, ignoreCase = true)) {
                partFile.delete()
                return@withContext UpdateDownloadOutcome.Error(
                    "SHA-256 checksum mismatch. Downloaded APK was deleted for your safety."
                )
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }

            val certCheckError = verifyDownloadedApkSignatureAndMetadata(context, finalFile, manifest)
            if (certCheckError != null) {
                finalFile.delete()
                return@withContext UpdateDownloadOutcome.Error(certCheckError)
            }

            UpdateDownloadOutcome.VerifiedReadyToInstall(finalFile, manifest)
        } catch (e: Exception) {
            partFile.delete()
            finalFile.delete()
            UpdateDownloadOutcome.Error(formatNetworkException(context, e))
        }
    }

    internal fun verifyDownloadedApkSignatureAndMetadata(
        context: Context,
        apkFile: File,
        manifest: UpdateManifest
    ): String? {
        val archiveInfo = getArchivePackageInfo(context, apkFile)
            ?: return "Downloaded file is not a valid Android APK package."

        if (archiveInfo.packageName != context.packageName) {
            return "APK packageId (${archiveInfo.packageName}) does not match ${context.packageName}."
        }

        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        if (archiveVersionCode != manifest.versionCode) {
            return "APK versionCode ($archiveVersionCode) does not match manifest (${manifest.versionCode})."
        }

        val (installedVersionCode, _) = getInstalledVersion(context)
        if (archiveVersionCode <= installedVersionCode) {
            return "Downloaded APK version ($archiveVersionCode) is not newer than installed ($installedVersionCode)."
        }

        val archiveCerts = extractCertSha256Set(archiveInfo)
        if (archiveCerts.isEmpty()) {
            return "Downloaded APK has no valid signing certificates."
        }

        if (manifest.signingCertSha256 != null && manifest.signingCertSha256 !in archiveCerts) {
            return "Downloaded APK certificate does not match the manifest signing digest."
        }

        val installedCerts = getInstalledCertSha256Set(context)
        if (installedCerts.isNotEmpty() && archiveCerts.none { it in installedCerts }) {
            return "Signing key mismatch: this APK was signed with a different certificate than the installed app and cannot upgrade cleanly."
        }

        return null
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun buildUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun getInstalledPackageInfo(context: Context): PackageInfo {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }
    }

    private fun getArchivePackageInfo(context: Context, apkFile: File): PackageInfo? {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
        }
    }

    private fun getInstalledCertSha256Set(context: Context): Set<String> {
        return try {
            extractCertSha256Set(getInstalledPackageInfo(context))
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun extractCertSha256Set(info: PackageInfo): Set<String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashes = mutableSetOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            val signatures = when {
                signingInfo == null -> null
                signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners
                else -> signingInfo.signingCertificateHistory
            }
            signatures?.forEach { sig ->
                hashes.add(digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) })
            }
        }
        if (hashes.isEmpty()) {
            @Suppress("DEPRECATION")
            info.signatures?.forEach { sig ->
                hashes.add(digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) })
            }
        }
        return hashes
    }

    private fun formatHttpError(code: Int, isManifest: Boolean): String {
        val target = if (isManifest) "latest.json manifest" else "release APK"
        return when (code) {
            401, 403 -> "Access denied (HTTP $code) fetching $target. If the source repo is private, point OMNIKIT_UPDATE_MANIFEST_URL to a public releases repo."
            404 -> "Not found (HTTP 404) fetching $target. Confirm the release exists in a public repo or check OMNIKIT_UPDATE_MANIFEST_URL."
            429 -> "GitHub rate limit reached (HTTP 429). Wait a moment and retry."
            in 500..599 -> "Update server error (HTTP $code). Please try again shortly."
            else -> "Unexpected HTTP $code while fetching $target."
        }
    }

    private fun formatNetworkException(context: Context, e: Exception): String {
        if (!isNetworkAvailable(context)) {
            return "Internet connection dropped during the update check."
        }
        return when (e) {
            is UnknownHostException -> "DNS resolution failed (${e.message ?: "host not found"}). Check your network or manifest URL."
            is SocketTimeoutException -> "Update request timed out. Check your connection and try again."
            is SSLException -> "Secure HTTPS verification failed: ${e.message ?: "untrusted connection"}."
            else -> e.message ?: "Update failed due to a network error."
        }
    }
}
