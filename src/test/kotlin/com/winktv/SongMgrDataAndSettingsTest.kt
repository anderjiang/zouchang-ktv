package com.winktv

import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.SongEntity
import com.winktv.data.songmgr.SongMgrSchemaMigration
import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.data.songmgr.SongMgrSingerRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.BatchSongPatch
import com.winktv.domain.songmgr.model.LanguageCodeRange
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.PatchValue
import com.winktv.domain.songmgr.model.SingerSortField
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.model.SongQueryFilter
import com.winktv.domain.songmgr.model.SongSortField
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.domain.songmgr.parser.SongFileNameEngine
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.sql.DriverManager

class SongMgrDataAndSettingsTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun migratesLegacyV5DatabaseIdempotentlyAndBackfillsColumns() = runBlocking {
        val dbFile = tempFolder.newFile("legacy_ktv.db")
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE `songs` (
                        `id` TEXT PRIMARY KEY NOT NULL,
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
                        `channelMapSource` TEXT NOT NULL DEFAULT 'DEFAULT'
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE `artists` (
                        `id` TEXT PRIMARY KEY NOT NULL,
                        `name` TEXT NOT NULL,
                        `nameKey` TEXT NOT NULL,
                        `pinyinInitial` TEXT NOT NULL,
                        `bopomofoInitial` TEXT NOT NULL,
                        `category` TEXT
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    INSERT INTO `songs` VALUES (
                        'old_1', 'D:\Songs\晴天.mpg', 'local', '晴天.mpg', '晴天',
                        1024, 1700000000, 240000, '國語', '男歌手', 2, 'QT', 'ㄑㄊ',
                        'LEFT_ORIGINAL_RIGHT_VOCAL', NULL, 1, 1, 1700001234, 1, 5, NULL,
                        NULL, NULL, '10001', 'MANUAL'
                    )
                    """.trimIndent()
                )
                st.execute(
                    "INSERT INTO `artists` VALUES ('art_1', '周杰倫', '周杰倫', 'ZJL', 'ㄓㄐㄌ', '男歌手')"
                )
            }
            assertEquals(0, SongMgrSchemaMigration.currentVersion(conn))
        }

        // 以 KtvDatabase 開啟觸發 Migration，並驗證冪等性
        KtvDatabase(dbFile).use { db ->
            val repo = SongMgrSongRepository(db)
            val migrated = repo.findById("old_1")
            assertNotNull(migrated)
            assertEquals("mpg", migrated!!.fileFormat)
            assertEquals(1700001234L, migrated.createdAt)
            assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, migrated.vocalTrack)
            assertEquals("10001", migrated.songCode)

            val singerRepo = SongMgrSingerRepository(db)
            val artist = singerRepo.findById("art_1")
            assertNotNull(artist)
            assertEquals(0, artist!!.strokeCount)
            assertTrue(artist.aliases.isEmpty())
        }

        // 第二次開啟確保冪等且版本為 CURRENT_SCHEMA_VERSION
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            SongMgrSchemaMigration.migrate(conn)
            assertEquals(SongMgrSchemaMigration.CURRENT_SCHEMA_VERSION, SongMgrSchemaMigration.currentVersion(conn))
        }
    }

    @Test
    fun loadsDefaultsAndPersistsSettingsIncludingOpenCcSwitch() = runBlocking {
        val dbFile = tempFolder.newFile("settings_ktv.db")
        KtvDatabase(dbFile).use { db ->
            val settingsRepo = SongMgrSettingsRepository(db, defaultLibraryRoot = "D:\\KTV_Library")

            val defaults = settingsRepo.load()
            assertEquals(
                setOf("mp4", "mkv", "mpg", "avi", "dat", "vob", "ts", "wmv"),
                defaults.allowedExtensions
            )
            assertEquals(5, defaults.songCodeDigits)
            assertEquals("D:\\KTV_Library", defaults.libraryRootPath)
            assertEquals(AddSongMode.IN_PLACE, defaults.addSongMode)
            assertTrue(defaults.openCcEnabled)

            val updated = defaults.copy(
                songCodeDigits = 6,
                libraryRootPath = "E:\\MyKTV",
                addSongMode = AddSongMode.AUTO_MOVE,
                watchFolderPath = "E:\\Inbox",
                openCcEnabled = false,
                languageCodeRanges = SongMgrSettings.defaultCodeRanges(6) +
                    LanguageCodeRange("越南語", 995000, 999999)
            )
            settingsRepo.save(updated)

            val reloaded = settingsRepo.load()
            assertEquals(6, reloaded.songCodeDigits)
            assertEquals("E:\\MyKTV", reloaded.libraryRootPath)
            assertEquals(AddSongMode.AUTO_MOVE, reloaded.addSongMode)
            assertEquals("E:\\Inbox", reloaded.watchFolderPath)
            assertFalse(reloaded.openCcEnabled)
            assertEquals(ScriptConversionMode.NONE, reloaded.toParsingProfile().scriptConversionMode)
            assertTrue(reloaded.languageCodeRanges.any { it.language == "越南語" && it.startCode == 995000 })

            // 關閉 OpenCC 開關後，直接驅動 SongFileNameEngine 應保留簡體原字
            val engine = SongFileNameEngine(reloaded.toParsingProfile())
            val parsed = engine.parse("周杰伦 - 晴天.mp4")
            assertEquals(listOf("周杰伦"), parsed.singers)
        }
    }

    @Test
    fun supportsSongCrudFilteredPagingSearchAndBatchUpdate() = runBlocking {
        val dbFile = tempFolder.newFile("songs_ktv.db")
        KtvDatabase(dbFile).use { db ->
            val repo = SongMgrSongRepository(db)
            val singerRepo = SongMgrSingerRepository(db)

            val s1 = repo.upsert(
                ManagedSong(
                    songCode = "10001",
                    title = "晴天",
                    singers = listOf("周杰倫"),
                    language = "國語",
                    singerType = "男歌手",
                    versionCategory = "原版",
                    vocalTrack = VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL,
                    filePath = "D:\\KTV\\10001.mp4",
                    sizeBytes = 1000L
                )
            )
            val s2 = repo.upsert(
                ManagedSong(
                    songCode = "50001",
                    title = "家後",
                    singers = listOf("江蕙"),
                    language = "台語",
                    singerType = "女歌手",
                    versionCategory = "演唱會",
                    vocalTrack = VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL,
                    filePath = "D:\\KTV\\50001.mpg",
                    sizeBytes = 2000L
                )
            )
            val s3 = repo.upsert(
                ManagedSong(
                    songCode = null,
                    title = "100%_幸福",
                    singers = emptyList(),
                    language = null,
                    filePath = "D:\\KTV\\unknown.mkv",
                    sizeBytes = 3000L
                )
            )

            // 幫周杰倫加上簡體別名，測試透過別名搜尋歌曲
            val jay = singerRepo.findByName("周杰倫")!!
            singerRepo.upsert(jay.copy(aliases = listOf("周杰伦", "Jay Chou")))

            // 1. 透過歌手別名模糊搜尋
            val aliasPage = repo.queryPage(SongQueryFilter(keyword = "Jay"))
            assertEquals(1, aliasPage.totalCount)
            assertEquals("晴天", aliasPage.items[0].title)

            // 2. LIKE 特殊字元（%）跳脫搜尋
            val percentPage = repo.queryPage(SongQueryFilter(keyword = "100%"))
            assertEquals(1, percentPage.totalCount)
            assertEquals(s3.id, percentPage.items[0].id)

            // 3. 篩選副檔名與缺少欄位
            val mpgPage = repo.queryPage(SongQueryFilter(fileFormat = "MPG"))
            assertEquals(1, mpgPage.totalCount)
            assertEquals("家後", mpgPage.items[0].title)

            val missingPage = repo.queryPage(SongQueryFilter(missingMetadataOnly = true))
            assertEquals(1, missingPage.totalCount)
            assertEquals(s3.id, missingPage.items[0].id)

            // 4. 分頁檢查
            val p1 = repo.queryPage(SongQueryFilter(sortBy = SongSortField.SONG_CODE), page = 1, pageSize = 2)
            assertEquals(3, p1.totalCount)
            assertEquals(2, p1.totalPages)
            assertTrue(p1.hasNext)
            assertFalse(p1.hasPrevious)
            assertEquals(2, p1.items.size)

            val p2 = repo.queryPage(SongQueryFilter(sortBy = SongSortField.SONG_CODE), page = 2, pageSize = 2)
            assertEquals(1, p2.items.size)
            assertFalse(p2.hasNext)
            assertTrue(p2.hasPrevious)

            // 5. 批次修改：同時改語系、分類、聲道、音量微調與點播次數
            val updatedRows = repo.batchUpdate(
                songIds = listOf(s1.id, s3.id),
                patch = BatchSongPatch(
                    language = PatchValue.Set("國語"),
                    versionCategory = PatchValue.Set("DJ版"),
                    vocalTrack = PatchValue.Set(VocalTrackSetting.TRACK_2_VOCAL),
                    volumeOffset = PatchValue.Set(-4),
                    playCount = PatchValue.Set(18L)
                )
            )
            assertEquals(2, updatedRows)

            val reloadedS3 = repo.findById(s3.id)!!
            assertEquals("國語", reloadedS3.language)
            assertEquals("DJ版", reloadedS3.versionCategory)
            assertEquals(VocalTrackSetting.TRACK_2_VOCAL, reloadedS3.vocalTrack)
            assertEquals(ChannelMapSource.MANUAL, reloadedS3.channelMapSource)
            assertEquals(-4, reloadedS3.volumeOffset)
            assertEquals(18L, reloadedS3.playCount)

            assertTrue(repo.updatePlayCount(s3.id, 42L))
            assertEquals(42L, repo.findById(s3.id)?.playCount)

            // 確認歌曲編號查重
            assertTrue(repo.existsSongCode("10001"))
            assertFalse(repo.existsSongCode("10001", excludeSongId = s1.id))
            assertEquals(setOf("10001", "50001"), repo.listAllUsedSongCodes())

            // 刪除驗證
            assertTrue(repo.deleteById(s2.id, cleanOrphanArtists = true))
            assertNull(repo.findById(s2.id))
        }
    }

    @Test
    fun previewsAndReplacesRootPathSafelyWithoutSilentOverwrite() = runBlocking {
        val dbFile = tempFolder.newFile("path_replace.db")
        KtvDatabase(dbFile).use { db ->
            val repo = SongMgrSongRepository(db)

            val s1 = repo.upsert(
                ManagedSong(
                    songCode = "10001",
                    title = "晴天",
                    filePath = "D:\\KTV\\國語\\晴天.mp4",
                    accompanimentPath = "D:\\KTV\\國語\\晴天_伴唱.mp3",
                    lyricsPath = "D:\\KTV\\國語\\晴天.lrc"
                )
            )
            val s2 = repo.upsert(
                ManagedSong(
                    songCode = "10002",
                    title = "七里香",
                    filePath = "D:\\KTV2\\國語\\七里香.mp4" // 相似字首不應被誤改
                )
            )

            // 正常取代（測試 Windows 大小寫與斜線容錯）
            val preview = repo.previewReplaceRootPath("d:/ktv", "E:\\NewKTV")
            assertEquals(1, preview.size)
            assertEquals(s1.id, preview[0].songId)
            assertEquals("E:\\NewKTV\\國語\\晴天.mp4", preview[0].newPath)
            assertFalse(preview[0].conflict)

            val count = repo.replaceRootPath("d:/ktv", "E:\\NewKTV")
            assertEquals(1, count)

            val updatedS1 = repo.findById(s1.id)!!
            assertEquals("E:\\NewKTV\\國語\\晴天.mp4", updatedS1.filePath)
            assertEquals("E:\\NewKTV\\國語\\晴天_伴唱.mp3", updatedS1.accompanimentPath)
            assertEquals("E:\\NewKTV\\國語\\晴天.lrc", updatedS1.lyricsPath)
            assertEquals("D:\\KTV2\\國語\\七里香.mp4", repo.findById(s2.id)!!.filePath)

            // 衝突測試：若 D:\KTV2\國語\晴天.mp4 已存在，把 E:\NewKTV 換成 D:\KTV2 必須被攔截
            repo.upsert(
                ManagedSong(
                    songCode = "10003",
                    title = "衝突測試",
                    filePath = "D:\\KTV2\\國語\\晴天.mp4"
                )
            )
            val conflictPreview = repo.previewReplaceRootPath("E:\\NewKTV", "D:\\KTV2")
            assertTrue(conflictPreview.any { it.conflict })

            var blocked = false
            try {
                repo.replaceRootPath("E:\\NewKTV", "D:\\KTV2")
            } catch (_: IllegalStateException) {
                blocked = true
            }
            assertTrue("衝突時必須拒絕執行取代", blocked)
        }
    }

    @Test
    fun supportsSingerCrudSortingAndSafeDuplicateMerge() = runBlocking {
        val dbFile = tempFolder.newFile("singers_ktv.db")
        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val singerRepo = SongMgrSingerRepository(db)

            val jayTrad = singerRepo.upsert(
                ManagedSinger(name = "周杰倫", aliases = listOf("周董"), type = "男歌手", strokeCount = 8)
            )
            val jaySimp = singerRepo.upsert(
                ManagedSinger(name = "周杰伦", aliases = listOf("Jay"), type = "男歌手", strokeCount = 8)
            )
            val amei = singerRepo.upsert(
                ManagedSinger(name = "張惠妹", type = "女歌手", strokeCount = 11)
            )

            // 歌曲 1：純周杰伦（簡體）；歌曲 2：周杰倫 & 周杰伦（測試同首歌重複關聯主鍵不衝突）
            songRepo.upsert(
                ManagedSong(
                    songCode = "10010",
                    title = "七里香",
                    singers = listOf("周杰伦"),
                    language = "國語",
                    filePath = "D:\\KTV\\10010.mp4"
                )
            )
            songRepo.upsert(
                ManagedSong(
                    songCode = "10011",
                    title = "雙節棍",
                    singers = listOf("周杰倫", "周杰伦"),
                    language = "國語",
                    filePath = "D:\\KTV\\10011.mp4"
                )
            )

            // 筆畫排序驗證
            val sortedPage = singerRepo.queryPage(sortBy = SingerSortField.STROKE_COUNT, ascending = true)
            assertEquals(3, sortedPage.totalCount)
            assertEquals(listOf("周杰伦", "周杰倫", "張惠妹"), sortedPage.items.map { it.name })

            // 乾跑預覽合併
            val mergePreview = singerRepo.previewMerge(listOf(jaySimp.id), jayTrad.id)
            assertEquals(2, mergePreview.affectedSongCount)
            assertEquals(listOf("周董", "周杰伦", "Jay"), mergePreview.mergedAliases)

            // 執行合併
            val mergeResult = singerRepo.mergeSingers(listOf(jaySimp.id), jayTrad.id)
            assertEquals(1, mergeResult.mergedSourceCount)
            assertEquals(2, mergeResult.updatedSongLinks)
            assertNull(singerRepo.findById(jaySimp.id))

            val updatedJay = singerRepo.findById(jayTrad.id)!!
            assertEquals(listOf("周董", "周杰伦", "Jay"), updatedJay.aliases)
            assertEquals(2, updatedJay.songCount)

            // 確認張惠妹未受影響並可刪除
            assertTrue(singerRepo.deleteById(amei.id))
            assertNull(singerRepo.findById(amei.id))

            // 確保 ChannelMap 橋接仍保持一致
            assertEquals(ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL, VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL.toChannelMap())
        }
    }

    @Test
    fun editingSongPreservesLegacyChannelMapUpdatesPerformanceTypePlayCountAndRecomputesTitleIndexes() = runBlocking {
        val dbFile = tempFolder.newFile("edit_preserve.db")
        KtvDatabase(dbFile).use { db ->
            db.songDao().insertIfNew(
                SongEntity(
                    id = "legacy_ch_1",
                    path = "D:\\KTV\\10099.mp4",
                    volumeId = "local_0",
                    fileName = "10099.mp4",
                    title = "晴天",
                    sizeBytes = 2048L,
                    modifiedAt = 100L,
                    durationMs = 180_000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 2,
                    pinyinInitial = "QT",
                    bopomofoInitial = "ㄑㄊ",
                    channelMap = ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 100L,
                    playCount = 5L,
                    songCode = "10099",
                    channelMapSource = ChannelMapSource.MANUAL.name
                )
            )
            // 模擬舊版資料表 vocalTrack=0 但 channelMap=LEFT_ORIGINAL_RIGHT_VOCAL
            DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { rawConn ->
                rawConn.createStatement().use { st ->
                    st.executeUpdate("UPDATE songs SET vocalTrack = 0 WHERE id = 'legacy_ch_1'")
                }
            }

            val songRepo = SongMgrSongRepository(db)
            val loaded = songRepo.findById("legacy_ch_1")!!
            assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, loaded.vocalTrack)

            // 修改歌名、版本分類與點播次數並存檔（應保留原本聲道，同時更新字數／首碼／performanceType／playCount）
            val updated = songRepo.upsert(
                loaded.copy(
                    title = "龍捲風暴雨版",
                    versionCategory = "演唱會",
                    playCount = 88L
                ),
                updatePlayCountOnConflict = true
            )
            assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, updated.vocalTrack)
            assertEquals(6, updated.wordCount)
            assertEquals("LJFBYB", updated.pinyinInitial)
            assertEquals(88L, updated.playCount)

            val rawEntity = db.songDao().findById("legacy_ch_1")!!
            assertEquals(ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL.name, rawEntity.channelMap)
            assertEquals("演唱會", rawEntity.performanceType)
            assertEquals(88L, rawEntity.playCount)
            assertEquals(6, rawEntity.wordCount)
        }
    }
}
