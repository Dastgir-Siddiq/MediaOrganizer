package com.mediaorganizer.app

import android.content.Context
import com.mediaorganizer.app.MediaScanner.MediaItem
import com.mediaorganizer.app.data.AppDatabase
import com.mediaorganizer.app.data.ImdbCacheDao
import com.mediaorganizer.app.data.MovedFileRecordEntity
import com.mediaorganizer.app.data.OrganizeBatchEntity
import com.mediaorganizer.app.data.RoomJsonConverters
import com.mediaorganizer.app.data.SubtitleMovePair
import com.mediaorganizer.app.data.TransactionDao
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class BatchExecutionResult(
    val batchId: Long?,
    val movieCount: Int,
    val tvCount: Int,
    val skippedMovieCount: Int,
    val skippedTvCount: Int,
    val failedCount: Int,
    val elapsedMillis: Long
)

data class UndoResult(
    val batchId: Long,
    val restoredVideos: Int,
    val restoredSubtitles: Int,
    val skippedMissingOrConflict: Int,
    val errorCount: Int,
    val markedUndone: Boolean
)

object MediaBatchExecutor {

    private data class DraftItem(
        val mediaItem: MediaItem,
        val folderKey: String,
        val targetDir: File,
        val searchDirsForExisting: List<File>,
        val cleanBaseStem: String,
        val rating: Double?,
        val badge: String?,
        val seasonRating: Double?,
        val seasonFolderName: String?,
        val ext: String
    )

    private data class ExistingFolderVideo(
        val file: File,
        val cleanBaseStem: String,
        val badge: String?
    )

    private fun canonicalSafe(file: File): String {
        return try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
    }

    internal fun findMatchingSeasonFolders(showFolder: File, season: Int): List<File> {
        if (!showFolder.exists() || !showFolder.isDirectory) return emptyList()
        return showFolder.listFiles { d ->
            d.isDirectory && ImdbTagHelper.isSeasonFolderMatching(d.name, season)
        }?.toList() ?: emptyList()
    }

    private fun extractExistingVideosForPass1(
        dirs: List<File>,
        excludedCanonicalPaths: Set<String>,
        ratingEnabled: Boolean,
        badgePattern: String
    ): List<ExistingFolderVideo> {
        val seen = mutableSetOf<String>()
        val results = mutableListOf<ExistingFolderVideo>()
        for (dir in dirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles { f -> MediaScanner.isVideoFile(f) } ?: continue
            for (file in files) {
                val canon = canonicalSafe(file)
                if (canon in excludedCanonicalPaths || !seen.add(canon)) continue
                val rawStem = file.nameWithoutExtension
                val cleanBase = ImdbTagHelper.stripImdbTags(rawStem).trimEnd()
                val badge = if (ratingEnabled) {
                    val existingNumeric = ImdbTagHelper.extractExistingImdbRatingValue(rawStem)
                    if (existingNumeric != null) {
                        ImdbTagHelper.formatBadge(existingNumeric, badgePattern)
                    } else {
                        ImdbTagHelper.extractExistingImdbBadge(rawStem)
                    }
                } else {
                    null
                }
                results.add(ExistingFolderVideo(file = file, cleanBaseStem = cleanBase, badge = badge))
            }
        }
        return results
    }

