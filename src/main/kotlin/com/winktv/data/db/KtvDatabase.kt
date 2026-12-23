package com.winktv.data.db

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.sqlite.SQLiteConfig
import java.io.Closeable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 與原 Android Room v5 Schema 100% 相容的純 SQLite 資料庫封裝：
 * 保持相同資料表與欄位名稱，確保未來若改寫為 C# (.NET 8) 可直接開啟同一個 ktv.db 無痛升級。
 */
class KtvDatabase(val dbFile: File) : Closeable {
    private class TxContext(val conn: Connection, val dirtyTables: MutableSet<TableTopic>) : CoroutineContext.Element {
        override val key: CoroutineContext.Key<TxContext> get() = Key
        companion object Key : CoroutineContext.Key<TxContext>
    }

    enum class TableTopic { SONGS, ARTISTS, VOLUMES, QUEUE, FAVORITES, HISTORY, SETTINGS }

    private val mutex = Mutex()
    private val readMutex = Mutex()
    internal val scanMutex = Mutex()
    private val connection: Connection
    private val readConnection: Connection

    private val songsChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    private val volumesChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val queueChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    private val _songsCacheEpoch = AtomicLong(0L)
    val songsCacheEpoch: Long get() = _songsCacheEpoch.get()
    private val lastDataVersion = AtomicLong(-1L)
    private val favoritesChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    private val historyChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    private val settingsChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    private val songDaoImpl = SongDao(this)
    private val artistDaoImpl = ArtistDao(this)
    private val storageVolumeDaoImpl = StorageVolumeDao(this)
    private val queueDaoImpl = QueueDao(this)
    private val favoriteDaoImpl = FavoriteDao(this)
    private val sungHistoryDaoImpl = SungHistoryDao(this)

    init {
        dbFile.parentFile?.mkdirs()
        Class.forName("org.sqlite.JDBC")
        val writeConfig = SQLiteConfig().apply {
            setBusyTimeout(5000)
            setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
        }
        connection = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}", writeConfig.toProperties())
        var openedReadConn: Connection? = null
        try {
            connection.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout = 5000;")
                st.execute("PRAGMA foreign_keys = ON;")
                st.execute("PRAGMA journal_mode = WAL;")
                st.execute("PRAGMA synchronous = NORMAL;")
            }
            createSchemaIfNeeded()
            seedDefaultFavoriteList()
            synchronized(connection) {
                com.winktv.data.songmgr.SongMgrSchemaMigration.migrate(connection)
                ensureKeyColumnsLocked(connection)
                lastDataVersion.set(queryDataVersionLocked(connection))
            }

