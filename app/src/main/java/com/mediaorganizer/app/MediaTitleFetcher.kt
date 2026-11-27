package com.mediaorganizer.app

import com.mediaorganizer.app.MediaScanner.MediaItem
import com.mediaorganizer.app.data.MetadataCacheDao

object MediaTitleFetcher {

    interface EpisodeRemoteProvider {
        fun fetchTvMazeSeason(showName: String, season: Int): Map<Int, String>
        fun fetchWikipediaSeason(showName: String, season: Int): Map<Int, String>
        fun fetchAllTvMazeSeasons(showName: String): Map<Int, Map<Int, String>> = emptyMap()
        fun fetchAllWikipediaSeasons(showName: String): Map<Int, Map<Int, String>> = emptyMap()
        fun fetchAlternateTvMazeShows(showName: String): List<Pair<String, Map<Int, Map<Int, String>>>> = emptyList()
    }

    private val defaultRemoteProvider = object : EpisodeRemoteProvider {
        override fun fetchTvMazeSeason(showName: String, season: Int): Map<Int, String> {
            return TvMazeApi.getSeasonEpisodesFromTvMaze(showName, season)
        }

        override fun fetchWikipediaSeason(showName: String, season: Int): Map<Int, String> {
            return WikipediaApi.getSeasonEpisodesFromWikipedia(showName, season)
        }

        override fun fetchAllTvMazeSeasons(showName: String): Map<Int, Map<Int, String>> {
            return TvMazeApi.getAllSeasonsFromTvMaze(showName)
        }

        override fun fetchAllWikipediaSeasons(showName: String): Map<Int, Map<Int, String>> {
            return WikipediaApi.getAllSeasonsFromWikipedia(showName)
        }

        override fun fetchAlternateTvMazeShows(showName: String): List<Pair<String, Map<Int, Map<Int, String>>>> {
            return TvMazeApi.searchCandidateShowSeasonsFromTvMaze(showName)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun getSeasonEpisodeMap(
        showName: String,
        season: Int,
        episodeNumbers: List<Int> = emptyList(),
        wikiFirst: Boolean = false,
        cacheDao: MetadataCacheDao? = null,
        ttlMillis: Long = 0L,
        nowMillis: Long = System.currentTimeMillis(),
        remoteProvider: EpisodeRemoteProvider = defaultRemoteProvider,
        itemsInSeason: List<MediaItem.TvEpisode> = emptyList(),
        onLog: (String) -> Unit = {}
    ): Map<Int, String> {
        return fetchBestSeasonForItems(
            showName = showName,
            season = season,
            itemsInSeason = itemsInSeason,
            wikiFirst = wikiFirst,
            remoteProvider = remoteProvider,
            onLog = onLog
        )
    }

    suspend fun getEpisodeTitles(
        showName: String,
        season: Int,
        episodeNumbers: List<Int>,
        wikiFirst: Boolean = false,
        cacheDao: MetadataCacheDao? = null,
        ttlMillis: Long = 0L,
        nowMillis: Long = System.currentTimeMillis(),
        remoteProvider: EpisodeRemoteProvider = defaultRemoteProvider,
        onLog: (String) -> Unit = {}
    ): Map<Int, String> {
        val seasonMap = getSeasonEpisodeMap(
            showName = showName,
            season = season,
            episodeNumbers = episodeNumbers,
            wikiFirst = wikiFirst,
            cacheDao = cacheDao,
            ttlMillis = ttlMillis,
            nowMillis = nowMillis,
            remoteProvider = remoteProvider,
            onLog = onLog
        )
        if (episodeNumbers.isEmpty()) return seasonMap
        val filtered = mutableMapOf<Int, String>()
        for (epNum in episodeNumbers) {
            seasonMap[epNum]?.let { filtered[epNum] = it }
        }
        return filtered
    }

    private data class SeasonCandidateEval(
        val sourceLabel: String,
        val matchedShowName: String,
        val seasonNum: Int,
        val isExactSeason: Boolean,
        val isPreferredSource: Boolean,
        val matchedCount: Int,
        val directMatchedCount: Int,
        val totalScore: Double,
        val map: Map<Int, String>
    )

    private fun evaluateSeasonCandidate(
        sourceLabel: String,
        matchedShowName: String,
        seasonNum: Int,
        requestedSeason: Int,
        isPreferredSource: Boolean,
        hintedItems: List<MediaItem.TvEpisode>,
        candidateMap: Map<Int, String>
    ): SeasonCandidateEval {
        var matchedCount = 0
        var directMatchedCount = 0
        var totalScore = 0.0

        for (item in hintedItems) {
            val directTitle = candidateMap[item.episode]
            val directScore = if (directTitle != null) titleSimilarity(item.titleHint, directTitle) else 0.0
            if (directScore >= 0.78) {
                directMatchedCount++
            }

            var bestScore = directScore
            for (title in candidateMap.values) {
                val s = titleSimilarity(item.titleHint, title)
                if (s > bestScore) {
                    bestScore = s
                }
            }
            if (bestScore >= 0.78) {
                matchedCount++
            }
            totalScore += bestScore
        }

        return SeasonCandidateEval(
            sourceLabel = sourceLabel,
            matchedShowName = matchedShowName,
            seasonNum = seasonNum,
            isExactSeason = seasonNum == requestedSeason,
            isPreferredSource = isPreferredSource,
            matchedCount = matchedCount,
            directMatchedCount = directMatchedCount,
            totalScore = totalScore,
            map = candidateMap
        )
    }

    private fun isBetterCandidate(candidate: SeasonCandidateEval, currentBest: SeasonCandidateEval?): Boolean {
        if (currentBest == null) return true
        if (candidate.matchedCount != currentBest.matchedCount) {
            return candidate.matchedCount > currentBest.matchedCount
        }
        if (candidate.directMatchedCount != currentBest.directMatchedCount) {
            return candidate.directMatchedCount > currentBest.directMatchedCount
        }
        if (candidate.isExactSeason != currentBest.isExactSeason) {
            return candidate.isExactSeason
        }
        if (candidate.isPreferredSource != currentBest.isPreferredSource) {
            return candidate.isPreferredSource
        }
        if (candidate.totalScore != currentBest.totalScore) {
            return candidate.totalScore > currentBest.totalScore
        }
        return candidate.map.size > currentBest.map.size
    }

    private fun safeFetchSeason(
        label: String,
        showName: String,
        logErrors: Boolean = true,
        onLog: (String) -> Unit,
        block: () -> Map<Int, String>
    ): Map<Int, String> {
        return try {
            block()
        } catch (e: Exception) {
            if (logErrors) {
                onLog("⚠️ $label error for $showName: ${e.message}")
            }
            emptyMap()
        }
    }

    /**
     * Fetches the best matching episode map for [season] from TVMaze and Wikipedia.
     * When scanned files carry filename episode title hints (e.g. "100 Years a Solid Fool")
     * that conflict with TVMaze's season numbering (e.g. American Dad S17 = TVMaze S16 = Wikipedia S17),
     * automatically cross-checks Wikipedia, other seasons, and alternate show search results.
     */
    private fun fetchBestSeasonForItems(
        showName: String,
        season: Int,
        itemsInSeason: List<MediaItem.TvEpisode>,
        wikiFirst: Boolean,
        remoteProvider: EpisodeRemoteProvider,
        onLog: (String) -> Unit
    ): Map<Int, String> {
        val hintedItems = itemsInSeason.filter { it.titleHint.isNotBlank() && it.episodeEnd == null }

        if (hintedItems.isEmpty()) {
            return fetchSeasonFromRemote(showName, season, wikiFirst, remoteProvider, onLog)
        }

        val primaryLabel = if (wikiFirst) "Wikipedia" else "TVMaze"
        val secondaryLabel = if (wikiFirst) "TVMaze" else "Wikipedia"

        val primaryMap = safeFetchSeason(primaryLabel, showName, onLog = onLog) {
            if (wikiFirst) {
                onLog("Fetching titles from Wikipedia for $showName Season $season...")
                remoteProvider.fetchWikipediaSeason(showName, season)
            } else {
                remoteProvider.fetchTvMazeSeason(showName, season)
            }
        }

        val primaryEval = evaluateSeasonCandidate(
            sourceLabel = primaryLabel,
            matchedShowName = showName,
            seasonNum = season,
            requestedSeason = season,
            isPreferredSource = true,
            hintedItems = hintedItems,
            candidateMap = primaryMap
        )

        // Fast path: primary source requested season already validates against filename hints
        if (primaryMap.isNotEmpty() &&
            primaryEval.matchedCount == hintedItems.size &&
            (primaryEval.directMatchedCount >= hintedItems.size - 1 || primaryEval.matchedCount >= 2)
        ) {
            return primaryMap
        }

        var bestEval: SeasonCandidateEval? = if (primaryMap.isNotEmpty()) primaryEval else null

        // Check secondary source for the requested season (e.g. Wikipedia S17 for American Dad!)
        if (primaryMap.isNotEmpty()) {
            onLog("ℹ️ $primaryLabel Season $season matched ${primaryEval.matchedCount}/${hintedItems.size} filename titles; checking $secondaryLabel & other seasons...")
        }
        val secondaryMap = safeFetchSeason(secondaryLabel, showName, onLog = onLog) {
            if (wikiFirst) {
                remoteProvider.fetchTvMazeSeason(showName, season)
            } else {
                remoteProvider.fetchWikipediaSeason(showName, season)
            }
        }
        if (secondaryMap.isNotEmpty()) {
            val secondaryEval = evaluateSeasonCandidate(
                sourceLabel = secondaryLabel,
                matchedShowName = showName,
                seasonNum = season,
                requestedSeason = season,
                isPreferredSource = false,
                hintedItems = hintedItems,
                candidateMap = secondaryMap
            )
            if (isBetterCandidate(secondaryEval, bestEval)) {
                bestEval = secondaryEval
            }
            if (bestEval != null &&
                bestEval.matchedCount == hintedItems.size &&
                bestEval.directMatchedCount == hintedItems.size
            ) {
                onLog("🧭 Matched $showName S${String.format("%02d", season)} via ${bestEval.sourceLabel} Season ${bestEval.seasonNum} (${bestEval.matchedCount}/${hintedItems.size} episodes)")
                return bestEval.map
            }
        }

        // Cross-check all seasons already downloaded from TVMaze and Wikipedia (handles TVDB vs TVMaze season splits)
        val allSeasonSources = mutableListOf<Triple<String, Boolean, Map<Int, Map<Int, String>>>>()
        val tvMazeAll = try { remoteProvider.fetchAllTvMazeSeasons(showName) } catch (_: Exception) { emptyMap() }
        val wikiAll = try { remoteProvider.fetchAllWikipediaSeasons(showName) } catch (_: Exception) { emptyMap() }
        if (wikiFirst) {
            allSeasonSources.add(Triple("Wikipedia", true, wikiAll))
            allSeasonSources.add(Triple("TVMaze", false, tvMazeAll))
        } else {
            allSeasonSources.add(Triple("TVMaze", true, tvMazeAll))
            allSeasonSources.add(Triple("Wikipedia", false, wikiAll))
        }

        for ((label, pref, seasonsByNum) in allSeasonSources) {
            for ((candSeason, candMap) in seasonsByNum) {
                if (candSeason == season || candMap.isEmpty()) continue
                val eval = evaluateSeasonCandidate(
                    sourceLabel = label,
                    matchedShowName = showName,
                    seasonNum = candSeason,
                    requestedSeason = season,
                    isPreferredSource = pref,
                    hintedItems = hintedItems,
                    candidateMap = candMap
                )
                if (eval.matchedCount > 0 && isBetterCandidate(eval, bestEval)) {
                    bestEval = eval
                }
            }
        }

        // Last resort: if zero matches across both primary sources & all seasons (e.g. US vs UK show remake),
        // check alternative TVMaze search results when multiple files confirm real distinct titles.
        if ((bestEval == null || bestEval.matchedCount == 0) && hintedItems.size >= 2) {
            val altShows = try { remoteProvider.fetchAlternateTvMazeShows(showName) } catch (_: Exception) { emptyList() }
            for ((altShowName, altSeasons) in altShows) {
                for ((candSeason, candMap) in altSeasons) {
                    if (candMap.isEmpty()) continue
                    val eval = evaluateSeasonCandidate(
                        sourceLabel = "TVMaze ($altShowName)",
                        matchedShowName = altShowName,
                        seasonNum = candSeason,
                        requestedSeason = season,
                        isPreferredSource = false,
                        hintedItems = hintedItems,
                        candidateMap = candMap
                    )
                    if (eval.matchedCount > 0 && isBetterCandidate(eval, bestEval)) {
                        bestEval = eval
                    }
                }
            }
        }

        if (bestEval != null && bestEval.matchedCount > 0) {
            if (bestEval.sourceLabel != primaryLabel || bestEval.seasonNum != season) {
                onLog("🧭 Matched $showName S${String.format("%02d", season)} via ${bestEval.sourceLabel} Season ${bestEval.seasonNum} (${bestEval.matchedCount}/${hintedItems.size} episodes)")
            }
            return bestEval.map
        }

        return bestEval?.map ?: emptyMap()
    }

    /**
     * Aligns each scanned [MediaItem.TvEpisode] against the fetched [seasonMap].
     * Handles shows where episode numbering differs from TVMaze/Wikipedia (e.g. pulled/missing
     * episodes shifting S03E01..E10 by +1) by matching filename title hints against [seasonMap],
     * and preserves distinct per-episode filename hints if [seasonMap] has zero overlap.
     */
    fun resolveEpisodeTitlesForSeason(
        itemsInSeason: List<MediaItem.TvEpisode>,
        seasonMap: Map<Int, String>,
        onLog: (String) -> Unit = {}
    ): Map<MediaItem.TvEpisode, String> {
        if (itemsInSeason.isEmpty()) return emptyMap()

        data class MatchInfo(
            val item: MediaItem.TvEpisode,
            val bestEp: Int?,
            val bestScore: Double,
            val directScore: Double
        )

        val matchInfos = itemsInSeason.map { item ->
            if (item.titleHint.isBlank() || item.episodeEnd != null || seasonMap.isEmpty()) {
                MatchInfo(item, null, 0.0, 0.0)
            } else {
                val directTitle = seasonMap[item.episode]
                val directScore = if (directTitle != null) titleSimilarity(item.titleHint, directTitle) else 0.0

                var bestEp: Int? = null
                var bestScore = 0.0
                for ((epNum, title) in seasonMap) {
                    val s = titleSimilarity(item.titleHint, title)
                    if (s > bestScore) {
                        bestScore = s
                        bestEp = epNum
                    }
                }
                MatchInfo(item, bestEp, bestScore, directScore)
            }
        }

        // Safety net: if 2+ files carry distinct per-episode titles and ZERO match anything in seasonMap,
        // the fetched seasonMap is for a different show/numbering—preserve original filename titles.
        val hintedInfos = matchInfos.filter { it.item.titleHint.isNotBlank() && it.item.episodeEnd == null }
        val distinctNormalizedHints = hintedInfos.map { normalizeTitleForMatch(it.item.titleHint) }.filter { it.isNotEmpty() }.toSet()
        val anyReasonableMatch = hintedInfos.any { it.bestScore >= 0.60 }
        if (hintedInfos.size >= 2 && distinctNormalizedHints.size >= 2 && seasonMap.isNotEmpty() && !anyReasonableMatch) {
            onLog("⚠️ Fetched episode titles for ${itemsInSeason.first().showName} Season ${itemsInSeason.first().season} did not match filename titles; keeping filename titles")
            val preserved = LinkedHashMap<MediaItem.TvEpisode, String>()
            for (item in itemsInSeason) {
                if (item.titleHint.isNotBlank()) {
                    preserved[item] = item.titleHint
                }
            }
            return preserved
        }

        // Detect uniform numbering shift (e.g. +1 when episode 1 was omitted from release)
        val offsetVotes = mutableMapOf<Int, Int>()
        var zeroVotes = 0
        for (info in matchInfos) {
            if (info.bestEp != null && info.bestScore >= 0.78) {
                val offset = info.bestEp - info.item.episode
                if (offset == 0) {
                    zeroVotes++
                } else {
                    offsetVotes[offset] = (offsetVotes[offset] ?: 0) + 1
                }
            }
        }

        val bestNonZero = offsetVotes.maxByOrNull { it.value }
        val chosenOffset = if (bestNonZero != null &&
            bestNonZero.value > zeroVotes &&
            (bestNonZero.value >= 2 || (zeroVotes == 0 && matchInfos.any { it.bestScore >= 0.85 }))
        ) {
            onLog("🧭 Detected episode numbering offset ${if (bestNonZero.key > 0) "+${bestNonZero.key}" else "${bestNonZero.key}"} for ${itemsInSeason.first().showName} Season ${itemsInSeason.first().season}")
            bestNonZero.key
        } else {
            0
        }

        val resolved = LinkedHashMap<MediaItem.TvEpisode, String>()
        for (info in matchInfos) {
            val item = info.item
            if (item.episodeEnd != null) {
                val epTitles = (item.episode..item.episodeEnd).mapNotNull {
                    seasonMap[it + chosenOffset] ?: seasonMap[it]
                }
                if (epTitles.isNotEmpty()) {
                    resolved[item] = epTitles.joinToString(" & ")
                }
                continue
            }

            // 1. If titleHint matched an episode in seasonMap with high confidence (>= 0.78),
            // and that episode exists in seasonMap, use that matched episode title:
            val matchedTitle = if (info.bestEp != null && info.bestScore >= 0.78 && seasonMap.containsKey(info.bestEp)) {
                seasonMap[info.bestEp]
            } else {
                val targetEp = item.episode + chosenOffset
                seasonMap[targetEp] ?: seasonMap[item.episode]
            }

            // 2. If a title was retrieved from TVMaze/Wikipedia, ALWAYS use it!
            // Only if TVMaze/Wikipedia has no title for this episode, fall back to titleHint (if present).
            if (!matchedTitle.isNullOrBlank()) {
                resolved[item] = matchedTitle
            } else if (item.titleHint.isNotBlank()) {
                resolved[item] = item.titleHint
            }
        }
        return resolved
    }

    internal fun normalizeTitleForMatch(text: String): String {
        return text.lowercase()
            .replace("&", " and ")
            .replace("'", "")
            .replace("’", "")
            .replace("`", "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    internal fun titleSimilarity(a: String, b: String): Double {
        val na = normalizeTitleForMatch(a)
        val nb = normalizeTitleForMatch(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0

        val compactA = na.replace(" ", "")
        val compactB = nb.replace(" ", "")
        if (compactA == compactB) return 0.98

        val tokensA = na.split(" ").filter { it.isNotEmpty() }.toSet()
        val tokensB = nb.split(" ").filter { it.isNotEmpty() }.toSet()
        val intersection = tokensA.intersect(tokensB).size
        val union = tokensA.union(tokensB).size
        return if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    private fun fetchSeasonFromRemote(
        showName: String,
        season: Int,
        wikiFirst: Boolean,
        remoteProvider: EpisodeRemoteProvider,
        onLog: (String) -> Unit
    ): Map<Int, String> {
        val result = mutableMapOf<Int, String>()

        if (wikiFirst) {
            try {
                onLog("Fetching titles from Wikipedia for $showName Season $season...")
                result.putAll(remoteProvider.fetchWikipediaSeason(showName, season))
            } catch (e: Exception) {
                onLog("⚠️ Wikipedia error for $showName: ${e.message}")
            }

            if (result.isNotEmpty()) return result

            try {
                onLog("Fetching missing titles from TVMaze for $showName Season $season...")
                result.putAll(remoteProvider.fetchTvMazeSeason(showName, season))
            } catch (e: Exception) {
                onLog("⚠️ TVMaze error for $showName: ${e.message}")
            }
        } else {
            try {
                result.putAll(remoteProvider.fetchTvMazeSeason(showName, season))
            } catch (e: Exception) {
                onLog("⚠️ TVMaze error for $showName: ${e.message}")
            }

            if (result.isNotEmpty()) return result

            try {
                onLog("Fetching missing titles from Wikipedia for $showName Season $season...")
                result.putAll(remoteProvider.fetchWikipediaSeason(showName, season))
            } catch (e: Exception) {
                onLog("⚠️ Wikipedia error for $showName: ${e.message}")
            }
        }

        return result
    }
}
