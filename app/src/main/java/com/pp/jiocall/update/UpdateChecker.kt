package com.pp.jiocall.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/** One newer release from the project's GitHub Releases. */
data class UpdateInfo(
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val apkUrl: String,
    val apkSize: Long,
    val apkSha256: String?,
)

/**
 * Checks the JioCall GitHub release feed and downloads the signed release APK.
 * All network and file work runs on [Dispatchers.IO].
 */
object UpdateChecker {
    private const val API_URL =
        "https://api.github.com/repos/ap415274-cmyk/JioCall/releases/latest"
    private const val REPO_DOWNLOAD_PREFIX =
        "/ap415274-cmyk/jiocall/releases/download/"
    private const val USER_AGENT = "JioCall-Android"
    private const val MAX_APK_BYTES = 200L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    /** Automatic checks (foreground open and background service) run at most
     *  once every five minutes. Keeps well under GitHub's 60 requests/hour
     *  rate limit while a new release is never hidden for more than ~5 min. */
    const val AUTO_CHECK_INTERVAL_MS = 5L * 60L * 1000L
    /** After a failed background check, try again in one hour. */
    const val RETRY_INTERVAL_MS = 60L * 60L * 1000L

    /** Installed versionName from Android, or an empty string if it cannot be read. */
    fun installedVersionName(context: Context): String = runCatching {
        val manager = context.applicationContext.packageManager
        @Suppress("DEPRECATION")
        manager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()?.trim().orEmpty()

    /**
     * Numeric parts of a version such as "v1.14" or "1.15.0".
     * Returns an empty list for malformed versions so they never compare as newer.
     */
    internal fun parseVersion(value: String): List<Int> {
        val cleaned = value.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .substringBefore(' ')
            .trim()
        if (cleaned.isEmpty()) return emptyList()
        val parts = cleaned.split('.')
        if (parts.size > 8) return emptyList()
        val numbers = ArrayList<Int>(parts.size)
        for (part in parts) {
            val text = part.trim()
            if (text.isEmpty() || !text.all { it.isDigit() }) return emptyList()
            val number = text.toLongOrNull()?.takeIf { it <= Int.MAX_VALUE }?.toInt()
                ?: return emptyList()
            numbers += number
        }
        return numbers
    }

    /** True only when [latest] is strictly newer than [current]. */
    internal fun isNewerVersion(latest: String, current: String): Boolean {
        val a = parseVersion(latest)
        val b = parseVersion(current)
        if (a.isEmpty() || b.isEmpty()) return false
        val count = maxOf(a.size, b.size)
        for (index in 0 until count) {
            val left = a.getOrElse(index) { 0 }
            val right = b.getOrElse(index) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    /** True only for HTTPS APK links in this repository's GitHub Releases. */
    internal fun isAllowedReleaseAssetUrl(raw: String): Boolean {
        return try {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase(Locale.US)
            val host = uri.host?.lowercase(Locale.US)
            val path = uri.path?.lowercase(Locale.US).orEmpty()
            scheme == "https" &&
                host == "github.com" &&
                path.startsWith(REPO_DOWNLOAD_PREFIX)
        } catch (_: Exception) {
            false
        }
    }

    private fun isAllowedRedirectUrl(raw: String): Boolean {
        return try {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase(Locale.US)
            val host = uri.host?.lowercase(Locale.US) ?: return false
            val path = uri.path?.lowercase(Locale.US).orEmpty()
            if (scheme != "https") return false
            when {
                host == "github.com" -> path.startsWith(REPO_DOWNLOAD_PREFIX)
                host.endsWith(".githubusercontent.com") -> true
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Turns simple GitHub Markdown notes into plain text for the dialog. */
    internal fun cleanReleaseNotes(raw: String): String {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.lines().map { line ->
            line.trimEnd()
                .replace(Regex("^#{1,6}\\s*"), "")
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace(Regex("`([^`]*)`"), "$1")
        }
        return lines.joinToString("\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    internal fun parseLatestRelease(json: String): UpdateInfo? {
        val root = JSONObject(json)
        if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) return null
        val tag = root.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val version = tag.removePrefix("v").removePrefix("V").trim()
        if (parseVersion(version).isEmpty()) return null

        val assets = root.optJSONArray("assets") ?: return null
        var best: JSONObject? = null
        var bestName = ""
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name").trim()
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (name.contains("debug", ignoreCase = true)) continue
            val url = asset.optString("browser_download_url").trim()
            if (!isAllowedReleaseAssetUrl(url)) continue
            val releaseNamed = name.contains("release", ignoreCase = true)
            val bestReleaseNamed = bestName.contains("release", ignoreCase = true)
            if (best == null || (releaseNamed && !bestReleaseNamed)) {
                best = asset
                bestName = name
            }
        }
        val apk = best ?: return null
        val size = apk.optLong("size", 0L)
        if (size <= 0L || size > MAX_APK_BYTES) return null

        val digest = apk.optString("digest", "").trim().lowercase(Locale.US)
        val sha256 = if (digest.startsWith("sha256:")) {
            digest.removePrefix("sha256:").takeIf { value ->
                value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
            }
        } else {
            null
        }
        val notes = cleanReleaseNotes(root.optString("body", ""))
        val title = root.optString("name", "").trim().ifBlank { "JioCall v$version" }
        return UpdateInfo(
            versionName = version,
            title = title,
            releaseNotes = notes,
            apkUrl = apk.optString("browser_download_url").trim(),
            apkSize = size,
            apkSha256 = sha256,
        )
    }

    private fun fetchLatestReleaseJson(): String {
        val connection = (URL(API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("GitHub returned HTTP $code")
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (text.length > 1_000_000) throw IOException("GitHub response is too large")
            return text
        } finally {
            connection.disconnect()
        }
    }

    /** Returns the newer release, or null when this build is current. */
    suspend fun checkLatest(currentVersion: String): Result<UpdateInfo?> = withContext(Dispatchers.IO) {
        try {
            val release = parseLatestRelease(fetchLatestReleaseJson())
            val newer = release != null && isNewerVersion(release.versionName, currentVersion)
            Result.success(if (newer) release else null)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /**
     * Downloads the release APK into the app cache. The file is checked against
     * the asset size and GitHub's SHA-256 digest before it can be installed.
     */
    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { old ->
            if (old != null && old.name.endsWith(".part")) old.delete()
        }
        val safeVersion = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)
        val outFile = File(dir, "JioCall-$safeVersion-update.apk")
        val partFile = File(dir, "JioCall-$safeVersion-update.apk.part")

        try {
            val connection = openValidatedDownload(info.apkUrl)
            try {
                val expected = if (info.apkSize > 0L) {
                    info.apkSize
                } else {
                    connection.contentLengthLong.takeIf { it > 0L } ?: -1L
                }
                if (expected > MAX_APK_BYTES) throw IOException("Update file is too large")
                onProgress(0L, expected.coerceAtLeast(0L))
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastPercent = -1

                FileOutputStream(partFile).use { output ->
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            if (downloaded > MAX_APK_BYTES) {
                                throw IOException("Update file is too large")
                            }
                            val total = if (expected > 0L) expected else downloaded
                            val percent = if (total > 0L) {
                                ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(downloaded, total)
                            }
                        }
                    }
                    output.flush()
                }

                if (downloaded <= 0L) throw IOException("Downloaded file is empty")
                if (expected > 0L && downloaded != expected) {
                    throw IOException("Download was incomplete. Try again.")
                }
                val actualSha = digest.digest().joinToString("") { byte ->
                    String.format(Locale.US, "%02x", byte)
                }
                info.apkSha256?.let { wanted ->
                    if (!actualSha.equals(wanted, ignoreCase = true)) {
                        throw IOException("Downloaded file failed its security check. Try again.")
                    }
                }
                checkZipHeader(partFile)
                if (outFile.exists()) outFile.delete()
                if (!partFile.renameTo(outFile)) {
                    partFile.copyTo(outFile, overwrite = true)
                    partFile.delete()
                }
                onProgress(downloaded, downloaded)
                Result.success(outFile)
            } finally {
                connection.disconnect()
            }
        } catch (cancel: CancellationException) {
            partFile.delete()
            throw cancel
        } catch (error: Exception) {
            partFile.delete()
            Result.failure(error)
        }
    }

    private fun openValidatedDownload(url: String): HttpURLConnection {
        if (!isAllowedReleaseAssetUrl(url)) {
            throw IOException("Update link is not from the JioCall GitHub releases")
        }
        var current = URL(url)
        var redirects = 0
        while (true) {
            val connection = (current.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = try {
                connection.responseCode
            } catch (error: IOException) {
                connection.disconnect()
                throw error
            }
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) throw IOException("GitHub sent an empty redirect")
                redirects++
                if (redirects > MAX_REDIRECTS) throw IOException("Too many redirects from GitHub")
                current = URL(current, location)
                if (!isAllowedRedirectUrl(current.toString())) {
                    throw IOException("GitHub redirected to an unsafe host")
                }
                continue
            }
            if (code != HttpURLConnection.HTTP_OK) {
                connection.disconnect()
                throw IOException("GitHub returned HTTP $code")
            }
            return connection
        }
    }

    private fun checkZipHeader(file: File) {
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(header) < 4) throw IOException("Downloaded file is not a valid APK")
        }
        if (header[0] != 'P'.code.toByte() || header[1] != 'K'.code.toByte()) {
            throw IOException("Downloaded file is not a valid APK")
        }
    }

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen where the user allows installs from JioCall. */
    fun openInstallPermissionSettings(context: Context): Boolean {
        val perApp = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(perApp) }.isSuccess) return true
        val fallback = Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(fallback) }.isSuccess
    }

    /** Opens Android's package installer for a downloaded update APK. */
    fun installApk(context: Context, file: File): Result<Unit> = runCatching {
        if (!file.isFile || file.length() <= 0L) {
            throw IOException("The update file is missing. Download it again.")
        }
        if (!canInstallPackages(context)) {
            throw IOException("Allow installs from JioCall, then try again.")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
