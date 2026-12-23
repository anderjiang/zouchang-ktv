package com.winktv.data.songmgr

import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import java.sql.Connection
import java.sql.SQLException
import java.util.Locale

/**
 * Modern SongMgr 資料庫向後相容遷移器（冪等執行）：
 * 安全擴充既有的 `songs`、`artists` 資料表，並建立 `songmgr_settings` 與 `songmgr_migrations`。
 */
object SongMgrSchemaMigration {

    const val CURRENT_SCHEMA_VERSION = 1

    private val SONG_EXTRA_COLUMNS = listOf(
        "versionCategory" to "ALTER TABLE `songs` ADD COLUMN `versionCategory` TEXT",
        "vocalTrack" to "ALTER TABLE `songs` ADD COLUMN `vocalTrack` INTEGER NOT NULL DEFAULT 0",
        "fileFormat" to "ALTER TABLE `songs` ADD COLUMN `fileFormat` TEXT NOT NULL DEFAULT ''",
        "volumeOffset" to "ALTER TABLE `songs` ADD COLUMN `volumeOffset` INTEGER NOT NULL DEFAULT 0",
        "createdAt" to "ALTER TABLE `songs` ADD COLUMN `createdAt` INTEGER NOT NULL DEFAULT 0"
    )

    private val ARTIST_EXTRA_COLUMNS = listOf(
        "alias" to "ALTER TABLE `artists` ADD COLUMN `alias` TEXT NOT NULL DEFAULT ''",
        "strokeCount" to "ALTER TABLE `artists` ADD COLUMN `strokeCount` INTEGER NOT NULL DEFAULT 0"
    )

