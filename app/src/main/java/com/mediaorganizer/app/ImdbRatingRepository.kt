package com.mediaorganizer.app

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.mediaorganizer.app.MediaScanner.MediaItem
import com.mediaorganizer.app.data.ImdbCacheDao
import com.mediaorganizer.app.data.ImdbIdCacheEntity
import com.mediaorganizer.app.data.ImdbMovieRatingEntity
import com.mediaorganizer.app.data.ImdbSeasonRatingEntity
import com.mediaorganizer.app.data.RoomJsonConverters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class ImdbSuggestCandidate(
    val imdbId: String,
    val title: String,
    val qid: String,
    val year: Int?
)

data class CinemetaCatalogCandidate(
    val imdbId: String,
    val name: String,
    val releaseInfo: String,
    val type: String
)

data class CinemetaSeriesMetaResult(
    val overallRating: Double?,
    val episodesBySeason: Map<Int, Map<Int, Double>>
)

data class DirectImdbHttpResult(
    val ok: Boolean,
    val blockedByWaf: Boolean,
    val body: String?
)

data class BatchImdbRatings(
    val movieRatings: Map<String, Double> = emptyMap(), // key = movieLookupKey
    val seasonRatings: Map<Pair<String, Int>, Double> = emptyMap(),
    val episodeRatings: Map<Pair<String, Int>, Map<Int, Double>> = emptyMap(),
    val seriesImdbIds: Map<String, String> = emptyMap()
)

interface ImdbRemoteClient {
    fun fetchImdbSuggestions(query: String): List<ImdbSuggestCandidate>?
    fun searchCinemeta(type: String, query: String): List<CinemetaCatalogCandidate>?
    fun fetchTvMazeImdbId(showName: String): String?
    fun fetchCinemetaMovieRating(imdbId: String): Pair<Double?, Boolean> // rating to hadNetworkOrHttpError
    fun fetchCinemetaSeriesMeta(imdbId: String): Pair<CinemetaSeriesMetaResult?, Boolean>
    fun fetchOmdbMovieRating(imdbId: String, apiKey: String): Pair<Double?, Boolean>
    fun fetchOmdbSeasonRatings(imdbId: String, season: Int, apiKey: String): Triple<Double?, Map<Int, Double>, Boolean>
    fun fetchDirectImdbMovieHtml(imdbId: String): DirectImdbHttpResult
    fun fetchDirectImdbSeasonHtml(imdbId: String, season: Int): DirectImdbHttpResult
}

