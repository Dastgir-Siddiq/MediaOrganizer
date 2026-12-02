package com.mediaorganizer.app

import java.io.File
import java.util.Locale

object ImdbTagHelper {

    const val DEFAULT_BADGE_PATTERN = "[★ IMDb - {rating}]"

    // Strips any variant like "[★ IMDb - 8.2]", "[IMDb 8.2]", "【★ IMDb - 8.2】", etc.
    private val SQUARE_IMDB_TAG_REGEX = Regex("\\s*\\[[^\\]]*?imdb[^\\]]*\\]", RegexOption.IGNORE_CASE)
    private val CJK_IMDB_TAG_REGEX = Regex("\\s*【[^】]*?imdb[^】]*】", RegexOption.IGNORE_CASE)
    private val RATING_NUMBER_REGEX = Regex("(\\d{1,2}(?:\\.\\d)?)")
    private val SEASON_DIR_REGEX = Regex("^(?:(?:season|series|vol(?:ume)?|s)\\s*[-_.]?\\s*)?(\\d{1,3})$", RegexOption.IGNORE_CASE)

    fun formatRatingValue(rating: Double): String {
        val rounded = kotlin.math.round(rating.coerceIn(0.0, 10.0) * 10.0) / 10.0
        return String.format(Locale.US, "%.1f", rounded)
    }

    fun sanitizeBadgePattern(pattern: String): String {
        val candidate = pattern.trim().ifBlank { DEFAULT_BADGE_PATTERN }
        val safe = MediaScanner.sanitizeFilename(candidate)
        return if (safe.contains("{rating}", ignoreCase = true)) {
            safe
        } else {
            DEFAULT_BADGE_PATTERN
        }
    }

    fun formatBadge(rating: Double, pattern: String = DEFAULT_BADGE_PATTERN): String {
        val safePattern = sanitizeBadgePattern(pattern)
        val ratingStr = formatRatingValue(rating)
        val replaced = safePattern.replace("{rating}", ratingStr, ignoreCase = true)
        return MediaScanner.sanitizeFilename(replaced).trim()
    }

    fun formatSeasonFolderName(
        season: Int,
        seasonRating: Double?,
        enabled: Boolean,
        pattern: String = DEFAULT_BADGE_PATTERN
    ): String {
        val seasonStr = String.format(Locale.US, "%02d", season)
        if (!enabled || seasonRating == null || seasonRating <= 0.0) {
            return seasonStr
        }
        return "$seasonStr ${formatBadge(seasonRating, pattern)}"
    }

    /**
     * Strips any existing IMDb rating badge (`[...IMDb...]` or `【...IMDb...】`) from a filename stem
     * or folder name, collapsing duplicate spaces left behind by badge alignment padding.
     */
    fun stripImdbTags(text: String): String {
        if (text.isEmpty()) return ""
        var cleaned = SQUARE_IMDB_TAG_REGEX.replace(text, " ")
        cleaned = CJK_IMDB_TAG_REGEX.replace(cleaned, " ")
        return cleaned.replace(Regex("\\s{2,}"), " ").trim()
    }

    /**
     * Extracts the first existing IMDb badge substring (e.g. `[★ IMDb - 8.2]`) from a filename or folder name.
     */
    fun extractExistingImdbBadge(text: String): String? {
        val m1 = SQUARE_IMDB_TAG_REGEX.find(text)
        if (m1 != null) return m1.value.trim()
        val m2 = CJK_IMDB_TAG_REGEX.find(text)
        if (m2 != null) return m2.value.trim()
        return null
    }

    fun extractExistingImdbRatingValue(text: String): Double? {
        val badge = extractExistingImdbBadge(text) ?: return null
        val numMatch = RATING_NUMBER_REGEX.find(badge) ?: return null
        val value = numMatch.groupValues[1].toDoubleOrNull() ?: return null
        return value.takeIf { it in 0.1..10.0 }
    }

    fun isSeasonFolderMatching(folderName: String, season: Int): Boolean {
        val clean = stripImdbTags(folderName).trim()
        val match = SEASON_DIR_REGEX.matchEntire(clean) ?: return false
        return match.groupValues[1].toIntOrNull() == season
    }

    fun extractSeasonNumberFromFolder(folderName: String): Int? {
        val clean = stripImdbTags(folderName).trim()
        val match = SEASON_DIR_REGEX.matchEntire(clean) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    /**
     * Strips IMDb tags from parent directories and skips over season folders (e.g. `01 [★ IMDb - 8.8]`)
     * to infer the actual TV show name cleanly.
     */
    fun inferShowNameFromParentDirs(file: File): String {
        val parent = file.parentFile ?: return ""
        val cleanParent = stripImdbTags(parent.name)
        if (cleanParent.isEmpty()) return ""

        if (SEASON_DIR_REGEX.matches(cleanParent)) {
            val showDir = parent.parentFile
            if (showDir != null) {
                val cleanShowDir = stripImdbTags(showDir.name)
                if (cleanShowDir.isNotEmpty() && !SEASON_DIR_REGEX.matches(cleanShowDir)) {
                    return cleanShowDir
                }
            }
        }
        return cleanParent
    }
}
