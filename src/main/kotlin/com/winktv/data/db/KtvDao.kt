package com.winktv.data.db

import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.flow.Flow
import java.sql.ResultSet

object SqlQueryEscaper {
    fun toLikePattern(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val escaped = trimmed
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return "%$escaped%"
    }
}

data class LibraryCountSummary(
    val totalAvailable: Int,
    val localAvailable: Int,
    val usbAvailable: Int
)

data class SongFileIdentityRow(
    val id: String,
    val fileName: String,
    val sizeBytes: Long
)

data class SungHistoryWithSong(
    val historyId: Long,
    val playedAt: Long,
    val songId: String,
    val title: String,
    val language: String?,
    val category: String?,
    val wordCount: Int,
    val available: Boolean,
    val playCount: Long,
    val path: String,
    val songCode: String?,
    val volumeId: String = "",
    val fileName: String = "",
    val channelMap: String = "LEFT_VOCAL_RIGHT_ORIGINAL",
    val channelMapSource: String = "DEFAULT"
)

data class FavoriteListWithCount(
    val id: String,
    val name: String,
    val sortOrder: Int,
    val createdAt: Long,
    val songCount: Int
)

data class FavoritePairRow(
    val listId: String,
    val songId: String
)

private fun ResultSet.toSongEntity(): SongEntity = SongEntity(
    id = getString("id"),
    path = getString("path"),
    volumeId = getString("volumeId"),
    fileName = getString("fileName"),
    title = getString("title"),
    sizeBytes = getLong("sizeBytes"),
    modifiedAt = getLong("modifiedAt"),
    durationMs = getNullableLong("durationMs"),
    language = getString("language"),
    category = getString("category"),
    wordCount = getInt("wordCount"),
    pinyinInitial = getString("pinyinInitial"),
    bopomofoInitial = getString("bopomofoInitial"),
    channelMap = getString("channelMap"),
    performanceType = getString("performanceType"),
    available = getInt("available") != 0,
    parseSucceeded = getInt("parseSucceeded") != 0,
    addedAt = getLong("addedAt"),
    lastSeenScanId = getLong("lastSeenScanId"),
    playCount = getLong("playCount"),
    lastPlayedAt = getNullableLong("lastPlayedAt"),
    accompanimentPath = getString("accompanimentPath"),
    lyricsPath = getString("lyricsPath"),
    songCode = getString("songCode"),
    channelMapSource = getString("channelMapSource") ?: "DEFAULT",
    vocalTrack = runCatching { getInt("vocalTrack") }.getOrDefault(0),
    volumeOffset = runCatching { getInt("volumeOffset") }.getOrDefault(0),
    preferredKeySemitones = runCatching { (getObject("preferredKeySemitones") as? Number)?.toInt() }.getOrNull()
)

private fun ResultSet.toArtistEntity(): ArtistEntity = ArtistEntity(
    id = getString("id"),
    name = getString("name"),
    nameKey = getString("nameKey"),
    pinyinInitial = getString("pinyinInitial"),
    bopomofoInitial = getString("bopomofoInitial"),
    category = getString("category")
)

private fun ResultSet.toStorageVolumeEntity(): StorageVolumeEntity = StorageVolumeEntity(
    volumeId = getString("volumeId"),
    rootPath = getString("rootPath"),
    label = getString("label"),
    removable = getInt("removable") != 0,
    mounted = getInt("mounted") != 0,
    lastScanAt = getNullableLong("lastScanAt")
)

private fun ResultSet.toQueueEntryEntity(): QueueEntryEntity = QueueEntryEntity(
    id = getString("id"),
    songId = getString("songId"),
    position = getInt("position"),
    queuedAt = getLong("queuedAt"),
    insertedFirst = getInt("insertedFirst") != 0,
    availableSnapshot = getInt("availableSnapshot") != 0,
    requestedBy = getString("requestedBy"),
    keySemitones = runCatching { (getObject("keySemitones") as? Number)?.toInt() }.getOrNull()
)

private fun ResultSet.toFavoriteListEntity(): FavoriteListEntity = FavoriteListEntity(
    id = getString("id"),
    name = getString("name"),
    sortOrder = getInt("sortOrder"),
    createdAt = getLong("createdAt")
)