object OkHttpImdbRemoteClient : ImdbRemoteClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun encodeQuery(q: String): String = URLEncoder.encode(q, "UTF-8").replace("+", "%20")

    private fun parsePositiveRating(raw: Any?): Double? {
        val num = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        return if (num > 0.0 && num <= 10.0) kotlin.math.round(num * 10.0) / 10.0 else null
    }

    override fun fetchImdbSuggestions(query: String): List<ImdbSuggestCandidate>? {
        val clean = query.lowercase().trim()
        if (clean.isEmpty()) return emptyList()
        val url = "https://v3.sg.media-imdb.com/suggestion/x/${encodeQuery(clean)}.json"
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val mapType = object : TypeToken<Map<String, Any>>() {}.type
                val parsed: Map<String, Any> = gson.fromJson(body, mapType) ?: return emptyList()
                val items = parsed["d"] as? List<*> ?: return emptyList()
                items.mapNotNull { entry ->
                    val m = entry as? Map<*, *> ?: return@mapNotNull null
                    val id = (m["id"] as? String)?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
                    val title = m["l"] as? String ?: return@mapNotNull null
                    val qid = m["qid"] as? String ?: ""
                    val year = (m["y"] as? Double)?.toInt()
                    ImdbSuggestCandidate(id, title, qid, year)
                }
            }
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    override fun searchCinemeta(type: String, query: String): List<CinemetaCatalogCandidate>? {
        val url = "https://v3-cinemeta.strem.io/catalog/$type/top/search=${encodeQuery(query)}.json"
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val mapType = object : TypeToken<Map<String, Any>>() {}.type
                val parsed: Map<String, Any> = gson.fromJson(body, mapType) ?: return emptyList()
                val metas = parsed["metas"] as? List<*> ?: return emptyList()
                metas.mapNotNull { entry ->
                    val m = entry as? Map<*, *> ?: return@mapNotNull null
                    val imdb = ((m["imdb_id"] as? String) ?: (m["id"] as? String))
                        ?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
                    val name = m["name"] as? String ?: return@mapNotNull null
                    val releaseInfo = m["releaseInfo"] as? String ?: ""
                    val mType = m["type"] as? String ?: type
                    CinemetaCatalogCandidate(imdb, name, releaseInfo, mType)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun fetchTvMazeImdbId(showName: String): String? {
        return TvMazeApi.fetchImdbIdFromTvMaze(showName)
    }

    override fun fetchCinemetaMovieRating(imdbId: String): Pair<Double?, Boolean> {
        val url = "https://v3-cinemeta.strem.io/meta/movie/$imdbId.json"
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null to true
                val body = resp.body?.string() ?: return null to true
                val root = JsonParser.parseString(body).asJsonObject
                val meta = root.getAsJsonObject("meta") ?: return null to false
                val rating = meta.get("imdbRating")?.let {
                    if (it.isJsonPrimitive) parsePositiveRating(it.asString) else null
                }
                rating to false
            }
        } catch (_: Exception) {
            null to true
        }
    }

    override fun fetchCinemetaSeriesMeta(imdbId: String): Pair<CinemetaSeriesMetaResult?, Boolean> {
        val url = "https://v3-cinemeta.strem.io/meta/series/$imdbId.json"
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null to true
                val body = resp.body?.string() ?: return null to true
                val root = JsonParser.parseString(body).asJsonObject
                val meta = root.getAsJsonObject("meta") ?: return null to false
                val overall = meta.get("imdbRating")?.let {
                    if (it.isJsonPrimitive) parsePositiveRating(it.asString) else null
                }
                val epMap = mutableMapOf<Int, MutableMap<Int, Double>>()
                val videos = meta.getAsJsonArray("videos")
                if (videos != null) {
                    for (vidEl in videos) {
                        if (!vidEl.isJsonObject) continue
                        val vid = vidEl.asJsonObject
                        val s = vid.get("season")?.takeIf { it.isJsonPrimitive }?.asInt ?: continue
                        val ep = (vid.get("episode") ?: vid.get("number"))
                            ?.takeIf { it.isJsonPrimitive }?.asInt ?: continue
                        val rEl = vid.get("rating")
                        val r = if (rEl != null && rEl.isJsonPrimitive) parsePositiveRating(rEl.asString) else null
                        if (r != null && s >= 0 && ep >= 1) {
                            epMap.getOrPut(s) { mutableMapOf() }[ep] = r
                        }
                    }
                }
                CinemetaSeriesMetaResult(overall, epMap) to false
            }
        } catch (_: Exception) {
            null to true
        }
    }

    override fun fetchOmdbMovieRating(imdbId: String, apiKey: String): Pair<Double?, Boolean> {
        if (apiKey.isBlank()) return null to false
        val url = "https://www.omdbapi.com/?i=$imdbId&apikey=${URLEncoder.encode(apiKey.trim(), "UTF-8")}"
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null to true
                val body = resp.body?.string() ?: return null to true
                val obj = JsonParser.parseString(body).asJsonObject
                if (obj.get("Response")?.asString.equals("False", ignoreCase = true)) {
                    return null to false
                }
                val r = obj.get("imdbRating")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                    parsePositiveRating(it)
                }
                r to false
            }
        } catch (_: Exception) {
            null to true
        }
    }

    override fun fetchOmdbSeasonRatings(
        imdbId: String,
        season: Int,
        apiKey: String
    ): Triple<Double?, Map<Int, Double>, Boolean> {
        if (apiKey.isBlank()) return Triple(null, emptyMap(), false)
        val keyEnc = URLEncoder.encode(apiKey.trim(), "UTF-8")
        val epUrl = "https://www.omdbapi.com/?i=$imdbId&Season=$season&apikey=$keyEnc"
        val request = Request.Builder().url(epUrl).header("User-Agent", USER_AGENT).get().build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return Triple(null, emptyMap(), true)
                val body = resp.body?.string() ?: return Triple(null, emptyMap(), true)
                val obj = JsonParser.parseString(body).asJsonObject
                if (obj.get("Response")?.asString.equals("False", ignoreCase = true)) {
                    return Triple(null, emptyMap(), false)
                }
                val epMap = mutableMapOf<Int, Double>()
                val episodes = obj.getAsJsonArray("Episodes")
                if (episodes != null) {
                    for (el in episodes) {
                        if (!el.isJsonObject) continue
                        val epObj = el.asJsonObject
                        val epNum = epObj.get("Episode")?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()
                            ?: continue
                        val r = epObj.get("imdbRating")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                            parsePositiveRating(it)
                        }
                        if (r != null) {
                            epMap[epNum] = r
                        }
                    }
                }
                val overall = fetchOmdbMovieRating(imdbId, apiKey).first
                Triple(overall, epMap, false)
            }
        } catch (_: Exception) {
            Triple(null, emptyMap(), true)
        }
    }

    private fun executeDirectImdbGet(url: String): DirectImdbHttpResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                val wafAction = resp.header("x-amzn-waf-action")
                if (resp.code != 200 || !wafAction.isNullOrBlank()) {
                    return@use DirectImdbHttpResult(ok = false, blockedByWaf = true, body = null)
                }
                val body = resp.body?.string()
                if (body.isNullOrBlank()) {
                    DirectImdbHttpResult(ok = false, blockedByWaf = false, body = null)
                } else {
                    DirectImdbHttpResult(ok = true, blockedByWaf = false, body = body)
                }
            }
        } catch (_: Exception) {
            DirectImdbHttpResult(ok = false, blockedByWaf = true, body = null)
        }
    }

    override fun fetchDirectImdbMovieHtml(imdbId: String): DirectImdbHttpResult {
        return executeDirectImdbGet("https://www.imdb.com/title/$imdbId/")
    }

    override fun fetchDirectImdbSeasonHtml(imdbId: String, season: Int): DirectImdbHttpResult {
        return executeDirectImdbGet("https://www.imdb.com/title/$imdbId/episodes/?season=$season")
    }
}

