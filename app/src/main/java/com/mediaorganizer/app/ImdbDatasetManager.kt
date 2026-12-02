package com.mediaorganizer.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

data class ImdbDatasetState(
    val isDownloading: Boolean = false,
    val currentFile: String = "",
    val progress: Float = 0f,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val lastUpdatedMillis: Long? = null,
    val statusMessage: String = "Not downloaded yet"
)

data class DatasetLookupRequest(
    val movieIds: Set<String> = emptySet(),
    val seriesIds: Set<String> = emptySet()
)

data class DatasetLookupResult(
    val movieRatings: Map<String, Double> = emptyMap(),
    val seriesOverallRatings: Map<String, Double> = emptyMap(),
    val episodeRatingsBySeries: Map<String, Map<Int, Map<Int, Double>>> = emptyMap()
)

object ImdbDatasetManager {

    const val RATINGS_DATASET_URL = "https://datasets.imdbws.com/title.ratings.tsv.gz"
    const val EPISODE_DATASET_URL = "https://datasets.imdbws.com/title.episode.tsv.gz"
    const val RATINGS_FILENAME = "title.ratings.tsv.gz"
    const val EPISODE_FILENAME = "title.episode.tsv.gz"
    const val DEFAULT_DATASET_TTL_MILLIS = 7L * 24L * 60L * 60L * 1000L // 7 days

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val _datasetState = MutableStateFlow(ImdbDatasetState())
    val datasetState: StateFlow<ImdbDatasetState> = _datasetState.asStateFlow()

    fun datasetDir(cacheDir: File): File = File(cacheDir, "imdb_datasets")

    fun ratingsFile(cacheDir: File): File = File(datasetDir(cacheDir), RATINGS_FILENAME)

    fun episodeFile(cacheDir: File): File = File(datasetDir(cacheDir), EPISODE_FILENAME)

    fun refreshCachedStateSummary(cacheDir: File?) {
        if (cacheDir == null) return
        val ratings = ratingsFile(cacheDir)
        val episodes = episodeFile(cacheDir)
        if (isValidGzipFile(ratings) && isValidGzipFile(episodes)) {
            val oldest = minOf(ratings.lastModified(), episodes.lastModified())
            val mb = (ratings.length() + episodes.length()) / (1024.0 * 1024.0)
            _datasetState.value = _datasetState.value.copy(
                isDownloading = false,
                lastUpdatedMillis = oldest,
                statusMessage = String.format(java.util.Locale.US, "Cached (%.1f MB)", mb)
            )
        } else {
            _datasetState.value = _datasetState.value.copy(
                isDownloading = false,
                lastUpdatedMillis = null,
                statusMessage = "Not downloaded (auto-downloads on first scan)"
            )
        }
    }

