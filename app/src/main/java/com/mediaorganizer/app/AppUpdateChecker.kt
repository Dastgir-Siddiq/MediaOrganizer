package com.mediaorganizer.app

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class AppReleaseInfo(
    val tagName: String,
    val version: String,
    val releaseName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?
)

data class AppUpdateCheckResult(
    val currentVersion: String,
    val latestRelease: AppReleaseInfo? = null,
    val isUpdateAvailable: Boolean = false,
    val errorMessage: String? = null
)

object AppUpdateChecker {

    const val DEVELOPER_NAME = "Dastgir Siddiq"
    const val REPOSITORY_SLUG = "Dastgir-Siddiq/MediaOrganizer"
    const val REPOSITORY_URL = "https://github.com/Dastgir-Siddiq/MediaOrganizer"
    const val RELEASES_PAGE_URL = "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases"
    const val RELEASES_API_URL = "https://api.github.com/repos/Dastgir-Siddiq/MediaOrganizer/releases"

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val SEMVER_REGEX = Regex("^v?(\\d+(?:\\.\\d+)*)(?:[-+].*)?$", RegexOption.IGNORE_CASE)

    internal fun parseSemVerParts(raw: String): List<Int>? {
        val m = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
        return m.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
    }

    /**
     * Compares two version strings such as "v1.1.0" vs "1.1.0" or "v1.10.0" vs "1.2.0".
     * Returns > 0 if [a] > [b], < 0 if [a] < [b], or 0 if equal.
     */
    fun compareVersions(a: String, b: String): Int {
        val partsA = parseSemVerParts(a) ?: return 0
        val partsB = parseSemVerParts(b) ?: return 0
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    internal fun parseLatestReleaseFromJson(json: String, currentVersion: String): AppUpdateCheckResult {
        return try {
            val root = JsonParser.parseString(json)
            if (!root.isJsonArray) {
                return AppUpdateCheckResult(currentVersion, errorMessage = "Unexpected release payload")
            }

            val candidates = mutableListOf<Pair<List<Int>, AppReleaseInfo>>()
            for (el in root.asJsonArray) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val isDraft = obj.get("draft")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                val isPre = obj.get("prerelease")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                if (isDraft || isPre) continue

                val tagName = obj.get("tag_name")?.takeIf { it.isJsonPrimitive }?.asString?.trim() ?: continue
                val versionParts = parseSemVerParts(tagName) ?: continue // Ignore non-version legacy tags
                val cleanVersion = tagName.removePrefix("v").removePrefix("V")
                val releaseName = obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                    .ifEmpty { tagName }
                val releaseNotes = obj.get("body")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val htmlUrl = obj.get("html_url")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                    .ifEmpty { RELEASES_PAGE_URL }

                var apkUrl: String? = null
                val assets = obj.getAsJsonArray("assets")
                if (assets != null) {
                    for (assetEl in assets) {
                        if (!assetEl.isJsonObject) continue
                        val assetObj = assetEl.asJsonObject
                        val name = assetObj.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                        val dlUrl = assetObj.get("browser_download_url")?.takeIf { it.isJsonPrimitive }?.asString
                        if (name.endsWith(".apk", ignoreCase = true) && !dlUrl.isNullOrBlank()) {
                            apkUrl = dlUrl
                            break
                        }
                    }
                }

                candidates.add(
                    versionParts to AppReleaseInfo(
                        tagName = tagName,
                        version = cleanVersion,
                        releaseName = releaseName,
                        releaseNotes = releaseNotes,
                        htmlUrl = htmlUrl,
                        apkDownloadUrl = apkUrl
                    )
                )
            }

            if (candidates.isEmpty()) {
                return AppUpdateCheckResult(
                    currentVersion = currentVersion,
                    latestRelease = null,
                    isUpdateAvailable = false
                )
            }

            val best = candidates.maxWithOrNull { a, b ->
                compareVersions(a.second.version, b.second.version)
            }!!.second

            val updateAvailable = compareVersions(best.version, currentVersion) > 0
            AppUpdateCheckResult(
                currentVersion = currentVersion,
                latestRelease = best,
                isUpdateAvailable = updateAvailable
            )
        } catch (e: Exception) {
            AppUpdateCheckResult(
                currentVersion = currentVersion,
                errorMessage = e.message ?: "Failed to parse release info"
            )
        }
    }

    suspend fun checkForUpdate(currentVersion: String = BuildConfig.VERSION_NAME): AppUpdateCheckResult =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(RELEASES_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "MediaOrganizer/${currentVersion}")
                .get()
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext AppUpdateCheckResult(
                            currentVersion = currentVersion,
                            errorMessage = "GitHub HTTP ${response.code}"
                        )
                    }
                    val body = response.body?.string() ?: ""
                    parseLatestReleaseFromJson(body, currentVersion)
                }
            } catch (e: Exception) {
                AppUpdateCheckResult(
                    currentVersion = currentVersion,
                    errorMessage = e.message ?: "Network error"
                )
            }
        }
}