            val readConfig = SQLiteConfig().apply {
                setBusyTimeout(5000)
            }
            openedReadConn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}", readConfig.toProperties())
            openedReadConn.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout = 5000;")
                st.execute("PRAGMA query_only = ON;")
            }
            readConnection = openedReadConn
        } catch (t: Throwable) {
            runCatching { openedReadConn?.takeIf { !it.isClosed }?.close() }
            runCatching { if (!connection.isClosed) connection.close() }
            throw t
        }
    }

    fun songDao(): SongDao = songDaoImpl
    fun artistDao(): ArtistDao = artistDaoImpl
    fun storageVolumeDao(): StorageVolumeDao = storageVolumeDaoImpl
    fun queueDao(): QueueDao = queueDaoImpl
    fun favoriteDao(): FavoriteDao = favoriteDaoImpl
    fun sungHistoryDao(): SungHistoryDao = sungHistoryDaoImpl

    /**
     * 偵測跨進程（例如 `SongMgr.exe`）對同一個 SQLite 資料庫檔提交的新異動；
     * 僅當另一條連線／進程提交交易使 `PRAGMA data_version` 遞增時回傳 `true` 並廣播刷新。
     */
    suspend fun pollExternalChanges(): Boolean {
        val changed = mutex.withLock {
            withContext(Dispatchers.IO) {
                synchronized(connection) {
                    val ver = queryDataVersionLocked(connection)
                    if (ver <= 0L) return@synchronized false
                    val prev = lastDataVersion.getAndSet(ver)
                    prev >= 0L && prev != ver
                }
            }
        }
        if (changed) {
            emitTopics(TableTopic.entries.toSet())
        }
        return changed
    }

    fun observeSongsChanges(): Flow<Long> =
        observe(TableTopic.SONGS, TableTopic.ARTISTS, TableTopic.VOLUMES) { songsCacheEpoch }

    /** 在單一唯讀交易快照中執行查詢，確保備份匯出等跨表讀取的一致性。 */
    suspend fun <T> withReadTransaction(block: suspend () -> T): T {
        val existingTx = coroutineContext[TxContext]
        if (existingTx != null) {
            return block()
        }
        return readMutex.withLock {
            var started = false
            try {
                withContext(Dispatchers.IO) {
                    synchronized(readConnection) {
                        readConnection.createStatement().use { it.execute("BEGIN DEFERRED;") }
                        started = true
                    }
                }
                val readTx = TxContext(readConnection, Collections.synchronizedSet(LinkedHashSet()))
                withContext(readTx) { block() }
            } finally {
                if (started) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            synchronized(readConnection) {
                                readConnection.createStatement().use { it.execute("COMMIT;") }
                            }
                        }.onFailure {
                            runCatching {
                                synchronized(readConnection) {
                                    readConnection.createStatement().use { st -> st.execute("ROLLBACK;") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun queryDataVersionLocked(conn: Connection): Long = runCatching {
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA data_version;").use { rs ->
                if (rs.next()) rs.getLong(1) else -1L
            }
        }
    }.getOrDefault(-1L)

    suspend fun <T> withTransaction(block: suspend () -> T): T {
        val existingTx = coroutineContext[TxContext]
        if (existingTx != null) {
            return block()
        }
        return mutex.withLock {
            val dirty = Collections.synchronizedSet(LinkedHashSet<TableTopic>())
            var txStarted = false
            var committed = false
            val result = try {
                withContext(Dispatchers.IO) {
                    synchronized(connection) {
                        connection.autoCommit = false
                        txStarted = true
                    }
                }
                val tx = TxContext(connection, dirty)
                val out = withContext(tx) { block() }
                withContext(NonCancellable + Dispatchers.IO) {
                    synchronized(connection) {
                        connection.commit()
                        committed = true
                    }
                }
                out
            } catch (t: Throwable) {
                if (txStarted && !committed) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            synchronized(connection) {
                                if (!connection.autoCommit) {
                                    connection.rollback()
                                }
                            }
                        }
                    }
                }
                throw t
            } finally {
                if (txStarted) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            synchronized(connection) {
                                if (!connection.autoCommit) {
                                    connection.autoCommit = true
                                }
                            }
                        }
                    }
                }
            }
            if (committed) {
                emitTopics(dirty.toSet())
            }
            result
        }
    }

    internal suspend fun <T> runDb(
        notifyTopic: TableTopic? = null,
        block: (Connection) -> T
    ): T = runDb(
        notifyTopics = if (notifyTopic != null) setOf(notifyTopic) else emptySet(),
        block = block
    )

    internal suspend fun <T> runDb(
        notifyTopics: Set<TableTopic>,
        block: (Connection) -> T
    ): T {
        val activeTx = coroutineContext[TxContext]
        if (activeTx != null) {
            val res = withContext(Dispatchers.IO) {
                synchronized(activeTx.conn) {
                    block(activeTx.conn)
                }
            }
            if (notifyTopics.isNotEmpty()) activeTx.dirtyTables.addAll(notifyTopics)
            return res
        }
        if (notifyTopics.isEmpty()) {
            return readMutex.withLock {
                withContext(Dispatchers.IO) {
                    synchronized(readConnection) {
                        block(readConnection)
                    }
                }
            }
        }
        val res = mutex.withLock {
            withContext(Dispatchers.IO) {
                synchronized(connection) {
                    block(connection)
                }
            }
        }
        emitTopics(notifyTopics)
        return res
    }

    internal fun <T> observe(vararg topics: TableTopic, loader: suspend () -> T): Flow<T> = channelFlow {
        val uniqueTopics = topics.distinct()
        if (uniqueTopics.isEmpty()) {
            send(loader())
            return@channelFlow
        }
        val trigger = Channel<Unit>(Channel.CONFLATED)
        for (topic in uniqueTopics) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                topicFlow(topic).collect {
                    trigger.trySend(Unit)
                }
            }
        }
        send(loader())
        while (true) {
            trigger.receive()
            send(loader())
        }
    }

    private fun topicFlow(topic: TableTopic): MutableSharedFlow<Unit> = when (topic) {
        TableTopic.SONGS -> songsChanges
        TableTopic.ARTISTS -> songsChanges
        TableTopic.VOLUMES -> volumesChanges
        TableTopic.QUEUE -> queueChanges
        TableTopic.FAVORITES -> favoritesChanges
        TableTopic.HISTORY -> historyChanges
        TableTopic.SETTINGS -> settingsChanges
    }

    private fun emitTopics(topics: Set<TableTopic>) {
        for (t in topics) {
            when (t) {
                TableTopic.SONGS, TableTopic.ARTISTS -> {
                    _songsCacheEpoch.incrementAndGet()
                    songsChanges.tryEmit(Unit)
                }
                TableTopic.VOLUMES -> {
                    _songsCacheEpoch.incrementAndGet()
                    volumesChanges.tryEmit(Unit)
                }
                TableTopic.QUEUE -> queueChanges.tryEmit(Unit)
                TableTopic.FAVORITES -> favoritesChanges.tryEmit(Unit)
                TableTopic.HISTORY -> historyChanges.tryEmit(Unit)
                TableTopic.SETTINGS -> settingsChanges.tryEmit(Unit)
            }
        }
    }

    suspend fun reindexAndAnalyze() {
        runDb(setOf(TableTopic.SONGS)) { conn ->
            conn.createStatement().use { st ->
                st.execute("REINDEX;")
                st.execute("ANALYZE;")
            }
        }
    }

    override fun close() {
        val closedCleanly = runCatching {
            runBlocking {
                withTimeoutOrNull(3_000L) {
                    readMutex.withLock {
                        synchronized(readConnection) {
                            if (!readConnection.isClosed) readConnection.close()
                        }
                    }
                    mutex.withLock {
                        synchronized(connection) {
                            if (!connection.isClosed) connection.close()
                        }
                    }
                    true
                } ?: false
            }
        }.getOrDefault(false)
        if (!closedCleanly) {
            runCatching {
                synchronized(readConnection) {
                    if (!readConnection.isClosed) readConnection.close()
                }
            }
            runCatching {
                synchronized(connection) {
                    if (!connection.isClosed) connection.close()
                }
            }
        }
    }

    private fun ensureKeyColumnsLocked(conn: Connection) {
        ensureColumnExistsLocked(conn, "songs", "preferredKeySemitones", "ALTER TABLE `songs` ADD COLUMN `preferredKeySemitones` INTEGER")
        ensureColumnExistsLocked(conn, "queue_entries", "keySemitones", "ALTER TABLE `queue_entries` ADD COLUMN `keySemitones` INTEGER")
    }

    private fun ensureColumnExistsLocked(conn: Connection, table: String, column: String, alterSql: String) {
        val existing = HashSet<String>()
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(`$table`)").use { rs ->
                while (rs.next()) {
                    existing.add(rs.getString("name").lowercase())
                }
            }
        }
        if (column.lowercase() !in existing) {
            try {
                conn.createStatement().use { it.execute(alterSql) }
            } catch (e: java.sql.SQLException) {
                if (e.message?.contains("duplicate column", ignoreCase = true) != true) {
                    throw e
                }
            }
        }
    }

    private fun createSchemaIfNeeded() {
        val statements = listOf(
            """
            CREATE TABLE IF NOT EXISTS `songs` (
                `id` TEXT NOT NULL,
                `path` TEXT NOT NULL,
                `volumeId` TEXT NOT NULL,
                `fileName` TEXT NOT NULL,
                `title` TEXT NOT NULL,
                `sizeBytes` INTEGER NOT NULL,
                `modifiedAt` INTEGER NOT NULL,
                `durationMs` INTEGER,
                `language` TEXT,
                `category` TEXT,
                `wordCount` INTEGER NOT NULL,
                `pinyinInitial` TEXT NOT NULL,
                `bopomofoInitial` TEXT NOT NULL,
                `channelMap` TEXT NOT NULL,
                `performanceType` TEXT,
                `available` INTEGER NOT NULL,
                `parseSucceeded` INTEGER NOT NULL,
                `addedAt` INTEGER NOT NULL,
                `lastSeenScanId` INTEGER NOT NULL,
                `playCount` INTEGER NOT NULL,
                `lastPlayedAt` INTEGER,
                `accompanimentPath` TEXT,
                `lyricsPath` TEXT,
                `songCode` TEXT,
                `channelMapSource` TEXT NOT NULL DEFAULT 'DEFAULT',
                `preferredKeySemitones` INTEGER,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_songs_path` ON `songs` (`path`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_volumeId` ON `songs` (`volumeId`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_title` ON `songs` (`title`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_language` ON `songs` (`language`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_category` ON `songs` (`category`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_wordCount` ON `songs` (`wordCount`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_available` ON `songs` (`available`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_playCount` ON `songs` (`playCount`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_addedAt` ON `songs` (`addedAt`)",
            "CREATE INDEX IF NOT EXISTS `index_songs_songCode` ON `songs` (`songCode`)",
            """
            CREATE TABLE IF NOT EXISTS `artists` (
                `id` TEXT NOT NULL,
                `name` TEXT NOT NULL,
                `nameKey` TEXT NOT NULL,
                `pinyinInitial` TEXT NOT NULL,
                `bopomofoInitial` TEXT NOT NULL,
                `category` TEXT,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_artists_name` ON `artists` (`name`)",
            "CREATE INDEX IF NOT EXISTS `index_artists_nameKey` ON `artists` (`nameKey`)",
            "CREATE INDEX IF NOT EXISTS `index_artists_pinyinInitial` ON `artists` (`pinyinInitial`)",
            "CREATE INDEX IF NOT EXISTS `index_artists_bopomofoInitial` ON `artists` (`bopomofoInitial`)",
            "CREATE INDEX IF NOT EXISTS `index_artists_category` ON `artists` (`category`)",
            """
            CREATE TABLE IF NOT EXISTS `song_artists` (
                `songId` TEXT NOT NULL,
                `artistId` TEXT NOT NULL,
                `position` INTEGER NOT NULL,
                PRIMARY KEY(`songId`, `artistId`),
                FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                FOREIGN KEY(`artistId`) REFERENCES `artists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_song_artists_artistId` ON `song_artists` (`artistId`)",
            """
            CREATE TABLE IF NOT EXISTS `storage_volumes` (
                `volumeId` TEXT NOT NULL,
                `rootPath` TEXT NOT NULL,
                `label` TEXT NOT NULL,
                `removable` INTEGER NOT NULL,
                `mounted` INTEGER NOT NULL,
                `lastScanAt` INTEGER,
                PRIMARY KEY(`volumeId`)
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_storage_volumes_rootPath` ON `storage_volumes` (`rootPath`)",
            """
            CREATE TABLE IF NOT EXISTS `queue_entries` (
                `id` TEXT NOT NULL,
                `songId` TEXT NOT NULL,
                `position` INTEGER NOT NULL,
                `queuedAt` INTEGER NOT NULL,
                `insertedFirst` INTEGER NOT NULL,
                `availableSnapshot` INTEGER NOT NULL,
                `requestedBy` TEXT,
                `keySemitones` INTEGER,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_queue_entries_position` ON `queue_entries` (`position`)",
            "CREATE INDEX IF NOT EXISTS `index_queue_entries_songId` ON `queue_entries` (`songId`)",
            """
            CREATE TABLE IF NOT EXISTS `favorite_lists` (
                `id` TEXT NOT NULL,
                `name` TEXT NOT NULL,
                `sortOrder` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_favorite_lists_name` ON `favorite_lists` (`name`)",
            """
            CREATE TABLE IF NOT EXISTS `favorites` (
                `listId` TEXT NOT NULL,
                `songId` TEXT NOT NULL,
                `addedAt` INTEGER NOT NULL,
                PRIMARY KEY(`listId`, `songId`),
                FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                FOREIGN KEY(`listId`) REFERENCES `favorite_lists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_favorites_songId` ON `favorites` (`songId`)",
            "CREATE INDEX IF NOT EXISTS `index_favorites_listId` ON `favorites` (`listId`)",
            """
            CREATE TABLE IF NOT EXISTS `sung_history` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `songId` TEXT NOT NULL,
                `playedAt` INTEGER NOT NULL,
                FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_sung_history_songId` ON `sung_history` (`songId`)",
            "CREATE INDEX IF NOT EXISTS `index_sung_history_playedAt` ON `sung_history` (`playedAt`)"
        )
        synchronized(connection) {
            connection.createStatement().use { st ->
                for (sql in statements) {
                    st.execute(sql)
                }
            }
        }
    }

    private fun seedDefaultFavoriteList() {
        synchronized(connection) {
            connection.prepareStatement(
                """
                INSERT OR IGNORE INTO `favorite_lists` (`id`, `name`, `sortOrder`, `createdAt`)
                VALUES (?, ?, 0, 0)
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, FavoriteListEntity.DEFAULT_LIST_ID)
                ps.setString(2, FavoriteListEntity.DEFAULT_LIST_NAME)
                ps.executeUpdate()
            }
        }
    }
}

internal inline fun <T> Connection.queryList(
    sql: String,
    bind: (PreparedStatement) -> Unit = {},
    mapper: (ResultSet) -> T
): List<T> {
    prepareStatement(sql).use { ps ->
        bind(ps)
        ps.executeQuery().use { rs ->
            val out = ArrayList<T>()
            while (rs.next()) {
                out.add(mapper(rs))
            }
            return out
        }
    }
}

internal inline fun <T> Connection.queryOne(
    sql: String,
    bind: (PreparedStatement) -> Unit = {},
    mapper: (ResultSet) -> T
): T? {
    prepareStatement(sql).use { ps ->
        bind(ps)
        ps.executeQuery().use { rs ->
            return if (rs.next()) mapper(rs) else null
        }
    }
}

internal fun Connection.executeUpdate(
    sql: String,
    bind: (PreparedStatement) -> Unit = {}
): Int {
    prepareStatement(sql).use { ps ->
        bind(ps)
        return ps.executeUpdate()
    }
}

internal fun PreparedStatement.setNullableString(index: Int, value: String?) {
    if (value == null) setNull(index, java.sql.Types.VARCHAR) else setString(index, value)
}

internal fun PreparedStatement.setNullableLong(index: Int, value: Long?) {
    if (value == null) setNull(index, java.sql.Types.BIGINT) else setLong(index, value)
}

internal fun PreparedStatement.setNullableInt(index: Int, value: Int?) {
    if (value == null) setNull(index, java.sql.Types.INTEGER) else setInt(index, value)
}

internal fun ResultSet.getNullableLong(col: String): Long? {
    val v = getLong(col)
    return if (wasNull()) null else v
}

internal fun Statement.executeIgnore(sql: String) {
    execute(sql)
}