    fun isValidGzipFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 18L) return false
        return try {
            FileInputStream(file).use { fis ->
                val b0 = fis.read()
                val b1 = fis.read()
                b0 == 0x1f && b1 == 0x8b
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isDatasetFresh(file: File, ttlMillis: Long, nowMillis: Long): Boolean {
        if (!isValidGzipFile(file)) return false
        return (nowMillis - file.lastModified()) <= ttlMillis
    }

    fun ensureDatasetsReady(
        cacheDir: File,
        forceRefresh: Boolean = false,
        ttlMillis: Long = DEFAULT_DATASET_TTL_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
        onLog: (String) -> Unit = {}
    ): Boolean {
        val dir = datasetDir(cacheDir)
        if (!dir.exists()) dir.mkdirs()

        val ratingsTarget = ratingsFile(cacheDir)
        val episodesTarget = episodeFile(cacheDir)

        val needRatings = forceRefresh || !isDatasetFresh(ratingsTarget, ttlMillis, nowMillis)
        val needEpisodes = forceRefresh || !isDatasetFresh(episodesTarget, ttlMillis, nowMillis)

        if (!needRatings && !needEpisodes) {
            refreshCachedStateSummary(cacheDir)
            return true
        }

        val tasks = mutableListOf<Pair<String, File>>()
        if (needRatings) tasks.add(RATINGS_DATASET_URL to ratingsTarget)
        if (needEpisodes) tasks.add(EPISODE_DATASET_URL to episodesTarget)

        var allOk = true
        for ((index, pair) in tasks.withIndex()) {
            val (url, target) = pair
            onLog("⬇️ Downloading IMDb dataset ${target.name} (${index + 1}/${tasks.size})...")
            val ok = downloadAtomically(url, target, index, tasks.size)
            if (!ok) {
                allOk = false
                // If target existed earlier and is still structurally valid, allow offline fallback
                if (!isValidGzipFile(target)) {
                    target.delete()
                }
            }
        }

        val ready = isValidGzipFile(ratingsTarget) && isValidGzipFile(episodesTarget)
        if (ready) {
            refreshCachedStateSummary(cacheDir)
            if (allOk) {
                onLog("✅ IMDb datasets ready.")
            }
        } else {
            _datasetState.value = _datasetState.value.copy(
                isDownloading = false,
                progress = 0f,
                statusMessage = "Dataset download failed (using online API fallbacks)"
            )
            onLog("⚠️ IMDb dataset unavailable; using fallback metadata sources.")
        }
        return ready
    }

    internal fun downloadAtomically(
        url: String,
        target: File,
        fileIndex: Int,
        totalFiles: Int
    ): Boolean {
        target.parentFile?.mkdirs()
        val tmpFile = File(target.parentFile, "${target.name}.tmp")
        if (tmpFile.exists()) tmpFile.delete()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "MediaOrganizer/1.0")
            .get()
            .build()

        return try {
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return false
                }
                val body = response.body ?: return false
                val contentLength = body.contentLength()
                var downloaded = 0L

                _datasetState.value = _datasetState.value.copy(
                    isDownloading = true,
                    currentFile = target.name,
                    bytesDownloaded = 0L,
                    totalBytes = contentLength,
                    progress = fileIndex.toFloat() / totalFiles.coerceAtLeast(1).toFloat(),
                    statusMessage = "Downloading ${target.name}..."
                )

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read

                            if (downloaded - lastEmit >= 128 * 1024) {
                                lastEmit = downloaded
                                val fileFrac = if (contentLength > 0L) {
                                    (downloaded.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    0.5f
                                }
                                val overall = (fileIndex.toFloat() + fileFrac) / totalFiles.coerceAtLeast(1).toFloat()
                                _datasetState.value = _datasetState.value.copy(
                                    isDownloading = true,
                                    currentFile = target.name,
                                    bytesDownloaded = downloaded,
                                    totalBytes = contentLength,
                                    progress = overall,
                                    statusMessage = String.format(
                                        java.util.Locale.US,
                                        "Downloading %s (%.1f MB)",
                                        target.name,
                                        downloaded / (1024.0 * 1024.0)
                                    )
                                )
                            }
                        }
                        output.flush()
                    }
                }

                if (!isValidGzipFile(tmpFile)) {
                    tmpFile.delete()
                    return false
                }

                try {
                    Files.move(
                        tmpFile.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Exception) {
                    Files.move(
                        tmpFile.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
                true
            }
        } catch (_: Exception) {
            false
        } finally {
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    /**
     * Streams `title.episode.tsv.gz` and `title.ratings.tsv.gz` in a single batched pass,
     * keeping memory strictly bounded to the requested movies and series.
     * Automatically deletes and re-downloads corrupt gzip files once if needed.
     */
    fun queryBatchFromDatasets(
        cacheDir: File,
        request: DatasetLookupRequest,
        ttlMillis: Long = DEFAULT_DATASET_TTL_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
        onLog: (String) -> Unit = {}
    ): DatasetLookupResult {
        if (request.movieIds.isEmpty() && request.seriesIds.isEmpty()) {
            return DatasetLookupResult()
        }
        val ready = ensureDatasetsReady(
            cacheDir = cacheDir,
            forceRefresh = false,
            ttlMillis = ttlMillis,
            nowMillis = nowMillis,
            onLog = onLog
        )
        if (!ready) return DatasetLookupResult()

        val epFile = episodeFile(cacheDir)
        val rtFile = ratingsFile(cacheDir)

        return try {
            queryGzipFiles(epFile, rtFile, request)
        } catch (e: IOException) {
            onLog("⚠️ Cached IMDb dataset corrupted (${e.message}); re-downloading...")
            epFile.delete()
            rtFile.delete()
            val recovered = ensureDatasetsReady(
                cacheDir = cacheDir,
                forceRefresh = true,
                ttlMillis = ttlMillis,
                nowMillis = nowMillis,
                onLog = onLog
            )
            if (!recovered) return DatasetLookupResult()
            try {
                queryGzipFiles(epFile, rtFile, request)
            } catch (_: Exception) {
                DatasetLookupResult()
            }
        }
    }

    fun queryGzipFiles(
        episodeGzipFile: File,
        ratingsGzipFile: File,
        request: DatasetLookupRequest
    ): DatasetLookupResult {
        val episodeMeta = if (request.seriesIds.isNotEmpty() && episodeGzipFile.exists()) {
            FileInputStream(episodeGzipFile).use { fis ->
                GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                    parseEpisodeTsvStream(gz, request.seriesIds)
                }
            }
        } else {
            emptyMap()
        }

        val allNeededTconsts = HashSet<String>(
            request.movieIds.size + request.seriesIds.size + episodeMeta.size
        )
        allNeededTconsts.addAll(request.movieIds)
        allNeededTconsts.addAll(request.seriesIds)
        allNeededTconsts.addAll(episodeMeta.keys)

        val ratingsByTconst = if (allNeededTconsts.isNotEmpty() && ratingsGzipFile.exists()) {
            FileInputStream(ratingsGzipFile).use { fis ->
                GZIPInputStream(BufferedInputStream(fis, 64 * 1024), 64 * 1024).use { gz ->
                    parseRatingsTsvStream(gz, allNeededTconsts)
                }
            }
        } else {
            emptyMap()
        }

        return assembleLookupResult(request, episodeMeta, ratingsByTconst)
    }

    internal fun assembleLookupResult(
        request: DatasetLookupRequest,
        episodeMeta: Map<String, Triple<String, Int, Int>>,
        ratingsByTconst: Map<String, Double>
    ): DatasetLookupResult {
        val movieRatings = mutableMapOf<String, Double>()
        for (id in request.movieIds) {
            ratingsByTconst[id]?.let { movieRatings[id] = it }
        }

        val seriesOverallRatings = mutableMapOf<String, Double>()
        for (id in request.seriesIds) {
            ratingsByTconst[id]?.let { seriesOverallRatings[id] = it }
        }

        val epRatingsBySeries = mutableMapOf<String, MutableMap<Int, MutableMap<Int, Double>>>()
        for ((epTconst, meta) in episodeMeta) {
            val rating = ratingsByTconst[epTconst] ?: continue
            val (parentTconst, season, episode) = meta
            epRatingsBySeries
                .getOrPut(parentTconst) { mutableMapOf() }
                .getOrPut(season) { mutableMapOf() }[episode] = rating
        }

        return DatasetLookupResult(
            movieRatings = movieRatings,
            seriesOverallRatings = seriesOverallRatings,
            episodeRatingsBySeries = epRatingsBySeries
        )
    }

    /**
     * Parses uncompressed `title.episode.tsv` lines (`tconst \t parentTconst \t seasonNumber \t episodeNumber`)
     * collecting only episodes whose `parentTconst` is in [neededSeriesIds].
     */
    fun parseEpisodeTsvStream(
        tsvStream: InputStream,
        neededSeriesIds: Set<String>
    ): Map<String, Triple<String, Int, Int>> {
        if (neededSeriesIds.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Triple<String, Int, Int>>()
        val reader = BufferedReader(InputStreamReader(tsvStream, Charsets.UTF_8), 64 * 1024)

        var isFirst = true
        while (true) {
            val line = reader.readLine() ?: break
            if (isFirst) {
                isFirst = false
                if (line.startsWith("tconst\t")) continue
            }
            val t1 = line.indexOf('\t')
            if (t1 <= 0) continue
            val t2 = line.indexOf('\t', t1 + 1)
            if (t2 <= t1 + 1) continue

            val parentTconst = line.substring(t1 + 1, t2)
            if (parentTconst !in neededSeriesIds) continue

            val t3 = line.indexOf('\t', t2 + 1)
            if (t3 <= t2 + 1) continue

            val seasonStr = line.substring(t2 + 1, t3)
            val episodeStr = line.substring(t3 + 1)
            if (seasonStr == "\\N" || episodeStr == "\\N") continue

            val season = seasonStr.toIntOrNull() ?: continue
            val episode = episodeStr.toIntOrNull() ?: continue
            if (season < 0 || episode < 0) continue

            val tconst = line.substring(0, t1)
            result[tconst] = Triple(parentTconst, season, episode)
        }
        return result
    }

    /**
     * Parses uncompressed `title.ratings.tsv` lines (`tconst \t averageRating \t numVotes`),
     * collecting only ratings for IDs in [neededTconsts].
     */
    fun parseRatingsTsvStream(
        tsvStream: InputStream,
        neededTconsts: Set<String>
    ): Map<String, Double> {
        if (neededTconsts.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Double>()
        val reader = BufferedReader(InputStreamReader(tsvStream, Charsets.UTF_8), 64 * 1024)

        var isFirst = true
        while (true) {
            val line = reader.readLine() ?: break
            if (isFirst) {
                isFirst = false
                if (line.startsWith("tconst\t")) continue
            }
            val t1 = line.indexOf('\t')
            if (t1 <= 0) continue
            val tconst = line.substring(0, t1)
            if (tconst !in neededTconsts) continue

            val t2 = line.indexOf('\t', t1 + 1)
            val ratingStr = if (t2 > t1) line.substring(t1 + 1, t2) else line.substring(t1 + 1)
            val rating = ratingStr.toDoubleOrNull() ?: continue
            if (rating > 0.0 && rating <= 10.0) {
                result[tconst] = kotlin.math.round(rating * 10.0) / 10.0
            }
        }
        return result
    }

    private fun roundToOneDecimalHalfUp(value: Double): Double {
        return java.math.BigDecimal.valueOf(value)
            .setScale(1, java.math.RoundingMode.HALF_UP)
            .toDouble()
    }

    fun computeSeasonMeanRating(episodeRatings: Map<Int, Double>): Double? {
        val valid = episodeRatings.values.filter { it > 0.0 && it <= 10.0 }
        if (valid.isEmpty()) return null
        val mean = valid.sum() / valid.size.toDouble()
        return roundToOneDecimalHalfUp(mean)
    }

    fun computeMultiEpisodeRating(
        episode: Int,
        episodeEnd: Int?,
        episodeRatings: Map<Int, Double>
    ): Double? {
        if (episodeEnd == null || episodeEnd <= episode) {
            return episodeRatings[episode]?.takeIf { it > 0.0 }
        }
        val values = (episode..episodeEnd).mapNotNull { ep ->
            episodeRatings[ep]?.takeIf { it > 0.0 && it <= 10.0 }
        }
        if (values.isEmpty()) return null
        val mean = values.sum() / values.size.toDouble()
        return roundToOneDecimalHalfUp(mean)
    }
}
