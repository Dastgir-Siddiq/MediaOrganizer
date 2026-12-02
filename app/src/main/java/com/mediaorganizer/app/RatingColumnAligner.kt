package com.mediaorganizer.app

import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.roundToInt

enum class AlignmentMode {
    PROPORTIONAL,
    MONOSPACE;

    companion object {
        fun fromString(raw: String?): AlignmentMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PROPORTIONAL
        }
    }
}

fun interface TextWidthMeasurer {
    fun measure(text: String): Float
}

object MonospaceWidthMeasurer : TextWidthMeasurer {
    override fun measure(text: String): Float = text.length.toFloat()
}

object AndroidProportionalWidthMeasurer : TextWidthMeasurer {
    private val threadPaint = ThreadLocal.withInitial {
        Paint().apply {
            typeface = Typeface.DEFAULT
            textSize = 16f
        }
    }

    override fun measure(text: String): Float {
        if (text.isEmpty()) return 0f
        return try {
            val paint = threadPaint.get()
            val measured = paint?.measureText(text) ?: -1f
            if (measured > 0f) measured else fallbackProportionalWidth(text)
        } catch (_: RuntimeException) {
            // Unmocked android.graphics.Paint in local JVM unit tests: fall back deterministically.
            fallbackProportionalWidth(text)
        }
    }

    internal fun fallbackProportionalWidth(text: String): Float {
        var total = 0f
        for (ch in text) {
            total += when (ch) {
                'i', 'l', 'I', '!', '|', '.', ',', ':', ';', '\'', '`' -> 4.2f
                'f', 'j', 'r', 't', '(', ')', '[', ']', '-', '/', '\\', ' ' -> 5.4f
                'm', 'w', 'M', 'W', '@', '%', '★' -> 13.0f
                in 'A'..'Z' -> 10.2f
                else -> 8.6f
            }
        }
        return total
    }
}

data class AlignmentEntry(
    val id: String,
    val baseStem: String,
    val badge: String?
)

data class AlignedEntryResult(
    val id: String,
    val cleanBaseStem: String,
    val badge: String?,
    val paddingSpaces: Int,
    val finalStem: String
)

object RatingColumnAligner {

    const val MAX_SAFE_STEM_UTF8_BYTES = 240
    const val DEFAULT_COLUMN_GAP = 4

    fun measurerFor(mode: AlignmentMode): TextWidthMeasurer {
        return when (mode) {
            AlignmentMode.PROPORTIONAL -> AndroidProportionalWidthMeasurer
            AlignmentMode.MONOSPACE -> MonospaceWidthMeasurer
        }
    }