    private val EXTRA_TABLES_AND_INDEXES = listOf(
        """
        CREATE TABLE IF NOT EXISTS `songmgr_migrations` (
            `version` INTEGER PRIMARY KEY NOT NULL,
            `name` TEXT NOT NULL,
            `appliedAt` INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS `songmgr_settings` (
            `key` TEXT PRIMARY KEY NOT NULL,
            `value` TEXT NOT NULL,
            `updatedAt` INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS `index_songs_fileFormat` ON `songs` (`fileFormat`)",
        "CREATE INDEX IF NOT EXISTS `index_songs_versionCategory` ON `songs` (`versionCategory`)",
        "CREATE INDEX IF NOT EXISTS `index_songs_vocalTrack` ON `songs` (`vocalTrack`)",
        "CREATE INDEX IF NOT EXISTS `index_artists_strokeCount` ON `artists` (`strokeCount`)"
    )

    fun migrate(connection: Connection) {
        if (currentVersion(connection) >= CURRENT_SCHEMA_VERSION) {
            return
        }
        val manageTx = connection.autoCommit
        if (manageTx) {
            connection.createStatement().use { it.execute("BEGIN IMMEDIATE;") }
        }
        try {
            if (currentVersion(connection) >= CURRENT_SCHEMA_VERSION) {
                if (manageTx) {
                    connection.createStatement().use { it.execute("COMMIT;") }
                }
                return
            }

            val songColumns = readTableColumns(connection, "songs")
            for ((colName, ddl) in SONG_EXTRA_COLUMNS) {
                if (colName.lowercase(Locale.ROOT) !in songColumns) {
                    executeAddColumnIdempotent(connection, ddl)
                }
            }

            val artistColumns = readTableColumns(connection, "artists")
            for ((colName, ddl) in ARTIST_EXTRA_COLUMNS) {
                if (colName.lowercase(Locale.ROOT) !in artistColumns) {
                    executeAddColumnIdempotent(connection, ddl)
                }
            }

            connection.createStatement().use { st ->
                for (sql in EXTRA_TABLES_AND_INDEXES) {
                    st.execute(sql)
                }
            }

            backfillLegacyRows(connection)

            connection.prepareStatement(
                "INSERT OR IGNORE INTO `songmgr_migrations` (`version`, `name`, `appliedAt`) VALUES (?, ?, ?)"
            ).use { ps ->
                ps.setInt(1, CURRENT_SCHEMA_VERSION)
                ps.setString(2, "songmgr_v1_initial_extensions")
                ps.setLong(3, System.currentTimeMillis())
                ps.executeUpdate()
            }

            if (manageTx) {
                connection.createStatement().use { it.execute("COMMIT;") }
            }
        } catch (t: Throwable) {
            if (manageTx) {
                runCatching { connection.createStatement().use { it.execute("ROLLBACK;") } }
            }
            throw t
        }
    }

    private fun executeAddColumnIdempotent(connection: Connection, ddl: String) {
        try {
            connection.createStatement().use { it.execute(ddl) }
        } catch (e: SQLException) {
            if (e.message?.contains("duplicate column", ignoreCase = true) != true) {
                throw e
            }
        }
    }

    fun currentVersion(connection: Connection): Int {
        val hasTable = connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='songmgr_migrations' LIMIT 1"
        ).use { ps ->
            ps.executeQuery().use { rs -> rs.next() }
        }
        if (!hasTable) return 0
        return connection.createStatement().use { st ->
            st.executeQuery("SELECT COALESCE(MAX(version), 0) FROM `songmgr_migrations`").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
    }

    private fun readTableColumns(connection: Connection, tableName: String): Set<String> {
        val cols = HashSet<String>()
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(`$tableName`)").use { rs ->
                while (rs.next()) {
                    val name = rs.getString("name")
                    if (!name.isNullOrBlank()) {
                        cols.add(name.lowercase(Locale.ROOT))
                    }
                }
            }
        }
        return cols
    }

    private fun backfillLegacyRows(connection: Connection) {
        // 1. 回填 createdAt
        connection.createStatement().use { st ->
            st.executeUpdate("UPDATE `songs` SET `createdAt` = `addedAt` WHERE `createdAt` = 0 AND `addedAt` > 0")
        }

        // 2. 回填小寫副檔名 fileFormat（略過 YouTube 虛擬曲目，避免把上傳者名稱中的 '.' 誤當副檔名）
        val pendingFormat = ArrayList<Pair<String, String>>()
        connection.createStatement().use { st ->
            st.executeQuery("SELECT `id`, `fileName`, `path` FROM `songs` WHERE `fileFormat` = '' AND `volumeId` != 'youtube'").use { rs ->
                while (rs.next()) {
                    val id = rs.getString("id")
                    val fileName = rs.getString("fileName").orEmpty().ifBlank {
                        rs.getString("path").orEmpty().replace('\\', '/').substringAfterLast('/')
                    }
                    val (_, ext) = TagNormalizer.splitFileExtension(fileName)
                    if (ext.isNotEmpty()) {
                        pendingFormat.add(id to ext)
                    }
                }
            }
        }
        if (pendingFormat.isNotEmpty()) {
            connection.prepareStatement("UPDATE `songs` SET `fileFormat` = ? WHERE `id` = ?").use { ps ->
                for ((id, ext) in pendingFormat) {
                    ps.setString(1, ext)
                    ps.setString(2, id)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }

        // 3. 回填明確指定過聲道的舊歌 vocalTrack
        val pendingVocal = ArrayList<Pair<String, Int>>()
        connection.createStatement().use { st ->
            st.executeQuery(
                "SELECT `id`, `channelMap`, `channelMapSource` FROM `songs` WHERE `vocalTrack` = 0 AND `channelMapSource` IN ('FILENAME', 'MANUAL', 'AUTO')"
            ).use { rs ->
                while (rs.next()) {
                    val id = rs.getString("id")
                    val mapped = when (rs.getString("channelMap")) {
                        "LEFT_VOCAL_RIGHT_ORIGINAL" -> VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL.code
                        "LEFT_ORIGINAL_RIGHT_VOCAL" -> VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL.code
                        "STEREO_VOCAL_CANCEL" -> VocalTrackSetting.STEREO_VOCAL_CANCEL.code
                        else -> VocalTrackSetting.UNSPECIFIED.code
                    }
                    if (mapped != VocalTrackSetting.UNSPECIFIED.code) {
                        pendingVocal.add(id to mapped)
                    }
                }
            }
        }
        if (pendingVocal.isNotEmpty()) {
            connection.prepareStatement("UPDATE `songs` SET `vocalTrack` = ? WHERE `id` = ?").use { ps ->
                for ((id, code) in pendingVocal) {
                    ps.setInt(1, code)
                    ps.setString(2, id)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }
}