    suspend fun buildPreviewItems(
        rawItems: List<MediaItem>,
        config: AppConfig,
        context: Context? = null,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
        imdbRemoteClient: ImdbRemoteClient = OkHttpImdbRemoteClient,
        datasetQueryFn: ((File, DatasetLookupRequest, (String) -> Unit) -> DatasetLookupResult)? = null,
        widthMeasurer: TextWidthMeasurer? = null,
        imdbCacheDaoOverride: ImdbCacheDao? = null,
        cacheDirOverride: File? = null
    ): List<ScanPreviewItem> {
        // Ensure every scan performs live TV title lookups without stale session state
        TvMazeApi.clearSessionCache()
        WikipediaApi.clearSessionCache()

        val resolvedEpisodeTitles = mutableMapOf<MediaItem.TvEpisode, String>()
        val tvMazeImdbHints = mutableMapOf<String, String>()

        val tvItems = rawItems.filterIsInstance<MediaItem.TvEpisode>()
        val tvGroups = tvItems.groupBy { Pair(it.showName, it.season) }
        val totalGroups = tvGroups.size.coerceAtLeast(1)
        var groupIdx = 0

        for ((key, itemsInSeason) in tvGroups) {
            val (showName, season) = key
            val episodeNumbers = mutableSetOf<Int>()
            for (item in itemsInSeason) {
                episodeNumbers.add(item.episode)
                if (item.episodeEnd != null) {
                    for (n in item.episode..item.episodeEnd) {
                        episodeNumbers.add(n)
                    }
                }
            }

            val sortedEpNums = episodeNumbers.sorted()
            onLog("Fetching titles for $showName Season $season...")
            val seasonMap = try {
                MediaTitleFetcher.getSeasonEpisodeMap(
                    showName = showName,
                    season = season,
                    episodeNumbers = sortedEpNums,
                    wikiFirst = config.wikiFirst,
                    itemsInSeason = itemsInSeason,
                    onLog = onLog
                )
            } catch (e: Exception) {
                onLog("⚠️ Could not fetch titles for $showName: ${e.message}")
                emptyMap()
            }

            TvMazeApi.getCachedImdbId(showName)?.let { imdbHint ->
                tvMazeImdbHints[showName] = imdbHint
            }

            val groupResolved = MediaTitleFetcher.resolveEpisodeTitlesForSeason(
                itemsInSeason = itemsInSeason,
                seasonMap = seasonMap,
                onLog = onLog
            )
            resolvedEpisodeTitles.putAll(groupResolved)

            groupIdx++
            onProgress(0.3f + (groupIdx.toFloat() / totalGroups.toFloat()) * 0.35f)
        }

        // Resolve movie display titles
        val movieResolvedTitles = mutableMapOf<MediaItem.Movie, String>()
        for (item in rawItems) {
            if (item is MediaItem.Movie) {
                movieResolvedTitles[item] = MovieMetadataFetcher.resolveMovieTitle(
                    parsedTitle = item.movieName,
                    year = item.year,
                    onlineLookupEnabled = config.movieLookupOnline,
                    onLog = onLog
                )
            }
        }

        onProgress(0.7f)

        // Resolve IMDb ratings cleanly in a single batched IO + dataset pass
        val movieRatingQueries = rawItems.filterIsInstance<MediaItem.Movie>().map { item ->
            (movieResolvedTitles[item] ?: item.movieName) to item.year
        }
        val tvSeasonQueries = tvGroups.keys.toList()

        val cacheDao = imdbCacheDaoOverride ?: context?.let { AppDatabase.getInstance(it).imdbCacheDao() }
        val effectiveCacheDir = cacheDirOverride ?: context?.cacheDir

        val batchRatings = if (config.moviesRatingEnabled || config.tvSeasonRatingEnabled || config.tvEpisodeRatingEnabled) {
            onLog("⭐ Fetching IMDb ratings (datasets + multi-layer fallbacks)...")
            ImdbRatingRepository.resolveBatchRatings(
                movies = movieRatingQueries,
                tvSeasons = tvSeasonQueries,
                config = config,
                cacheDir = effectiveCacheDir,
                cacheDao = cacheDao,
                tvMazeImdbHints = tvMazeImdbHints,
                remoteClient = imdbRemoteClient,
                datasetQueryFn = datasetQueryFn,
                onLog = onLog
            )
        } else {
            BatchImdbRatings()
        }

        onProgress(0.85f)

        // Pass 1 Preparation: Assemble draft entries per logical destination folder
        val drafts = mutableListOf<DraftItem>()
        val allIncomingCanonicalPaths = rawItems.map { canonicalSafe(it.file) }.toSet()

        for (item in rawItems) {
            when (item) {
                is MediaItem.Movie -> {
                    val resolvedTitle = movieResolvedTitles[item] ?: item.movieName
                    val baseStem = NamingTemplateFormatter.formatMovieBaseStem(
                        template = config.movieTemplate,
                        movieName = resolvedTitle,
                        year = item.year,
                        tags = item.tags
                    )
                    val mKey = ImdbRatingRepository.movieKey(resolvedTitle, item.year)
                    val rating = if (config.moviesRatingEnabled) batchRatings.movieRatings[mKey] else null
                    val badge = if (rating != null && rating > 0.0) {
                        ImdbTagHelper.formatBadge(rating, config.imdbBadgePattern)
                    } else null
                    val destDir = File(config.movieDir)
                    drafts.add(
                        DraftItem(
                            mediaItem = item,
                            folderKey = "MOVIE|${canonicalSafe(destDir)}",
                            targetDir = destDir,
                            searchDirsForExisting = listOf(destDir),
                            cleanBaseStem = baseStem,
                            rating = rating,
                            badge = badge,
                            seasonRating = null,
                            seasonFolderName = null,
                            ext = item.file.extension
                        )
                    )
                }
                is MediaItem.TvEpisode -> {
                    val epTitle = resolvedEpisodeTitles[item]
                    val baseStem = NamingTemplateFormatter.formatTvEpisodeBaseStem(
                        template = config.tvTemplate,
                        showName = item.showName,
                        season = item.season,
                        episode = item.episode,
                        episodeEnd = item.episodeEnd,
                        tag = item.tag,
                        episodeTitle = epTitle,
                        tags = item.tags
                    )
                    val showSeasonKey = item.showName to item.season
                    val seasonRating = if (config.tvSeasonRatingEnabled) batchRatings.seasonRatings[showSeasonKey] else null
                    val seasonFolderName = ImdbTagHelper.formatSeasonFolderName(
                        season = item.season,
                        seasonRating = seasonRating,
                        enabled = config.tvSeasonRatingEnabled,
                        pattern = config.imdbBadgePattern
                    )
                    val epRatingsMap = batchRatings.episodeRatings[showSeasonKey] ?: emptyMap()
                    val epRating = if (config.tvEpisodeRatingEnabled) {
                        ImdbDatasetManager.computeMultiEpisodeRating(item.episode, item.episodeEnd, epRatingsMap)
                    } else null
                    val badge = if (epRating != null && epRating > 0.0) {
                        ImdbTagHelper.formatBadge(epRating, config.imdbBadgePattern)
                    } else null

                    val showFolder = File(config.tvDir, item.showName)
                    val targetSeasonDir = File(showFolder, seasonFolderName)
                    val existingSeasonDirs = findMatchingSeasonFolders(showFolder, item.season)
                    val searchDirs = (existingSeasonDirs + targetSeasonDir).distinctBy { canonicalSafe(it) }

                    drafts.add(
                        DraftItem(
                            mediaItem = item,
                            folderKey = "TV|${canonicalSafe(showFolder)}|${item.season}",
                            targetDir = targetSeasonDir,
                            searchDirsForExisting = searchDirs,
                            cleanBaseStem = baseStem,
                            rating = epRating,
                            badge = badge,
                            seasonRating = seasonRating,
                            seasonFolderName = seasonFolderName,
                            ext = item.file.extension
                        )
                    )
                }
            }
        }

        // Two-pass column alignment per logical destination folder
        val alignedByDraftIndex = arrayOfNulls<AlignedEntryResult>(drafts.size)
        val indexedDraftsByFolder = drafts.withIndex().groupBy { it.value.folderKey }

        for ((_, folderGroup) in indexedDraftsByFolder) {
            val firstDraft = folderGroup.first().value
            val isMovieGroup = firstDraft.mediaItem is MediaItem.Movie
            val ratingEnabled = if (isMovieGroup) config.moviesRatingEnabled else config.tvEpisodeRatingEnabled
            val existingSearchDirs = folderGroup.flatMap { it.value.searchDirsForExisting }
                .distinctBy { canonicalSafe(it) }

            val existingVideos = extractExistingVideosForPass1(
                dirs = existingSearchDirs,
                excludedCanonicalPaths = allIncomingCanonicalPaths,
                ratingEnabled = ratingEnabled,
                badgePattern = config.imdbBadgePattern
            )

            val entries = mutableListOf<AlignmentEntry>()
            for ((draftIdx, draft) in folderGroup) {
                entries.add(
                    AlignmentEntry(
                        id = "INCOMING:$draftIdx",
                        baseStem = draft.cleanBaseStem,
                        badge = draft.badge
                    )
                )
            }
            for ((existIdx, existing) in existingVideos.withIndex()) {
                entries.add(
                    AlignmentEntry(
                        id = "EXISTING:$existIdx",
                        baseStem = existing.cleanBaseStem,
                        badge = existing.badge
                    )
                )
            }

            val alignedResults = RatingColumnAligner.alignFolderEntries(
                entries = entries,
                alignColumn = config.alignRatingsColumn,
                alignmentMode = config.alignmentMode,
                columnGap = config.ratingColumnGap,
                customMeasurer = widthMeasurer
            )

            for (res in alignedResults) {
                if (res.id.startsWith("INCOMING:")) {
                    val idx = res.id.removePrefix("INCOMING:").toInt()
                    alignedByDraftIndex[idx] = res
                }
            }
        }

        val previewList = mutableListOf<ScanPreviewItem>()
        for ((idx, draft) in drafts.withIndex()) {
            val aligned = alignedByDraftIndex[idx]
            val finalStem = aligned?.finalStem ?: draft.cleanBaseStem
            val destName = if (draft.ext.isNotBlank()) "$finalStem.${draft.ext}" else finalStem
            val destPath = File(draft.targetDir, destName).absolutePath

            previewList.add(
                ScanPreviewItem(
                    mediaItem = draft.mediaItem,
                    proposedName = destName,
                    proposedPath = destPath,
                    cleanBaseStem = draft.cleanBaseStem,
                    imdbRating = draft.rating,
                    imdbBadge = draft.badge,
                    seasonRating = draft.seasonRating,
                    seasonFolderName = draft.seasonFolderName
                )
            )

            val subNotice = if (draft.mediaItem.companionSubtitles.isNotEmpty()) {
                " (+${draft.mediaItem.companionSubtitles.size} subs)"
            } else ""
            when (draft.mediaItem) {
                is MediaItem.Movie -> onLog("Found Movie: ${draft.mediaItem.originalName}$subNotice → $destName")
                is MediaItem.TvEpisode -> {
                    val folderLabel = draft.seasonFolderName?.let { "$it/" } ?: ""
                    onLog("Found TV Episode: ${draft.mediaItem.originalName}$subNotice → $folderLabel$destName")
                }
            }
        }

        onProgress(1f)
        return previewList
    }

