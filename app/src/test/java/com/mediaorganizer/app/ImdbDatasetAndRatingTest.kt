package com.mediaorganizer.app

import com.mediaorganizer.app.data.ImdbCacheDao
import com.mediaorganizer.app.data.ImdbIdCacheEntity
import com.mediaorganizer.app.data.ImdbMovieRatingEntity
import com.mediaorganizer.app.data.ImdbSeasonRatingEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

class ImdbDatasetAndRatingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeImdbCacheDao : ImdbCacheDao {
        val ids = mutableMapOf<String, ImdbIdCacheEntity>()
        val movieRatings = mutableMapOf<String, ImdbMovieRatingEntity>()
        val seasonRatings = mutableMapOf<String, ImdbSeasonRatingEntity>()

        override suspend fun getImdbId(lookupKey: String): ImdbIdCacheEntity? = ids[lookupKey]
        override suspend fun upsertImdbId(entity: ImdbIdCacheEntity) {
            ids[entity.lookupKey] = entity
        }
        override suspend fun getMovieRating(imdbId: String): ImdbMovieRatingEntity? = movieRatings[imdbId]
        override suspend fun upsertMovieRating(entity: ImdbMovieRatingEntity) {
            movieRatings[entity.imdbId] = entity
        }
        override suspend fun getSeasonRating(cacheKey: String): ImdbSeasonRatingEntity? = seasonRatings[cacheKey]
        override suspend fun upsertSeasonRating(entity: ImdbSeasonRatingEntity) {
            seasonRatings[entity.cacheKey] = entity
        }
        override suspend fun clearIds() = ids.clear()
        override suspend fun clearMovieRatings() = movieRatings.clear()
        override suspend fun clearSeasonRatings() = seasonRatings.clear()
    }

    private fun writeGzipTsv(file: File, lines: List<String>) {
        file.parentFile?.mkdirs()
        GZIPOutputStream(FileOutputStream(file)).bufferedWriter(Charsets.UTF_8).use { writer ->
            lines.forEach {
                writer.write(it)
                writer.newLine()
            }
        }
    }

    @Test
    fun parsesImdbEpisodeAndRatingsGzipStreamsInSingleBatchedPass() {
        val cacheDir = tempFolder.newFolder("cache")
        val epFile = ImdbDatasetManager.episodeFile(cacheDir)
        val ratingsFile = ImdbDatasetManager.ratingsFile(cacheDir)

        writeGzipTsv(
            epFile,
            listOf(
                "tconst\tparentTconst\tseasonNumber\tepisodeNumber",
                "tt1001\ttt0903747\t1\t1",
                "tt1002\ttt0903747\t1\t2",
                "tt1003\ttt0903747\t1\t3",
                "tt1004\ttt0903747\t2\t1",
                "tt1005\ttt0903747\t\\N\t\\N",
                "tt9991\ttt9999999\t1\t1" // unrelated show should not be retained
            )
        )

        writeGzipTsv(
            ratingsFile,
            listOf(
                "tconst\taverageRating\tnumVotes",
                "tt1375666\t8.8\t2500000",
                "tt0903747\t9.5\t2100000",
                "tt1001\t9.0\t45000",
                "tt1002\t8.6\t38000",
                "tt1003\t8.8\t36000",
                "tt1004\t8.7\t31000",
                "tt9991\t5.1\t500"
            )
        )

        val result = ImdbDatasetManager.queryBatchFromDatasets(
            cacheDir = cacheDir,
            request = DatasetLookupRequest(
                movieIds = setOf("tt1375666"),
                seriesIds = setOf("tt0903747")
            )
        )

        assertEquals(8.8, result.movieRatings["tt1375666"]!!, 0.01)
        assertEquals(9.5, result.seriesOverallRatings["tt0903747"]!!, 0.01)
        val s1 = result.episodeRatingsBySeries["tt0903747"]?.get(1)
        assertEquals(mapOf(1 to 9.0, 2 to 8.6, 3 to 8.8), s1)
        assertNull(result.episodeRatingsBySeries["tt9999999"])
    }

    @Test
    fun computesSeasonMeanAndMultiEpisodeAveragesAccurately() {
        val seasonEpisodes = mapOf(1 to 8.0, 2 to 9.0, 3 to 8.7)
        // (8.0 + 9.0 + 8.7) / 3 = 8.5666... -> 8.6
        assertEquals(8.6, ImdbDatasetManager.computeSeasonMeanRating(seasonEpisodes)!!, 0.01)
        assertNull(ImdbDatasetManager.computeSeasonMeanRating(mapOf(1 to 0.0)))

        // Multi-episode average: E01=9.0, E02=8.7 -> 8.85 -> 8.9
        val epMap = mapOf(1 to 9.0, 2 to 8.7, 3 to 8.2)
        assertEquals(8.9, ImdbDatasetManager.computeMultiEpisodeRating(1, 2, epMap)!!, 0.01)
        assertEquals(8.2, ImdbDatasetManager.computeMultiEpisodeRating(3, null, epMap)!!, 0.01)
    }

    @Test
    fun resolvesIdsFallsBackCleanlyAndDoesNotCacheWafOrTransientFailures() = runBlocking {
        val dao = FakeImdbCacheDao()
        val cacheDir = tempFolder.newFolder("empty_cache")

        val jsonLdHtml = """
            <html><head>
            <script type="application/ld+json">
              {"@type":"Movie","name":"Fallback Film","aggregateRating":{"ratingValue":"7.9"}}
            </script>
            </head></html>
        """.trimIndent()

        val nextDataHtml = """
            <html><body>
            <script id="__NEXT_DATA__" type="application/json">
              {"props":{"pageProps":{"episodes":[{"episode":1,"aggregateRating":8.4},{"episode":2,"aggregateRating":8.6}]}}}
            </script>
            </body></html>
        """.trimIndent()

        var directMovieResult = DirectImdbHttpResult(ok = false, blockedByWaf = true, body = null)

        val mockRemote = object : ImdbRemoteClient {
            override fun fetchImdbSuggestions(query: String): List<ImdbSuggestCandidate>? {
                return when {
                    query.contains("blocked", true) -> listOf(ImdbSuggestCandidate("tt7770001", "Blocked Film", "movie", 2023))
                    query.contains("direct", true) -> listOf(ImdbSuggestCandidate("tt7770002", "Direct Film", "movie", 2023))
                    else -> emptyList()
                }
            }

            override fun searchCinemeta(type: String, query: String): List<CinemetaCatalogCandidate>? {
                return if (type == "series") {
                    listOf(CinemetaCatalogCandidate("tt8880001", "Next Show", "2022", "series"))
                } else emptyList()
            }

            override fun fetchTvMazeImdbId(showName: String): String? = null
            override fun fetchCinemetaMovieRating(imdbId: String): Pair<Double?, Boolean> = null to false
            override fun fetchCinemetaSeriesMeta(imdbId: String): Pair<CinemetaSeriesMetaResult?, Boolean> = null to false
            override fun fetchOmdbMovieRating(imdbId: String, apiKey: String): Pair<Double?, Boolean> = null to false
            override fun fetchOmdbSeasonRatings(imdbId: String, season: Int, apiKey: String): Triple<Double?, Map<Int, Double>, Boolean> =
                Triple(null, emptyMap(), false)

            override fun fetchDirectImdbMovieHtml(imdbId: String): DirectImdbHttpResult {
                return if (imdbId == "tt7770001") directMovieResult
                else DirectImdbHttpResult(ok = true, blockedByWaf = false, body = jsonLdHtml)
            }

            override fun fetchDirectImdbSeasonHtml(imdbId: String, season: Int): DirectImdbHttpResult {
                return DirectImdbHttpResult(ok = true, blockedByWaf = false, body = nextDataHtml)
            }
        }

        // WAF blocked movie must NOT cache empty rating; Direct JSON-LD + __NEXT_DATA__ must work cleanly
        val ratings = ImdbRatingRepository.resolveBatchRatings(
            movies = listOf("Blocked Film" to "2023", "Direct Film" to "2023"),
            tvSeasons = listOf("Next Show" to 1),
            config = AppConfig(),
            cacheDir = cacheDir,
            cacheDao = dao,
            remoteClient = mockRemote,
            datasetQueryFn = { _, _, _ -> DatasetLookupResult() }
        )

        assertNull(ratings.movieRatings[ImdbRatingRepository.movieKey("Blocked Film", "2023")])
        assertNull("WAF error must not be cached permanently", dao.getMovieRating("tt7770001"))

        assertEquals(7.9, ratings.movieRatings[ImdbRatingRepository.movieKey("Direct Film", "2023")]!!, 0.01)
        assertEquals(7.9, dao.getMovieRating("tt7770002")?.rating!!, 0.01)

        // Season average of E01(8.4) & E02(8.6) = 8.5
        assertEquals(8.5, ratings.seasonRatings["Next Show" to 1]!!, 0.01)
        assertEquals(8.4, ratings.episodeRatings["Next Show" to 1]?.get(1)!!, 0.01)
        assertTrue(dao.getSeasonRating("tt8880001|1") != null)
    }
}
