package com.mediaorganizer.app

import com.mediaorganizer.app.MediaScanner.MediaItem
import com.mediaorganizer.app.data.BatchWithRecords
import com.mediaorganizer.app.data.MovedFileRecordEntity
import com.mediaorganizer.app.data.OrganizeBatchEntity
import com.mediaorganizer.app.data.TransactionDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImdbAlignmentAndNamingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeTxDao : TransactionDao {
        private var nextId = 1L
        val batches = mutableListOf<OrganizeBatchEntity>()
        val records = mutableListOf<MovedFileRecordEntity>()
        private val flow = MutableStateFlow<List<BatchWithRecords>>(emptyList())

        override suspend fun insertBatch(batch: OrganizeBatchEntity): Long {
            val b = batch.copy(id = nextId++)
            batches.add(b)
            return b.id
        }
        override suspend fun insertRecords(records: List<MovedFileRecordEntity>) {
            this.records.addAll(records)
        }
        override fun getAllBatchesFlow(): Flow<List<BatchWithRecords>> = flow
        override suspend fun getAllBatches(): List<BatchWithRecords> = emptyList()
        override suspend fun getLatestActiveBatch(): BatchWithRecords? = null
        override suspend fun getBatchById(batchId: Long): BatchWithRecords? = null
        override suspend fun markBatchUndone(batchId: Long, undoneAt: Long) {}
        override suspend fun deleteBatch(batchId: Long) {}
        override suspend fun clearAllHistory() {}
    }

    @Test
    fun stripsExistingImdbTagsBeforeClassifyingMoviesAndInferringShowFolderNames() {
        val m1 = MediaScanner.classifyMovie("Inception (2010)    [★ IMDb - 8.8].mkv")
        assertNotNull(m1)
        assertEquals("Inception", m1!!.movieName)
        assertEquals("2010", m1.year)

        val m2 = MediaScanner.classifyMovie("Movie Name (2024) 【IMDb 8.2】.mkv")
        assertNotNull(m2)
        assertEquals("Movie Name", m2!!.movieName)
        assertEquals("2024", m2.year)

        val root = tempFolder.newFolder("Library")
        val showDir = File(root, "Breaking Bad [★ IMDb - 9.5]").apply { mkdirs() }
        val seasonDir = File(showDir, "01 [★ IMDb - 8.8]").apply { mkdirs() }
        val epFile = File(seasonDir, "S01E01 - Pilot    [★ IMDb - 9.0].mkv").apply { writeText("v") }

        val scanned = MediaScanner.scanDirectory(root)
        assertEquals(1, scanned.size)
        val ep = scanned[0] as MediaItem.TvEpisode
        assertEquals("Breaking Bad", ep.showName)
        assertEquals(1, ep.season)
        assertEquals(1, ep.episode)
        assertEquals("Pilot", ep.titleHint)
        assertTrue(epFile.exists())
    }

    @Test
    fun preservesLanguageAndModifierSubtitleSuffixesWhenSynchronizingWithAlignedStem() {
        val alignedStem = "Movie Name (2024)      [★ IMDb - 8.2]"
        val used = emptySet<String>()

        assertEquals(
            "$alignedStem.en.forced.srt",
            SubtitleHelper.subtitleDestinationName(alignedStem, "/tmp/Movie.2024.en.forced.srt", used)
        )
        assertEquals(
            "$alignedStem.en.sdh.srt",
            SubtitleHelper.subtitleDestinationName(alignedStem, "/tmp/Movie.2024.eng.sdh.srt", used)
        )
        assertEquals(
            "$alignedStem.hi.srt",
            SubtitleHelper.subtitleDestinationName(alignedStem, "/tmp/Movie.2024.hi.srt", used)
        )
        assertEquals(
            "$alignedStem.en.hi.srt",
            SubtitleHelper.subtitleDestinationName(alignedStem, "/tmp/Movie.2024.en.hi.srt", used)
        )
    }

    @Test
    fun twoPassColumnAlignmentWorksInMonospaceAndProportionalModesAndCapsAt240Bytes() {
        // 1. Monospace alignment: shorter titles padded to align '[★ IMDb - ...]' in exact column
        val monoAligned = RatingColumnAligner.alignFolderEntries(
            entries = listOf(
                AlignmentEntry("1", "Short (2020)", "[★ IMDb - 8.1]"),
                AlignmentEntry("2", "Much Longer Movie (2022)", "[★ IMDb - 7.9]")
            ),
            alignColumn = true,
            alignmentMode = AlignmentMode.MONOSPACE,
            columnGap = 4
        )
        val col1 = monoAligned[0].finalStem.indexOf("[★")
        val col2 = monoAligned[1].finalStem.indexOf("[★")
        assertEquals(col1, col2)
        assertEquals(4, monoAligned[1].paddingSpaces) // Longest keeps exact column gap = 4

        // 2. Proportional measurement alignment: narrow "iiiiiiiiii" vs wide "WWWWWWWWWW"
        val propMeasurer = TextWidthMeasurer { text ->
            var sum = 0f
            for (c in text) {
                sum += when (c) {
                    'i' -> 3f
                    'W' -> 12f
                    ' ' -> 4f
                    else -> 8f
                }
            }
            sum
        }
        val propAligned = RatingColumnAligner.alignFolderEntries(
            entries = listOf(
                AlignmentEntry("1", "iiiiiiiiii", "[★ IMDb - 8.0]"), // width 30
                AlignmentEntry("2", "WWWWWWWWWW", "[★ IMDb - 8.5]")  // width 120
            ),
            alignColumn = true,
            alignmentMode = AlignmentMode.PROPORTIONAL,
            columnGap = 4,
            customMeasurer = propMeasurer
        )
        // round((120 - 30) / 4) + 4 = 23 + 4 = 27 spaces
        assertEquals(27, propAligned[0].paddingSpaces)
        assertEquals(4, propAligned[1].paddingSpaces)

        // 3. 240-byte UTF-8 stem safety cap with multi-byte badge "★" and UTF-8 title chars
        val hugeTitle = "É".repeat(130) // 260 bytes in UTF-8
        val capped = RatingColumnAligner.alignFolderEntries(
            entries = listOf(AlignmentEntry("1", hugeTitle, "[★ IMDb - 9.1]")),
            alignColumn = true,
            alignmentMode = AlignmentMode.MONOSPACE,
            columnGap = 4
        )
        val stemBytes = capped[0].finalStem.toByteArray(Charsets.UTF_8).size
        assertTrue("Stem bytes ($stemBytes) must be <= 240", stemBytes <= 240)
        assertTrue(capped[0].finalStem.endsWith("[★ IMDb - 9.1]"))
    }

    @Test
    fun realignsExistingMoviesAndRemovesBadgesCleanlyWhenToggledOff() = runBlocking {
        val downloadDir = tempFolder.newFolder("Download")
        val movieDir = tempFolder.newFolder("Movies")
        val tvDir = tempFolder.newFolder("TV")
        val cacheDir = tempFolder.newFolder("Cache")

        // Existing movie + subtitle already in Movies folder with tighter alignment
        val existingMovie = File(movieDir, "Up (2009)    [★ IMDb - 8.3].mkv").apply { writeText("old-movie") }
        val existingSub = File(movieDir, "Up (2009)    [★ IMDb - 8.3].en.forced.srt").apply { writeText("old-sub") }

        // Incoming wider movie in Download folder
        File(downloadDir, "Everything.Everywhere.All.at.Once.2022.1080p.mkv").apply { writeText("new-movie") }
        File(downloadDir, "Everything.Everywhere.All.at.Once.2022.1080p.en.forced.srt").apply { writeText("new-sub") }

        val fakeRemote = object : ImdbRemoteClient {
            override fun fetchImdbSuggestions(query: String): List<ImdbSuggestCandidate>? =
                listOf(ImdbSuggestCandidate("tt6710474", "Everything Everywhere All at Once", "movie", 2022))
            override fun searchCinemeta(type: String, query: String): List<CinemetaCatalogCandidate>? = emptyList()
            override fun fetchTvMazeImdbId(showName: String): String? = null
            override fun fetchCinemetaMovieRating(imdbId: String): Pair<Double?, Boolean> =
                (if (imdbId == "tt6710474") 7.8 else null) to false
            override fun fetchCinemetaSeriesMeta(imdbId: String): Pair<CinemetaSeriesMetaResult?, Boolean> = null to false
            override fun fetchOmdbMovieRating(imdbId: String, apiKey: String): Pair<Double?, Boolean> = null to false
            override fun fetchOmdbSeasonRatings(imdbId: String, season: Int, apiKey: String): Triple<Double?, Map<Int, Double>, Boolean> =
                Triple(null, emptyMap(), false)
            override fun fetchDirectImdbMovieHtml(imdbId: String) = DirectImdbHttpResult(false, false, null)
            override fun fetchDirectImdbSeasonHtml(imdbId: String, season: Int) = DirectImdbHttpResult(false, false, null)
        }

        val configOn = AppConfig(
            basePath = downloadDir.absolutePath,
            movieDir = movieDir.absolutePath,
            tvDir = tvDir.absolutePath,
            moviesRatingEnabled = true,
            alignRatingsColumn = true,
            alignmentMode = AlignmentMode.MONOSPACE,
            ratingColumnGap = 4
        )

        val scanned = MediaScanner.scanDirectory(downloadDir)
        val preview = MediaBatchExecutor.buildPreviewItems(
            rawItems = scanned,
            config = configOn,
            imdbRemoteClient = fakeRemote,
            datasetQueryFn = { _, _, _ -> DatasetLookupResult() },
            cacheDirOverride = cacheDir
        )

        assertEquals(1, preview.size)
        assertEquals("Everything Everywhere All at Once (2022)    [★ IMDb - 7.8].mkv", preview[0].proposedName)

        val txDao = FakeTxDao()
        MediaBatchExecutor.executeBatch(items = preview, transactionDao = txDao, config = configOn)

        // Pre-existing "Up (2009)" AND its ".en.forced.srt" must now be re-aligned to the same column as the wider movie!
        assertFalse(existingMovie.exists())
        assertFalse(existingSub.exists())
        val expectedUpName = "Up (2009)" + " ".repeat(35) + "[★ IMDb - 8.3].mkv"
        val realignedUp = File(movieDir, expectedUpName)
        val realignedUpSub = File(movieDir, expectedUpName.removeSuffix(".mkv") + ".en.forced.srt")
        assertTrue("Expected re-aligned Up file in Movies dir: ${movieDir.list()?.toList()}", realignedUp.exists())
        assertTrue(realignedUpSub.exists())

        val movedNew = File(movieDir, "Everything Everywhere All at Once (2022)    [★ IMDb - 7.8].mkv")
        assertTrue(movedNew.exists())
        assertEquals(movedNew.name.indexOf("[★"), realignedUp.name.indexOf("[★"))

        // Now turn moviesRatingEnabled OFF and re-run on movieDir -> old IMDb badges stripped cleanly!
        val configOff = configOn.copy(basePath = movieDir.absolutePath, moviesRatingEnabled = false)
        val rescanOff = MediaScanner.scanDirectory(movieDir)
        val previewOff = MediaBatchExecutor.buildPreviewItems(
            rawItems = rescanOff,
            config = configOff,
            imdbRemoteClient = fakeRemote,
            datasetQueryFn = { _, _, _ -> DatasetLookupResult() },
            cacheDirOverride = cacheDir
        )
        MediaBatchExecutor.executeBatch(items = previewOff, transactionDao = txDao, config = configOff)

        assertTrue(File(movieDir, "Up (2009).mkv").exists())
        assertTrue(File(movieDir, "Up (2009).en.forced.srt").exists())
        assertTrue(File(movieDir, "Everything Everywhere All at Once (2022).mkv").exists())
        assertTrue(File(movieDir, "Everything Everywhere All at Once (2022).en.forced.srt").exists())
    }

    @Test
    fun tvSeasonFolderAndEpisodeRatingsFormatAndStripCleanlyWhenToggledOff() = runBlocking {
        val downloadDir = tempFolder.newFolder("DownloadTv")
        val movieDir = tempFolder.newFolder("MoviesTv")
        val tvDir = tempFolder.newFolder("TVRoot")
        val cacheDir = tempFolder.newFolder("CacheTv")

        File(downloadDir, "Severance.S01E01.Good.News.About.Hell.1080p.mkv").writeText("e1")
        File(downloadDir, "Severance.S01E01.Good.News.About.Hell.1080p.en.forced.srt").writeText("s1")
        File(downloadDir, "Severance.S01E02.Half.Loop.1080p.mkv").writeText("e2")

        val fakeRemote = object : ImdbRemoteClient {
            override fun fetchImdbSuggestions(query: String) =
                listOf(ImdbSuggestCandidate("tt11280740", "Severance", "tvSeries", 2022))
            override fun searchCinemeta(type: String, query: String): List<CinemetaCatalogCandidate>? = emptyList()
            override fun fetchTvMazeImdbId(showName: String): String = "tt11280740"
            override fun fetchCinemetaMovieRating(imdbId: String): Pair<Double?, Boolean> = null to false
            override fun fetchCinemetaSeriesMeta(imdbId: String): Pair<CinemetaSeriesMetaResult?, Boolean> {
                return CinemetaSeriesMetaResult(
                    overallRating = 8.7,
                    episodesBySeason = mapOf(1 to mapOf(1 to 8.4, 2 to 8.1, 3 to 9.0))
                ) to false
            }
            override fun fetchOmdbMovieRating(imdbId: String, apiKey: String): Pair<Double?, Boolean> = null to false
            override fun fetchOmdbSeasonRatings(imdbId: String, season: Int, apiKey: String): Triple<Double?, Map<Int, Double>, Boolean> =
                Triple(null, emptyMap(), false)
            override fun fetchDirectImdbMovieHtml(imdbId: String) = DirectImdbHttpResult(false, false, null)
            override fun fetchDirectImdbSeasonHtml(imdbId: String, season: Int) = DirectImdbHttpResult(false, false, null)
        }

        val configOn = AppConfig(
            basePath = downloadDir.absolutePath,
            movieDir = movieDir.absolutePath,
            tvDir = tvDir.absolutePath,
            tvSeasonRatingEnabled = true,
            tvEpisodeRatingEnabled = true,
            alignRatingsColumn = true,
            alignmentMode = AlignmentMode.MONOSPACE,
            ratingColumnGap = 4
        )

        val rawItems = MediaScanner.scanDirectory(downloadDir)
        val previewOn = MediaBatchExecutor.buildPreviewItems(
            rawItems = rawItems,
            config = configOn,
            imdbRemoteClient = fakeRemote,
            datasetQueryFn = { _, _, _ -> DatasetLookupResult() },
            cacheDirOverride = cacheDir
        )

        // Mean of all 3 season 1 episodes (8.4 + 8.1 + 9.0) / 3 = 8.5 -> Folder "01 [★ IMDb - 8.5]"
        assertEquals(2, previewOn.size)
        val ep1Preview = previewOn.first { (it.mediaItem as MediaItem.TvEpisode).episode == 1 }
        val ep2Preview = previewOn.first { (it.mediaItem as MediaItem.TvEpisode).episode == 2 }
        assertEquals("01 [★ IMDb - 8.5]", ep1Preview.seasonFolderName)
        assertTrue(ep1Preview.proposedName.endsWith("[★ IMDb - 8.4].mkv"))
        assertFalse(ep1Preview.proposedName.contains("8.5")) // Never repeat season rating inside episode filename
        assertTrue(ep2Preview.proposedName.endsWith("[★ IMDb - 8.1].mkv"))
        assertEquals(ep1Preview.proposedName.indexOf("[★"), ep2Preview.proposedName.indexOf("[★"))

        val txDao = FakeTxDao()
        MediaBatchExecutor.executeBatch(items = previewOn, transactionDao = txDao, config = configOn)

        val ratedSeasonDir = File(File(tvDir, "Severance"), "01 [★ IMDb - 8.5]")
        assertTrue(ratedSeasonDir.exists())
        assertTrue(File(ratedSeasonDir, ep1Preview.proposedName).exists())
        assertTrue(File(ratedSeasonDir, ep1Preview.proposedName.removeSuffix(".mkv") + ".en.forced.srt").exists())

        // Now turn BOTH TV season and TV episode ratings OFF and re-run on TVRoot
        val configOff = configOn.copy(
            basePath = tvDir.absolutePath,
            tvSeasonRatingEnabled = false,
            tvEpisodeRatingEnabled = false
        )
        val rescanTv = MediaScanner.scanDirectory(tvDir)
        val previewOff = MediaBatchExecutor.buildPreviewItems(
            rawItems = rescanTv,
            config = configOff,
            imdbRemoteClient = fakeRemote,
            datasetQueryFn = { _, _, _ -> DatasetLookupResult() },
            cacheDirOverride = cacheDir
        )
        MediaBatchExecutor.executeBatch(items = previewOff, transactionDao = txDao, config = configOff)

        val cleanSeasonDir = File(File(tvDir, "Severance"), "01")
        assertTrue(cleanSeasonDir.exists())
        assertFalse(ratedSeasonDir.exists())
        assertTrue(File(cleanSeasonDir, "Severance S01E01 - Good News About Hell.mkv").exists())
        assertTrue(File(cleanSeasonDir, "Severance S01E01 - Good News About Hell.en.forced.srt").exists())
        assertTrue(File(cleanSeasonDir, "Severance S01E02 - Half Loop.mkv").exists())
    }
}