class SongDao(private val db: KtvDatabase) {
    suspend fun insertIfNew(song: SongEntity): Long = db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
        val fileFormat = if (song.volumeId == "youtube") "" else TagNormalizer.splitFileExtension(song.fileName).second
        val resolvedVocalTrack = if (song.vocalTrack != 0) {
            song.vocalTrack
        } else if (song.channelMapSource != "DEFAULT") {
            VocalTrackSetting.fromChannelMapName(song.channelMap).code
        } else {
            0
        }
        val sql = """
            INSERT OR IGNORE INTO songs (
                id, path, volumeId, fileName, title, sizeBytes, modifiedAt, durationMs,
                language, category, wordCount, pinyinInitial, bopomofoInitial, channelMap,
                performanceType, available, parseSucceeded, addedAt, lastSeenScanId,
                playCount, lastPlayedAt, accompanimentPath, lyricsPath, songCode, channelMapSource,
                vocalTrack, fileFormat, volumeOffset, createdAt
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """.trimIndent()
        val affected = conn.executeUpdate(sql) { ps ->
            ps.setString(1, song.id)
            ps.setString(2, song.path)
            ps.setString(3, song.volumeId)
            ps.setString(4, song.fileName)
            ps.setString(5, song.title)
            ps.setLong(6, song.sizeBytes)
            ps.setLong(7, song.modifiedAt)
            ps.setNullableLong(8, song.durationMs)
            ps.setNullableString(9, song.language)
            ps.setNullableString(10, song.category)
            ps.setInt(11, song.wordCount)
            ps.setString(12, song.pinyinInitial)
            ps.setString(13, song.bopomofoInitial)
            ps.setString(14, song.channelMap)
            ps.setNullableString(15, song.performanceType)
            ps.setInt(16, if (song.available) 1 else 0)
            ps.setInt(17, if (song.parseSucceeded) 1 else 0)
            ps.setLong(18, song.addedAt)
            ps.setLong(19, song.lastSeenScanId)
            ps.setLong(20, song.playCount)
            ps.setNullableLong(21, song.lastPlayedAt)
            ps.setNullableString(22, song.accompanimentPath)
            ps.setNullableString(23, song.lyricsPath)
            ps.setNullableString(24, song.songCode)
            ps.setString(25, song.channelMapSource)
            ps.setInt(26, resolvedVocalTrack)
            ps.setString(27, fileFormat)
            ps.setInt(28, song.volumeOffset)
            ps.setLong(29, song.addedAt)
        }
        if (affected > 0) 1L else -1L
    }

    suspend fun refreshYouTubeMetadata(
        id: String,
        title: String,
        uploader: String,
        durationMs: Long?,
        modifiedAt: Long
    ) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate(
                """
                UPDATE songs SET title=?, fileName=?, durationMs=COALESCE(?, durationMs),
                modifiedAt=?, available=1 WHERE id=? AND volumeId='youtube'
                """.trimIndent()
            ) { ps ->
                ps.setString(1, title)
                ps.setString(2, uploader)
                ps.setNullableLong(3, durationMs)
                ps.setLong(4, modifiedAt)
                ps.setString(5, id)
            }
        }
    }

    suspend fun refreshScannedMetadata(
        id: String, path: String, volumeId: String, fileName: String, title: String, sizeBytes: Long,
        modifiedAt: Long, language: String?, category: String?, wordCount: Int,
        pinyinInitial: String, bopomofoInitial: String, channelMap: String,
        channelMapSource: String,
        performanceType: String?, parseSucceeded: Boolean, scanId: Long,
        accompanimentPath: String?, lyricsPath: String?, songCode: String?,
        vocalTrack: Int? = null
    ) {
        val fileFormat = if (volumeId == "youtube") "" else TagNormalizer.splitFileExtension(fileName).second
        val mappedVocalFromChannel = VocalTrackSetting.fromChannelMapName(channelMap).code
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate(
                """
                UPDATE songs SET path=?, volumeId=?, fileName=?, title=?,
                sizeBytes=?, modifiedAt=?, language=?, category=?,
                wordCount=?, pinyinInitial=?, bopomofoInitial=?,
                channelMap=?, channelMapSource=?, performanceType=?,
                available=1, lastSeenScanId=?, parseSucceeded=?,
                accompanimentPath=?, lyricsPath=?,
                songCode=?, fileFormat=?,
                vocalTrack=COALESCE(?, CASE WHEN ?!='DEFAULT' THEN ? ELSE vocalTrack END)
                WHERE id=?
                """.trimIndent()
            ) { ps ->
                ps.setString(1, path)
                ps.setString(2, volumeId)
                ps.setString(3, fileName)
                ps.setString(4, title)
                ps.setLong(5, sizeBytes)
                ps.setLong(6, modifiedAt)
                ps.setNullableString(7, language)
                ps.setNullableString(8, category)
                ps.setInt(9, wordCount)
                ps.setString(10, pinyinInitial)
                ps.setString(11, bopomofoInitial)
                ps.setString(12, channelMap)
                ps.setString(13, channelMapSource)
                ps.setNullableString(14, performanceType)
                ps.setLong(15, scanId)
                ps.setInt(16, if (parseSucceeded) 1 else 0)
                ps.setNullableString(17, accompanimentPath)
                ps.setNullableString(18, lyricsPath)
                ps.setNullableString(19, songCode)
                ps.setString(20, fileFormat)
                ps.setNullableInt(21, vocalTrack)
                ps.setString(22, channelMapSource)
                ps.setInt(23, mappedVocalFromChannel)
                ps.setString(24, id)
            }
        }
    }

    suspend fun markVolumeUnavailable(volumeId: String) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET available=0 WHERE volumeId=?") { it.setString(1, volumeId) }
        }
    }

    suspend fun markVolumeAvailable(volumeId: String) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET available=1 WHERE volumeId=?") { it.setString(1, volumeId) }
        }
    }

    suspend fun markUnavailable(songId: String) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET available=0 WHERE id=?") { it.setString(1, songId) }
        }
    }

    suspend fun markSeen(songId: String, scanId: Long) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET available=1, lastSeenScanId=? WHERE id=?") {
                it.setLong(1, scanId)
                it.setString(2, songId)
            }
        }
    }

    suspend fun markSeenBatch(songIds: List<String>, scanId: Long) {
        if (songIds.isEmpty()) return
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            for (chunk in songIds.chunked(250)) {
                val placeholders = chunk.joinToString(",") { "?" }
                conn.executeUpdate("UPDATE songs SET available=1, lastSeenScanId=? WHERE id IN ($placeholders)") { ps ->
                    ps.setLong(1, scanId)
                    chunk.forEachIndexed { index, id -> ps.setString(index + 2, id) }
                }
            }
        }
    }

    suspend fun markUnseenUnavailable(volumeId: String, scanId: Long) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET available=0 WHERE volumeId=? AND lastSeenScanId!=?") {
                it.setString(1, volumeId)
                it.setLong(2, scanId)
            }
        }
    }

    suspend fun findById(id: String): SongEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM songs WHERE id=? LIMIT 1", { it.setString(1, id) }) { it.toSongEntity() }
    }

    suspend fun findByIds(ids: Collection<String>): Map<String, SongEntity> {
        val unique = ids.distinct()
        if (unique.isEmpty()) return emptyMap()
        return db.runDb { conn ->
            val out = LinkedHashMap<String, SongEntity>(unique.size)
            for (chunk in unique.chunked(250)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val rows = conn.queryList(
                    "SELECT * FROM songs WHERE id IN ($placeholders)",
                    { ps -> chunk.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }
                ) { it.toSongEntity() }
                for (row in rows) {
                    out[row.id] = row
                }
            }
            out
        }
    }

    suspend fun findByPath(path: String): SongEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM songs WHERE path=? LIMIT 1", { it.setString(1, path) }) { it.toSongEntity() }
    }

    suspend fun findByPathIgnoreCase(path: String): SongEntity? = db.runDb { conn ->
        val normalized = path.replace('\\', '/').trimEnd('/')
        conn.queryOne(
            "SELECT * FROM songs WHERE path=? COLLATE NOCASE OR LOWER(REPLACE(path, '\\', '/')) = LOWER(?) LIMIT 1",
            {
                it.setString(1, path)
                it.setString(2, normalized)
            }
        ) { it.toSongEntity() }
    }

    suspend fun getAvailableByVolume(volumeId: String): List<SongEntity> = db.runDb { conn ->
        conn.queryList("SELECT * FROM songs WHERE volumeId=? AND available=1", { it.setString(1, volumeId) }) { it.toSongEntity() }
    }

    fun search(query: String, limit: Int, offset: Int): Flow<List<SongEntity>> = db.observe(KtvDatabase.TableTopic.SONGS) {
        db.runDb { conn ->
            conn.queryList(
                """
                SELECT DISTINCT s.* FROM songs s LEFT JOIN song_artists sa ON sa.songId=s.id
                LEFT JOIN artists a ON a.id=sa.artistId
                WHERE s.available=1 AND s.volumeId!='youtube' AND (s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\'
                OR s.pinyinInitial LIKE ? ESCAPE '\'
                OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\'
                OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
                ORDER BY s.title COLLATE NOCASE LIMIT ? OFFSET ?
                """.trimIndent(),
                { ps ->
                    for (i in 1..8) ps.setString(i, query)
                    ps.setInt(9, limit)
                    ps.setInt(10, offset)
                }
            ) { it.toSongEntity() }
        }
    }

    fun recent(limit: Int, offset: Int): Flow<List<SongEntity>> = db.observe(KtvDatabase.TableTopic.SONGS) {
        recentFiltered(null, limit, offset)
    }

    suspend fun recentFiltered(wordCount: Int?, limit: Int, offset: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT * FROM songs WHERE available=1 AND volumeId!='youtube'
              AND (? IS NULL OR wordCount=?)
            ORDER BY addedAt DESC LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setNullableInt(1, wordCount)
                ps.setNullableInt(2, wordCount)
                ps.setInt(3, limit)
                ps.setInt(4, offset)
            }
        ) { it.toSongEntity() }
    }

    fun popular(limit: Int, offset: Int): Flow<List<SongEntity>> = db.observe(KtvDatabase.TableTopic.SONGS) {
        popularFiltered(null, limit, offset)
    }

    suspend fun popularFiltered(wordCount: Int?, limit: Int, offset: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT * FROM songs WHERE available=1 AND volumeId!='youtube'
              AND (? IS NULL OR wordCount=?)
            ORDER BY playCount DESC, title COLLATE NOCASE LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setNullableInt(1, wordCount)
                ps.setNullableInt(2, wordCount)
                ps.setInt(3, limit)
                ps.setInt(4, offset)
            }
        ) { it.toSongEntity() }
    }

    suspend fun listAvailableByTitle(limit: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            "SELECT * FROM songs WHERE available=1 AND volumeId!='youtube' ORDER BY title COLLATE NOCASE LIMIT ?",
            { it.setInt(1, limit) }
        ) { it.toSongEntity() }
    }

    suspend fun listAvailableRandom(limit: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            "SELECT * FROM songs WHERE available=1 AND volumeId!='youtube' ORDER BY RANDOM() LIMIT ?",
            { it.setInt(1, limit) }
        ) { it.toSongEntity() }
    }

    suspend fun listPopularForPublicPlayback(limit: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT * FROM songs WHERE available=1 AND volumeId!='youtube' AND playCount > 0
            ORDER BY playCount DESC, lastPlayedAt DESC, title COLLATE NOCASE LIMIT ?
            """.trimIndent(),
            { it.setInt(1, limit) }
        ) { it.toSongEntity() }
    }

    suspend fun updateChannelMap(songId: String, channelMap: String) {
        val vocalCode = VocalTrackSetting.fromChannelMapName(channelMap).code
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET channelMap=?, vocalTrack=? WHERE id=?") {
                it.setString(1, channelMap)
                it.setInt(2, vocalCode)
                it.setString(3, songId)
            }
        }
    }

    suspend fun updateChannelMapWithSource(songId: String, channelMap: String, source: String) {
        val vocalCode = VocalTrackSetting.fromChannelMapName(channelMap).code
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET channelMap=?, channelMapSource=?, vocalTrack=? WHERE id=?") {
                it.setString(1, channelMap)
                it.setString(2, source)
                it.setInt(3, vocalCode)
                it.setString(4, songId)
            }
        }
    }

    suspend fun updatePreferredKey(songId: String, keySemitones: Int?) {
        val clamped = keySemitones?.coerceIn(-6, 6)
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET preferredKeySemitones=? WHERE id=?") {
                it.setNullableInt(1, clamped)
                it.setString(2, songId)
            }
        }
    }

    suspend fun updateChannelMapIfDefault(songId: String, channelMap: String, source: String): Int {
        val vocalCode = VocalTrackSetting.fromChannelMapName(channelMap).code
        return db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET channelMap=?, channelMapSource=?, vocalTrack=? WHERE id=? AND channelMapSource='DEFAULT' AND vocalTrack NOT IN (3, 4)") {
                it.setString(1, channelMap)
                it.setString(2, source)
                it.setInt(3, vocalCode)
                it.setString(4, songId)
            }
        }
    }

    fun availableCount(): Flow<Int> = db.observe(KtvDatabase.TableTopic.SONGS) { countAvailable() }

    fun observeAvailableSummary(): Flow<LibraryCountSummary> = db.observe(KtvDatabase.TableTopic.SONGS, KtvDatabase.TableTopic.VOLUMES) {
        getAvailableSummary()
    }

    suspend fun getAvailableSummary(): LibraryCountSummary = db.runDb { conn ->
        conn.queryOne(
            """
            SELECT COUNT(*) AS totalAvailable,
                   COALESCE(SUM(CASE WHEN COALESCE(v.removable, 0)=0 THEN 1 ELSE 0 END), 0) AS localAvailable,
                   COALESCE(SUM(CASE WHEN COALESCE(v.removable, 0)=1 THEN 1 ELSE 0 END), 0) AS usbAvailable
            FROM songs s
            LEFT JOIN storage_volumes v ON v.volumeId = s.volumeId
            WHERE s.available=1 AND s.volumeId!='youtube'
            """.trimIndent()
        ) { rs ->
            LibraryCountSummary(
                totalAvailable = rs.getInt("totalAvailable"),
                localAvailable = rs.getInt("localAvailable"),
                usbAvailable = rs.getInt("usbAvailable")
            )
        } ?: LibraryCountSummary(0, 0, 0)
    }

    suspend fun countAll(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COUNT(*) FROM songs WHERE volumeId!='youtube'") { it.getInt(1) } ?: 0
    }

    suspend fun countAvailable(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COUNT(*) FROM songs WHERE available=1 AND volumeId!='youtube'") { it.getInt(1) } ?: 0
    }

    suspend fun countUnavailable(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COUNT(*) FROM songs WHERE available=0 AND volumeId!='youtube'") { it.getInt(1) } ?: 0
    }

    suspend fun countLocalAll(): Int = db.runDb { conn ->
        conn.queryOne(
            "SELECT COUNT(*) FROM songs s LEFT JOIN storage_volumes v ON v.volumeId = s.volumeId WHERE s.volumeId!='youtube' AND COALESCE(v.removable, 0)=0"
        ) { it.getInt(1) } ?: 0
    }

    suspend fun countLocalAvailable(): Int = db.runDb { conn ->
        conn.queryOne(
            "SELECT COUNT(*) FROM songs s LEFT JOIN storage_volumes v ON v.volumeId = s.volumeId WHERE s.volumeId!='youtube' AND COALESCE(v.removable, 0)=0 AND s.available=1"
        ) { it.getInt(1) } ?: 0
    }

    suspend fun countUsbAll(): Int = db.runDb { conn ->
        conn.queryOne(
            "SELECT COUNT(*) FROM songs s JOIN storage_volumes v ON v.volumeId = s.volumeId WHERE v.removable=1"
        ) { it.getInt(1) } ?: 0
    }

    suspend fun countUsbAvailable(): Int = db.runDb { conn ->
        conn.queryOne(
            "SELECT COUNT(*) FROM songs s JOIN storage_volumes v ON v.volumeId = s.volumeId WHERE v.removable=1 AND s.available=1"
        ) { it.getInt(1) } ?: 0
    }

    suspend fun availableLanguages(): List<String> = db.runDb { conn ->
        conn.queryList(
            "SELECT DISTINCT language FROM songs WHERE available=1 AND volumeId!='youtube' AND language IS NOT NULL ORDER BY language"
        ) { it.getString(1) }
    }

    suspend fun availableWordCounts(): List<Int> = db.runDb { conn ->
        conn.queryList(
            "SELECT DISTINCT wordCount FROM songs WHERE available=1 AND volumeId!='youtube' ORDER BY wordCount"
        ) { it.getInt(1) }
    }

    suspend fun searchBySongCode(codeQuery: String, limit: Int, offset: Int): List<SongEntity> = db.runDb { conn ->
        val trimmed = codeQuery.trim()
        val like = SqlQueryEscaper.toLikePattern(trimmed)
        val prefixLike = if (trimmed.isEmpty()) "" else like.removePrefix("%")
        conn.queryList(
            """
            SELECT * FROM songs
            WHERE available=1 AND volumeId!='youtube'
              AND songCode IS NOT NULL AND songCode != ''
              AND (?='' OR songCode LIKE ? ESCAPE '\')
            ORDER BY
              CASE
                WHEN ?='' THEN 0
                WHEN songCode = ? THEN 0
                WHEN songCode LIKE ? ESCAPE '\' THEN 1
                ELSE 2
              END,
              CAST(songCode AS INTEGER),
              songCode,
              title COLLATE NOCASE
            LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setString(1, trimmed)
                ps.setString(2, like)
                ps.setString(3, trimmed)
                ps.setString(4, trimmed)
                ps.setString(5, prefixLike)
                ps.setInt(6, limit)
                ps.setInt(7, offset)
            }
        ) { it.toSongEntity() }
    }

    suspend fun countBySongCode(codeQuery: String): Int = db.runDb { conn ->
        val trimmed = codeQuery.trim()
        val like = SqlQueryEscaper.toLikePattern(trimmed)
        conn.queryOne(
            """
            SELECT COUNT(*) FROM songs
            WHERE available=1 AND volumeId!='youtube'
              AND songCode IS NOT NULL AND songCode != ''
              AND (?='' OR songCode LIKE ? ESCAPE '\')
            """.trimIndent(),
            { ps ->
                ps.setString(1, trimmed)
                ps.setString(2, like)
            }
        ) { it.getInt(1) } ?: 0
    }

    suspend fun browseExtended(
        query: String,
        language: String?,
        artist: String?,
        singerType: String?,
        wordCount: Int?,
        duetOnly: Boolean,
        limit: Int,
        offset: Int,
        songCode: String? = null,
        wordCountAtLeast: Boolean = false
    ): List<SongEntity> = db.runDb { conn ->
        val wcAtLeast = if (wordCountAtLeast) 1 else 0
        conn.queryList(
            """
            SELECT DISTINCT s.* FROM songs s LEFT JOIN song_artists sa ON sa.songId=s.id
            LEFT JOIN artists a ON a.id=sa.artistId
            WHERE s.available=1 AND s.volumeId!='youtube'
              AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.pinyinInitial LIKE ? ESCAPE '\' OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
              AND (? IS NULL OR s.language=?)
              AND (? IS NULL OR a.name=?)
              AND (? IS NULL OR s.category=?)
              AND (? IS NULL OR (?=1 AND s.wordCount>=?) OR (?=0 AND s.wordCount=?))
              AND (?=0 OR s.category='合唱' OR s.performanceType LIKE '%合唱%' OR s.performanceType LIKE '%對唱%')
              AND (? IS NULL OR s.songCode=?)
            ORDER BY s.title COLLATE NOCASE LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setString(1, query)
                for (i in 2..10) ps.setString(i, query)
                ps.setNullableString(11, language); ps.setNullableString(12, language)
                ps.setNullableString(13, artist); ps.setNullableString(14, artist)
                ps.setNullableString(15, singerType); ps.setNullableString(16, singerType)
                ps.setNullableInt(17, wordCount)
                ps.setInt(18, wcAtLeast); ps.setNullableInt(19, wordCount)
                ps.setInt(20, wcAtLeast); ps.setNullableInt(21, wordCount)
                ps.setInt(22, if (duetOnly) 1 else 0)
                ps.setNullableString(23, songCode); ps.setNullableString(24, songCode)
                ps.setInt(25, limit)
                ps.setInt(26, offset)
            }
        ) { it.toSongEntity() }
    }

    suspend fun countBrowseExtended(
        query: String,
        language: String?,
        artist: String?,
        singerType: String?,
        wordCount: Int?,
        duetOnly: Boolean,
        songCode: String? = null,
        wordCountAtLeast: Boolean = false
    ): Int = db.runDb { conn ->
        val wcAtLeast = if (wordCountAtLeast) 1 else 0
        conn.queryOne(
            """
            SELECT COUNT(DISTINCT s.id) FROM songs s LEFT JOIN song_artists sa ON sa.songId=s.id
            LEFT JOIN artists a ON a.id=sa.artistId
            WHERE s.available=1 AND s.volumeId!='youtube'
              AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.pinyinInitial LIKE ? ESCAPE '\' OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
              AND (? IS NULL OR s.language=?)
              AND (? IS NULL OR a.name=?)
              AND (? IS NULL OR s.category=?)
              AND (? IS NULL OR (?=1 AND s.wordCount>=?) OR (?=0 AND s.wordCount=?))
              AND (?=0 OR s.category='合唱' OR s.performanceType LIKE '%合唱%' OR s.performanceType LIKE '%對唱%')
              AND (? IS NULL OR s.songCode=?)
            """.trimIndent(),
            { ps ->
                ps.setString(1, query)
                for (i in 2..10) ps.setString(i, query)
                ps.setNullableString(11, language); ps.setNullableString(12, language)
                ps.setNullableString(13, artist); ps.setNullableString(14, artist)
                ps.setNullableString(15, singerType); ps.setNullableString(16, singerType)
                ps.setNullableInt(17, wordCount)
                ps.setInt(18, wcAtLeast); ps.setNullableInt(19, wordCount)
                ps.setInt(20, wcAtLeast); ps.setNullableInt(21, wordCount)
                ps.setInt(22, if (duetOnly) 1 else 0)
                ps.setNullableString(23, songCode); ps.setNullableString(24, songCode)
            }
        ) { it.getInt(1) } ?: 0
    }

    suspend fun recentSearch(
        query: String,
        language: String?,
        wordCount: Int?,
        limit: Int,
        offset: Int,
        wordCountAtLeast: Boolean = false
    ): List<SongEntity> =
        db.runDb { conn ->
            val wcAtLeast = if (wordCountAtLeast) 1 else 0
            conn.queryList(
                """
                SELECT DISTINCT s.* FROM songs s LEFT JOIN song_artists sa ON sa.songId=s.id
                LEFT JOIN artists a ON a.id=sa.artistId
                WHERE s.available=1 AND s.volumeId!='youtube'
                  AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.pinyinInitial LIKE ? ESCAPE '\' OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
                  AND (? IS NULL OR s.language=?)
                  AND (? IS NULL OR (?=1 AND s.wordCount>=?) OR (?=0 AND s.wordCount=?))
                ORDER BY s.addedAt DESC LIMIT ? OFFSET ?
                """.trimIndent(),
                { ps ->
                    ps.setString(1, query)
                    for (i in 2..10) ps.setString(i, query)
                    ps.setNullableString(11, language); ps.setNullableString(12, language)
                    ps.setNullableInt(13, wordCount)
                    ps.setInt(14, wcAtLeast); ps.setNullableInt(15, wordCount)
                    ps.setInt(16, wcAtLeast); ps.setNullableInt(17, wordCount)
                    ps.setInt(18, limit); ps.setInt(19, offset)
                }
            ) { it.toSongEntity() }
        }

    suspend fun popularSearch(
        query: String,
        language: String?,
        wordCount: Int?,
        limit: Int,
        offset: Int,
        wordCountAtLeast: Boolean = false
    ): List<SongEntity> =
        db.runDb { conn ->
            val wcAtLeast = if (wordCountAtLeast) 1 else 0
            conn.queryList(
                """
                SELECT DISTINCT s.* FROM songs s LEFT JOIN song_artists sa ON sa.songId=s.id
                LEFT JOIN artists a ON a.id=sa.artistId
                WHERE s.available=1 AND s.volumeId!='youtube'
                  AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.pinyinInitial LIKE ? ESCAPE '\' OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
                  AND (? IS NULL OR s.language=?)
                  AND (? IS NULL OR (?=1 AND s.wordCount>=?) OR (?=0 AND s.wordCount=?))
                ORDER BY s.playCount DESC, s.title COLLATE NOCASE LIMIT ? OFFSET ?
                """.trimIndent(),
                { ps ->
                    ps.setString(1, query)
                    for (i in 2..10) ps.setString(i, query)
                    ps.setNullableString(11, language); ps.setNullableString(12, language)
                    ps.setNullableInt(13, wordCount)
                    ps.setInt(14, wcAtLeast); ps.setNullableInt(15, wordCount)
                    ps.setInt(16, wcAtLeast); ps.setNullableInt(17, wordCount)
                    ps.setInt(18, limit); ps.setInt(19, offset)
                }
            ) { it.toSongEntity() }
        }

    suspend fun countLocalFiles(volumeId: String?, query: String): Int = db.runDb { conn ->
        conn.queryOne(
            """
            SELECT COUNT(DISTINCT s.id) FROM songs s
            LEFT JOIN storage_volumes v ON v.volumeId = s.volumeId
            LEFT JOIN song_artists sa ON sa.songId=s.id
            LEFT JOIN artists a ON a.id=sa.artistId
            WHERE s.volumeId!='youtube' AND COALESCE(v.removable, 0)=0
              AND (? IS NULL OR s.volumeId=?)
              AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.fileName LIKE ? ESCAPE '\' OR s.path LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\')
            """.trimIndent(),
            { ps ->
                ps.setNullableString(1, volumeId); ps.setNullableString(2, volumeId)
                ps.setString(3, query)
                for (i in 4..8) ps.setString(i, query)
            }
        ) { it.getInt(1) } ?: 0
    }

    suspend fun browseLocalFiles(volumeId: String?, query: String, limit: Int, offset: Int): List<SongEntity> =
        db.runDb { conn ->
            conn.queryList(
                """
                SELECT DISTINCT s.* FROM songs s
                LEFT JOIN storage_volumes v ON v.volumeId = s.volumeId
                LEFT JOIN song_artists sa ON sa.songId=s.id
                LEFT JOIN artists a ON a.id=sa.artistId
                WHERE s.volumeId!='youtube' AND COALESCE(v.removable, 0)=0
                  AND (? IS NULL OR s.volumeId=?)
                  AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.fileName LIKE ? ESCAPE '\' OR s.path LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\')
                ORDER BY s.available DESC, s.path COLLATE NOCASE LIMIT ? OFFSET ?
                """.trimIndent(),
                { ps ->
                    ps.setNullableString(1, volumeId); ps.setNullableString(2, volumeId)
                    ps.setString(3, query)
                    for (i in 4..8) ps.setString(i, query)
                    ps.setInt(9, limit); ps.setInt(10, offset)
                }
            ) { it.toSongEntity() }
        }

    suspend fun listRemovableSongs(limit: Int, offset: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT s.* FROM songs s
            JOIN storage_volumes v ON v.volumeId = s.volumeId
            WHERE s.available=1 AND v.removable=1
            ORDER BY s.title COLLATE NOCASE LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps -> ps.setInt(1, limit); ps.setInt(2, offset) }
        ) { it.toSongEntity() }
    }

    suspend fun listAvailableLocalFileIdentities(): List<SongFileIdentityRow> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT s.id, s.fileName, s.sizeBytes FROM songs s
            LEFT JOIN storage_volumes v ON v.volumeId = s.volumeId
            WHERE s.volumeId!='youtube' AND COALESCE(v.removable, 0)=0 AND s.available=1
            """.trimIndent()
        ) { rs -> SongFileIdentityRow(rs.getString("id"), rs.getString("fileName"), rs.getLong("sizeBytes")) }
    }

    suspend fun listAvailableRemovableFileIdentities(): List<SongFileIdentityRow> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT s.id, s.fileName, s.sizeBytes FROM songs s
            JOIN storage_volumes v ON v.volumeId = s.volumeId
            WHERE v.removable=1 AND s.available=1
            """.trimIndent()
        ) { rs -> SongFileIdentityRow(rs.getString("id"), rs.getString("fileName"), rs.getLong("sizeBytes")) }
    }

    suspend fun incrementPlayCount(songId: String, playedAt: Long) {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET playCount=playCount+1, lastPlayedAt=? WHERE id=?") {
                it.setLong(1, playedAt)
                it.setString(2, songId)
            }
        }
    }

    suspend fun resetPlayCounts() {
        db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
            conn.executeUpdate("UPDATE songs SET playCount=0, lastPlayedAt=NULL")
        }
    }

    private val songDeleteTopics = setOf(
        KtvDatabase.TableTopic.SONGS,
        KtvDatabase.TableTopic.QUEUE,
        KtvDatabase.TableTopic.FAVORITES,
        KtvDatabase.TableTopic.HISTORY
    )

    suspend fun deleteById(songId: String) {
        db.runDb(songDeleteTopics) { conn ->
            conn.executeUpdate("DELETE FROM songs WHERE id=?") { it.setString(1, songId) }
        }
    }

    suspend fun deleteUnavailableSongs(): Int = db.runDb(songDeleteTopics) { conn ->
        conn.executeUpdate("DELETE FROM songs WHERE available=0")
    }

    suspend fun deleteVolumeSongs(volumeId: String) {
        db.runDb(songDeleteTopics) { conn ->
            conn.executeUpdate("DELETE FROM songs WHERE volumeId=?") { it.setString(1, volumeId) }
        }
    }

    suspend fun deleteRemovableSongs(): Int = db.runDb(songDeleteTopics) { conn ->
        conn.executeUpdate("DELETE FROM songs WHERE volumeId IN (SELECT volumeId FROM storage_volumes WHERE removable=1)")
    }

    suspend fun markAllRemovableUnavailable(): Int = db.runDb(KtvDatabase.TableTopic.SONGS) { conn ->
        conn.executeUpdate("UPDATE songs SET available=0 WHERE volumeId IN (SELECT volumeId FROM storage_volumes WHERE removable=1)")
    }

    suspend fun deleteAll() {
        db.runDb(songDeleteTopics) { conn ->
            conn.executeUpdate("DELETE FROM songs")
        }
    }
}

class ArtistDao(private val db: KtvDatabase) {
    suspend fun insertArtists(artists: List<ArtistEntity>) {
        if (artists.isEmpty()) return
        db.runDb(KtvDatabase.TableTopic.ARTISTS) { conn ->
            conn.prepareStatement(
                "INSERT OR IGNORE INTO artists (id, name, nameKey, pinyinInitial, bopomofoInitial, category) VALUES (?,?,?,?,?,?)"
            ).use { ps ->
                for (artist in artists) {
                    ps.setString(1, artist.id)
                    ps.setString(2, artist.name)
                    ps.setString(3, artist.nameKey)
                    ps.setString(4, artist.pinyinInitial)
                    ps.setString(5, artist.bopomofoInitial)
                    ps.setNullableString(6, artist.category)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    suspend fun refreshArtist(id: String, nameKey: String, pinyinInitial: String, bopomofoInitial: String, category: String?) {
        db.runDb(KtvDatabase.TableTopic.ARTISTS) { conn ->
            conn.executeUpdate(
                """
                UPDATE artists SET nameKey=?, pinyinInitial=?, bopomofoInitial=?,
                category=CASE WHEN ?='合唱' AND category IS NOT NULL AND category!='' THEN category ELSE COALESCE(?, category) END
                WHERE id=?
                """.trimIndent()
            ) { ps ->
                ps.setString(1, nameKey)
                ps.setString(2, pinyinInitial)
                ps.setString(3, bopomofoInitial)
                ps.setNullableString(4, category)
                ps.setNullableString(5, category)
                ps.setString(6, id)
            }
        }
    }

    suspend fun insertLinks(links: List<SongArtistEntity>) {
        if (links.isEmpty()) return
        db.runDb(KtvDatabase.TableTopic.ARTISTS) { conn ->
            conn.prepareStatement("INSERT OR IGNORE INTO song_artists (songId, artistId, position) VALUES (?,?,?)").use { ps ->
                for (link in links) {
                    ps.setString(1, link.songId)
                    ps.setString(2, link.artistId)
                    ps.setInt(3, link.position)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    suspend fun deleteLinksForSong(songId: String) {
        db.runDb(KtvDatabase.TableTopic.ARTISTS) { conn ->
            conn.executeUpdate("DELETE FROM song_artists WHERE songId=?") { it.setString(1, songId) }
        }
    }

    suspend fun findByName(name: String): ArtistEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM artists WHERE name=? LIMIT 1", { it.setString(1, name) }) { it.toArtistEntity() }
    }

    fun page(limit: Int, offset: Int): Flow<List<ArtistEntity>> = db.observe(KtvDatabase.TableTopic.ARTISTS) {
        db.runDb { conn ->
            conn.queryList("SELECT * FROM artists ORDER BY name COLLATE NOCASE LIMIT ? OFFSET ?", {
                it.setInt(1, limit); it.setInt(2, offset)
            }) { it.toArtistEntity() }
        }
    }

    suspend fun pageByCategory(category: String?, limit: Int, offset: Int): List<ArtistEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT DISTINCT a.* FROM artists a
            JOIN song_artists sa ON sa.artistId=a.id
            JOIN songs s ON s.id=sa.songId
            WHERE s.available=1 AND s.volumeId!='youtube' AND (? IS NULL OR a.category=?)
            ORDER BY a.name COLLATE NOCASE LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setNullableString(1, category); ps.setNullableString(2, category)
                ps.setInt(3, limit); ps.setInt(4, offset)
            }
        ) { it.toArtistEntity() }
    }

    suspend fun searchByCategory(query: String, category: String?, limit: Int, offset: Int): List<ArtistEntity> =
        db.runDb { conn ->
            conn.queryList(
                """
                SELECT DISTINCT a.* FROM artists a
                JOIN song_artists sa ON sa.artistId=a.id
                JOIN songs s ON s.id=sa.songId
                WHERE s.available=1 AND s.volumeId!='youtube'
                  AND (
                    ? IS NULL
                    OR (? = '$UNCATEGORIZED_CATEGORY' AND (a.category IS NULL OR a.category = ''))
                    OR (? != '$UNCATEGORIZED_CATEGORY' AND a.category = ?)
                  )
                  AND (?='' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
                ORDER BY a.name COLLATE NOCASE LIMIT ? OFFSET ?
                """.trimIndent(),
                { ps ->
                    ps.setNullableString(1, category)
                    ps.setNullableString(2, category)
                    ps.setNullableString(3, category)
                    ps.setNullableString(4, category)
                    ps.setString(5, query)
                    for (i in 6..9) ps.setString(i, query)
                    ps.setInt(10, limit); ps.setInt(11, offset)
                }
            ) { it.toArtistEntity() }
        }

    suspend fun countByCategory(query: String, category: String?): Int = db.runDb { conn ->
        conn.queryOne(
            """
            SELECT COUNT(DISTINCT a.id) FROM artists a
            JOIN song_artists sa ON sa.artistId=a.id
            JOIN songs s ON s.id=sa.songId
            WHERE s.available=1 AND s.volumeId!='youtube'
              AND (
                ? IS NULL
                OR (? = '$UNCATEGORIZED_CATEGORY' AND (a.category IS NULL OR a.category = ''))
                OR (? != '$UNCATEGORIZED_CATEGORY' AND a.category = ?)
              )
              AND (?='' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
            """.trimIndent(),
            { ps ->
                ps.setNullableString(1, category)
                ps.setNullableString(2, category)
                ps.setNullableString(3, category)
                ps.setNullableString(4, category)
                ps.setString(5, query)
                for (i in 6..9) ps.setString(i, query)
            }
        ) { it.getInt(1) } ?: 0
    }

    suspend fun countUncategorized(): Int = db.runDb { conn ->
        conn.queryOne(
            """
            SELECT COUNT(DISTINCT a.id) FROM artists a
            JOIN song_artists sa ON sa.artistId=a.id
            JOIN songs s ON s.id=sa.songId
            WHERE s.available=1 AND s.volumeId!='youtube'
              AND (a.category IS NULL OR a.category = '')
            """.trimIndent()
        ) { it.getInt(1) } ?: 0
    }

    suspend fun namesForSong(songId: String): List<String> = db.runDb { conn ->
        conn.queryList(
            "SELECT name FROM artists JOIN song_artists ON artists.id=song_artists.artistId WHERE song_artists.songId=? ORDER BY song_artists.position",
            { it.setString(1, songId) }
        ) { it.getString(1) }
    }

    suspend fun namesForSongs(songIds: Collection<String>): Map<String, List<String>> {
        val unique = songIds.distinct()
        if (unique.isEmpty()) return emptyMap()
        return db.runDb { conn ->
            val out = LinkedHashMap<String, MutableList<String>>(unique.size)
            for (chunk in unique.chunked(250)) {
                val placeholders = chunk.joinToString(",") { "?" }
                conn.queryList(
                    """
                    SELECT sa.songId, a.name FROM song_artists sa
                    JOIN artists a ON a.id = sa.artistId
                    WHERE sa.songId IN ($placeholders)
                    ORDER BY sa.songId, sa.position
                    """.trimIndent(),
                    { ps -> chunk.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }
                ) { rs ->
                    rs.getString(1) to rs.getString(2)
                }.forEach { (sid, name) ->
                    out.getOrPut(sid) { ArrayList() }.add(name)
                }
            }
            out
        }
    }

    suspend fun deleteOrphanArtists(): Int = db.runDb(KtvDatabase.TableTopic.ARTISTS) { conn ->
        conn.executeUpdate("DELETE FROM artists WHERE id NOT IN (SELECT DISTINCT artistId FROM song_artists)")
    }

    suspend fun deleteAll() {
        db.runDb(KtvDatabase.TableTopic.ARTISTS) { conn ->
            conn.executeUpdate("DELETE FROM artists")
        }
    }

    companion object {
        const val UNCATEGORIZED_CATEGORY = "__UNCATEGORIZED__"
    }
}

class StorageVolumeDao(private val db: KtvDatabase) {
    suspend fun insertIfNew(volume: StorageVolumeEntity): Long = db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
        val affected = conn.executeUpdate(
            "INSERT OR IGNORE INTO storage_volumes (volumeId, rootPath, label, removable, mounted, lastScanAt) VALUES (?,?,?,?,?,?)"
        ) { ps ->
            ps.setString(1, volume.volumeId)
            ps.setString(2, volume.rootPath)
            ps.setString(3, volume.label)
            ps.setInt(4, if (volume.removable) 1 else 0)
            ps.setInt(5, if (volume.mounted) 1 else 0)
            ps.setNullableLong(6, volume.lastScanAt)
        }
        if (affected > 0) 1L else -1L
    }

    suspend fun refresh(volumeId: String, rootPath: String, label: String, removable: Boolean, mounted: Boolean) {
        db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
            conn.executeUpdate(
                "UPDATE storage_volumes SET rootPath=?, label=?, removable=?, mounted=? WHERE volumeId=?"
            ) { ps ->
                ps.setString(1, rootPath)
                ps.setString(2, label)
                ps.setInt(3, if (removable) 1 else 0)
                ps.setInt(4, if (mounted) 1 else 0)
                ps.setString(5, volumeId)
            }
        }
    }

    suspend fun save(volume: StorageVolumeEntity) {
        db.withTransaction {
            db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
                conn.executeUpdate("DELETE FROM storage_volumes WHERE rootPath=? AND volumeId!=?") { ps ->
                    ps.setString(1, volume.rootPath)
                    ps.setString(2, volume.volumeId)
                }
            }
            insertIfNew(volume)
            refresh(volume.volumeId, volume.rootPath, volume.label, volume.removable, volume.mounted)
        }
    }

    fun observeAll(): Flow<List<StorageVolumeEntity>> = db.observe(KtvDatabase.TableTopic.VOLUMES) { all() }

    suspend fun all(): List<StorageVolumeEntity> = db.runDb { conn ->
        conn.queryList("SELECT * FROM storage_volumes ORDER BY rootPath") { it.toStorageVolumeEntity() }
    }

    suspend fun find(id: String): StorageVolumeEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM storage_volumes WHERE volumeId=? LIMIT 1", { it.setString(1, id) }) { it.toStorageVolumeEntity() }
    }

    suspend fun findContainingPath(path: String): StorageVolumeEntity? {
        val normInput = normalizeWindowsPath(path)
        return all().filter { vol ->
            val normRoot = normalizeWindowsPath(vol.rootPath)
            normInput == normRoot || normInput.startsWith("$normRoot/")
        }.maxByOrNull { it.rootPath.length }
    }

    suspend fun setMounted(id: String, mounted: Boolean) {
        db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
            conn.executeUpdate("UPDATE storage_volumes SET mounted=? WHERE volumeId=?") {
                it.setInt(1, if (mounted) 1 else 0)
                it.setString(2, id)
            }
        }
    }

    suspend fun setLastScan(id: String, time: Long) {
        db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
            conn.executeUpdate("UPDATE storage_volumes SET lastScanAt=? WHERE volumeId=?") {
                it.setLong(1, time)
                it.setString(2, id)
            }
        }
    }

    suspend fun deleteRemovableVolumes(): Int = db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
        conn.executeUpdate("DELETE FROM storage_volumes WHERE removable=1")
    }

    suspend fun markAllRemovableUnmounted(): Int = db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
        conn.executeUpdate("UPDATE storage_volumes SET mounted=0 WHERE removable=1")
    }

    suspend fun deleteAll() {
        db.runDb(KtvDatabase.TableTopic.VOLUMES) { conn ->
            conn.executeUpdate("DELETE FROM storage_volumes")
        }
    }

    private fun normalizeWindowsPath(raw: String): String =
        raw.replace('\\', '/').trimEnd('/').lowercase()
}

class QueueDao(private val db: KtvDatabase) {
    fun observeQueue(): Flow<List<QueueEntryEntity>> = db.observe(KtvDatabase.TableTopic.QUEUE) { all() }

    suspend fun page(limit: Int, offset: Int): List<QueueEntryEntity> = db.runDb { conn ->
        conn.queryList("SELECT * FROM queue_entries ORDER BY position LIMIT ? OFFSET ?", {
            it.setInt(1, limit); it.setInt(2, offset)
        }) { it.toQueueEntryEntity() }
    }

    suspend fun all(): List<QueueEntryEntity> = db.runDb { conn ->
        conn.queryList("SELECT * FROM queue_entries ORDER BY position") { it.toQueueEntryEntity() }
    }

    suspend fun find(id: String): QueueEntryEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM queue_entries WHERE id=? LIMIT 1", { it.setString(1, id) }) { it.toQueueEntryEntity() }
    }

    suspend fun count(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COUNT(*) FROM queue_entries") { it.getInt(1) } ?: 0
    }

    suspend fun maxPosition(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COALESCE(MAX(position), -1) FROM queue_entries") { it.getInt(1) } ?: -1
    }

    suspend fun insert(entry: QueueEntryEntity) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate(
                "INSERT INTO queue_entries (id, songId, position, queuedAt, insertedFirst, availableSnapshot, requestedBy, keySemitones) VALUES (?,?,?,?,?,?,?,?)"
            ) { ps ->
                ps.setString(1, entry.id)
                ps.setString(2, entry.songId)
                ps.setInt(3, entry.position)
                ps.setLong(4, entry.queuedAt)
                ps.setInt(5, if (entry.insertedFirst) 1 else 0)
                ps.setInt(6, if (entry.availableSnapshot) 1 else 0)
                ps.setNullableString(7, entry.requestedBy)
                ps.setNullableInt(8, entry.keySemitones?.coerceIn(-6, 6))
            }
        }
    }

    suspend fun setKeySemitones(entryId: String, keySemitones: Int?) {
        val clamped = keySemitones?.coerceIn(-6, 6)
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET keySemitones=? WHERE id=?") {
                it.setNullableInt(1, clamped)
                it.setString(2, entryId)
            }
        }
    }

    suspend fun shiftDownForInsertFirst() {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET position=position+1 WHERE position>=0")
        }
    }

    suspend fun delete(entryId: String) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("DELETE FROM queue_entries WHERE id=?") { it.setString(1, entryId) }
        }
    }

    suspend fun clearAll() {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("DELETE FROM queue_entries")
        }
    }

    suspend fun setPosition(entryId: String, position: Int) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET position=? WHERE id=?") {
                it.setInt(1, position)
                it.setString(2, entryId)
            }
        }
    }

    suspend fun markSongUnavailable(songId: String) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET availableSnapshot=0 WHERE songId=?") { it.setString(1, songId) }
        }
    }

    suspend fun markVolumeUnavailable(volumeId: String) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate(
                "UPDATE queue_entries SET availableSnapshot=0 WHERE songId IN (SELECT id FROM songs WHERE volumeId=?)"
            ) { it.setString(1, volumeId) }
        }
    }

    suspend fun removeSong(songId: String) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("DELETE FROM queue_entries WHERE songId=?") { it.setString(1, songId) }
        }
    }

    suspend fun removeVolumeSongs(volumeId: String) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("DELETE FROM queue_entries WHERE songId IN (SELECT id FROM songs WHERE volumeId=?)") {
                it.setString(1, volumeId)
            }
        }
    }

    suspend fun markUnavailableEntries() {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET availableSnapshot=0 WHERE songId IN (SELECT id FROM songs WHERE available=0)")
        }
    }

    suspend fun markAvailableEntries() {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET availableSnapshot=1 WHERE songId IN (SELECT id FROM songs WHERE available=1)")
        }
    }

    suspend fun removeUnavailableEntries() {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("DELETE FROM queue_entries WHERE songId IN (SELECT id FROM songs WHERE available=0)")
        }
    }

    suspend fun migrateSongId(oldSongId: String, newSongId: String) {
        db.runDb(KtvDatabase.TableTopic.QUEUE) { conn ->
            conn.executeUpdate("UPDATE queue_entries SET songId=?, availableSnapshot=1 WHERE songId=?") {
                it.setString(1, newSongId)
                it.setString(2, oldSongId)
            }
        }
    }
}

class FavoriteDao(private val db: KtvDatabase) {
    suspend fun insertList(list: FavoriteListEntity): Long {
        if (findListById(list.id) != null) return -1L
        return db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            val affected = conn.executeUpdate(
                "INSERT OR IGNORE INTO favorite_lists (id, name, sortOrder, createdAt) VALUES (?,?,?,?)"
            ) { ps ->
                ps.setString(1, list.id)
                ps.setString(2, list.name)
                ps.setInt(3, list.sortOrder)
                ps.setLong(4, list.createdAt)
            }
            if (affected > 0) 1L else -1L
        }
    }

    suspend fun allLists(): List<FavoriteListEntity> = db.runDb { conn ->
        conn.queryList("SELECT * FROM favorite_lists ORDER BY sortOrder ASC, createdAt ASC") { it.toFavoriteListEntity() }
    }

    fun observeLists(): Flow<List<FavoriteListEntity>> = db.observe(KtvDatabase.TableTopic.FAVORITES) { allLists() }

    suspend fun allListsWithCount(): List<FavoriteListWithCount> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT l.id AS id, l.name AS name, l.sortOrder AS sortOrder, l.createdAt AS createdAt,
                   COUNT(CASE WHEN s.available=1 THEN 1 END) AS songCount
            FROM favorite_lists l
            LEFT JOIN favorites f ON f.listId = l.id
            LEFT JOIN songs s ON s.id = f.songId
            GROUP BY l.id
            ORDER BY l.sortOrder ASC, l.createdAt ASC
            """.trimIndent()
        ) { rs ->
            FavoriteListWithCount(
                id = rs.getString("id"),
                name = rs.getString("name"),
                sortOrder = rs.getInt("sortOrder"),
                createdAt = rs.getLong("createdAt"),
                songCount = rs.getInt("songCount")
            )
        }
    }

    suspend fun findListById(listId: String): FavoriteListEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM favorite_lists WHERE id=? LIMIT 1", { it.setString(1, listId) }) { it.toFavoriteListEntity() }
    }

    suspend fun findListByNameIgnoreCase(name: String): FavoriteListEntity? = db.runDb { conn ->
        conn.queryOne("SELECT * FROM favorite_lists WHERE LOWER(name)=LOWER(?) LIMIT 1", { it.setString(1, name) }) { it.toFavoriteListEntity() }
    }

    suspend fun maxSortOrder(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COALESCE(MAX(sortOrder), 0) FROM favorite_lists") { it.getInt(1) } ?: 0
    }

    suspend fun renameList(listId: String, name: String) {
        db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            conn.executeUpdate("UPDATE favorite_lists SET name=? WHERE id=?") {
                it.setString(1, name)
                it.setString(2, listId)
            }
        }
    }

    suspend fun deleteListById(listId: String): Int = db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
        conn.executeUpdate("DELETE FROM favorite_lists WHERE id=?") { it.setString(1, listId) }
    }

    suspend fun deleteCustomLists(defaultListId: String = FavoriteListEntity.DEFAULT_LIST_ID): Int =
        db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            conn.executeUpdate("DELETE FROM favorite_lists WHERE id!=?") { it.setString(1, defaultListId) }
        }

    suspend fun insert(favorite: FavoriteEntity) {
        db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            conn.executeUpdate("INSERT OR REPLACE INTO favorites (listId, songId, addedAt) VALUES (?,?,?)") { ps ->
                ps.setString(1, favorite.listId)
                ps.setString(2, favorite.songId)
                ps.setLong(3, favorite.addedAt)
            }
        }
    }

    suspend fun delete(songId: String) {
        db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            conn.executeUpdate("DELETE FROM favorites WHERE songId=?") { it.setString(1, songId) }
        }
    }

    suspend fun deleteFromList(listId: String, songId: String) {
        db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            conn.executeUpdate("DELETE FROM favorites WHERE listId=? AND songId=?") {
                it.setString(1, listId)
                it.setString(2, songId)
            }
        }
    }

    suspend fun deleteItemsByList(listId: String): Int = db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
        conn.executeUpdate("DELETE FROM favorites WHERE listId=?") { it.setString(1, listId) }
    }

    suspend fun isFavorite(songId: String): Boolean = db.runDb { conn ->
        (conn.queryOne("SELECT EXISTS(SELECT 1 FROM favorites WHERE songId=?)", { it.setString(1, songId) }) { it.getInt(1) } ?: 0) != 0
    }

    suspend fun listIdsForSong(songId: String): List<String> = db.runDb { conn ->
        conn.queryList("SELECT listId FROM favorites WHERE songId=? ORDER BY addedAt ASC", { it.setString(1, songId) }) {
            it.getString(1)
        }
    }

    suspend fun allPairs(): List<FavoritePairRow> = db.runDb { conn ->
        conn.queryList("SELECT listId, songId FROM favorites ORDER BY addedAt ASC") {
            FavoritePairRow(it.getString("listId"), it.getString("songId"))
        }
    }

    suspend fun pairsForSongs(songIds: Collection<String>): Map<String, List<String>> {
        val unique = songIds.distinct()
        if (unique.isEmpty()) return emptyMap()
        return db.runDb { conn ->
            val out = LinkedHashMap<String, MutableList<String>>(unique.size)
            for (chunk in unique.chunked(250)) {
                val placeholders = chunk.joinToString(",") { "?" }
                conn.queryList(
                    "SELECT songId, listId FROM favorites WHERE songId IN ($placeholders) ORDER BY addedAt ASC",
                    { ps -> chunk.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }
                ) { rs ->
                    rs.getString(1) to rs.getString(2)
                }.forEach { (sid, lid) ->
                    out.getOrPut(sid) { ArrayList() }.add(lid)
                }
            }
            out
        }
    }

    suspend fun allIds(): List<String> = db.runDb { conn ->
        conn.queryList("SELECT DISTINCT songId FROM favorites") { it.getString(1) }
    }

    fun observeIds(): Flow<List<String>> = db.observe(KtvDatabase.TableTopic.FAVORITES) { allIds() }

    fun observeKeys(): Flow<List<String>> = db.observe(KtvDatabase.TableTopic.FAVORITES) {
        db.runDb { conn ->
            conn.queryList("SELECT listId || ':' || songId FROM favorites ORDER BY listId, songId") { it.getString(1) }
        }
    }

    suspend fun count(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COUNT(DISTINCT songId) FROM favorites") { it.getInt(1) } ?: 0
    }

    suspend fun pageSongs(limit: Int, offset: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT s.* FROM songs s
            JOIN (SELECT songId, MAX(addedAt) AS lastAddedAt FROM favorites GROUP BY songId) f ON f.songId = s.id
            WHERE s.available=1
            ORDER BY f.lastAddedAt DESC LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps -> ps.setInt(1, limit); ps.setInt(2, offset) }
        ) { it.toSongEntity() }
    }

    suspend fun pageSongsByList(listId: String, limit: Int, offset: Int): List<SongEntity> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT s.* FROM songs s
            JOIN favorites f ON f.songId = s.id
            WHERE s.available=1 AND f.listId=?
            ORDER BY f.addedAt DESC LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps -> ps.setString(1, listId); ps.setInt(2, limit); ps.setInt(3, offset) }
        ) { it.toSongEntity() }
    }

    suspend fun searchPageSongs(
        listId: String?,
        query: String,
        language: String?,
        wordCount: Int?,
        limit: Int,
        offset: Int,
        wordCountAtLeast: Boolean = false
    ): List<SongEntity> = db.runDb { conn ->
        val wcAtLeast = if (wordCountAtLeast) 1 else 0
        conn.queryList(
            """
            SELECT s.* FROM songs s
            JOIN favorites f ON f.songId = s.id
            LEFT JOIN song_artists sa ON sa.songId = s.id
            LEFT JOIN artists a ON a.id = sa.artistId
            WHERE s.available=1
              AND (? IS NULL OR f.listId = ?)
              AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.pinyinInitial LIKE ? ESCAPE '\' OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
              AND (? IS NULL OR s.language=?)
              AND (? IS NULL OR (?=1 AND s.wordCount>=?) OR (?=0 AND s.wordCount=?))
            GROUP BY s.id
            ORDER BY MAX(f.addedAt) DESC LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setNullableString(1, listId); ps.setNullableString(2, listId)
                ps.setString(3, query)
                for (i in 4..12) ps.setString(i, query)
                ps.setNullableString(13, language); ps.setNullableString(14, language)
                ps.setNullableInt(15, wordCount)
                ps.setInt(16, wcAtLeast); ps.setNullableInt(17, wordCount)
                ps.setInt(18, wcAtLeast); ps.setNullableInt(19, wordCount)
                ps.setInt(20, limit); ps.setInt(21, offset)
            }
        ) { it.toSongEntity() }
    }

    suspend fun countSearchSongs(
        listId: String?,
        query: String,
        language: String?,
        wordCount: Int?,
        wordCountAtLeast: Boolean = false
    ): Int = db.runDb { conn ->
        val wcAtLeast = if (wordCountAtLeast) 1 else 0
        conn.queryOne(
            """
            SELECT COUNT(DISTINCT s.id) FROM songs s
            JOIN favorites f ON f.songId = s.id
            LEFT JOIN song_artists sa ON sa.songId = s.id
            LEFT JOIN artists a ON a.id = sa.artistId
            WHERE s.available=1
              AND (? IS NULL OR f.listId = ?)
              AND (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR s.pinyinInitial LIKE ? ESCAPE '\' OR s.bopomofoInitial LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\' OR a.pinyinInitial LIKE ? ESCAPE '\' OR a.bopomofoInitial LIKE ? ESCAPE '\')
              AND (? IS NULL OR s.language=?)
              AND (? IS NULL OR (?=1 AND s.wordCount>=?) OR (?=0 AND s.wordCount=?))
            """.trimIndent(),
            { ps ->
                ps.setNullableString(1, listId); ps.setNullableString(2, listId)
                ps.setString(3, query)
                for (i in 4..12) ps.setString(i, query)
                ps.setNullableString(13, language); ps.setNullableString(14, language)
                ps.setNullableInt(15, wordCount)
                ps.setInt(16, wcAtLeast); ps.setNullableInt(17, wordCount)
                ps.setInt(18, wcAtLeast); ps.setNullableInt(19, wordCount)
            }
        ) { it.getInt(1) } ?: 0
    }

    suspend fun clearAll(): Int = db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
        conn.executeUpdate("DELETE FROM favorites")
    }

    suspend fun copyFavoriteToSong(oldSongId: String, newSongId: String) {
        db.runDb(KtvDatabase.TableTopic.FAVORITES) { conn ->
            conn.executeUpdate(
                "INSERT OR IGNORE INTO favorites (listId, songId, addedAt) SELECT listId, ?, addedAt FROM favorites WHERE songId=?"
            ) {
                it.setString(1, newSongId)
                it.setString(2, oldSongId)
            }
        }
    }

    suspend fun ensureDefaultList() {
        if (findListById(FavoriteListEntity.DEFAULT_LIST_ID) != null) return
        insertList(
            FavoriteListEntity(
                id = FavoriteListEntity.DEFAULT_LIST_ID,
                name = FavoriteListEntity.DEFAULT_LIST_NAME,
                sortOrder = 0,
                createdAt = 0L
            )
        )
    }
}

class SungHistoryDao(private val db: KtvDatabase) {
    suspend fun insert(entry: SungHistoryEntity) {
        db.runDb(KtvDatabase.TableTopic.HISTORY) { conn ->
            conn.executeUpdate("INSERT INTO sung_history (songId, playedAt) VALUES (?,?)") {
                it.setString(1, entry.songId)
                it.setLong(2, entry.playedAt)
            }
        }
    }

    suspend fun pageRecent(limit: Int, offset: Int): List<SungHistoryWithSong> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT h.id AS historyId, h.playedAt AS playedAt, s.id AS songId, s.title AS title,
                   s.language AS language, s.category AS category, s.wordCount AS wordCount,
                   s.available AS available, s.playCount AS playCount, s.path AS path, s.songCode AS songCode,
                   s.volumeId AS volumeId, s.fileName AS fileName, s.channelMap AS channelMap,
                   s.channelMapSource AS channelMapSource
            FROM sung_history h
            JOIN songs s ON s.id = h.songId
            ORDER BY h.playedAt DESC LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps -> ps.setInt(1, limit); ps.setInt(2, offset) }
        ) { rs ->
            SungHistoryWithSong(
                historyId = rs.getLong("historyId"),
                playedAt = rs.getLong("playedAt"),
                songId = rs.getString("songId"),
                title = rs.getString("title"),
                language = rs.getString("language"),
                category = rs.getString("category"),
                wordCount = rs.getInt("wordCount"),
                available = rs.getInt("available") != 0,
                playCount = rs.getLong("playCount"),
                path = rs.getString("path"),
                songCode = rs.getString("songCode"),
                volumeId = rs.getString("volumeId") ?: "",
                fileName = rs.getString("fileName") ?: "",
                channelMap = rs.getString("channelMap") ?: "LEFT_VOCAL_RIGHT_ORIGINAL",
                channelMapSource = rs.getString("channelMapSource") ?: "DEFAULT"
            )
        }
    }

    suspend fun searchPageRecent(query: String, limit: Int, offset: Int): List<SungHistoryWithSong> = db.runDb { conn ->
        conn.queryList(
            """
            SELECT h.id AS historyId, h.playedAt AS playedAt, s.id AS songId, s.title AS title,
                   s.language AS language, s.category AS category, s.wordCount AS wordCount,
                   s.available AS available, s.playCount AS playCount, s.path AS path, s.songCode AS songCode,
                   s.volumeId AS volumeId, s.fileName AS fileName, s.channelMap AS channelMap,
                   s.channelMapSource AS channelMapSource
            FROM sung_history h
            JOIN songs s ON s.id = h.songId
            LEFT JOIN song_artists sa ON sa.songId = s.id
            LEFT JOIN artists a ON a.id = sa.artistId
            WHERE (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\')
            GROUP BY h.id
            ORDER BY h.playedAt DESC LIMIT ? OFFSET ?
            """.trimIndent(),
            { ps ->
                ps.setString(1, query)
                for (i in 2..6) ps.setString(i, query)
                ps.setInt(7, limit)
                ps.setInt(8, offset)
            }
        ) { rs ->
            SungHistoryWithSong(
                historyId = rs.getLong("historyId"),
                playedAt = rs.getLong("playedAt"),
                songId = rs.getString("songId"),
                title = rs.getString("title"),
                language = rs.getString("language"),
                category = rs.getString("category"),
                wordCount = rs.getInt("wordCount"),
                available = rs.getInt("available") != 0,
                playCount = rs.getLong("playCount"),
                path = rs.getString("path"),
                songCode = rs.getString("songCode"),
                volumeId = rs.getString("volumeId") ?: "",
                fileName = rs.getString("fileName") ?: "",
                channelMap = rs.getString("channelMap") ?: "LEFT_VOCAL_RIGHT_ORIGINAL",
                channelMapSource = rs.getString("channelMapSource") ?: "DEFAULT"
            )
        }
    }

    suspend fun countSearch(query: String): Int = db.runDb { conn ->
        conn.queryOne(
            """
            SELECT COUNT(DISTINCT h.id) FROM sung_history h
            JOIN songs s ON s.id = h.songId
            LEFT JOIN song_artists sa ON sa.songId = s.id
            LEFT JOIN artists a ON a.id = sa.artistId
            WHERE (?='' OR s.title LIKE ? ESCAPE '\' OR s.songCode LIKE ? ESCAPE '\' OR a.name LIKE ? ESCAPE '\' OR a.nameKey LIKE ? ESCAPE '\' OR a.alias LIKE ? ESCAPE '\')
            """.trimIndent(),
            { ps ->
                ps.setString(1, query)
                for (i in 2..6) ps.setString(i, query)
            }
        ) { it.getInt(1) } ?: 0
    }

    suspend fun count(): Int = db.runDb { conn ->
        conn.queryOne("SELECT COUNT(*) FROM sung_history") { it.getInt(1) } ?: 0
    }

    fun observeCount(): Flow<Int> = db.observe(KtvDatabase.TableTopic.HISTORY) { count() }

    suspend fun clearAll(): Int = db.runDb(KtvDatabase.TableTopic.HISTORY) { conn ->
        conn.executeUpdate("DELETE FROM sung_history")
    }
}
