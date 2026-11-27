package com.mediaorganizer.app

import com.mediaorganizer.app.data.CachedMovieEntity
import com.mediaorganizer.app.data.CachedShowEpisodesEntity
import com.mediaorganizer.app.data.MetadataCacheDao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class OfflineMetadataCacheTest {

    private class FakeMetadataCacheDao : MetadataCacheDao {
        private val shows = mutableMapOf<String, CachedShowEpisodesEntity>()
        private val movies = mutableMapOf<String, CachedMovieEntity>()

        override suspend fun getShowEpisodes(cacheKey: String): CachedShowEpisodesEntity? = shows[cacheKey]

        override suspend fun upsertShowEpisodes(entity: CachedShowEpisodesEntity) {
            shows[entity.cacheKey] = entity
        }

        override suspend fun getMovie(lookupKey: String): CachedMovieEntity? = movies[lookupKey]

        override suspend fun upsertMovie(entity: CachedMovieEntity) {
            movies[entity.lookupKey] = entity
        }

        override suspend fun getCachedShowCount(): Int = shows.size
        override suspend fun getCachedMovieCount(): Int = movies.size
        override suspend fun deleteExpiredShows(now: Long) {
            shows.entries.removeIf { it.value.expiresAt < now }
        }
        override suspend fun deleteExpiredMovies(now: Long) {
            movies.entries.removeIf { it.value.expiresAt < now }
        }
        override suspend fun clearAllShows() = shows.clear()
        override suspend fun clearAllMovies() = movies.clear()
    }

    @Test
    fun alwaysFetchesEpisodeTitlesLiveOnlineWithoutRoomCache() = runBlocking {
        val dao = FakeMetadataCacheDao()
        var remoteCalls = 0

        val provider = object : MediaTitleFetcher.EpisodeRemoteProvider {
            override fun fetchTvMazeSeason(showName: String, season: Int): Map<Int, String> {
                remoteCalls++
                return mapOf(1 to "Good News About Hell", 2 to "Half Loop")
            }

            override fun fetchWikipediaSeason(showName: String, season: Int): Map<Int, String> {
                return emptyMap()
            }
        }

        // 1. First fetch
        val first = MediaTitleFetcher.getEpisodeTitles(
            showName = "Severance",
            season = 1,
            episodeNumbers = listOf(1, 2),
            cacheDao = dao,
            remoteProvider = provider
        )
        assertEquals(mapOf(1 to "Good News About Hell", 2 to "Half Loop"), first)
        assertEquals(1, remoteCalls)
        assertEquals(0, dao.getCachedShowCount()) // Does not store to Room cache

        // 2. Second fetch performs live online fetch directly, no cache hit
        val second = MediaTitleFetcher.getEpisodeTitles(
            showName = "Severance",
            season = 1,
            episodeNumbers = listOf(1, 2),
            cacheDao = dao,
            remoteProvider = provider
        )
        assertEquals(first, second)
        assertEquals(2, remoteCalls)
        assertEquals(0, dao.getCachedShowCount())
    }

    @Test
    fun alwaysFetchesMovieLookupsLiveOnlineWithoutRoomCache() = runBlocking {
        val dao = FakeMetadataCacheDao()
        var lookups = 0

        val movieProvider = object : MovieMetadataFetcher.MovieRemoteProvider {
            override fun lookupMovieTitle(title: String, year: String): String? {
                lookups++
                return "Spider-Man"
            }
        }

        val first = MovieMetadataFetcher.resolveMovieTitle(
            parsedTitle = "Spider Man",
            year = "2002",
            onlineLookupEnabled = true,
            cacheDao = dao,
            remoteProvider = movieProvider
        )
        assertEquals("Spider-Man", first)
        assertEquals(1, lookups)
        assertEquals(0, dao.getCachedMovieCount())

        val second = MovieMetadataFetcher.resolveMovieTitle(
            parsedTitle = "Spider Man",
            year = "2002",
            onlineLookupEnabled = true,
            cacheDao = dao,
            remoteProvider = movieProvider
        )
        assertEquals("Spider-Man", second)
        assertEquals(2, lookups)
        assertEquals(0, dao.getCachedMovieCount())
    }
}
