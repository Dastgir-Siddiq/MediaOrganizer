package com.mediaorganizer.app

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.regex.Pattern

object TvMazeApi {

    private val client = OkHttpClient.Builder().build()
    private val gson = Gson()

    private const val USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private const val TVMAZE_SEARCH_URL = "https://api.tvmaze.com/singlesearch/shows?q=%s"
    private const val TVMAZE_MULTI_SEARCH_URL = "https://api.tvmaze.com/search/shows?q=%s"
    private const val TVMAZE_EPISODES_URL = "https://api.tvmaze.com/shows/%d/episodes"

    private val TRAILING_YEAR_REGEX = Pattern.compile("\\s+((?:19|20)\\d{2})$")

    // Session-scoped caches (cleared at the start of each scan batch)
    private val showIdCache = mutableMapOf<String, Int?>()
    private val showImdbIdCache = mutableMapOf<String, String?>()
    private val tvmazeEpisodesCache = mutableMapOf<String, Map<Pair<Int, Int>, String>>()

    fun clearSessionCache() {
        showIdCache.clear()
        showImdbIdCache.clear()
        tvmazeEpisodesCache.clear()
    }

    fun getCachedImdbId(show: String): String? {
        return showImdbIdCache[show.lowercase().trim()]
    }

    fun fetchImdbIdFromTvMaze(show: String): String? {
        val normalized = show.lowercase().trim()
        if (showImdbIdCache.containsKey(normalized)) {
            return showImdbIdCache[normalized]
        }
        findShowId(show)
        val cached = showImdbIdCache[normalized]
        if (!cached.isNullOrBlank()) return cached

        val id = showIdCache[normalized] ?: return null
        val url = "https://api.tvmaze.com/shows/$id"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val bodyString = response.body?.string() ?: return@use null
                val mapType = object : TypeToken<Map<String, Any>>() {}.type
                val map: Map<String, Any> = gson.fromJson(bodyString, mapType)
                val ext = map["externals"] as? Map<*, *>
                val imdb = (ext?.get("imdb") as? String)?.takeIf { it.startsWith("tt") }
                if (imdb != null) {
                    showImdbIdCache[normalized] = imdb
                }
                imdb
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun <T> retryRequest(maxRetries: Int = 3, backoffMillis: Long = 1500, block: () -> T): T {
        var lastErr: Exception? = null
        for (attempt in 0 until maxRetries) {
            try {
                return block()
            } catch (e: IOException) {
                lastErr = e
            } catch (e: Exception) {
                lastErr = e
            }
            if (attempt < maxRetries - 1) {
                try {
                    Thread.sleep(backoffMillis * (attempt + 1))
                } catch (_: InterruptedException) {
                }
            }
        }
        throw lastErr ?: IOException("Request failed after $maxRetries retries")
    }

    private fun singlesearch(query: String): Pair<Int, String?>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = String.format(TVMAZE_SEARCH_URL, encoded)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        return client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) return null
            val bodyString = response.body?.string() ?: return null
            val mapType = object : TypeToken<Map<String, Any>>() {}.type
            val map: Map<String, Any> = gson.fromJson(bodyString, mapType)
            val id = (map["id"] as? Double)?.toInt() ?: return null
            val externals = map["externals"] as? Map<*, *>
            val imdb = (externals?.get("imdb") as? String)?.takeIf { it.startsWith("tt") }
            Pair(id, imdb)
        }
    }

    private fun normalizeTitleForCompare(text: String): String {
        return text.lowercase()
            .replace("&", "and")
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun multisearch(query: String, targetYear: String? = null): Pair<Int, String?>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = String.format(TVMAZE_MULTI_SEARCH_URL, encoded)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val bodyString = response.body?.string() ?: return null
            val listType = object : TypeToken<List<Map<String, Any>>>() {}.type
            val results: List<Map<String, Any>> = gson.fromJson(bodyString, listType)
            if (results.isEmpty()) return null

            val normalizedQuery = normalizeTitleForCompare(query)
            var bestId: Int? = null
            var bestImdb: String? = null
            var bestScore = Int.MIN_VALUE

            for ((index, entry) in results.withIndex()) {
                val showObj = entry["show"] as? Map<*, *> ?: continue
                val id = (showObj["id"] as? Double)?.toInt() ?: continue
                val name = showObj["name"] as? String ?: ""
                val premiered = showObj["premiered"] as? String ?: ""
                val externals = showObj["externals"] as? Map<*, *>
                val imdb = (externals?.get("imdb") as? String)?.takeIf { it.startsWith("tt") }
                val normName = normalizeTitleForCompare(name)

                var score = (results.size - index)
                if (normName == normalizedQuery) {
                    score += 100
                } else if (normName.startsWith(normalizedQuery) || normalizedQuery.startsWith(normName)) {
                    score += 40
                }
                if (!targetYear.isNullOrEmpty() && premiered.startsWith(targetYear)) {
                    score += 80
                }
                if (score > bestScore) {
                    bestScore = score
                    bestId = id
                    bestImdb = imdb
                }
            }
            bestId?.let { Pair(it, bestImdb) }
        }
    }

    private fun findShowId(show: String): Int? {
        val normalized = show.lowercase().trim()
        if (showIdCache.containsKey(normalized)) {
            return showIdCache[normalized]
        }

        val yearMatcher = TRAILING_YEAR_REGEX.matcher(show)
        val trailingYear = if (yearMatcher.find()) yearMatcher.group(1) else null
        val stripped = TRAILING_YEAR_REGEX.matcher(show).replaceAll("").trim()

        // If show includes a year, try multisearch with year disambiguation first so remakes pick the right series.
        if (trailingYear != null && stripped.isNotEmpty()) {
            val yearMatched = retryRequest { multisearch(stripped, trailingYear) }
            if (yearMatched != null) {
                showIdCache[normalized] = yearMatched.first
                yearMatched.second?.let { showImdbIdCache[normalized] = it }
                return yearMatched.first
            }
        }

        // 1. Try exact name via singlesearch
        var found = retryRequest { singlesearch(show) }
        if (found != null) {
            showIdCache[normalized] = found.first
            found.second?.let { showImdbIdCache[normalized] = it }
            return found.first
        }

        // 2. Strip trailing year and retry (e.g. "Sugar 2024" -> "Sugar")
        if (stripped.isNotEmpty() && stripped != show) {
            found = retryRequest { singlesearch(stripped) }
            if (found != null) {
                showIdCache[normalized] = found.first
                found.second?.let { showImdbIdCache[normalized] = it }
                return found.first
            }
        }

        // 3. Fall back to multi-result search with exact-title scoring
        found = retryRequest { multisearch(show, trailingYear) }
        if (found != null) {
            showIdCache[normalized] = found.first
            found.second?.let { showImdbIdCache[normalized] = it }
            return found.first
        }

        if (stripped.isNotEmpty() && stripped != show) {
            found = retryRequest { multisearch(stripped, trailingYear) }
            if (found != null) {
                showIdCache[normalized] = found.first
                found.second?.let { showImdbIdCache[normalized] = it }
                return found.first
            }
        }

        showIdCache[normalized] = null
        return null
    }

    private fun fetchEpisodesByShowId(showId: Int): Map<Pair<Int, Int>, String> {
        val episodesUrl = String.format(TVMAZE_EPISODES_URL, showId)
        val request = Request.Builder()
            .url(episodesUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        val allEpisodes: List<Map<String, Any>> = retryRequest {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("TVMaze episodes fetch HTTP ${response.code}")
                val bodyString = response.body?.string() ?: throw IOException("Empty episodes body")
                val listType = object : TypeToken<List<Map<String, Any>>>() {}.type
                gson.fromJson(bodyString, listType)
            }
        }

        val epLookup = mutableMapOf<Pair<Int, Int>, String>()
        for (e in allEpisodes) {
            val s = (e["season"] as? Double)?.toInt()
            val n = (e["number"] as? Double)?.toInt()
            val name = e["name"] as? String
            if (s != null && n != null && !name.isNullOrBlank()) {
                epLookup[Pair(s, n)] = name
            }
        }
        return epLookup
    }

    private fun fetchTvMazeEpisodes(show: String): Map<Pair<Int, Int>, String> {
        val normalized = show.lowercase().trim()
        if (tvmazeEpisodesCache.containsKey(normalized)) {
            return tvmazeEpisodesCache[normalized]!!
        }

        val showId = findShowId(show) ?: run {
            tvmazeEpisodesCache[normalized] = emptyMap()
            return emptyMap()
        }

        val epLookup = fetchEpisodesByShowId(showId)
        tvmazeEpisodesCache[normalized] = epLookup
        return epLookup
    }

    private fun groupBySeason(epLookup: Map<Pair<Int, Int>, String>): Map<Int, Map<Int, String>> {
        if (epLookup.isEmpty()) return emptyMap()
        val grouped = mutableMapOf<Int, MutableMap<Int, String>>()
        for ((key, title) in epLookup) {
            grouped.getOrPut(key.first) { mutableMapOf() }[key.second] = title
        }
        return grouped
    }

    fun getAllSeasonsFromTvMaze(show: String): Map<Int, Map<Int, String>> {
        return groupBySeason(fetchTvMazeEpisodes(show))
    }

    /**
     * Searches TVMaze for alternative shows matching [show] (e.g. UK vs US adaptations)
     * when the default show result did not match any episode title hints.
     */
    fun searchCandidateShowSeasonsFromTvMaze(show: String, limit: Int = 4): List<Pair<String, Map<Int, Map<Int, String>>>> {
        val stripped = TRAILING_YEAR_REGEX.matcher(show).replaceAll("").trim().ifEmpty { show }
        val encoded = URLEncoder.encode(stripped, "UTF-8")
        val url = String.format(TVMAZE_MULTI_SEARCH_URL, encoded)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        val primaryId = findShowId(show)
        val results: List<Map<String, Any>> = try {
            retryRequest {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use emptyList()
                    val bodyString = response.body?.string() ?: return@use emptyList()
                    val listType = object : TypeToken<List<Map<String, Any>>>() {}.type
                    gson.fromJson(bodyString, listType)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }

        val candidates = mutableListOf<Pair<String, Map<Int, Map<Int, String>>>>()
        val seenIds = mutableSetOf<Int>()
        if (primaryId != null) seenIds.add(primaryId)

        for (entry in results) {
            if (candidates.size >= limit) break
            val showObj = entry["show"] as? Map<*, *> ?: continue
            val id = (showObj["id"] as? Double)?.toInt() ?: continue
            if (!seenIds.add(id)) continue
            val name = showObj["name"] as? String ?: continue
            val externals = showObj["externals"] as? Map<*, *>
            val altImdb = (externals?.get("imdb") as? String)?.takeIf { it.startsWith("tt") }
            val epLookup = try {
                fetchEpisodesByShowId(id)
            } catch (_: Exception) {
                emptyMap()
            }
            val seasons = groupBySeason(epLookup)
            if (seasons.isNotEmpty()) {
                if (altImdb != null) {
                    showImdbIdCache[name.lowercase().trim()] = altImdb
                }
                candidates.add(name to seasons)
            }
        }
        return candidates
    }

    fun getSeasonEpisodesFromTvMaze(show: String, season: Int): Map<Int, String> {
        val epLookup = fetchTvMazeEpisodes(show)
        if (epLookup.isEmpty()) return emptyMap()

        val exactSeasonMap = mutableMapOf<Int, String>()
        for ((key, title) in epLookup) {
            if (key.first == season) {
                exactSeasonMap[key.second] = title
            }
        }
        if (exactSeasonMap.isNotEmpty()) {
            return exactSeasonMap
        }

        // Only try adjacent seasons if the requested season has zero episodes in TVMaze.
        val offsets = listOf(1, -1, 2, -2)
        for (offset in offsets) {
            val altSeason = season + offset
            if (altSeason < 1) continue
            val altMap = mutableMapOf<Int, String>()
            for ((key, title) in epLookup) {
                if (key.first == altSeason) {
                    altMap[key.second] = title
                }
            }
            if (altMap.isNotEmpty()) {
                return altMap
            }
        }
        return emptyMap()
    }

    fun getTitlesFromTvMaze(show: String, season: Int, episodeNumbers: List<Int>): Map<Int, String> {
        val seasonMap = getSeasonEpisodesFromTvMaze(show, season)
        if (seasonMap.isEmpty()) return emptyMap()
        if (episodeNumbers.isEmpty()) return seasonMap

        val result = mutableMapOf<Int, String>()
        for (epNum in episodeNumbers) {
            seasonMap[epNum]?.let { result[epNum] = it }
        }
        return result
    }
}
