package com.winktv.data.songmgr

import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.SqlQueryEscaper
import com.winktv.data.db.executeUpdate
import com.winktv.data.db.queryList
import com.winktv.data.db.queryOne
import com.winktv.data.db.setNullableInt
import com.winktv.data.db.setNullableLong
import com.winktv.data.db.setNullableString
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.NameInitials
import com.winktv.domain.parser.SongIdHasher
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.songmgr.model.BatchSongPatch
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.PageResult
import com.winktv.domain.songmgr.model.PatchValue
import com.winktv.domain.songmgr.model.PathReplacementPreview
import com.winktv.domain.songmgr.model.SongAnomalyFilter
import com.winktv.domain.songmgr.model.SongDuplicateMatcher
import com.winktv.domain.songmgr.model.SongQueryFilter
import com.winktv.domain.songmgr.model.SongSortField
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import java.io.File
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Locale

/**
 * Modern SongMgr 歌曲資料倉儲：
 * 負責歌曲 CRUD、多條件分頁模糊搜尋、批次修補、已用編號查詢與根目錄路徑取代（含 Dry Run）。
 */
class SongMgrSongRepository(
    private val database: KtvDatabase,
    private val initials: NameInitials = TinyPinyinInitials()
) {
    internal val db: KtvDatabase get() = database

    private data class ExistingSongRow(
        val id: String,
        val addedAt: Long,
        val createdAt: Long,
        val title: String,
        val channelMap: String,
        val channelMapSource: String,
        val vocalTrack: Int
    )

    suspend fun upsert(song: ManagedSong, updatePlayCountOnConflict: Boolean = false): ManagedSong {
        require(song.title.isNotBlank()) { "歌名不可空白" }
        require(song.filePath.isNotBlank()) { "檔案路徑不可空白" }
        val cleanVolumeOffset = song.volumeOffset.coerceIn(MIN_VOLUME_OFFSET, MAX_VOLUME_OFFSET)
        val cleanTitle = song.title.trim()
        val derivedFileName = song.fileName.trim().ifEmpty {
            song.filePath.replace('\\', '/').substringAfterLast('/')
        }
        val derivedFormat = song.fileFormat.trim().trimStart('.').lowercase(Locale.ROOT).ifEmpty {
            TagNormalizer.splitFileExtension(derivedFileName).second
        }
        val cleanSingers = song.singers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val normalizedPath = SongIdHasher.normalizePathForId(song.filePath)

        return database.withTransaction {
            database.runDb(setOf(KtvDatabase.TableTopic.SONGS, KtvDatabase.TableTopic.ARTISTS)) { conn ->
                val cleanInputId = song.id.trim()
                val existing = (if (cleanInputId.isNotEmpty()) {
                    conn.queryOne(
                        "SELECT `id`, `addedAt`, `createdAt`, `title`, `channelMap`, `channelMapSource`, `vocalTrack` FROM `songs` WHERE `id` = ? LIMIT 1",
                        { it.setString(1, cleanInputId) }
                    ) { rs ->
                        ExistingSongRow(
                            rs.getString("id"),
                            rs.getLong("addedAt"),
                            rs.getLong("createdAt"),
                            rs.getString("title").orEmpty(),
                            rs.getString("channelMap").orEmpty(),
                            rs.getString("channelMapSource").orEmpty(),
                            rs.getInt("vocalTrack")
                        )
                    }
                } else null) ?: conn.queryOne(
                    "SELECT `id`, `addedAt`, `createdAt`, `title`, `channelMap`, `channelMapSource`, `vocalTrack` FROM `songs` WHERE `path` = ? COLLATE NOCASE OR LOWER(REPLACE(`path`, '\\', '/')) = ? LIMIT 1",
                    {
                        it.setString(1, song.filePath)
                        it.setString(2, normalizedPath)
                    }
                ) { rs ->
                    ExistingSongRow(
                        rs.getString("id"),
                        rs.getLong("addedAt"),
                        rs.getLong("createdAt"),
                        rs.getString("title").orEmpty(),
                        rs.getString("channelMap").orEmpty(),
                        rs.getString("channelMapSource").orEmpty(),
                        rs.getInt("vocalTrack")
                    )
                }

                val titleChanged = existing != null && existing.title.trim() != cleanTitle
                val derivedWordCount = if (titleChanged || song.wordCount <= 0) {
                    FileNameParser.countWords(cleanTitle)
                } else {
                    song.wordCount
                }
                val derivedPinyin = if (titleChanged || song.pinyinInitial.isBlank()) {
                    initials.pinyin(cleanTitle)
                } else {
                    song.pinyinInitial
                }
                val derivedBopomofo = if (titleChanged || song.bopomofoInitial.isBlank()) {
                    initials.bopomofo(cleanTitle)
                } else {
                    song.bopomofoInitial
                }

                val preserveLegacyChannel = song.vocalTrack == VocalTrackSetting.UNSPECIFIED &&
                    existing != null &&
                    existing.channelMapSource != ChannelMapSource.DEFAULT.name
                val resolvedChannelMap = if (preserveLegacyChannel) {
                    existing!!.channelMap.ifBlank { song.vocalTrack.toChannelMap().name }
                } else {
                    song.vocalTrack.toChannelMap().name
                }
                val resolvedChannelSource = if (preserveLegacyChannel) {
                    existing!!.channelMapSource
                } else {
                    song.channelMapSource.name
                }
                val resolvedVocalTrackCode = if (preserveLegacyChannel) {
                    if (existing!!.vocalTrack != 0) existing.vocalTrack
                    else VocalTrackSetting.fromChannelMapName(existing.channelMap).code
                } else {
                    song.vocalTrack.code
                }

                val resolvedId = cleanInputId.ifEmpty {
                    existing?.id ?: stableSongId(song.filePath)
                }
                val addedAt = existing?.addedAt ?: song.createdAt
                val createdAt = existing?.createdAt?.takeIf { it > 0L } ?: song.createdAt

                val sql = """
                    INSERT INTO `songs` (
                        `id`, `path`, `volumeId`, `fileName`, `title`, `sizeBytes`, `modifiedAt`, `durationMs`,
                        `language`, `category`, `wordCount`, `pinyinInitial`, `bopomofoInitial`, `channelMap`,
                        `performanceType`, `available`, `parseSucceeded`, `addedAt`, `lastSeenScanId`,
                        `playCount`, `lastPlayedAt`, `accompanimentPath`, `lyricsPath`, `songCode`,
                        `channelMapSource`, `versionCategory`, `vocalTrack`, `fileFormat`, `volumeOffset`, `createdAt`
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(`id`) DO UPDATE SET
                        `path` = excluded.`path`,
                        `volumeId` = excluded.`volumeId`,
                        `fileName` = excluded.`fileName`,
                        `title` = excluded.`title`,
                        `sizeBytes` = excluded.`sizeBytes`,
                        `modifiedAt` = excluded.`modifiedAt`,
                        `durationMs` = COALESCE(excluded.`durationMs`, `songs`.`durationMs`),
                        `language` = excluded.`language`,
                        `category` = excluded.`category`,
                        `wordCount` = excluded.`wordCount`,
                        `pinyinInitial` = excluded.`pinyinInitial`,
                        `bopomofoInitial` = excluded.`bopomofoInitial`,
                        `channelMap` = excluded.`channelMap`,
                        `performanceType` = excluded.`performanceType`,
                        `available` = excluded.`available`,
                        `parseSucceeded` = excluded.`parseSucceeded`,
                        `playCount` = CASE WHEN ? = 1 THEN excluded.`playCount` ELSE `songs`.`playCount` END,
                        `accompanimentPath` = excluded.`accompanimentPath`,
                        `lyricsPath` = excluded.`lyricsPath`,
                        `songCode` = excluded.`songCode`,
                        `channelMapSource` = excluded.`channelMapSource`,
                        `versionCategory` = excluded.`versionCategory`,
                        `vocalTrack` = excluded.`vocalTrack`,
                        `fileFormat` = excluded.`fileFormat`,
                        `volumeOffset` = excluded.`volumeOffset`
                """.trimIndent()

                conn.executeUpdate(sql) { ps ->
                    ps.setString(1, resolvedId)
                    ps.setString(2, song.filePath)
                    ps.setString(3, song.volumeId.ifBlank { "local_songmgr" })
                    ps.setString(4, derivedFileName)
                    ps.setString(5, cleanTitle)
                    ps.setLong(6, song.sizeBytes)
                    ps.setLong(7, song.modifiedAt)
                    ps.setNullableLong(8, song.durationMs)
                    ps.setNullableString(9, song.language?.trim()?.ifEmpty { null })
                    ps.setNullableString(10, song.singerType?.trim()?.ifEmpty { null })
                    ps.setInt(11, derivedWordCount)
                    ps.setString(12, derivedPinyin)
                    ps.setString(13, derivedBopomofo)
                    ps.setString(14, resolvedChannelMap)
                    ps.setNullableString(15, song.versionCategory?.trim()?.ifEmpty { null })
                    ps.setInt(16, if (song.available) 1 else 0)
                    ps.setInt(17, if (song.parseSucceeded) 1 else 0)
                    ps.setLong(18, addedAt)
                    ps.setLong(19, 0L)
                    ps.setLong(20, song.playCount)
                    ps.setNullableLong(21, null)
                    ps.setNullableString(22, song.accompanimentPath)
                    ps.setNullableString(23, song.lyricsPath)
                    ps.setNullableString(24, song.songCode?.trim()?.ifEmpty { null })
                    ps.setString(25, resolvedChannelSource)
                    ps.setNullableString(26, song.versionCategory?.trim()?.ifEmpty { null })
                    ps.setInt(27, resolvedVocalTrackCode)
                    ps.setString(28, derivedFormat)
                    ps.setInt(29, cleanVolumeOffset)
                    ps.setLong(30, createdAt)
                    ps.setInt(31, if (updatePlayCountOnConflict) 1 else 0)
                }

                syncSongArtists(conn, resolvedId, cleanSingers, song.singerType)

                song.copy(
                    id = resolvedId,
                    title = cleanTitle,
                    singers = cleanSingers,
                    vocalTrack = VocalTrackSetting.fromCode(resolvedVocalTrackCode),
                    channelMapSource = ChannelMapSource.fromNameOrDefault(resolvedChannelSource),
                    fileName = derivedFileName,
                    fileFormat = derivedFormat,
                    wordCount = derivedWordCount,
                    pinyinInitial = derivedPinyin,
                    bopomofoInitial = derivedBopomofo,
                    volumeOffset = cleanVolumeOffset,
                    createdAt = createdAt
                )
            }
        }
    }

    suspend fun findById(id: String): ManagedSong? = database.runDb { conn ->
        val row = conn.queryOne(
            "SELECT * FROM `songs` WHERE `id` = ? LIMIT 1",
            { it.setString(1, id) }
        ) { it.toManagedSong(emptyList()) } ?: return@runDb null
        val singersMap = loadSingersForSongs(conn, listOf(row.id))
        row.copy(singers = singersMap[row.id].orEmpty())
    }

    suspend fun findBySongCode(songCode: String): ManagedSong? = database.runDb { conn ->
        val row = conn.queryOne(
            "SELECT * FROM `songs` WHERE `songCode` = ? LIMIT 1",
            { it.setString(1, songCode.trim()) }
        ) { it.toManagedSong(emptyList()) } ?: return@runDb null
        val singersMap = loadSingersForSongs(conn, listOf(row.id))
        row.copy(singers = singersMap[row.id].orEmpty())
    }

    suspend fun findByPath(path: String): ManagedSong? = database.runDb { conn ->
        val row = conn.queryOne(
            "SELECT * FROM `songs` WHERE `path` = ? LIMIT 1",
            { it.setString(1, path.trim()) }
        ) { it.toManagedSong(emptyList()) } ?: return@runDb null
        val singersMap = loadSingersForSongs(conn, listOf(row.id))
        row.copy(singers = singersMap[row.id].orEmpty())
    }

    suspend fun existsSongCode(songCode: String, excludeSongId: String? = null): Boolean = database.runDb { conn ->
        val cleanCode = songCode.trim()
        if (cleanCode.isEmpty()) return@runDb false
        if (excludeSongId.isNullOrBlank()) {
            conn.queryOne(
                "SELECT 1 FROM `songs` WHERE `songCode` = ? LIMIT 1",
                { it.setString(1, cleanCode) }
            ) { 1 } != null
        } else {
            conn.queryOne(
                "SELECT 1 FROM `songs` WHERE `songCode` = ? AND `id` != ? LIMIT 1",
                { ps ->
                    ps.setString(1, cleanCode)
                    ps.setString(2, excludeSongId)
                }
            ) { 1 } != null
        }
    }

    suspend fun queryPage(
        filter: SongQueryFilter = SongQueryFilter(),
        page: Int = 1,
        pageSize: Int = 50
    ): PageResult<ManagedSong> {
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 500)
        val offset = (safePage - 1) * safePageSize
        val effectiveAnomaly = filter.effectiveAnomalyFilter

        if (effectiveAnomaly == SongAnomalyFilter.ALL || effectiveAnomaly == SongAnomalyFilter.MISSING_METADATA) {
            val (whereClause, binders) = buildWhereClause(filter)
            val orderBy = buildOrderBy(filter.sortBy, filter.ascending)

            return database.runDb { conn ->
                val totalCount = conn.queryOne(
                    "SELECT COUNT(*) AS cnt FROM `songs` s WHERE $whereClause",
                    { ps -> bindParams(ps, binders) }
                ) { rs -> rs.getInt("cnt") } ?: 0

                if (totalCount == 0) {
                    return@runDb PageResult(emptyList(), 0, safePage, safePageSize)
                }

                val rows = conn.queryList(
                    """
                    SELECT s.* FROM `songs` s
                    WHERE $whereClause
                    ORDER BY $orderBy
                    LIMIT ? OFFSET ?
                    """.trimIndent(),
                    { ps ->
                        val nextIdx = bindParams(ps, binders)
                        ps.setInt(nextIdx, safePageSize)
                        ps.setInt(nextIdx + 1, offset)
                    }
                ) { it.toManagedSong(emptyList()) }

                val singersMap = loadSingersForSongs(conn, rows.map { it.id })
                val enriched = rows.map { song ->
                    song.copy(singers = singersMap[song.id].orEmpty())
                }
                PageResult(enriched, totalCount, safePage, safePageSize)
            }
        }

        val baseFilter = filter.copy(missingMetadataOnly = false, anomalyFilter = SongAnomalyFilter.ALL)
        val (whereClause, binders) = buildWhereClause(baseFilter)
        val orderBy = buildOrderBy(filter.sortBy, filter.ascending)

        return database.runDb { conn ->
            val rows = conn.queryList(
                """
                SELECT s.* FROM `songs` s
                WHERE $whereClause
                ORDER BY $orderBy
                """.trimIndent(),
                { ps -> bindParams(ps, binders) }
            ) { it.toManagedSong(emptyList()) }
            val singersMap = loadSingersForSongs(conn, rows.map { it.id })
            val candidates = rows.map { song ->
                song.copy(singers = singersMap[song.id].orEmpty())
            }

            val matched = filterByAnomaly(candidates, effectiveAnomaly)
            if (matched.isEmpty()) {
                return@runDb PageResult(emptyList(), 0, safePage, safePageSize)
            }
            val paged = if (offset >= matched.size) {
                emptyList()
            } else {
                matched.subList(offset, (offset + safePageSize).coerceAtMost(matched.size))
            }
            PageResult(paged, matched.size, safePage, safePageSize)
        }
    }

    private fun filterByAnomaly(candidates: List<ManagedSong>, anomaly: SongAnomalyFilter): List<ManagedSong> {
        if (anomaly == SongAnomalyFilter.MISSING_FILE) {
            return candidates.filter { !File(it.filePath).isFile }
        }
        val grouped = LinkedHashMap<String, MutableList<ManagedSong>>()
        for (song in candidates) {
            val key: String? = when (anomaly) {
                SongAnomalyFilter.DUPLICATE_EXACT -> {
                    val hasSinger = song.singers.any { it.isNotBlank() && it != "未知" }
                    if (song.title.isBlank() || !hasSinger) null
                    else SongDuplicateMatcher.exactLogicalKey(song.language, song.singers, song.title, song.versionCategory)
                }
                SongAnomalyFilter.DUPLICATE_IGNORE_VERSION -> {
                    val hasSinger = song.singers.any { it.isNotBlank() && it != "未知" }
                    if (song.title.isBlank() || !hasSinger) null
                    else SongDuplicateMatcher.looseLogicalKey(song.language, song.singers, song.title)
                }
                SongAnomalyFilter.DUPLICATE_SAME_TITLE -> {
                    if (song.title.isBlank()) null
                    else SongDuplicateMatcher.titleOnlyKey(song.language, song.title)
                }
                SongAnomalyFilter.DUPLICATE_SAME_FILE -> {
                    SongDuplicateMatcher.normalizePathKey(song.filePath).ifBlank { null }
                }
                else -> null
            }
            if (key != null) {
                grouped.getOrPut(key) { ArrayList() }.add(song)
            }
        }
        return buildList {
            for (group in grouped.values) {
                if (group.size >= 2) {
                    addAll(group.sortedWith(compareByDescending<ManagedSong> { it.sizeBytes }.thenBy { it.songCode.orEmpty() }.thenBy { it.id }))
                }
            }
        }
    }

    suspend fun deleteById(id: String, cleanOrphanArtists: Boolean = false): Boolean =
        deleteByIds(listOf(id), cleanOrphanArtists) > 0

    suspend fun deleteByIds(ids: List<String>, cleanOrphanArtists: Boolean = false): Int {
        val uniqueIds = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return 0
        return database.withTransaction {
            database.runDb(
                setOf(
                    KtvDatabase.TableTopic.SONGS,
                    KtvDatabase.TableTopic.ARTISTS,
                    KtvDatabase.TableTopic.QUEUE,
                    KtvDatabase.TableTopic.FAVORITES,
                    KtvDatabase.TableTopic.HISTORY
                )
            ) { conn ->
                var totalDeleted = 0
                for (chunk in uniqueIds.chunked(250)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    totalDeleted += conn.executeUpdate("DELETE FROM `songs` WHERE `id` IN ($placeholders)") { ps ->
                        chunk.forEachIndexed { idx, songId -> ps.setString(idx + 1, songId) }
                    }
                }
                if (totalDeleted > 0 && cleanOrphanArtists) {
                    conn.executeUpdate(
                        "DELETE FROM `artists` WHERE NOT EXISTS (SELECT 1 FROM `song_artists` sa WHERE sa.`artistId` = `artists`.`id`)"
                    )
                }
                totalDeleted
            }
        }
    }

    suspend fun batchUpdate(songIds: List<String>, patch: BatchSongPatch): Int {
        val uniqueIds = songIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return 0

        val setClauses = ArrayList<String>()
        val setBinders = ArrayList<(PreparedStatement, Int) -> Unit>()

        if (patch.language is PatchValue.Set) {
            val v = patch.language.value?.trim()?.ifEmpty { null }
            setClauses.add("`language` = ?")
            setBinders.add { ps, idx -> ps.setNullableString(idx, v) }
        }
        if (patch.singerType is PatchValue.Set) {
            val v = patch.singerType.value?.trim()?.ifEmpty { null }
            setClauses.add("`category` = ?")
            setBinders.add { ps, idx -> ps.setNullableString(idx, v) }
        }
        if (patch.versionCategory is PatchValue.Set) {
            val v = patch.versionCategory.value?.trim()?.ifEmpty { null }
            setClauses.add("`versionCategory` = ?")
            setClauses.add("`performanceType` = ?")
            setBinders.add { ps, idx -> ps.setNullableString(idx, v) }
            setBinders.add { ps, idx -> ps.setNullableString(idx, v) }
        }
        if (patch.vocalTrack is PatchValue.Set) {
            val vt = patch.vocalTrack.value
            setClauses.add("`vocalTrack` = ?")
            setClauses.add("`channelMap` = ?")
            setClauses.add("`channelMapSource` = ?")
            setBinders.add { ps, idx -> ps.setInt(idx, vt.code) }
            setBinders.add { ps, idx -> ps.setString(idx, vt.toChannelMap().name) }
            setBinders.add { ps, idx -> ps.setString(idx, ChannelMapSource.MANUAL.name) }
        }
        if (patch.volumeOffset is PatchValue.Set) {
            val vol = patch.volumeOffset.value.coerceIn(MIN_VOLUME_OFFSET, MAX_VOLUME_OFFSET)
            setClauses.add("`volumeOffset` = ?")
            setBinders.add { ps, idx -> ps.setInt(idx, vol) }
        }
        if (patch.playCount is PatchValue.Set) {
            val plays = patch.playCount.value.coerceAtLeast(0L)
            setClauses.add("`playCount` = ?")
            setBinders.add { ps, idx -> ps.setLong(idx, plays) }
        }

        if (setClauses.isEmpty()) return 0

        return database.withTransaction {
            database.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
                var totalUpdated = 0
                for (chunk in uniqueIds.chunked(250)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    val sql = "UPDATE `songs` SET ${setClauses.joinToString(", ")} WHERE `id` IN ($placeholders)"
                    totalUpdated += conn.executeUpdate(sql) { ps ->
                        var idx = 1
                        for (binder in setBinders) {
                            binder(ps, idx++)
                        }
                        for (id in chunk) {
                            ps.setString(idx++, id)
                        }
                    }
                }
                totalUpdated
            }
        }
    }

    suspend fun updateDurationMs(songId: String, durationMs: Long): Boolean {
        if (durationMs <= 0L) return false
        return database.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE `songs` SET `durationMs` = ? WHERE `id` = ?") { ps ->
                ps.setLong(1, durationMs)
                ps.setString(2, songId)
            } > 0
        }
    }

    suspend fun updatePlayCount(songId: String, playCount: Long): Boolean {
        val safePlays = playCount.coerceAtLeast(0L)
        return database.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE `songs` SET `playCount` = ? WHERE `id` = ?") { ps ->
                ps.setLong(1, safePlays)
                ps.setString(2, songId)
            } > 0
        }
    }

    suspend fun listAllUsedSongCodes(): Set<String> = database.runDb { conn ->
        conn.queryList(
            "SELECT DISTINCT `songCode` FROM `songs` WHERE `songCode` IS NOT NULL AND TRIM(`songCode`) != ''"
        ) { rs -> rs.getString(1).trim() }.toSet()
    }

    suspend fun listAllSongsForMaintenance(): List<ManagedSong> = database.runDb { conn ->
        val rows = conn.queryList(
            "SELECT * FROM `songs` WHERE `volumeId` != 'youtube' ORDER BY `songCode` ASC, `title` ASC"
        ) { it.toManagedSong(emptyList()) }
        val singersMap = loadSingersForSongs(conn, rows.map { it.id })
        rows.map { it.copy(singers = singersMap[it.id].orEmpty()) }
    }

    suspend fun listAllIndexedFilePaths(): Set<String> = database.runDb { conn ->
        conn.queryList(
            "SELECT `path` FROM `songs` WHERE `volumeId` != 'youtube' AND TRIM(`path`) != ''"
        ) { rs -> rs.getString(1) }.toSet()
    }

    suspend fun batchUpdateVolumeOffsets(updates: Map<String, Int>): Int {
        if (updates.isEmpty()) return 0
        return database.withTransaction {
            database.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
                var count = 0
                conn.prepareStatement("UPDATE `songs` SET `volumeOffset` = ? WHERE `id` = ?").use { ps ->
                    for ((songId, offset) in updates) {
                        ps.setInt(1, offset.coerceIn(MIN_VOLUME_OFFSET, MAX_VOLUME_OFFSET))
                        ps.setString(2, songId)
                        ps.addBatch()
                    }
                    val results = ps.executeBatch()
                    for (r in results) {
                        if (r > 0 || r == java.sql.Statement.SUCCESS_NO_INFO) count++
                    }
                }
                count
            }
        }
    }

    suspend fun resetAllVolumeOffsets(): Int =
        database.withTransaction {
            database.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
                conn.executeUpdate("UPDATE `songs` SET `volumeOffset` = 0 WHERE `volumeOffset` != 0")
            }
        }

    /** 乾跑（Dry Run）預覽批次取代歌庫根目錄路徑，提前標記目標路徑衝突。 */
    suspend fun previewReplaceRootPath(oldRoot: String, newRoot: String): List<PathReplacementPreview> {
        val cleanOld = normalizeRootTrim(oldRoot)
        val cleanNew = normalizeRootTrim(newRoot)
        require(cleanOld.isNotEmpty()) { "舊根目錄路徑不可空白" }
        require(cleanNew.isNotEmpty()) { "新根目錄路徑不可空白" }

        return database.runDb { conn ->
            val allRows = conn.queryList(
                "SELECT `id`, `title`, `path`, `accompanimentPath`, `lyricsPath` FROM `songs` WHERE `volumeId` != 'youtube'"
            ) { rs ->
                PathRow(
                    id = rs.getString("id"),
                    title = rs.getString("title"),
                    path = rs.getString("path"),
                    accompanimentPath = rs.getString("accompanimentPath"),
                    lyricsPath = rs.getString("lyricsPath")
                )
            }
            computePathReplacementPreviews(allRows, cleanOld, cleanNew)
        }
    }

    /**
     * 執行批次取代根目錄路徑。
     * 若預覽中偵測到任何目標路徑衝突，將拒絕寫入並拋出 `IllegalStateException`，避免靜默覆寫。
     */
    suspend fun replaceRootPath(oldRoot: String, newRoot: String): Int {
        val cleanOld = normalizeRootTrim(oldRoot)
        val cleanNew = normalizeRootTrim(newRoot)
        require(cleanOld.isNotEmpty()) { "舊根目錄路徑不可空白" }
        require(cleanNew.isNotEmpty()) { "新根目錄路徑不可空白" }

        return database.withTransaction {
            database.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
                val allRows = conn.queryList(
                    "SELECT `id`, `title`, `path`, `accompanimentPath`, `lyricsPath` FROM `songs` WHERE `volumeId` != 'youtube'"
                ) { rs ->
                    PathRow(
                        id = rs.getString("id"),
                        title = rs.getString("title"),
                        path = rs.getString("path"),
                        accompanimentPath = rs.getString("accompanimentPath"),
                        lyricsPath = rs.getString("lyricsPath")
                    )
                }
                val previews = computePathReplacementPreviews(allRows, cleanOld, cleanNew)
                val conflicts = previews.filter { it.conflict }
                if (conflicts.isNotEmpty()) {
                    throw IllegalStateException(
                        "偵測到 ${conflicts.size} 筆目標路徑衝突，已取消取代操作（例如：${conflicts.first().newPath}）"
                    )
                }
                if (previews.isEmpty()) return@runDb 0

                val rowById = allRows.associateBy { it.id }
                conn.prepareStatement(
                    "UPDATE `songs` SET `path` = ?, `accompanimentPath` = ?, `lyricsPath` = ? WHERE `id` = ?"
                ).use { ps ->
                    for (item in previews) {
                        val orig = rowById[item.songId] ?: continue
                        val newAcc = orig.accompanimentPath?.let { replacePrefix(it, cleanOld, cleanNew) ?: it }
                        val newLrc = orig.lyricsPath?.let { replacePrefix(it, cleanOld, cleanNew) ?: it }
                        ps.setString(1, item.newPath)
                        ps.setNullableString(2, newAcc)
                        ps.setNullableString(3, newLrc)
                        ps.setString(4, item.songId)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
                previews.size
            }
        }
    }

    private fun computePathReplacementPreviews(
        allRows: List<PathRow>,
        cleanOld: String,
        cleanNew: String
    ): List<PathReplacementPreview> {
        val candidates = ArrayList<PathReplacementPreview>()
        val untouchedLowerPaths = HashSet<String>()

        for (row in allRows) {
            val replaced = replacePrefix(row.path, cleanOld, cleanNew)
            if (replaced != null && replaced != row.path) {
                candidates.add(
                    PathReplacementPreview(
                        songId = row.id,
                        title = row.title,
                        oldPath = row.path,
                        newPath = replaced,
                        conflict = false
                    )
                )
            } else {
                untouchedLowerPaths.add(normalizeCompareKey(row.path))
            }
        }

        val targetCounts = HashMap<String, Int>()
        for (item in candidates) {
            val key = normalizeCompareKey(item.newPath)
            targetCounts[key] = (targetCounts[key] ?: 0) + 1
        }

        return candidates.map { item ->
            val key = normalizeCompareKey(item.newPath)
            when {
                key in untouchedLowerPaths -> item.copy(
                    conflict = true,
                    conflictReason = "目標路徑已存在於其他歌曲紀錄中"
                )
                (targetCounts[key] ?: 0) > 1 -> item.copy(
                    conflict = true,
                    conflictReason = "取代後與另一筆待更新歌曲路徑重複"
                )
                else -> item
            }
        }
    }

    private fun replacePrefix(path: String, oldRoot: String, newRoot: String): String? {
        val normPath = path.replace('\\', '/')
        val normOld = oldRoot.replace('\\', '/')
        val lowerPath = normPath.lowercase(Locale.ROOT)
        val lowerOld = normOld.lowercase(Locale.ROOT)

        val suffix = when {
            lowerPath == lowerOld -> ""
            lowerPath.startsWith("$lowerOld/") -> normPath.substring(normOld.length)
            else -> return null
        }

        val useBackslash = newRoot.contains('\\') || (!newRoot.contains('/') && path.contains('\\'))
        val sep = if (useBackslash) '\\' else '/'
        val adjustedSuffix = suffix.replace('/', sep)
        return newRoot + adjustedSuffix
    }

    private fun normalizeRootTrim(root: String): String =
        root.trim().trimEnd('\\', '/')

    private fun normalizeCompareKey(path: String): String =
        path.replace('\\', '/').lowercase(Locale.ROOT)

    private fun syncSongArtists(
        conn: Connection,
        songId: String,
        singers: List<String>,
        singerType: String?
    ) {
        conn.executeUpdate("DELETE FROM `song_artists` WHERE `songId` = ?") {
            it.setString(1, songId)
        }
        if (singers.isEmpty()) return

        singers.forEachIndexed { index, singerName ->
            val proposedId = stableArtistId(singerName)
            conn.executeUpdate(
                """
                INSERT OR IGNORE INTO `artists` (`id`, `name`, `nameKey`, `pinyinInitial`, `bopomofoInitial`, `category`, `alias`, `strokeCount`)
                VALUES (?, ?, ?, ?, ?, ?, '', 0)
                """.trimIndent()
            ) { ps ->
                ps.setString(1, proposedId)
                ps.setString(2, singerName)
                ps.setString(3, singerName.lowercase(Locale.ROOT))
                ps.setString(4, initials.pinyin(singerName))
                ps.setString(5, initials.bopomofo(singerName))
                ps.setNullableString(6, singerType?.trim()?.ifEmpty { null })
            }

            val actualArtistId = conn.queryOne(
                "SELECT `id` FROM `artists` WHERE `name` = ? LIMIT 1",
                { it.setString(1, singerName) }
            ) { it.getString("id") } ?: proposedId

            conn.executeUpdate(
                "INSERT OR IGNORE INTO `song_artists` (`songId`, `artistId`, `position`) VALUES (?, ?, ?)"
            ) { ps ->
                ps.setString(1, songId)
                ps.setString(2, actualArtistId)
                ps.setInt(3, index)
            }
        }
    }

    private fun loadSingersForSongs(conn: Connection, songIds: List<String>): Map<String, List<String>> {
        if (songIds.isEmpty()) return emptyMap()
        val result = HashMap<String, MutableList<String>>(songIds.size)
        for (chunk in songIds.distinct().chunked(250)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val rows = conn.queryList(
                """
                SELECT sa.`songId`, a.`name`
                FROM `song_artists` sa
                JOIN `artists` a ON a.`id` = sa.`artistId`
                WHERE sa.`songId` IN ($placeholders)
                ORDER BY sa.`songId`, sa.`position` ASC
                """.trimIndent(),
                { ps -> chunk.forEachIndexed { i, id -> ps.setString(i + 1, id) } }
            ) { rs -> rs.getString("songId") to rs.getString("name") }
            for ((songId, name) in rows) {
                result.getOrPut(songId) { ArrayList() }.add(name)
            }
        }
        return result
    }

    private fun buildWhereClause(filter: SongQueryFilter): Pair<String, List<SqlBinder>> {
        val clauses = ArrayList<String>()
        val binders = ArrayList<SqlBinder>()

        if (!filter.includeYouTube) {
            clauses.add("s.`volumeId` != 'youtube'")
        }
        if (filter.keyword.isNotBlank()) {
            val pattern = SqlQueryEscaper.toLikePattern(filter.keyword)
            clauses.add(
                """
                (s.`songCode` LIKE ? ESCAPE '\' OR s.`title` LIKE ? ESCAPE '\' OR s.`fileName` LIKE ? ESCAPE '\'
                 OR s.`pinyinInitial` LIKE ? ESCAPE '\' OR s.`bopomofoInitial` LIKE ? ESCAPE '\'
                 OR EXISTS (
                     SELECT 1 FROM `song_artists` sa JOIN `artists` a ON a.`id` = sa.`artistId`
                     WHERE sa.`songId` = s.`id` AND (
                         a.`name` LIKE ? ESCAPE '\' OR a.`nameKey` LIKE ? ESCAPE '\' OR a.`alias` LIKE ? ESCAPE '\'
                     )
                 ))
                """.trimIndent()
            )
            repeat(8) { binders.add(SqlBinder.Str(pattern)) }
        }
        filter.songCode?.trim()?.takeIf { it.isNotEmpty() }?.let { code ->
            clauses.add("s.`songCode` LIKE ? ESCAPE '\\'")
            binders.add(SqlBinder.Str(SqlQueryEscaper.toLikePattern(code)))
        }
        filter.language?.trim()?.takeIf { it.isNotEmpty() }?.let { lang ->
            clauses.add("s.`language` = ?")
            binders.add(SqlBinder.Str(lang))
        }
        filter.singerName?.trim()?.takeIf { it.isNotEmpty() }?.let { singer ->
            val pattern = SqlQueryEscaper.toLikePattern(singer)
            clauses.add(
                """
                EXISTS (
                    SELECT 1 FROM `song_artists` sa JOIN `artists` a ON a.`id` = sa.`artistId`
                    WHERE sa.`songId` = s.`id` AND (a.`name` LIKE ? ESCAPE '\' OR a.`alias` LIKE ? ESCAPE '\')
                )
                """.trimIndent()
            )
            binders.add(SqlBinder.Str(pattern))
            binders.add(SqlBinder.Str(pattern))
        }
        filter.fileFormat?.trim()?.trimStart('.')?.takeIf { it.isNotEmpty() }?.let { fmt ->
            clauses.add("LOWER(s.`fileFormat`) = ?")
            binders.add(SqlBinder.Str(fmt.lowercase(Locale.ROOT)))
        }
        filter.versionCategory?.trim()?.takeIf { it.isNotEmpty() }?.let { ver ->
            clauses.add("s.`versionCategory` = ?")
            binders.add(SqlBinder.Str(ver))
        }
        filter.vocalTrack?.let { vt ->
            clauses.add("s.`vocalTrack` = ?")
            binders.add(SqlBinder.IntVal(vt.code))
        }
        filter.availableOnly?.let { avail ->
            clauses.add("s.`available` = ?")
            binders.add(SqlBinder.IntVal(if (avail) 1 else 0))
        }
        if (filter.effectiveAnomalyFilter == SongAnomalyFilter.MISSING_METADATA) {
            clauses.add(
                """
                (s.`language` IS NULL OR TRIM(s.`language`) = ''
                 OR s.`songCode` IS NULL OR TRIM(s.`songCode`) = ''
                 OR NOT EXISTS (
                     SELECT 1 FROM `song_artists` sa JOIN `artists` a ON a.`id` = sa.`artistId`
                     WHERE sa.`songId` = s.`id` AND a.`name` != '未知'
                 ))
                """.trimIndent()
            )
        }

        val where = if (clauses.isEmpty()) "1=1" else clauses.joinToString(" AND ")
        return where to binders
    }

    private fun buildOrderBy(sortBy: SongSortField, ascending: Boolean): String {
        val dir = if (ascending) "ASC" else "DESC"
        return when (sortBy) {
            SongSortField.SONG_CODE ->
                "CASE WHEN s.`songCode` IS NULL OR TRIM(s.`songCode`) = '' THEN 1 ELSE 0 END ASC, s.`songCode` $dir, s.`title` ASC"
            SongSortField.TITLE -> "s.`title` $dir, s.`id` ASC"
            SongSortField.CREATED_AT -> "s.`createdAt` $dir, s.`id` ASC"
            SongSortField.PLAY_COUNT -> "s.`playCount` $dir, s.`title` ASC"
            SongSortField.LANGUAGE -> "COALESCE(s.`language`, '') $dir, s.`title` ASC"
            SongSortField.FILE_FORMAT -> "COALESCE(s.`fileFormat`, '') $dir, s.`title` ASC"
        }
    }

    private fun bindParams(ps: PreparedStatement, binders: List<SqlBinder>): Int {
        var idx = 1
        for (b in binders) {
            when (b) {
                is SqlBinder.Str -> ps.setString(idx++, b.value)
                is SqlBinder.IntVal -> ps.setInt(idx++, b.value)
            }
        }
        return idx
    }

    private fun ResultSet.toManagedSong(singers: List<String>): ManagedSong {
        val createdCol = getLong("createdAt")
        val addedCol = getLong("addedAt")
        val fileNameVal = getString("fileName").orEmpty()
        val formatVal = getString("fileFormat").orEmpty().ifBlank {
            TagNormalizer.splitFileExtension(fileNameVal).second
        }
        val versionVal = getString("versionCategory") ?: getString("performanceType")
        val sourceEnum = ChannelMapSource.fromNameOrDefault(getString("channelMapSource"))
        val rawVocal = getInt("vocalTrack")
        val vocal = if (rawVocal != 0) {
            VocalTrackSetting.fromCode(rawVocal)
        } else if (sourceEnum != ChannelMapSource.DEFAULT) {
            VocalTrackSetting.fromChannelMapName(getString("channelMap"))
        } else {
            VocalTrackSetting.UNSPECIFIED
        }

        return ManagedSong(
            id = getString("id"),
            songCode = getString("songCode"),
            title = getString("title"),
            singers = singers,
            language = getString("language"),
            singerType = getString("category"),
            versionCategory = versionVal,
            vocalTrack = vocal,
            channelMapSource = sourceEnum,
            filePath = getString("path"),
            fileName = fileNameVal,
            fileFormat = formatVal,
            sizeBytes = getLong("sizeBytes"),
            modifiedAt = getLong("modifiedAt"),
            durationMs = getLong("durationMs").let { if (wasNull()) null else it },
            volumeOffset = getInt("volumeOffset"),
            playCount = getLong("playCount"),
            wordCount = getInt("wordCount"),
            pinyinInitial = getString("pinyinInitial").orEmpty(),
            bopomofoInitial = getString("bopomofoInitial").orEmpty(),
            available = getInt("available") != 0,
            parseSucceeded = getInt("parseSucceeded") != 0,
            volumeId = getString("volumeId"),
            accompanimentPath = getString("accompanimentPath"),
            lyricsPath = getString("lyricsPath"),
            createdAt = if (createdCol > 0L) createdCol else addedCol
        )
    }

    private sealed class SqlBinder {
        data class Str(val value: String) : SqlBinder()
        data class IntVal(val value: Int) : SqlBinder()
    }

    private data class PathRow(
        val id: String,
        val title: String,
        val path: String,
        val accompanimentPath: String?,
        val lyricsPath: String?
    )

    companion object {
        const val MIN_VOLUME_OFFSET = -20
        const val MAX_VOLUME_OFFSET = 20

        fun stableSongId(path: String): String = SongIdHasher.stableSongId(path)

        fun stableArtistId(name: String): String = SongIdHasher.stableArtistId(name)
    }
}