    fun truncateUtf8ToMaxBytes(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text

        val sb = StringBuilder(text.length)
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val charCount = Character.charCount(cp)
            val chunk = text.substring(i, i + charCount)
            val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
            if (usedBytes + chunkBytes > maxBytes) {
                break
            }
            sb.append(chunk)
            usedBytes += chunkBytes
            i += charCount
        }
        return sb.toString().trimEnd()
    }

    /**
     * Two-pass folder column aligner:
     * - Pass 1: Strips old IMDb tags, enforces per-entry byte room, and computes max base width in the folder.
     * - Pass 2: Pads each badged entry so its `[★ IMDb - X.X]` column aligns cleanly while respecting
     *   [maxStemBytes] (default 240 UTF-8 bytes) without collapsing intentional alignment spaces.
     */
    fun alignFolderEntries(
        entries: List<AlignmentEntry>,
        alignColumn: Boolean,
        alignmentMode: AlignmentMode,
        columnGap: Int = DEFAULT_COLUMN_GAP,
        maxStemBytes: Int = MAX_SAFE_STEM_UTF8_BYTES,
        customMeasurer: TextWidthMeasurer? = null
    ): List<AlignedEntryResult> {
        if (entries.isEmpty()) return emptyList()

        val safeGap = columnGap.coerceAtLeast(1)
        val measurer = customMeasurer ?: measurerFor(alignmentMode)
        val rawSpaceWidth = measurer.measure(" ")
        val spaceWidth = if (rawSpaceWidth > 0f) rawSpaceWidth else 1f

        // Pass 1: Clean base stems, respect 240-byte headroom, and measure maximum visual width
        val cleanEntries = entries.map { entry ->
            val strippedBase = ImdbTagHelper.stripImdbTags(entry.baseStem).trimEnd()
            val cleanBadge = entry.badge?.trim()?.takeIf { it.isNotEmpty() }
            val reservedSuffixBytes = if (cleanBadge != null) {
                cleanBadge.toByteArray(Charsets.UTF_8).size + safeGap
            } else {
                0
            }
            val cappedBase = truncateUtf8ToMaxBytes(
                strippedBase,
                (maxStemBytes - reservedSuffixBytes).coerceAtLeast(1)
            ).trimEnd()
            val width = measurer.measure(cappedBase)
            Triple(entry, cappedBase, cleanBadge to width)
        }

        val maxBaseWidth = cleanEntries.maxOfOrNull { it.third.second } ?: 0f

        // Pass 2: Compute space padding for every file with a rating badge and clamp strictly to maxStemBytes
        return cleanEntries.map { (entry, cappedBase, badgeWidthPair) ->
            val cleanBadge = badgeWidthPair.first
            val baseWidth = badgeWidthPair.second

            if (cleanBadge == null) {
                val safeUnbadged = truncateUtf8ToMaxBytes(cappedBase, maxStemBytes).trimEnd()
                AlignedEntryResult(
                    id = entry.id,
                    cleanBaseStem = safeUnbadged,
                    badge = null,
                    paddingSpaces = 0,
                    finalStem = safeUnbadged
                )
            } else {
                val desiredSpaces = if (alignColumn) {
                    val widthDiff = (maxBaseWidth - baseWidth).coerceAtLeast(0f)
                    (widthDiff / spaceWidth).roundToInt() + safeGap
                } else {
                    safeGap
                }.coerceAtLeast(safeGap)

                val finalPair = fitStemWithinMaxBytes(
                    baseStem = cappedBase,
                    spaces = desiredSpaces,
                    badge = cleanBadge,
                    maxStemBytes = maxStemBytes
                )

                AlignedEntryResult(
                    id = entry.id,
                    cleanBaseStem = finalPair.first,
                    badge = cleanBadge,
                    paddingSpaces = finalPair.second,
                    finalStem = "${finalPair.first}${" ".repeat(finalPair.second)}$cleanBadge"
                )
            }
        }
    }

    private fun fitStemWithinMaxBytes(
        baseStem: String,
        spaces: Int,
        badge: String,
        maxStemBytes: Int
    ): Pair<String, Int> {
        val badgeBytes = badge.toByteArray(Charsets.UTF_8).size
        val baseBytes = baseStem.toByteArray(Charsets.UTF_8).size
        val total = baseBytes + spaces + badgeBytes
        if (total <= maxStemBytes) {
            return baseStem to spaces
        }

        // First trim excess alignment padding while preserving at least 1 space separator if possible
        val maxSpacesWithFullBase = maxStemBytes - baseBytes - badgeBytes
        if (maxSpacesWithFullBase >= 1) {
            return baseStem to maxSpacesWithFullBase
        }

        // Otherwise keep a single space and truncate the base title safely along UTF-8 boundaries
        val minSpaces = if (maxStemBytes > badgeBytes + 1) 1 else 0
        val allowedBaseBytes = (maxStemBytes - badgeBytes - minSpaces).coerceAtLeast(0)
        val trimmedBase = truncateUtf8ToMaxBytes(baseStem, allowedBaseBytes).trimEnd()
        val remainingSpaces = (maxStemBytes - trimmedBase.toByteArray(Charsets.UTF_8).size - badgeBytes)
            .coerceAtMost(spaces)
            .coerceAtLeast(minSpaces)
        return trimmedBase to remainingSpaces
    }
}
