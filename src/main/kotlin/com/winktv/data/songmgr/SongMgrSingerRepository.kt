package com.winktv.data.songmgr

import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.SqlQueryEscaper
import com.winktv.data.db.executeUpdate
import com.winktv.data.db.queryList
import com.winktv.data.db.queryOne
import com.winktv.data.db.setNullableString
import com.winktv.domain.parser.NameInitials
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.PageResult
import com.winktv.domain.songmgr.model.SingerMergePreview
import com.winktv.domain.songmgr.model.SingerMergeResult
import com.winktv.domain.songmgr.model.SingerSortField
import java.sql.ResultSet
import java.util.Locale

/**
 * Modern SongMgr 歌手資料倉儲：
 * 負責歌手 CRUD、別名／筆畫排序、分頁模糊搜尋，以及合併重複歌手（含 Dry Run 預覽）。
 */
class SongMgrSingerRepository(
    private val database: KtvDatabase,
    private val initials: NameInitials = TinyPinyinInitials()
) {
    suspend fun upsert(singer: ManagedSinger): ManagedSinger {
        val cleanName = singer.name.trim()
        require(cleanName.isNotEmpty()) { "歌手名稱不可空白" }

        val cleanAliases = singer.aliases
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(cleanName, ignoreCase = false) }
            .distinct()
        val cleanType = singer.type?.trim()?.ifEmpty { null }
        val cleanStroke = singer.strokeCount.coerceAtLeast(0)
        val cleanPinyin = singer.pinyinInitial.ifBlank { initials.pinyin(cleanName) }
        val cleanBopomofo = singer.bopomofoInitial.ifBlank { initials.bopomofo(cleanName) }
        val nameKey = cleanName.lowercase(Locale.ROOT)
        val aliasString = cleanAliases.joinToString(ALIAS_DELIMITER)

        return database.withTransaction {
            database.runDb(setOf(KtvDatabase.TableTopic.ARTISTS, KtvDatabase.TableTopic.SONGS)) { conn ->
                val resolvedId = singer.id.trim().ifEmpty {
                    conn.queryOne(
                        "SELECT `id` FROM `artists` WHERE `name` = ? LIMIT 1",
                        { it.setString(1, cleanName) }
                    ) { rs -> rs.getString("id") } ?: SongMgrSongRepository.stableArtistId(cleanName)
                }

                val sql = """
                    INSERT INTO `artists` (
                        `id`, `name`, `nameKey`, `pinyinInitial`, `bopomofoInitial`, `category`, `alias`, `strokeCount`
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(`id`) DO UPDATE SET
                        `name` = excluded.`name`,
                        `nameKey` = excluded.`nameKey`,
                        `pinyinInitial` = excluded.`pinyinInitial`,
                        `bopomofoInitial` = excluded.`bopomofoInitial`,
                        `category` = excluded.`category`,
                        `alias` = excluded.`alias`,
                        `strokeCount` = excluded.`strokeCount`
                """.trimIndent()

                conn.executeUpdate(sql) { ps ->
                    ps.setString(1, resolvedId)
                    ps.setString(2, cleanName)
                    ps.setString(3, nameKey)
                    ps.setString(4, cleanPinyin)
                    ps.setString(5, cleanBopomofo)
                    ps.setNullableString(6, cleanType)
                    ps.setString(7, aliasString)
                    ps.setInt(8, cleanStroke)
                }

                val count = conn.queryOne(
                    "SELECT COUNT(*) AS cnt FROM `song_artists` WHERE `artistId` = ?",
                    { it.setString(1, resolvedId) }
                ) { rs -> rs.getInt("cnt") } ?: 0

                ManagedSinger(
                    id = resolvedId,
                    name = cleanName,
                    aliases = cleanAliases,
                    type = cleanType,
                    strokeCount = cleanStroke,
                    pinyinInitial = cleanPinyin,
                    bopomofoInitial = cleanBopomofo,
                    songCount = count
                )
            }
        }
    }

    suspend fun findById(id: String): ManagedSinger? = database.runDb { conn ->
        conn.queryOne(
            """
            SELECT a.*, COUNT(sa.`songId`) AS `songCount`
            FROM `artists` a
            LEFT JOIN `song_artists` sa ON sa.`artistId` = a.`id`
            WHERE a.`id` = ?
            GROUP BY a.`id`
            LIMIT 1
            """.trimIndent(),
            { it.setString(1, id.trim()) }
        ) { it.toManagedSinger() }
    }

    suspend fun findByName(name: String): ManagedSinger? = database.runDb { conn ->
        conn.queryOne(
            """
            SELECT a.*, COUNT(sa.`songId`) AS `songCount`
            FROM `artists` a
            LEFT JOIN `song_artists` sa ON sa.`artistId` = a.`id`
            WHERE a.`name` = ?
            GROUP BY a.`id`
            LIMIT 1
            """.trimIndent(),
            { it.setString(1, name.trim()) }
        ) { it.toManagedSinger() }
    }

    suspend fun queryPage(
        keyword: String = "",
        singerType: String? = null,
        sortBy: SingerSortField = SingerSortField.STROKE_COUNT,
        ascending: Boolean = true,
        page: Int = 1,
        pageSize: Int = 50
    ): PageResult<ManagedSinger> {
        val safePage = page.coerceAtLeast(1)
        val safePageSize = pageSize.coerceIn(1, 500)
        val offset = (safePage - 1) * safePageSize

        val clauses = ArrayList<String>()
        val params = ArrayList<String>()

        if (keyword.isNotBlank()) {
            val pattern = SqlQueryEscaper.toLikePattern(keyword)
            clauses.add(
                """
                (a.`name` LIKE ? ESCAPE '\' OR a.`nameKey` LIKE ? ESCAPE '\' OR a.`alias` LIKE ? ESCAPE '\'
                 OR a.`pinyinInitial` LIKE ? ESCAPE '\' OR a.`bopomofoInitial` LIKE ? ESCAPE '\')
                """.trimIndent()
            )
            repeat(5) { params.add(pattern) }
        }
        singerType?.trim()?.takeIf { it.isNotEmpty() }?.let { type ->
            clauses.add("a.`category` = ?")
            params.add(type)
        }

        val where = if (clauses.isEmpty()) "1=1" else clauses.joinToString(" AND ")
        val orderBy = buildOrderBy(sortBy, ascending)

        return database.runDb { conn ->
            val totalCount = conn.queryOne(
                "SELECT COUNT(*) AS cnt FROM `artists` a WHERE $where",
                { ps -> params.forEachIndexed { idx, v -> ps.setString(idx + 1, v) } }
            ) { rs -> rs.getInt("cnt") } ?: 0

            if (totalCount == 0) {
                return@runDb PageResult(emptyList(), 0, safePage, safePageSize)
            }

            val items = conn.queryList(
                """
                SELECT a.*, COUNT(sa.`songId`) AS `songCount`
                FROM `artists` a
                LEFT JOIN `song_artists` sa ON sa.`artistId` = a.`id`
                WHERE $where
                GROUP BY a.`id`
                ORDER BY $orderBy
                LIMIT ? OFFSET ?
                """.trimIndent(),
                { ps ->
                    var idx = 1
                    for (v in params) ps.setString(idx++, v)
                    ps.setInt(idx++, safePageSize)
                    ps.setInt(idx, offset)
                }
            ) { it.toManagedSinger() }

            PageResult(items, totalCount, safePage, safePageSize)
        }
    }

    suspend fun deleteById(id: String): Boolean = database.withTransaction {
        database.runDb(setOf(KtvDatabase.TableTopic.ARTISTS, KtvDatabase.TableTopic.SONGS)) { conn ->
            conn.executeUpdate("DELETE FROM `artists` WHERE `id` = ?") {
                it.setString(1, id.trim())
            } > 0
        }
    }

    /** 乾跑（Dry Run）預覽合併重複歌手，列出受影響曲數與合併後別名。 */
    suspend fun previewMerge(sourceSingerIds: List<String>, targetSingerId: String): SingerMergePreview {
        val cleanTargetId = targetSingerId.trim()
        val cleanSourceIds = sourceSingerIds.map { it.trim() }.filter { it.isNotEmpty() && it != cleanTargetId }.distinct()
        require(cleanTargetId.isNotEmpty()) { "目標歌手 ID 不可空白" }
        require(cleanSourceIds.isNotEmpty()) { "請至少選擇一位要合併的來源歌手" }

        return database.runDb { conn ->
            val target = loadSingerById(conn, cleanTargetId)
                ?: throw IllegalArgumentException("找不到目標歌手：$cleanTargetId")
            val sources = cleanSourceIds.map { id ->
                loadSingerById(conn, id) ?: throw IllegalArgumentException("找不到來源歌手：$id")
            }

            val placeholders = cleanSourceIds.joinToString(",") { "?" }
            val affectedSongs = conn.queryOne(
                "SELECT COUNT(DISTINCT `songId`) AS cnt FROM `song_artists` WHERE `artistId` IN ($placeholders)",
                { ps -> cleanSourceIds.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }
            ) { rs -> rs.getInt("cnt") } ?: 0

            val mergedAliases = computeMergedAliases(target, sources)
            SingerMergePreview(
                targetSinger = target,
                sourceSingers = sources,
                affectedSongCount = affectedSongs,
                mergedAliases = mergedAliases
            )
        }
    }

    /**
     * 執行合併重複歌手：
     * 將來源歌手的所有歌曲關聯轉移至目標歌手（安全處理合唱同曲主鍵衝突），
     * 累積別名至目標歌手的 `alias` 欄位後刪除來源歌手。
     */
    suspend fun mergeSingers(sourceSingerIds: List<String>, targetSingerId: String): SingerMergeResult {
        val cleanTargetId = targetSingerId.trim()
        val cleanSourceIds = sourceSingerIds.map { it.trim() }.filter { it.isNotEmpty() && it != cleanTargetId }.distinct()
        require(cleanTargetId.isNotEmpty()) { "目標歌手 ID 不可空白" }
        require(cleanSourceIds.isNotEmpty()) { "請至少選擇一位要合併的來源歌手" }

        return database.withTransaction {
            database.runDb(setOf(KtvDatabase.TableTopic.ARTISTS, KtvDatabase.TableTopic.SONGS)) { conn ->
                val target = loadSingerById(conn, cleanTargetId)
                    ?: throw IllegalArgumentException("找不到目標歌手：$cleanTargetId")
                val sources = cleanSourceIds.map { id ->
                    loadSingerById(conn, id) ?: throw IllegalArgumentException("找不到來源歌手：$id")
                }

                val placeholders = cleanSourceIds.joinToString(",") { "?" }
                val affectedSongs = conn.queryOne(
                    "SELECT COUNT(DISTINCT `songId`) AS cnt FROM `song_artists` WHERE `artistId` IN ($placeholders)",
                    { ps -> cleanSourceIds.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }
                ) { rs -> rs.getInt("cnt") } ?: 0

                conn.executeUpdate(
                    """
                    INSERT OR IGNORE INTO `song_artists` (`songId`, `artistId`, `position`)
                    SELECT `songId`, ?, `position` FROM `song_artists`
                    WHERE `artistId` IN ($placeholders)
                    """.trimIndent()
                ) { ps ->
                    ps.setString(1, cleanTargetId)
                    cleanSourceIds.forEachIndexed { idx, id -> ps.setString(idx + 2, id) }
                }

                conn.executeUpdate(
                    "DELETE FROM `song_artists` WHERE `artistId` IN ($placeholders)"
                ) { ps -> cleanSourceIds.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }

                val finalAliases = computeMergedAliases(target, sources)
                conn.executeUpdate(
                    "UPDATE `artists` SET `alias` = ? WHERE `id` = ?"
                ) { ps ->
                    ps.setString(1, finalAliases.joinToString(ALIAS_DELIMITER))
                    ps.setString(2, cleanTargetId)
                }

                conn.executeUpdate(
                    "DELETE FROM `artists` WHERE `id` IN ($placeholders)"
                ) { ps -> cleanSourceIds.forEachIndexed { idx, id -> ps.setString(idx + 1, id) } }

                SingerMergeResult(
                    targetSingerId = cleanTargetId,
                    mergedSourceCount = sources.size,
                    updatedSongLinks = affectedSongs,
                    finalAliases = finalAliases
                )
            }
        }
    }

    private fun loadSingerById(conn: java.sql.Connection, id: String): ManagedSinger? =
        conn.queryOne(
            """
            SELECT a.*, COUNT(sa.`songId`) AS `songCount`
            FROM `artists` a
            LEFT JOIN `song_artists` sa ON sa.`artistId` = a.`id`
            WHERE a.`id` = ?
            GROUP BY a.`id`
            LIMIT 1
            """.trimIndent(),
            { it.setString(1, id) }
        ) { it.toManagedSinger() }

    private fun computeMergedAliases(target: ManagedSinger, sources: List<ManagedSinger>): List<String> {
        val collected = LinkedHashSet<String>()
        for (a in target.aliases) {
            if (a.isNotBlank() && !a.equals(target.name, ignoreCase = false)) collected.add(a)
        }
        for (src in sources) {
            if (src.name.isNotBlank() && !src.name.equals(target.name, ignoreCase = false)) {
                collected.add(src.name)
            }
            for (a in src.aliases) {
                if (a.isNotBlank() && !a.equals(target.name, ignoreCase = false)) {
                    collected.add(a)
                }
            }
        }
        return collected.toList()
    }

    private fun buildOrderBy(sortBy: SingerSortField, ascending: Boolean): String {
        val dir = if (ascending) "ASC" else "DESC"
        return when (sortBy) {
            SingerSortField.STROKE_COUNT -> if (ascending) {
                "CASE WHEN a.`strokeCount` <= 0 THEN 1 ELSE 0 END ASC, a.`strokeCount` ASC, a.`name` ASC"
            } else {
                "a.`strokeCount` DESC, a.`name` ASC"
            }
            SingerSortField.NAME -> "a.`name` $dir, a.`id` ASC"
            SingerSortField.SONG_COUNT -> "`songCount` $dir, a.`name` ASC"
            SingerSortField.BOPOMOFO -> "a.`bopomofoInitial` $dir, a.`name` ASC"
        }
    }

    private fun ResultSet.toManagedSinger(): ManagedSinger {
        val rawAlias = getString("alias").orEmpty()
        val aliases = if (rawAlias.isBlank()) {
            emptyList()
        } else {
            rawAlias.split(ALIAS_DELIMITER).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
        return ManagedSinger(
            id = getString("id"),
            name = getString("name"),
            aliases = aliases,
            type = getString("category"),
            strokeCount = getInt("strokeCount"),
            pinyinInitial = getString("pinyinInitial").orEmpty(),
            bopomofoInitial = getString("bopomofoInitial").orEmpty(),
            songCount = getInt("songCount")
        )
    }

    companion object {
        const val ALIAS_DELIMITER = "|"
    }
}