object ImdbRatingRepository {

    const val ID_CACHE_TTL_MILLIS = 30L * 24L * 60L * 60L * 1000L // 30 days
    const val RATING_CACHE_TTL_MILLIS = 3L * 24L * 60L * 60L * 1000L // 3 days

    internal fun normalizeForCompare(text: String): String {
        return text.lowercase()
            .replace("&", " and ")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun movieKey(title: String, year: String): String {
        return "${normalizeForCompare(title)}|${year.trim()}"
    }

    internal fun parseJsonLdMovieRating(html: String): Double? {
        return try {
            val doc = Jsoup.parse(html)
            for (script in doc.select("script[type=application/ld+json]")) {
                val raw = script.data().ifBlank { script.html() }.trim()
                if (raw.isEmpty()) continue
                val el = JsonParser.parseString(raw)
                val obj = if (el.isJsonObject) el.asJsonObject else continue
                val agg = obj.getAsJsonObject("aggregateRating") ?: continue
                val valEl = agg.get("ratingValue") ?: continue
                val num = if (valEl.isJsonPrimitive) {
                    if (valEl.asJsonPrimitive.isNumber) valEl.asDouble
                    else valEl.asString.trim().toDoubleOrNull()
                } else null
                if (num != null && num > 0.0 && num <= 10.0) {
                    return kotlin.math.round(num * 10.0) / 10.0
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseNextDataSeasonRatings(html: String): Pair<Double?, Map<Int, Double>> {
        val result = mutableMapOf<Int, Double>()
        var seriesOverall: Double? = null
        try {
            val doc = Jsoup.parse(html)
            val script = doc.selectFirst("script#__NEXT_DATA__") ?: return null to emptyMap()
            val raw = script.data().ifBlank { script.html() }.trim()
            if (raw.isEmpty()) return null to emptyMap()
            val root = JsonParser.parseString(raw)

            fun extractRatingFromElement(el: JsonElement?): Double? {
                if (el == null) return null
                if (el.isJsonPrimitive) {
                    val v = if (el.asJsonPrimitive.isNumber) el.asDouble else el.asString.toDoubleOrNull()
                    return v?.takeIf { it > 0.0 && it <= 10.0 }?.let { kotlin.math.round(it * 10.0) / 10.0 }
                }
                if (el.isJsonObject) {
                    val obj = el.asJsonObject
                    return extractRatingFromElement(obj.get("aggregateRating"))
                        ?: extractRatingFromElement(obj.get("rating"))
                }
                return null
            }

            fun walk(el: JsonElement) {
                when {
                    el.isJsonArray -> {
                        for (child in el.asJsonArray) walk(child)
                    }
                    el.isJsonObject -> {
                        val obj = el.asJsonObject
                        val epNum = (obj.get("episode") ?: obj.get("episodeNumber"))
                            ?.takeIf { it.isJsonPrimitive }
                            ?.let { if (it.asJsonPrimitive.isNumber) it.asInt else it.asString.toIntOrNull() }
                        val ratingVal = extractRatingFromElement(obj.get("aggregateRating"))
                            ?: extractRatingFromElement(obj.get("ratingsSummary"))

                        if (epNum != null && epNum >= 1 && ratingVal != null && !result.containsKey(epNum)) {
                            result[epNum] = ratingVal
                        } else if (seriesOverall == null &&
                            epNum == null &&
                            obj.has("titleText") &&
                            ratingVal != null
                        ) {
                            seriesOverall = ratingVal
                        }

                        for ((_, child) in obj.entrySet()) {
                            walk(child)
                        }
                    }
                }
            }
            walk(root)
        } catch (_: Exception) {
        }
        return seriesOverall to result
    }

    internal suspend fun resolveMovieImdbId(
        title: String,
        year: String,
        cacheDao: ImdbCacheDao?,
        remoteClient: ImdbRemoteClient,
        nowMillis: Long = System.currentTimeMillis()
    ): String? = withContext(Dispatchers.IO) {
        val lookupKey = "MOVIE|${movieKey(title, year)}"
        val cached = cacheDao?.getImdbId(lookupKey)
        if (cached != null && cached.expiresAt > nowMillis && cached.imdbId.startsWith("tt")) {
            return@withContext cached.imdbId
        }

        val targetNorm = normalizeForCompare(title)
        val targetYear = year.toIntOrNull()

        // 1. IMDb Suggestion API
        val suggestions = remoteClient.fetchImdbSuggestions(title)
        var bestId: String? = null
        var bestSource = ""
        if (!suggestions.isNullOrEmpty()) {
            var bestScore = Int.MIN_VALUE
            for (cand in suggestions) {
                val isMovieKind = cand.qid.equals("movie", true) ||
                    cand.qid.equals("tvMovie", true) ||
                    cand.qid.equals("video", true) ||
                    cand.qid.isBlank()
                if (!isMovieKind) continue
                val normCand = normalizeForCompare(cand.title)
                var score = 0
                if (normCand == targetNorm) score += 100
                else if (normCand.contains(targetNorm) || targetNorm.contains(normCand)) score += 30
                else continue

                if (targetYear != null && cand.year != null) {
                    val diff = abs(cand.year - targetYear)
                    when {
                        diff == 0 -> score += 80
                        diff == 1 -> score += 30
                        else -> score -= 40
                    }
                }
                if (cand.qid.equals("movie", true)) score += 20
                if (score > bestScore) {
                    bestScore = score
                    bestId = cand.imdbId
                    bestSource = "IMDB_SUGGEST"
                }
            }
        }

        // 2. Cinemeta fallback search
        if (bestId == null) {
            val cinemeta = remoteClient.searchCinemeta("movie", title)
            if (!cinemeta.isNullOrEmpty()) {
                var bestScore = Int.MIN_VALUE
                for (cand in cinemeta) {
                    val normCand = normalizeForCompare(cand.name)
                    var score = 0
                    if (normCand == targetNorm) score += 100
                    else if (normCand.contains(targetNorm) || targetNorm.contains(normCand)) score += 30
                    else continue

                    val candYear = Regex("(19|20)\\d{2}").find(cand.releaseInfo)?.value?.toIntOrNull()
                    if (targetYear != null && candYear != null) {
                        val diff = abs(candYear - targetYear)
                        when {
                            diff == 0 -> score += 80
                            diff == 1 -> score += 30
                            else -> score -= 40
                        }
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestId = cand.imdbId
                        bestSource = "CINEMETA_CATALOG"
                    }
                }
            }
        }

        if (bestId != null && bestId.startsWith("tt")) {
            cacheDao?.upsertImdbId(
                ImdbIdCacheEntity(
                    lookupKey = lookupKey,
                    mediaType = "MOVIE",
                    imdbId = bestId,
                    resolvedTitle = title,
                    year = year,
                    source = bestSource,
                    fetchedAt = nowMillis,
                    expiresAt = nowMillis + ID_CACHE_TTL_MILLIS
                )
            )
        }
        bestId
    }

    internal suspend fun resolveSeriesImdbId(
        showName: String,
        tvMazeHintId: String?,
        cacheDao: ImdbCacheDao?,
        remoteClient: ImdbRemoteClient,
        nowMillis: Long = System.currentTimeMillis()
    ): String? = withContext(Dispatchers.IO) {
        val cleanShow = ImdbTagHelper.stripImdbTags(showName)
        val lookupKey = "SERIES|${normalizeForCompare(cleanShow)}"
        val cached = cacheDao?.getImdbId(lookupKey)
        if (cached != null && cached.expiresAt > nowMillis && cached.imdbId.startsWith("tt")) {
            return@withContext cached.imdbId
        }

        var resolvedId: String? = tvMazeHintId?.takeIf { it.startsWith("tt") }
        var source = if (resolvedId != null) "TVMAZE" else ""

        val yearInName = Regex("\\b((?:19|20)\\d{2})$").find(cleanShow)?.groupValues?.get(1)?.toIntOrNull()
        val strippedShow = cleanShow.replace(Regex("\\s+(?:19|20)\\d{2}$"), "").trim()
        val targetNorm = normalizeForCompare(strippedShow)

        // 1. Cinemeta series catalog search
        if (resolvedId == null) {
            val cinemeta = remoteClient.searchCinemeta("series", strippedShow)
            if (!cinemeta.isNullOrEmpty()) {
                var bestScore = Int.MIN_VALUE
                for (cand in cinemeta) {
                    val normCand = normalizeForCompare(cand.name)
                    var score = 0
                    if (normCand == targetNorm) score += 100
                    else if (normCand.contains(targetNorm) || targetNorm.contains(normCand)) score += 30
                    else continue

                    val candYear = Regex("(19|20)\\d{2}").find(cand.releaseInfo)?.value?.toIntOrNull()
                    if (yearInName != null && candYear != null) {
                        score += if (abs(candYear - yearInName) <= 1) 80 else -40
                    }
                    if (score > bestScore) {
                        bestScore = score
                        resolvedId = cand.imdbId
                        source = "CINEMETA_CATALOG"
                    }
                }
            }
        }

        // 2. IMDb suggestion API (tvSeries / tvMiniSeries)
        if (resolvedId == null) {
            val suggestions = remoteClient.fetchImdbSuggestions(strippedShow)
            if (!suggestions.isNullOrEmpty()) {
                var bestScore = Int.MIN_VALUE
                for (cand in suggestions) {
                    if (cand.qid != "tvSeries" && cand.qid != "tvMiniSeries") continue
                    val normCand = normalizeForCompare(cand.title)
                    var score = 0
                    if (normCand == targetNorm) score += 100
                    else if (normCand.contains(targetNorm) || targetNorm.contains(normCand)) score += 30
                    else continue
                    if (yearInName != null && cand.year != null) {
                        score += if (abs(cand.year - yearInName) <= 1) 80 else -40
                    }
                    if (score > bestScore) {
                        bestScore = score
                        resolvedId = cand.imdbId
                        source = "IMDB_SUGGEST"
                    }
                }
            }
        }

        // 3. TVMaze externals.imdb lookup
        if (resolvedId == null) {
            resolvedId = remoteClient.fetchTvMazeImdbId(cleanShow)?.takeIf { it.startsWith("tt") }
            if (resolvedId != null) source = "TVMAZE"
        }

        if (resolvedId != null) {
            cacheDao?.upsertImdbId(
                ImdbIdCacheEntity(
                    lookupKey = lookupKey,
                    mediaType = "SERIES",
                    imdbId = resolvedId,
                    resolvedTitle = cleanShow,
                    year = yearInName?.toString() ?: "",
                    source = source,
                    fetchedAt = nowMillis,
                    expiresAt = nowMillis + ID_CACHE_TTL_MILLIS
                )
            )
        }
        resolvedId
    }

    suspend fun resolveBatchRatings(
        movies: List<Pair<String, String>>, // (title, year)
        tvSeasons: List<Pair<String, Int>>, // (showName, season)
        config: AppConfig,
        cacheDir: File?,
        cacheDao: ImdbCacheDao?,
        tvMazeImdbHints: Map<String, String> = emptyMap(),
        remoteClient: ImdbRemoteClient = OkHttpImdbRemoteClient,
        datasetQueryFn: ((File, DatasetLookupRequest, (String) -> Unit) -> DatasetLookupResult)? = null,
        nowMillis: Long = System.currentTimeMillis(),
        onLog: (String) -> Unit = {}
    ): BatchImdbRatings = withContext(Dispatchers.IO) {
        val wantMovies = config.moviesRatingEnabled && movies.isNotEmpty()
        val wantTv = (config.tvSeasonRatingEnabled || config.tvEpisodeRatingEnabled) && tvSeasons.isNotEmpty()
        if (!wantMovies && !wantTv) {
            return@withContext BatchImdbRatings()
        }

        val resolvedMovieRatings = mutableMapOf<String, Double>()
        val resolvedSeasonRatings = mutableMapOf<Pair<String, Int>, Double>()
        val resolvedEpisodeRatings = mutableMapOf<Pair<String, Int>, Map<Int, Double>>()
        val resolvedSeriesIds = mutableMapOf<String, String>()

        val movieIdsByKey = mutableMapOf<String, String>()
        val moviesNeedingDataset = mutableSetOf<String>()

        if (wantMovies) {
            for ((title, year) in movies.distinct()) {
                val mKey = movieKey(title, year)
                val imdbId = resolveMovieImdbId(title, year, cacheDao, remoteClient, nowMillis)
                if (imdbId == null) {
                    onLog("⚠️ Could not resolve IMDb ID for movie: $title ($year)")
                    continue
                }
                movieIdsByKey[mKey] = imdbId
                val cached = cacheDao?.getMovieRating(imdbId)
                if (cached != null && cached.expiresAt > nowMillis && cached.rating > 0.0) {
                    resolvedMovieRatings[mKey] = cached.rating
                } else {
                    moviesNeedingDataset.add(imdbId)
                }
            }
        }

        val seriesIdByShow = mutableMapOf<String, String>()
        val seasonsNeedingDataset = mutableSetOf<Pair<String, Int>>()
        val seriesIdsForDataset = mutableSetOf<String>()

        if (wantTv) {
            val uniqueShows = tvSeasons.map { it.first }.distinct()
            for (show in uniqueShows) {
                val hint = tvMazeImdbHints[show] ?: TvMazeApi.getCachedImdbId(show)
                val imdbId = resolveSeriesImdbId(show, hint, cacheDao, remoteClient, nowMillis)
                if (imdbId != null) {
                    seriesIdByShow[show] = imdbId
                    resolvedSeriesIds[show] = imdbId
                } else {
                    onLog("⚠️ Could not resolve IMDb ID for TV show: $show")
                }
            }

            for ((show, season) in tvSeasons.distinct()) {
                val imdbId = seriesIdByShow[show] ?: continue
                val cached = cacheDao?.getSeasonRating("$imdbId|$season")
                if (cached != null && cached.expiresAt > nowMillis) {
                    val epMap = RoomJsonConverters.decodeEpisodeRatingsMap(cached.episodeRatingsJson)
                    val sRating = cached.seasonRating
                        ?: ImdbDatasetManager.computeSeasonMeanRating(epMap)
                        ?: cached.overallSeriesRating
                    if (epMap.isNotEmpty()) {
                        resolvedEpisodeRatings[show to season] = epMap
                    }
                    if (sRating != null && sRating > 0.0) {
                        resolvedSeasonRatings[show to season] = sRating
                    }
                } else {
                    seasonsNeedingDataset.add(show to season)
                    seriesIdsForDataset.add(imdbId)
                }
            }
        }

        // Single batched streaming pass over official IMDb datasets
        val datasetResult = if ((moviesNeedingDataset.isNotEmpty() || seriesIdsForDataset.isNotEmpty()) && cacheDir != null) {
            val request = DatasetLookupRequest(
                movieIds = moviesNeedingDataset,
                seriesIds = seriesIdsForDataset
            )
            if (datasetQueryFn != null) {
                datasetQueryFn(cacheDir, request, onLog)
            } else {
                ImdbDatasetManager.queryBatchFromDatasets(cacheDir, request, nowMillis = nowMillis, onLog = onLog)
            }
        } else {
            DatasetLookupResult()
        }

        // Apply dataset + fallbacks for Movies
        for ((mKey, imdbId) in movieIdsByKey) {
            if (resolvedMovieRatings.containsKey(mKey)) continue
            var rating: Double? = datasetResult.movieRatings[imdbId]
            var source = if (rating != null) "IMDB_DATASET" else ""
            var transientError = false

            if (rating == null) {
                val cin = remoteClient.fetchCinemetaMovieRating(imdbId)
                transientError = transientError || cin.second
                if (cin.first != null) {
                    rating = cin.first
                    source = "CINEMETA"
                }
            }
            if (rating == null && config.omdbApiKey.isNotBlank()) {
                val omdb = remoteClient.fetchOmdbMovieRating(imdbId, config.omdbApiKey)
                transientError = transientError || omdb.second
                if (omdb.first != null) {
                    rating = omdb.first
                    source = "OMDB"
                }
            }
            if (rating == null) {
                val direct = remoteClient.fetchDirectImdbMovieHtml(imdbId)
                if (direct.blockedByWaf || !direct.ok) {
                    transientError = true
                } else if (direct.body != null) {
                    val parsed = parseJsonLdMovieRating(direct.body)
                    if (parsed != null) {
                        rating = parsed
                        source = "IMDB_DIRECT"
                    }
                }
            }

            if (rating != null && rating > 0.0) {
                val normalizedRating = kotlin.math.round(rating * 10.0) / 10.0
                resolvedMovieRatings[mKey] = normalizedRating
                cacheDao?.upsertMovieRating(
                    ImdbMovieRatingEntity(
                        imdbId = imdbId,
                        rating = normalizedRating,
                        source = source,
                        fetchedAt = nowMillis,
                        expiresAt = nowMillis + RATING_CACHE_TTL_MILLIS
                    )
                )
            } else if (transientError) {
                onLog("⚠️ IMDb movie lookup incomplete ($imdbId); skipped permanent empty cache.")
            }
        }

        // Apply dataset + fallbacks for TV Seasons & Episodes (cache Cinemeta meta per series within batch)
        val cinemetaSeriesSession = mutableMapOf<String, Pair<CinemetaSeriesMetaResult?, Boolean>>()

        for ((show, season) in seasonsNeedingDataset) {
            val imdbId = seriesIdByShow[show] ?: continue
            val epRatings = mutableMapOf<Int, Double>()
            var overallRating: Double? = datasetResult.seriesOverallRatings[imdbId]
            var source = if (overallRating != null) "IMDB_DATASET" else ""
            var hadTransientFailure = false

            datasetResult.episodeRatingsBySeries[imdbId]?.get(season)?.let { dsEps ->
                epRatings.putAll(dsEps)
                if (dsEps.isNotEmpty() && source.isEmpty()) source = "IMDB_DATASET"
            }

            // Fallback chain if season episodes or overall rating are missing
            if (epRatings.isEmpty() || overallRating == null) {
                val cinPair = cinemetaSeriesSession.getOrPut(imdbId) {
                    remoteClient.fetchCinemetaSeriesMeta(imdbId)
                }
                hadTransientFailure = hadTransientFailure || cinPair.second
                val cinMeta = cinPair.first
                if (cinMeta != null) {
                    if (overallRating == null && cinMeta.overallRating != null) {
                        overallRating = cinMeta.overallRating
                        if (source.isEmpty()) source = "CINEMETA"
                    }
                    cinMeta.episodesBySeason[season]?.forEach { (ep, r) ->
                        if (!epRatings.containsKey(ep)) {
                            epRatings[ep] = r
                            if (source.isEmpty()) source = "CINEMETA"
                        }
                    }
                }
            }

            if (epRatings.isEmpty() && config.omdbApiKey.isNotBlank()) {
                val (omdbOverall, omdbEps, omdbErr) = remoteClient.fetchOmdbSeasonRatings(
                    imdbId, season, config.omdbApiKey
                )
                hadTransientFailure = hadTransientFailure || omdbErr
                if (overallRating == null && omdbOverall != null) overallRating = omdbOverall
                for ((ep, r) in omdbEps) {
                    if (!epRatings.containsKey(ep)) {
                        epRatings[ep] = r
                        if (source.isEmpty()) source = "OMDB"
                    }
                }
            }

            if (epRatings.isEmpty()) {
                val direct = remoteClient.fetchDirectImdbSeasonHtml(imdbId, season)
                if (direct.blockedByWaf || !direct.ok) {
                    hadTransientFailure = true
                } else if (direct.body != null) {
                    val (directOverall, directEps) = parseNextDataSeasonRatings(direct.body)
                    if (overallRating == null && directOverall != null) overallRating = directOverall
                    for ((ep, r) in directEps) {
                        if (!epRatings.containsKey(ep)) {
                            epRatings[ep] = r
                            if (source.isEmpty()) source = "IMDB_DIRECT"
                        }
                    }
                }
            }

            val seasonMean = ImdbDatasetManager.computeSeasonMeanRating(epRatings) ?: overallRating
            if (epRatings.isNotEmpty()) {
                resolvedEpisodeRatings[show to season] = epRatings
            }
            if (seasonMean != null && seasonMean > 0.0) {
                resolvedSeasonRatings[show to season] = seasonMean
            }

            // Never cache empty results caused by network or WAF challenges
            val hasUsableData = epRatings.isNotEmpty() || seasonMean != null
            if (hasUsableData && !hadTransientFailure) {
                cacheDao?.upsertSeasonRating(
                    ImdbSeasonRatingEntity(
                        cacheKey = "$imdbId|$season",
                        imdbId = imdbId,
                        season = season,
                        overallSeriesRating = overallRating,
                        seasonRating = seasonMean,
                        episodeRatingsJson = RoomJsonConverters.encodeEpisodeRatingsMap(epRatings),
                        source = source.ifBlank { "MIXED" },
                        fetchedAt = nowMillis,
                        expiresAt = nowMillis + RATING_CACHE_TTL_MILLIS
                    )
                )
            }
        }

        BatchImdbRatings(
            movieRatings = resolvedMovieRatings,
            seasonRatings = resolvedSeasonRatings,
            episodeRatings = resolvedEpisodeRatings,
            seriesImdbIds = resolvedSeriesIds
        )
    }

    suspend fun clearAllCachedRatings(cacheDao: ImdbCacheDao?) {
        cacheDao?.clearMovieRatings()
        cacheDao?.clearSeasonRatings()
        cacheDao?.clearIds()
    }
}
