package com.winktv.domain.scan

import com.winktv.data.db.ArtistEntity
import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.SongArtistEntity
import com.winktv.data.db.SongEntity
import com.winktv.data.db.StorageVolumeEntity
import com.winktv.data.storage.StorageRoot
import com.winktv.data.storage.StorageVolumeProvider
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.ParseFormat
import com.winktv.domain.parser.ParsedSongName
import com.winktv.domain.parser.SongIdHasher
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class ScanSummary(
    val scannedFiles: Int,
    val changedFiles: Int,
    val skippedFiles: Int,
    val inaccessibleDirectories: Int,
    val failedFiles: Int,
    val permissionGranted: Boolean = true,
    val skippedDuplicateFiles: Int = 0
)

data class ScanOptions(
    val excludedPaths: Set<String> = emptySet(),
    val removeUnavailableFromQueue: Boolean = false,
    val forceRefresh: Boolean = false
)

/** Windows 增量曲庫掃描器：支援多本機資料夾與 USB 隨身碟加歌／自動去重／側掛歌詞與伴唱偵測。 */
class MediaLibraryScanner(
    private val database: KtvDatabase,
    private val parser: FileNameParser,
    private val volumeProvider: StorageVolumeProvider
) {
    suspend fun scanAll(options: ScanOptions = ScanOptions()): ScanSummary = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            val roots = volumeProvider.mountedRoots().sortedBy { it.removable }
            val targets = roots.map { it to listOf(it.root) }
            scanGroupedRoots(
                targets = targets,
                options = options,
                reconcileUnmounted = true,
                allowUnseenUnavailable = true,
                allMountedVolumeIds = roots.map { it.volumeId }.toSet()
            )
        }
    }

    suspend fun deactivateRemovableVolumes(removeUnavailableFromQueue: Boolean) = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            database.withTransaction {
                database.songDao().markAllRemovableUnavailable()
                database.storageVolumeDao().markAllRemovableUnmounted()
                if (removeUnavailableFromQueue) {
                    database.queueDao().removeUnavailableEntries()
                } else {
                    database.queueDao().markUnavailableEntries()
                }
            }
        }
    }

    /**
     * 掃描所有本機設定的曲庫資料夾（預設 Songs / Imported ＋使用者新增的資料夾）。
     * 若帶入 deactivateRemovable = true，僅將先前的 USB 歌曲停用（available = 0），
     * 不刪除資料列，保留收藏、已唱歷史與待播紀錄。
     */
    suspend fun scanLocal(
        options: ScanOptions = ScanOptions(),
        deactivateRemovable: Boolean = false
    ): ScanSummary = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            if (deactivateRemovable) {
                database.withTransaction {
                    database.songDao().markAllRemovableUnavailable()
                    database.storageVolumeDao().markAllRemovableUnmounted()
                    if (options.removeUnavailableFromQueue) {
                        database.queueDao().removeUnavailableEntries()
                    } else {
                        database.queueDao().markUnavailableEntries()
                    }
                }
            }
            val roots = volumeProvider.mountedRoots()
            val localTargets = roots.filter { !it.removable }.map { it to listOf(it.root) }
            val mountedIds = if (deactivateRemovable) {
                roots.filter { !it.removable }.map { it.volumeId }.toSet()
            } else {
                roots.map { it.volumeId }.toSet()
            }
            val summary = scanGroupedRoots(
                targets = localTargets,
                options = options,
                reconcileUnmounted = true,
                allowUnseenUnavailable = true,
                allMountedVolumeIds = mountedIds
            )
            if (!deactivateRemovable) {
                reconcileRemovableDuplicatesWithLocalLocked()
            }
            summary
        }
    }

    /** 僅掃描目前掛載的可移動 USB 隨身碟，並自動排除與本機重複的曲目。 */
    suspend fun scanRemovable(options: ScanOptions = ScanOptions()): ScanSummary = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            val roots = volumeProvider.mountedRoots()
            val removableTargets = roots.filter { it.removable }.map { it to listOf(it.root) }
            scanGroupedRoots(
                targets = removableTargets,
                options = options,
                reconcileUnmounted = true,
                allowUnseenUnavailable = true,
                allMountedVolumeIds = roots.map { it.volumeId }.toSet()
            )
        }
    }

    /** 掃描使用者指定的隨身碟／外接資料夾（不寫入本機永久資料夾設定，並自動略過與本機重複曲目）。 */
    suspend fun scanRemovableDirectory(
        directory: File,
        options: ScanOptions = ScanOptions()
    ): ScanSummary = withContext(Dispatchers.IO) {
        val targetDir = File(canonical(directory))
        require(targetDir.isDirectory && targetDir.canRead()) {
            "找不到或無法讀取指定資料夾：${directory.absolutePath}"
        }
        database.scanMutex.withLock {
            val wantedKey = normalizePathKey(targetDir)
            val roots = volumeProvider.mountedRoots()
            val matchedRoot = roots.filter { root ->
                val rk = normalizePathKey(root.root)
                wantedKey == rk || wantedKey.startsWith("$rk/")
            }.maxByOrNull { it.root.absolutePath.length }

            val targetStorage = matchedRoot ?: StorageRoot(
                volumeId = "usb:${stableId(wantedKey).take(16)}",
                root = targetDir,
                label = "USB 資料夾 (${targetDir.name.ifBlank { targetDir.absolutePath }})",
                removable = true,
                mounted = true
            )
            val fullRoot = normalizePathKey(targetStorage.root) == wantedKey
            scanGroupedRoots(
                targets = listOf(targetStorage to listOf(targetDir)),
                options = options,
                reconcileUnmounted = false,
                allowUnseenUnavailable = fullRoot,
                allMountedVolumeIds = (roots.map { it.volumeId } + targetStorage.volumeId).toSet()
            )
        }
    }

    suspend fun syncMountStatus(path: String?) = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext
        database.scanMutex.withLock {
            val cleanAbsolute = File(path).absolutePath.trimEnd('\\', '/')
            val cleanCanonical = canonical(File(path))
            val dao = database.storageVolumeDao()
            val volume = dao.findContainingPath(cleanCanonical) ?: dao.findContainingPath(cleanAbsolute) ?: return@withLock
            dao.setMounted(volume.volumeId, true)
        }
    }

    suspend fun scanPath(path: String, options: ScanOptions = ScanOptions()): ScanSummary = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            val wanted = canonical(File(path))
            val wantedLower = wanted.lowercase(Locale.ROOT)
            val root = volumeProvider.mountedRoots().firstOrNull {
                val rootPath = canonical(it.root).lowercase(Locale.ROOT)
                wantedLower == rootPath || wantedLower.startsWith(rootPath + File.separator)
            }
            if (root == null) {
                ScanSummary(0, 0, 0, 0, 1)
            } else {
                val startDir = File(wanted).takeIf { it.isDirectory } ?: root.root
                val fullVolume = canonical(startDir).equals(canonical(root.root), ignoreCase = true)
                scanGroupedRoots(
                    targets = listOf(root to listOf(startDir)),
                    options = options,
                    reconcileUnmounted = false,
                    allowUnseenUnavailable = fullVolume
                )
            }
        }
    }

    suspend fun markUnmounted(path: String, removeQueueItems: Boolean = false) = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            val cleanAbsolute = File(path).absolutePath.trimEnd('\\', '/')
            val cleanCanonical = canonical(File(path))
            val dao = database.storageVolumeDao()
            val volume = dao.findContainingPath(cleanCanonical)
                ?: dao.findContainingPath(cleanAbsolute)
                ?: dao.all().firstOrNull {
                    matchesUnmountedVolumeName(cleanAbsolute, it.rootPath, it.removable)
                }
                ?: return@withLock
            markVolumeUnmounted(volume.volumeId, removeQueueItems)
        }
    }

    private suspend fun markVolumeUnmounted(volumeId: String, removeQueueItems: Boolean) {
        database.withTransaction {
            database.storageVolumeDao().setMounted(volumeId, false)
            database.songDao().markVolumeUnavailable(volumeId)
            if (removeQueueItems) database.queueDao().removeVolumeSongs(volumeId)
            else database.queueDao().markVolumeUnavailable(volumeId)
        }
    }

    suspend fun reconcileRemovableDuplicatesWithLocal(): Int = withContext(Dispatchers.IO) {
        database.scanMutex.withLock {
            reconcileRemovableDuplicatesWithLocalLocked()
        }
    }

    private suspend fun reconcileRemovableDuplicatesWithLocalLocked(): Int {
        val songDao = database.songDao()
        val localByIdentity = songDao.listAvailableLocalFileIdentities()
            .associate { fileIdentity(it.fileName, it.sizeBytes) to it.id }
        if (localByIdentity.isEmpty()) return 0
        val removableRows = songDao.listAvailableRemovableFileIdentities()
        val duplicates = removableRows.mapNotNull { row ->
            val localId = localByIdentity[fileIdentity(row.fileName, row.sizeBytes)] ?: return@mapNotNull null
            row.id to localId
        }
        if (duplicates.isEmpty()) return 0
        database.withTransaction {
            val queueDao = database.queueDao()
            val favoriteDao = database.favoriteDao()
            for ((usbSongId, localSongId) in duplicates) {
                queueDao.migrateSongId(usbSongId, localSongId)
                favoriteDao.copyFavoriteToSong(usbSongId, localSongId)
                favoriteDao.delete(usbSongId)
                songDao.markUnavailable(usbSongId)
            }
        }
        return duplicates.size
    }

    private suspend fun scanGroupedRoots(
        targets: List<Pair<StorageRoot, List<File>>>,
        options: ScanOptions,
        reconcileUnmounted: Boolean,
        allowUnseenUnavailable: Boolean,
        allMountedVolumeIds: Set<String> = targets.map { it.first.volumeId }.toSet()
    ): ScanSummary {
        var scanned = 0
        var changed = 0
        var skipped = 0
        var skippedDuplicates = 0
        var inaccessible = 0
        var failed = 0
        val excluded = options.excludedPaths.map { normalizePathKey(File(it)) }.toSet()
        val now = System.currentTimeMillis()
        val mountedVolumeIds = HashSet<String>(allMountedVolumeIds)

        for ((storage, startDirs) in targets) {
            mountedVolumeIds.add(storage.volumeId)
            val inaccessibleBefore = inaccessible
            val rootPath = canonical(storage.root)
            val rootKey = normalizePathKey(storage.root)
            val scanId = nextScanId(now + scanned + 1)
            val localIdentities: Set<String> = if (storage.removable) {
                database.songDao().listAvailableLocalFileIdentities()
                    .mapTo(HashSet()) { fileIdentity(it.fileName, it.sizeBytes) }
            } else {
                emptySet()
            }
            database.storageVolumeDao().save(
                StorageVolumeEntity(storage.volumeId, rootPath, storage.label, storage.removable, true, null)
            )
            val visitedDirs = HashSet<String>()
            val stack = java.util.ArrayDeque<File>()
            val pendingSeenIds = ArrayList<String>(SEEN_BATCH_SIZE)
            val pendingWrites = ArrayList<PendingSongWrite>(WRITE_BATCH_SIZE)
            startDirs.forEach { dir -> if (dir.isDirectory) stack.add(dir) }
            while (!stack.isEmpty()) {
                val directory = stack.removeLast()
                val directoryKey = normalizePathKey(directory)
                if (!visitedDirs.add(directoryKey)) continue
                if (isExcluded(directoryKey, rootKey, excluded)) { skipped++; continue }
                val children = try { directory.listFiles() } catch (_: SecurityException) { null }
                if (children == null) { inaccessible++; continue }
                val siblingsByLowerName = HashMap<String, File>(children.size)
                val videoStems = HashSet<String>()
                for (child in children) {
                    if (child.isFile) {
                        val lower = child.name.lowercaseCompat()
                        siblingsByLowerName[lower] = child
                        if (isVideo(lower)) {
                            videoStems.add(child.nameWithoutExtension.lowercaseCompat())
                        }
                    }
                }
                for (child in children) {
                    try {
                        if (child.isDirectory) {
                            val childKey = normalizePathKey(child)
                            if (childKey !in visitedDirs && !isExcluded(childKey, rootKey, excluded)) {
                                stack.add(child)
                            }
                        } else if (child.isFile && isPlayableMedia(child, videoStems)) {
                            if (!child.canRead()) {
                                inaccessible++
                            } else if (storage.removable && isDuplicateOfLocal(child.name, child.length(), localIdentities)) {
                                skippedDuplicates++
                            } else {
                                scanned++
                                val sidecars = findSidecars(child, siblingsByLowerName)
                                val outcome = scanFile(child, storage, scanId, sidecars, options.forceRefresh, pendingSeenIds, pendingWrites)
                                if (pendingSeenIds.size >= SEEN_BATCH_SIZE) {
                                    database.songDao().markSeenBatch(pendingSeenIds, scanId)
                                    pendingSeenIds.clear()
                                }
                                if (pendingWrites.size >= WRITE_BATCH_SIZE) {
                                    flushPendingWrites(pendingWrites, scanId)
                                }
                                when (outcome) {
                                    ScanOutcome.CHANGED -> changed++
                                    ScanOutcome.UNCHANGED -> Unit
                                    ScanOutcome.FAILED -> failed++
                                }
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: SecurityException) {
                        inaccessible++
                    } catch (_: Exception) {
                        failed++
                    }
                }
            }
            if (pendingWrites.isNotEmpty()) {
                flushPendingWrites(pendingWrites, scanId)
            }
            if (pendingSeenIds.isNotEmpty()) {
                database.songDao().markSeenBatch(pendingSeenIds, scanId)
                pendingSeenIds.clear()
            }
            if (storage.removable) {
                reconcileRemovableDuplicatesWithLocalLocked()
            }
            val allDirsAccessible = inaccessible == inaccessibleBefore
            if (allDirsAccessible && allowUnseenUnavailable) {
                database.songDao().markUnseenUnavailable(storage.volumeId, scanId)
            }
            database.storageVolumeDao().setLastScan(storage.volumeId, System.currentTimeMillis())
            database.withTransaction {
                database.queueDao().markAvailableEntries()
                if (options.removeUnavailableFromQueue) database.queueDao().removeUnavailableEntries()
                else database.queueDao().markUnavailableEntries()
            }
        }

        if (reconcileUnmounted) {
            val allVolumes = database.storageVolumeDao().all()
            for (vol in allVolumes) {
                if (vol.volumeId !in mountedVolumeIds) {
                    markVolumeUnmounted(vol.volumeId, options.removeUnavailableFromQueue)
                }
            }
        }
        return ScanSummary(
            scannedFiles = scanned,
            changedFiles = changed,
            skippedFiles = skipped,
            inaccessibleDirectories = inaccessible,
            failedFiles = failed,
            skippedDuplicateFiles = skippedDuplicates
        )
    }

    private suspend fun scanFile(
        file: File,
        volume: StorageRoot,
        scanId: Long,
        sidecars: Sidecars,
        forceRefresh: Boolean,
        pendingSeenIds: MutableList<String>,
        pendingWrites: MutableList<PendingSongWrite>
    ): ScanOutcome {
        val path = canonical(file)
        val statSize = file.length()
        val modified = file.lastModified()
        val id = SongIdHasher.stableSongId(path)
        val legacyId = SongIdHasher.sha256Hex12(path.lowercase(Locale.ROOT))
        val old = database.songDao().findById(id)
            ?: database.songDao().findById(legacyId)
            ?: database.songDao().findByPathIgnoreCase(path)
        if (!forceRefresh &&
            old != null &&
            old.volumeId == "local_songmgr" &&
            old.sizeBytes == statSize &&
            old.modifiedAt == modified
        ) {
            pendingSeenIds.add(old.id)
            return ScanOutcome.UNCHANGED
        }
        if (!forceRefresh &&
            old != null &&
            old.parseSucceeded &&
            old.path == path &&
            !(old.songCode == null && FileNameParser.mightHaveSongCode(file.name)) &&
            old.volumeId == volume.volumeId &&
            old.sizeBytes == statSize &&
            old.modifiedAt == modified &&
            old.accompanimentPath == sidecars.accompanimentPath &&
            old.lyricsPath == sidecars.lyricsPath
        ) {
            pendingSeenIds.add(old.id)
            return ScanOutcome.UNCHANGED
        }

        val parsed = try {
            parser.parse(file, file.parent)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            val fallbackTitle = file.nameWithoutExtension.ifBlank { file.name }
            ParsedSongName(
                title = fallbackTitle,
                artists = listOf(FileNameParser.UNKNOWN_ARTIST),
                language = null,
                singerType = null,
                wordCount = FileNameParser.countWords(fallbackTitle),
                performanceType = null,
                artistPinyinInitials = listOf(""),
                artistBopomofoInitials = listOf(""),
                channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
                pinyinInitial = "",
                bopomofoInitial = "",
                format = ParseFormat.FALLBACK,
                parseSucceeded = false
            )
        }
        val existing = old
        val keepExistingChannel = existing != null && (
            existing.channelMapSource == ChannelMapSource.MANUAL.name ||
                existing.vocalTrack == VocalTrackSetting.TRACK_1_VOCAL.code ||
                existing.vocalTrack == VocalTrackSetting.TRACK_2_VOCAL.code ||
                (existing.channelMapSource == ChannelMapSource.AUTO.name &&
                    parsed.channelMapSource == ChannelMapSource.DEFAULT &&
                    existing.sizeBytes == statSize &&
                    existing.modifiedAt == modified)
            )
        val resolvedChannelMap = if (keepExistingChannel) existing!!.channelMap else parsed.channelMap.name
        val resolvedChannelSource = if (keepExistingChannel) existing!!.channelMapSource else parsed.channelMapSource.name
        val resolvedVocalTrack = if (keepExistingChannel) {
            existing!!.vocalTrack
        } else if (parsed.channelMapSource != ChannelMapSource.DEFAULT) {
            VocalTrackSetting.fromChannelMapName(parsed.channelMap.name).code
        } else {
            0
        }
        val song = SongEntity(
            id = existing?.id ?: id,
            path = path,
            volumeId = volume.volumeId,
            fileName = file.name,
            title = parsed.title,
            sizeBytes = statSize,
            modifiedAt = modified,
            durationMs = existing?.durationMs,
            language = parsed.language,
            category = parsed.singerType,
            wordCount = parsed.wordCount,
            pinyinInitial = parsed.pinyinInitial,
            bopomofoInitial = parsed.bopomofoInitial,
            channelMap = resolvedChannelMap,
            performanceType = parsed.performanceType,
            available = true,
            parseSucceeded = parsed.parseSucceeded,
            addedAt = existing?.addedAt ?: System.currentTimeMillis(),
            lastSeenScanId = scanId,
            playCount = existing?.playCount ?: 0,
            lastPlayedAt = existing?.lastPlayedAt,
            accompanimentPath = sidecars.accompanimentPath,
            lyricsPath = sidecars.lyricsPath,
            songCode = parsed.songCode,
            channelMapSource = resolvedChannelSource,
            vocalTrack = resolvedVocalTrack
        )
        val artists = parsed.artists.mapIndexed { index, artistName ->
            ArtistEntity(
                stableId("artist:$artistName"), artistName, artistName.lowercaseCompat(),
                parsed.artistPinyinInitials.getOrElse(index) { "" },
                parsed.artistBopomofoInitials.getOrElse(index) { "" }, song.category
            )
        }
        pendingWrites.add(PendingSongWrite(song, artists))
        return ScanOutcome.CHANGED
    }

    private suspend fun flushPendingWrites(batch: MutableList<PendingSongWrite>, scanId: Long) {
        if (batch.isEmpty()) return
        val snapshot = batch.toList()
        val songDao = database.songDao()
        val artistDao = database.artistDao()
        database.withTransaction {
            val allArtists = LinkedHashMap<String, ArtistEntity>()
            for (item in snapshot) {
                for (artist in item.artists) {
                    allArtists[artist.name] = artist
                }
            }
            artistDao.insertArtists(allArtists.values.toList())
            val resolvedArtistIds = HashMap<String, String>(allArtists.size)
            for (artist in allArtists.values) {
                val stored = artistDao.findByName(artist.name) ?: artist
                artistDao.refreshArtist(stored.id, artist.nameKey, artist.pinyinInitial, artist.bopomofoInitial, artist.category)
                resolvedArtistIds[artist.name] = stored.id
            }
            val allLinks = ArrayList<SongArtistEntity>(snapshot.size * 2)
            for (item in snapshot) {
                val song = item.song
                val inserted = songDao.insertIfNew(song)
                if (inserted == -1L) {
                    songDao.refreshScannedMetadata(
                        song.id, song.path, song.volumeId, song.fileName, song.title, song.sizeBytes, song.modifiedAt,
                        song.language, song.category, song.wordCount, song.pinyinInitial, song.bopomofoInitial,
                        song.channelMap, song.channelMapSource, song.performanceType, song.parseSucceeded, scanId,
                        song.accompanimentPath, song.lyricsPath, song.songCode, song.vocalTrack
                    )
                }
                artistDao.deleteLinksForSong(song.id)
                item.artists.forEachIndexed { position, proposed ->
                    val artistId = resolvedArtistIds[proposed.name] ?: return@forEachIndexed
                    allLinks.add(SongArtistEntity(song.id, artistId, position))
                }
            }
            artistDao.insertLinks(allLinks)
        }
        batch.clear()
    }

    private fun findSidecars(videoFile: File, siblingsByLowerName: Map<String, File>): Sidecars {
        val stem = videoFile.nameWithoutExtension.lowercaseCompat()
        if (stem.isBlank()) return Sidecars(null, null)

        var lyricsPath: String? = null
        for (ext in LYRICS_EXTENSIONS) {
            val candidate = siblingsByLowerName["$stem.$ext"]
            if (candidate != null && candidate.canRead()) {
                lyricsPath = canonical(candidate)
                break
            }
        }

        var accompanimentPath: String? = null
        outer@ for (suffix in ACCOMPANIMENT_SUFFIXES) {
            for (ext in AUDIO_EXTENSIONS) {
                val candidate = siblingsByLowerName["$stem$suffix.$ext"]
                if (candidate != null && candidate.canRead()) {
                    accompanimentPath = canonical(candidate)
                    break@outer
                }
            }
        }
        return Sidecars(accompanimentPath, lyricsPath)
    }

    private fun isExcluded(pathKey: String, rootKey: String, excluded: Set<String>): Boolean {
        if (pathKey != rootKey && pathKey.startsWith("$rootKey/")) {
            val relative = pathKey.substring(rootKey.length + 1)
            if (relative.split('/').any { it in SYSTEM_DIRS || it.startsWith(".") }) return true
        }
        return excluded.any { pathKey == it || pathKey.startsWith("$it/") }
    }

    private fun isVideo(name: String): Boolean =
        name.substringAfterLast('.', "").lowercaseCompat() in VIDEO_EXTENSIONS

    private fun isAudio(name: String): Boolean =
        name.substringAfterLast('.', "").lowercaseCompat() in AUDIO_EXTENSIONS

    private fun isPlayableMedia(file: File, siblingVideoStems: Set<String>): Boolean {
        val name = file.name
        if (isVideo(name)) return true
        if (!isAudio(name)) return false
        val lowerStem = file.nameWithoutExtension.lowercaseCompat()
        if (lowerStem.isBlank()) return false
        if (lowerStem in siblingVideoStems) return false
        if (ACCOMPANIMENT_SUFFIXES.any { lowerStem.endsWith(it) }) return false
        return true
    }

    private fun canonical(file: File): String {
        val raw = try { file.canonicalPath } catch (_: Exception) { file.absolutePath }
        val trimmed = raw.trimEnd('\\', '/')
        return if (trimmed.length == 2 && trimmed[1] == ':' && trimmed[0].isLetter()) "$trimmed\\" else trimmed
    }

    private fun normalizePathKey(file: File): String =
        canonical(file).replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)

    private fun stableId(value: String): String = SongIdHasher.sha256Hex12(value)

    private fun String.lowercaseCompat(): String = lowercase(Locale.ROOT)

    private data class Sidecars(val accompanimentPath: String?, val lyricsPath: String?)
    private data class PendingSongWrite(val song: SongEntity, val artists: List<ArtistEntity>)
    private enum class ScanOutcome { CHANGED, UNCHANGED, FAILED }

    companion object {
        private const val SEEN_BATCH_SIZE = 250
        private const val WRITE_BATCH_SIZE = 50
        private val lastScanIdGenerator = AtomicLong(0L)
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "mpg", "mpeg", "dat", "ts", "avi", "wmv", "mov", "flv", "vob",
            "webm", "m2ts", "mts", "m4v", "rmvb", "rm", "asf", "3gp"
        )
        private val LYRICS_EXTENSIONS = listOf("lrc", "srt", "ass", "ssa")
        private val ACCOMPANIMENT_SUFFIXES = listOf(".accompaniment", "_伴唱", "_伴奏", ".inst", "_inst")
        private val AUDIO_EXTENSIONS = listOf("mp3", "m4a", "aac", "wav", "flac", "ogg")
        private val SYSTEM_DIRS = setOf("android", "lost.dir", "system volume information", "\$recycle.bin", ".thumbnails", "windows", "program files", "program files (x86)")
        private val AMBIGUOUS_VOLUME_NAMES = setOf("0", "emulated", "self", "storage", "mnt", "usb_storage", "media_rw", "sdcard")

        fun nextScanId(candidateMs: Long = System.currentTimeMillis()): Long {
            while (true) {
                val prev = lastScanIdGenerator.get()
                val next = if (candidateMs > prev) candidateMs else prev + 1L
                if (lastScanIdGenerator.compareAndSet(prev, next)) return next
            }
        }

        fun matchesUnmountedVolumeName(unmountedPath: String, volumeRootPath: String, removable: Boolean): Boolean {
            if (!removable) return false
            val volName = File(volumeRootPath).name
            if (volName.length < 2 || volName.lowercase(Locale.ROOT) in AMBIGUOUS_VOLUME_NAMES) return false
            val normalizedPath = unmountedPath.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
            val target = volName.lowercase(Locale.ROOT)
            return normalizedPath.endsWith("/$target") || normalizedPath.contains("/$target/")
        }

        fun fileIdentity(fileName: String, sizeBytes: Long): String =
            "${fileName.lowercase(Locale.ROOT)}|$sizeBytes"

        fun isDuplicateOfLocal(fileName: String, sizeBytes: Long, localIdentities: Set<String>): Boolean =
            localIdentities.isNotEmpty() && fileIdentity(fileName, sizeBytes) in localIdentities
    }
}