    private fun remapPath(file: File, dirRemap: Map<String, String>): File {
        if (dirRemap.isEmpty()) return file
        val canon = canonicalSafe(file)
        for ((oldPrefix, newPrefix) in dirRemap) {
            if (canon == oldPrefix) return File(newPrefix)
            if (canon.startsWith("$oldPrefix${File.separator}")) {
                val rel = canon.removePrefix("$oldPrefix${File.separator}")
                return File(newPrefix, rel)
            }
        }
        return file
    }

    internal data class TrackedMovedRecord(
        val record: MovedFileRecordEntity,
        val subtitleSourceByCurrentNewPath: MutableMap<String, String>
    )

    suspend fun executeBatch(
        items: List<ScanPreviewItem>,
        transactionDao: TransactionDao?,
        config: AppConfig? = null,
        widthMeasurer: TextWidthMeasurer? = null,
        onItemUpdated: (Int, ScanPreviewItem) -> Unit = { _, _ -> },
        onLog: (String) -> Unit = {}
    ): BatchExecutionResult {
        val startTime = System.currentTimeMillis()
        var movieCount = 0
        var tvCount = 0
        var skippedMovieCount = 0
        var skippedTvCount = 0
        var failedCount = 0

        val trackedRecords = mutableListOf<TrackedMovedRecord>()
        val dirRemap = mutableMapOf<String, String>()
        val touchedDestFolders = linkedMapOf<String, Pair<File, Boolean>>() // canon -> (dir, isMovieFolder)
        val cleanupEmptySourceDirs = mutableSetOf<File>()

        // Step A: Reconcile existing TV season folder names (e.g. "01" <-> "01 [★ IMDb - 8.8]")
        val tvSeasonTargets = items.filter {
            it.isSelected && it.status == RenameStatus.PENDING && it.mediaItem is MediaItem.TvEpisode
        }.groupBy {
            val ep = it.mediaItem as MediaItem.TvEpisode
            val targetDir = File(it.proposedPath).parentFile
            Triple(targetDir?.parentFile, ep.season, targetDir)
        }

        for ((key, _) in tvSeasonTargets) {
            val (showDir, season, targetSeasonDir) = key
            if (showDir == null || targetSeasonDir == null || !showDir.exists()) continue
            val existingMatching = findMatchingSeasonFolders(showDir, season)
            for (oldDir in existingMatching) {
                val oldCanon = canonicalSafe(oldDir)
                val targetCanon = canonicalSafe(targetSeasonDir)
                if (oldCanon != targetCanon) {
                    if (!targetSeasonDir.exists()) {
                        try {
                            Files.move(oldDir.toPath(), targetSeasonDir.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            dirRemap[oldCanon] = canonicalSafe(targetSeasonDir)
                            onLog("📁 Renamed season folder: ${oldDir.name} → ${targetSeasonDir.name}")
                        } catch (_: Exception) {
                            cleanupEmptySourceDirs.add(oldDir)
                        }
                    } else {
                        cleanupEmptySourceDirs.add(oldDir)
                    }
                }
            }
        }

        // Step B: Move/rename selected items & companion subtitles
        for (i in items.indices) {
            val previewItem = items[i]
            if (!previewItem.isSelected || previewItem.status != RenameStatus.PENDING) {
                continue
            }

            val sourceFile = remapPath(previewItem.mediaItem.file, dirRemap)
            val destFile = File(previewItem.proposedPath)
            val isMovie = previewItem.mediaItem is MediaItem.Movie

            destFile.parentFile?.let { destParent ->
                touchedDestFolders[canonicalSafe(destParent)] = destParent to isMovie
            }

            if (canonicalSafe(sourceFile) == canonicalSafe(destFile)) {
                onItemUpdated(i, previewItem.copy(status = RenameStatus.SUCCESS))
                if (isMovie) movieCount++ else tvCount++
                onLog("ℹ️ Already up to date: ${destFile.name}")
                continue
            }

            if (!sourceFile.exists()) {
                val failed = previewItem.copy(
                    status = RenameStatus.FAILED,
                    errorMessage = "Source file does not exist"
                )
                onItemUpdated(i, failed)
                failedCount++
                onLog("❌ Failed: Source file not found: ${previewItem.mediaItem.originalName}")
                continue
            }

            if (destFile.exists()) {
                val skipped = previewItem.copy(
                    status = RenameStatus.FAILED,
                    errorMessage = "Destination file already exists"
                )
                onItemUpdated(i, skipped)
                if (isMovie) skippedMovieCount++ else skippedTvCount++
                onLog("⚠️ Skipped: Destination already exists: ${previewItem.proposedName}")
                continue
            }

            try {
                sourceFile.parentFile?.let { srcParent ->
                    if (!isMovie && canonicalSafe(srcParent) != canonicalSafe(destFile.parentFile ?: srcParent)) {
                        cleanupEmptySourceDirs.add(srcParent)
                    }
                }
                destFile.parentFile?.mkdirs()
                moveFileSafely(sourceFile, destFile)

                val movedSubs = mutableListOf<SubtitleMovePair>()
                val subOrigByNewPath = mutableMapOf<String, String>()
                val usedNames = mutableSetOf<String>()
                val existingSubs = destFile.parentFile
                    ?.listFiles { f -> MediaScanner.isSubtitleFile(f) }
                    ?.map { it.name }
                    ?: emptyList()
                usedNames.addAll(existingSubs)

                for (rawSubFile in previewItem.mediaItem.companionSubtitles) {
                    val subFile = remapPath(rawSubFile, dirRemap)
                    if (subFile.exists()) {
                        val subDestName = computeSubtitleDestName(subFile, previewItem.proposedName, usedNames)
                        usedNames.add(subDestName)
                        val subDestFile = File(destFile.parentFile, subDestName)
                        if (!subDestFile.exists()) {
                            try {
                                val oldSubPath = rawSubFile.absolutePath
                                moveFileSafely(subFile, subDestFile)
                                movedSubs.add(SubtitleMovePair(oldPath = oldSubPath, newPath = subDestFile.absolutePath))
                                subOrigByNewPath[canonicalSafe(subDestFile)] = oldSubPath
                                onLog("   📄 Subtitle moved: ${subFile.name} → $subDestName")
                            } catch (subEx: Exception) {
                                onLog("   ⚠️ Subtitle move error: ${subEx.message}")
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                val record = MovedFileRecordEntity(
                    batchId = 0L,
                    oldPath = previewItem.mediaItem.file.absolutePath,
                    newPath = destFile.absolutePath,
                    movedSubtitlePairsJson = RoomJsonConverters.encodeSubtitlePairs(movedSubs),
                    mediaType = if (isMovie) "MOVIE" else "TV",
                    timestamp = now
                )
                trackedRecords.add(TrackedMovedRecord(record, subOrigByNewPath))

                onItemUpdated(i, previewItem.copy(status = RenameStatus.SUCCESS))
                if (isMovie) movieCount++ else tvCount++
                onLog("✅ Moved: ${previewItem.mediaItem.originalName} → ${previewItem.proposedName}")
            } catch (e: Exception) {
                failedCount++
                onItemUpdated(
                    i,
                    previewItem.copy(
                        status = RenameStatus.FAILED,
                        errorMessage = e.message
                    )
                )
                onLog("❌ Error moving ${previewItem.mediaItem.originalName}: ${e.message}")
            }
        }

        // Remove any old season folders that are now empty after in-place reorganization
        for (dir in cleanupEmptySourceDirs) {
            if (dir.exists() && dir.isDirectory && (dir.listFiles()?.isEmpty() == true)) {
                dir.delete()
            }
        }

        // Step C: Re-align all files (newly moved + pre-existing) & strip disabled badges per touched destination folder
        if (config != null) {
            for ((_, folderInfo) in touchedDestFolders) {
                val (destDir, isMovieFolder) = folderInfo
                realignDestinationFolder(
                    destDir = destDir,
                    isMovieFolder = isMovieFolder,
                    config = config,
                    widthMeasurer = widthMeasurer,
                    trackedRecords = trackedRecords,
                    onLog = onLog
                )
            }
        }

        val recordedMoves = trackedRecords.map { it.record }
        var batchId: Long? = null
        if (recordedMoves.isNotEmpty() && transactionDao != null) {
            val batch = OrganizeBatchEntity(
                timestamp = System.currentTimeMillis(),
                totalFiles = recordedMoves.size,
                movieCount = movieCount,
                tvCount = tvCount
            )
            batchId = transactionDao.insertBatchWithRecords(batch, recordedMoves)
            onLog("💾 Saved Batch #$batchId (${recordedMoves.size} files) to Undo History.")
        }

        val elapsedMillis = System.currentTimeMillis() - startTime
        return BatchExecutionResult(
            batchId = batchId,
            movieCount = movieCount,
            tvCount = tvCount,
            skippedMovieCount = skippedMovieCount,
            skippedTvCount = skippedTvCount,
            failedCount = failedCount,
            elapsedMillis = elapsedMillis
        )
    }

    /**
     * Re-aligns existing files (and their companion subtitles) inside [destDir] without re-fetching metadata.
     * Also cleanly removes old IMDb rating badges if the corresponding rating toggle was turned OFF.
     */
    internal fun realignDestinationFolder(
        destDir: File,
        isMovieFolder: Boolean,
        config: AppConfig,
        widthMeasurer: TextWidthMeasurer?,
        trackedRecords: MutableList<TrackedMovedRecord>,
        onLog: (String) -> Unit
    ) {
        if (!destDir.exists() || !destDir.isDirectory) return
        val videoFiles = destDir.listFiles { f -> MediaScanner.isVideoFile(f) }?.sortedBy { it.name.lowercase() }
            ?: return
        if (videoFiles.isEmpty()) return

        val ratingEnabled = if (isMovieFolder) config.moviesRatingEnabled else config.tvEpisodeRatingEnabled
        val entries = videoFiles.mapIndexed { idx, file ->
            val rawStem = file.nameWithoutExtension
            val stripped = ImdbTagHelper.stripImdbTags(rawStem).trimEnd()
            val badge = if (ratingEnabled) {
                val numeric = ImdbTagHelper.extractExistingImdbRatingValue(rawStem)
                if (numeric != null) {
                    ImdbTagHelper.formatBadge(numeric, config.imdbBadgePattern)
                } else {
                    ImdbTagHelper.extractExistingImdbBadge(rawStem)
                }
            } else {
                null
            }
            AlignmentEntry(id = idx.toString(), baseStem = stripped, badge = badge)
        }

        val alignedResults = RatingColumnAligner.alignFolderEntries(
            entries = entries,
            alignColumn = config.alignRatingsColumn,
            alignmentMode = config.alignmentMode,
            columnGap = config.ratingColumnGap,
            customMeasurer = widthMeasurer
        )

        for (idx in videoFiles.indices) {
            val file = videoFiles[idx]
            val aligned = alignedResults[idx]
            val ext = file.extension
            val targetName = if (ext.isNotBlank()) "${aligned.finalStem}.$ext" else aligned.finalStem
            if (targetName == file.name) continue

            val targetFile = File(destDir, targetName)
            if (targetFile.exists()) continue

            // Discover companion subtitles for this video BEFORE moving it
            val companionSubs = SubtitleHelper.findCompanionSubtitlesAdv(file, emptyList())
                .filter { canonicalSafe(it.parentFile ?: destDir) == canonicalSafe(destDir) }

            try {
                val oldFilePath = file.absolutePath
                val oldFileCanon = canonicalSafe(file)
                moveFileSafely(file, targetFile)
                onLog("📐 Re-aligned: ${file.name} → $targetName")

                val usedSubNames = destDir.listFiles { f -> MediaScanner.isSubtitleFile(f) }
                    ?.map { it.name }
                    ?.toMutableSet() ?: mutableSetOf()

                val realignedSubPairs = mutableListOf<SubtitleMovePair>()
                for (subFile in companionSubs) {
                    if (!subFile.exists()) continue
                    val oldSubPath = subFile.absolutePath
                    val oldSubCanon = canonicalSafe(subFile)
                    usedSubNames.remove(subFile.name)
                    val newSubName = SubtitleHelper.subtitleDestinationName(
                        baseStem = aligned.finalStem,
                        subtitlePath = subFile.absolutePath,
                        usedNames = usedSubNames
                    )
                    usedSubNames.add(newSubName)
                    if (newSubName == subFile.name) continue
                    val newSubFile = File(destDir, newSubName)
                    if (!newSubFile.exists()) {
                        moveFileSafely(subFile, newSubFile)
                        realignedSubPairs.add(SubtitleMovePair(oldPath = oldSubPath, newPath = newSubFile.absolutePath))
                        onLog("   📄 Subtitle re-aligned: ${subFile.name} → $newSubName")

                        // Update existing tracked record if this subtitle was just moved in Step B
                        trackedRecords.firstOrNull { tr ->
                            tr.subtitleSourceByCurrentNewPath.containsKey(oldSubCanon)
                        }?.let { tr ->
                            val origOld = tr.subtitleSourceByCurrentNewPath.remove(oldSubCanon)!!
                            tr.subtitleSourceByCurrentNewPath[canonicalSafe(newSubFile)] = origOld
                        }
                    }
                }

                // If this video was moved in Step B of this same batch, update its record directly for clean 1-step Undo
                val existingTrackedIdx = trackedRecords.indexOfFirst { canonicalSafe(File(it.record.newPath)) == oldFileCanon }
                if (existingTrackedIdx >= 0) {
                    val tracked = trackedRecords[existingTrackedIdx]
                    val currentSubs = RoomJsonConverters.decodeSubtitlePairs(tracked.record.movedSubtitlePairsJson)
                        .toMutableList()
                    for (pair in realignedSubPairs) {
                        val subIdx = currentSubs.indexOfFirst { canonicalSafe(File(it.newPath)) == canonicalSafe(File(pair.oldPath)) }
                        if (subIdx >= 0) {
                            currentSubs[subIdx] = currentSubs[subIdx].copy(newPath = pair.newPath)
                        } else {
                            currentSubs.add(pair)
                        }
                    }
                    trackedRecords[existingTrackedIdx] = tracked.copy(
                        record = tracked.record.copy(
                            newPath = targetFile.absolutePath,
                            movedSubtitlePairsJson = RoomJsonConverters.encodeSubtitlePairs(currentSubs)
                        )
                    )
                } else {
                    trackedRecords.add(
                        TrackedMovedRecord(
                            record = MovedFileRecordEntity(
                                batchId = 0L,
                                oldPath = oldFilePath,
                                newPath = targetFile.absolutePath,
                                movedSubtitlePairsJson = RoomJsonConverters.encodeSubtitlePairs(realignedSubPairs),
                                mediaType = if (isMovieFolder) "MOVIE" else "TV",
                                timestamp = System.currentTimeMillis()
                            ),
                            subtitleSourceByCurrentNewPath = realignedSubPairs.associate {
                                canonicalSafe(File(it.newPath)) to it.oldPath
                            }.toMutableMap()
                        )
                    )
                }
            } catch (e: Exception) {
                onLog("⚠️ Re-align error for ${file.name}: ${e.message}")
            }
        }
    }

    suspend fun undoBatch(
        batchId: Long,
        transactionDao: TransactionDao,
        movieDir: String,
        tvDir: String,
        onLog: (String) -> Unit = {}
    ): UndoResult {
        val batchWithRecords = transactionDao.getBatchById(batchId)
            ?: return UndoResult(batchId, 0, 0, 0, 1, false)

        if (batchWithRecords.batch.isUndone) {
            onLog("ℹ️ Batch #$batchId was already undone.")
            return UndoResult(batchId, 0, 0, 0, 0, true)
        }

        onLog("↩️ UNDOING BATCH #$batchId (${batchWithRecords.records.size} files)...")

        var restoredVideos = 0
        var restoredSubs = 0
        var skipped = 0
        var errors = 0

        val movieStopDir = File(movieDir)
        val tvStopDir = File(tvDir)

        for (record in batchWithRecords.records.asReversed()) {
            val currentFile = File(record.newPath)
            val originalFile = File(record.oldPath)

            if (!currentFile.exists()) {
                skipped++
                onLog("⚠️ Skipped undo (moved file missing): ${currentFile.name}")
            } else if (originalFile.exists()) {
                skipped++
                onLog("⚠️ Skipped undo (original path already occupied): ${originalFile.name}")
            } else {
                try {
                    val destParent = currentFile.parentFile
                    originalFile.parentFile?.mkdirs()
                    moveFileSafely(currentFile, originalFile)
                    restoredVideos++
                    onLog("↩️ Restored: ${currentFile.name} → ${originalFile.absolutePath}")

                    if (destParent != null) {
                        val stopAt = if (record.mediaType == "TV") tvStopDir else movieStopDir
                        cleanupEmptyDestinationParents(destParent, stopAt)
                    }
                } catch (e: Exception) {
                    errors++
                    onLog("❌ Failed to undo ${currentFile.name}: ${e.message}")
                }
            }

            val subtitlePairs = RoomJsonConverters.decodeSubtitlePairs(record.movedSubtitlePairsJson)
            for (pair in subtitlePairs) {
                val subCurrent = File(pair.newPath)
                val subOriginal = File(pair.oldPath)
                if (!subCurrent.exists() || subOriginal.exists()) {
                    continue
                }
                try {
                    val subDestParent = subCurrent.parentFile
                    subOriginal.parentFile?.mkdirs()
                    moveFileSafely(subCurrent, subOriginal)
                    restoredSubs++
                    onLog("   ↩️ Restored subtitle: ${subCurrent.name} → ${subOriginal.name}")
                    if (subDestParent != null) {
                        val stopAt = if (record.mediaType == "TV") tvStopDir else movieStopDir
                        cleanupEmptyDestinationParents(subDestParent, stopAt)
                    }
                } catch (e: Exception) {
                    errors++
                    onLog("   ⚠️ Failed to restore subtitle ${subCurrent.name}: ${e.message}")
                }
            }
        }

        val shouldMarkUndone = errors == 0
        if (shouldMarkUndone) {
            transactionDao.markBatchUndone(batchId, System.currentTimeMillis())
        }

        onLog("🎉 Undo complete for Batch #$batchId: $restoredVideos videos, $restoredSubs subtitles restored ($skipped skipped, $errors errors).")

        return UndoResult(
            batchId = batchId,
            restoredVideos = restoredVideos,
            restoredSubtitles = restoredSubs,
            skippedMissingOrConflict = skipped,
            errorCount = errors,
            markedUndone = shouldMarkUndone
        )
    }

    internal fun moveFileSafely(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            // Fallback across mount boundaries (e.g. internal storage <-> SD card)
            source.inputStream().use { input ->
                destination.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (destination.length() != source.length()) {
                destination.delete()
                throw IOException("Cross-volume copy verification failed for ${source.name}", e)
            }
            if (!source.delete()) {
                throw IOException("Copied to destination but could not delete source ${source.absolutePath}")
            }
        }
    }

    private fun computeSubtitleDestName(subFile: File, proposedName: String, usedNames: Set<String>): String {
        val extIndex = proposedName.lastIndexOf('.')
        val baseStem = if (extIndex > 0) proposedName.substring(0, extIndex) else proposedName
        return SubtitleHelper.subtitleDestinationName(baseStem, subFile.absolutePath, usedNames)
    }

    private fun cleanupEmptyDestinationParents(dir: File, stopAt: File) {
        var current: File? = dir
        val stopCanonical = canonicalSafe(stopAt)

        while (current != null && current.exists()) {
            val currentCanonical = canonicalSafe(current)
            if (currentCanonical == stopCanonical || !currentCanonical.startsWith("$stopCanonical${File.separator}")) {
                break
            }
            val children = current.listFiles()
            if (children != null && children.isEmpty()) {
                if (!current.delete()) break
            } else {
                break
            }
            current = current.parentFile
        }
    }
}
