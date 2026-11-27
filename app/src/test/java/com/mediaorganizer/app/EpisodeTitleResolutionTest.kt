package com.mediaorganizer.app

import com.mediaorganizer.app.MediaScanner.MediaItem
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class EpisodeTitleResolutionTest {

    @Test
    fun resolvesShiftedSeasonEpisodesUsingFilenameTitleHints() {
        val seasonMap = mapOf(
            1 to "Stark Raving Dad",
            2 to "Mr. Lisa Goes to Washington",
            3 to "When Flanders Failed",
            4 to "Bart the Murderer",
            5 to "Homer Defined",
            6 to "Like Father Like Clown",
            7 to "Treehouse of Horror II",
            8 to "Lisa's Pony",
            9 to "Saturdays of Thunder",
            10 to "Flaming Moe's",
            11 to "Burns Verkaufen der Kraftwerk"
        )

        val files = listOf(
            "The.Simpsons.S03E01.Mr.Lisa.Goes.to.Washington.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E02.When.Flanders.Failed.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E03.Bart.the.Murderer.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E04.Homer.Defined.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E05.Like.Father.Like.Clown.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E06.Treehouse.of.Horror.II.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E07.Lisas.Pony.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E08.Saturdays.of.Thunder.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E09.Flaming.Moes.720p.10Bit.English.Msubs.MoviesMod.org.mkv",
            "The.Simpsons.S03E10.Burns.Verkaufen.der.Kraftwerk.720p.10Bit.English.Msubs.MoviesMod.org.mkv"
        )

        val items = files.map { filename ->
            val info = MediaScanner.classifyTvEpisode("The Simpsons", filename)!!
            MediaItem.TvEpisode(
                file = File(filename),
                originalName = filename,
                showName = info.showName,
                season = info.season,
                episode = info.episode,
                episodeEnd = info.episodeEnd,
                tag = info.tag,
                tags = info.tags,
                titleHint = info.titleHint
            )
        }

        val resolved = MediaTitleFetcher.resolveEpisodeTitlesForSeason(items, seasonMap)

        assertEquals("Mr. Lisa Goes to Washington", resolved[items[0]])
        assertEquals("When Flanders Failed", resolved[items[1]])
        assertEquals("Bart the Murderer", resolved[items[2]])
        assertEquals("Homer Defined", resolved[items[3]])
        assertEquals("Like Father Like Clown", resolved[items[4]])
        assertEquals("Treehouse of Horror II", resolved[items[5]])
        assertEquals("Lisa's Pony", resolved[items[6]])
        assertEquals("Saturdays of Thunder", resolved[items[7]])
        assertEquals("Flaming Moe's", resolved[items[8]])
        assertEquals("Burns Verkaufen der Kraftwerk", resolved[items[9]])
    }

    @Test
    fun resolvesUnhintedEpisodesNormallyByEpisodeNumber() {
        val seasonMap = mapOf(
            1 to "Pilot",
            2 to "Cat's in the Bag..."
        )
        val ep1 = MediaItem.TvEpisode(
            file = File("Breaking.Bad.S01E01.1080p.mkv"),
            originalName = "Breaking.Bad.S01E01.1080p.mkv",
            showName = "Breaking Bad",
            season = 1,
            episode = 1,
            episodeEnd = null,
            tag = "S01E01",
            titleHint = ""
        )
        val resolved = MediaTitleFetcher.resolveEpisodeTitlesForSeason(listOf(ep1), seasonMap)
        assertEquals("Pilot", resolved[ep1])
    }

    @Test
    fun resolvesEpisodesWithReleaseTagsAndAudioLanguagesAccurately() {
        val seasonMap = mapOf(
            1 to "Sonnie's Edge",
            2 to "Three Robots",
            3 to "The Witness",
            4 to "Suits",
            5 to "Sucker of Souls",
            6 to "When the Yogurt Took Over"
        )

        val files = listOf(
            "Love.Death.and.Robots.S01E01.Hindi.English.MoviesFlix.Cc.mkv",
            "Love.Death.and.Robots.S01E02.Hindi.English.MoviesFlix.Cc.mkv",
            "Love.Death.and.Robots.S01E03.Hindi.English.MoviesFlix.Cc.mkv",
            "Love.Death.and.Robots.S01E04.Hindi.English.MoviesFlix.Cc.mkv",
            "Love.Death.and.Robots.S01E05.Hindi.English.MoviesFlix.Cc.mkv",
            "Love.Death.and.Robots.S01E06.Hindi.English.MoviesFlix.Cc.mkv"
        )

        val items = files.map { filename ->
            val info = MediaScanner.classifyTvEpisode("Love Death and Robots", filename)!!
            assertEquals("", info.titleHint) // Language & site tokens must never be considered title hints
            MediaItem.TvEpisode(
                file = File(filename),
                originalName = filename,
                showName = info.showName,
                season = info.season,
                episode = info.episode,
                episodeEnd = info.episodeEnd,
                tag = info.tag,
                tags = info.tags,
                titleHint = info.titleHint
            )
        }

        val resolved = MediaTitleFetcher.resolveEpisodeTitlesForSeason(items, seasonMap)

        assertEquals("Sonnie's Edge", resolved[items[0]])
        assertEquals("Three Robots", resolved[items[1]])
        assertEquals("The Witness", resolved[items[2]])
        assertEquals("Suits", resolved[items[3]])
        assertEquals("Sucker of Souls", resolved[items[4]])
        assertEquals("When the Yogurt Took Over", resolved[items[5]])
    }

    @Test
    fun parsesModernWikipediaHeadingWrapperAndSeasonColumn() {
        val html = """
            <html><body>
            <div class="mw-heading mw-heading2"><h2 id="Season_3">Season 3 (1991–1992)</h2></div>
            <table class="wikitable plainrowheaders wikiepisodetable">
              <tr>
                <th>No. overall</th>
                <th>No. in season</th>
                <th>Title</th>
              </tr>
              <tr class="vevent module-episode-list-row">
                <th>36</th>
                <td>1</td>
                <td class="summary">"Stark Raving Dad"<sup class="reference">[1]</sup></td>
              </tr>
              <tr class="vevent module-episode-list-row">
                <th>37</th>
                <td>2</td>
                <td class="summary">"Mr. Lisa Goes to Washington"</td>
              </tr>
            </table>
            </body></html>
        """.trimIndent()

        val parsed = WikipediaApi.parseWikiEpisodeTables(Jsoup.parse(html))
        assertEquals("Stark Raving Dad", parsed[3]?.get(1))
        assertEquals("Mr. Lisa Goes to Washington", parsed[3]?.get(2))
    }

    @Test
    fun parsesWikipediaVolumeHeadingAndParsoidBrColumn() {
        val html = """
            <html><body>
            <section>
              <div class="mw-heading mw-heading3"><h3 id="Volume_1">Volume 1 (2019)</h3></div>
              <table class="wikitable plainrowheaders wikiepisodetable">
                <tr>
                  <th>No.<br/>overall</th>
                  <th>No.<br/>in<br/>season</th>
                  <th>Title</th>
                </tr>
                <tr class="vevent module-episode-list-row">
                  <th>1</th>
                  <td>1</td>
                  <td class="summary">"Sonnie's Edge"</td>
                </tr>
                <tr class="vevent module-episode-list-row">
                  <th>2</th>
                  <td>2</td>
                  <td class="summary">"Three Robots"</td>
                </tr>
              </table>
            </section>
            </body></html>
        """.trimIndent()

        val parsed = WikipediaApi.parseWikiEpisodeTables(Jsoup.parse(html))
        assertEquals("Sonnie's Edge", parsed[1]?.get(1))
        assertEquals("Three Robots", parsed[1]?.get(2))
    }

    @Test
    fun switchesToWikipediaOrTvMazeOtherSeasonWhenTvMazeSeasonDisagreesLikeAmericanDad() = runBlocking {
        val files = listOf(
            "American Dad! S17E01 100 Years a Solid Fool.mkv",
            "American Dad! S17E02 Downtown.mkv",
            "American Dad! S17E03 Cheek to Cheek A Stripper`s Story.mkv",
            "American Dad! S17E04 A Starboy is Born.mkv",
            "American Dad! S17E05 Tapped Out.mkv",
            "American Dad! S17E06 Brave N00b World.mkv",
            "American Dad! S17E07 Into the Woods.mkv",
            "American Dad! S17E08 One Fish, Two Fish.mkv",
            "American Dad! S17E09 Exquisite Corpses.mkv"
        )

        val items = files.map { filename ->
            val info = MediaScanner.classifyTvEpisode("American Dad!", filename)!!
            MediaItem.TvEpisode(
                file = File(filename),
                originalName = filename,
                showName = info.showName,
                season = info.season,
                episode = info.episode,
                episodeEnd = info.episodeEnd,
                tag = info.tag,
                tags = info.tags,
                titleHint = info.titleHint
            )
        }

        val tvMazeSeason16 = mapOf(
            1 to "100 Years a Solid Fool",
            2 to "Downtown",
            3 to "Cheek to Cheek: A Stripper's Story",
            4 to "A Starboy is Born",
            5 to "Tapped Out",
            6 to "Brave N00b World",
            7 to "Into the Woods",
            8 to "One Fish, Two Fish",
            9 to "Exquisite Corpses"
        )
        val tvMazeSeason17 = mapOf(
            1 to "Who Smarted?",
            2 to "Russian Doll",
            3 to "Stan Moves to Chicago",
            4 to "Shakedown Steve",
            5 to "Klaus And Rogu In Thank God For Loose Rocks: An American Dad! Adventure",
            6 to "The Wondercabinet",
            7 to "Little Bonnie Ramirez",
            8 to "Dancin' A-with My Cell",
            9 to "Mused and Abused"
        )

        // 1. Wikipedia S17 agrees with filenames while TVMaze S17 disagrees -> selects Wikipedia S17
        val providerWithWiki = object : MediaTitleFetcher.EpisodeRemoteProvider {
            override fun fetchTvMazeSeason(showName: String, season: Int): Map<Int, String> =
                if (season == 17) tvMazeSeason17 else if (season == 16) tvMazeSeason16 else emptyMap()

            override fun fetchWikipediaSeason(showName: String, season: Int): Map<Int, String> =
                if (season == 17) tvMazeSeason16 else emptyMap()

            override fun fetchAllTvMazeSeasons(showName: String): Map<Int, Map<Int, String>> =
                mapOf(16 to tvMazeSeason16, 17 to tvMazeSeason17)
        }

        val mapViaWiki = MediaTitleFetcher.getSeasonEpisodeMap(
            showName = "American Dad!",
            season = 17,
            itemsInSeason = items,
            wikiFirst = false,
            remoteProvider = providerWithWiki
        )
        val resolvedViaWiki = MediaTitleFetcher.resolveEpisodeTitlesForSeason(items, mapViaWiki)
        assertEquals("100 Years a Solid Fool", resolvedViaWiki[items[0]])
        assertEquals("Downtown", resolvedViaWiki[items[1]])
        assertEquals("Cheek to Cheek: A Stripper's Story", resolvedViaWiki[items[2]])
        assertEquals("Exquisite Corpses", resolvedViaWiki[items[8]])

        // 2. Wikipedia offline/empty -> cross-checks TVMaze Season 16 and still resolves accurately
        val providerTvMazeOnly = object : MediaTitleFetcher.EpisodeRemoteProvider {
            override fun fetchTvMazeSeason(showName: String, season: Int): Map<Int, String> =
                if (season == 17) tvMazeSeason17 else if (season == 16) tvMazeSeason16 else emptyMap()

            override fun fetchWikipediaSeason(showName: String, season: Int): Map<Int, String> = emptyMap()

            override fun fetchAllTvMazeSeasons(showName: String): Map<Int, Map<Int, String>> =
                mapOf(16 to tvMazeSeason16, 17 to tvMazeSeason17)
        }

        val mapViaAltSeason = MediaTitleFetcher.getSeasonEpisodeMap(
            showName = "American Dad!",
            season = 17,
            itemsInSeason = items,
            wikiFirst = false,
            remoteProvider = providerTvMazeOnly
        )
        val resolvedViaAltSeason = MediaTitleFetcher.resolveEpisodeTitlesForSeason(items, mapViaAltSeason)
        assertEquals("100 Years a Solid Fool", resolvedViaAltSeason[items[0]])
        assertEquals("Cheek to Cheek: A Stripper's Story", resolvedViaAltSeason[items[2]])
        assertEquals("Exquisite Corpses", resolvedViaAltSeason[items[8]])
    }

    @Test
    fun fallsBackToAlternateShowAndPreservesDistinctTitlesWhenNoSourceMatches() = runBlocking {
        val usOfficeFiles = listOf(
            "The.Office.S01E01.Pilot.mkv",
            "The.Office.S01E02.Diversity.Day.mkv",
            "The.Office.S01E03.Health.Care.mkv"
        ).map { filename ->
            val info = MediaScanner.classifyTvEpisode("The Office", filename)!!
            MediaItem.TvEpisode(
                file = File(filename),
                originalName = filename,
                showName = info.showName,
                season = info.season,
                episode = info.episode,
                episodeEnd = info.episodeEnd,
                tag = info.tag,
                tags = info.tags,
                titleHint = info.titleHint
            )
        }

        val ukSeason1 = mapOf(1 to "Downsize", 2 to "Work Experience", 3 to "The Quiz")
        val usSeason1 = mapOf(1 to "Pilot", 2 to "Diversity Day", 3 to "Health Care")

        val altShowProvider = object : MediaTitleFetcher.EpisodeRemoteProvider {
            override fun fetchTvMazeSeason(showName: String, season: Int): Map<Int, String> = ukSeason1
            override fun fetchWikipediaSeason(showName: String, season: Int): Map<Int, String> = ukSeason1
            override fun fetchAllTvMazeSeasons(showName: String): Map<Int, Map<Int, String>> = mapOf(1 to ukSeason1)
            override fun fetchAllWikipediaSeasons(showName: String): Map<Int, Map<Int, String>> = mapOf(1 to ukSeason1)
            override fun fetchAlternateTvMazeShows(showName: String): List<Pair<String, Map<Int, Map<Int, String>>>> =
                listOf("The Office (US)" to mapOf(1 to usSeason1))
        }

        val altMap = MediaTitleFetcher.getSeasonEpisodeMap(
            showName = "The Office",
            season = 1,
            itemsInSeason = usOfficeFiles,
            remoteProvider = altShowProvider
        )
        val resolvedAlt = MediaTitleFetcher.resolveEpisodeTitlesForSeason(usOfficeFiles, altMap)
        assertEquals("Pilot", resolvedAlt[usOfficeFiles[0]])
        assertEquals("Diversity Day", resolvedAlt[usOfficeFiles[1]])
        assertEquals("Health Care", resolvedAlt[usOfficeFiles[2]])

        // If even alternate lookups completely fail/disagree, never clobber distinct filename titles
        val completelyWrongMap = mapOf(1 to "Unrelated A", 2 to "Unrelated B", 3 to "Unrelated C")
        val preserved = MediaTitleFetcher.resolveEpisodeTitlesForSeason(usOfficeFiles, completelyWrongMap)
        assertEquals("Pilot", preserved[usOfficeFiles[0]])
        assertEquals("Diversity Day", preserved[usOfficeFiles[1]])
        assertEquals("Health Care", preserved[usOfficeFiles[2]])
    }
}
