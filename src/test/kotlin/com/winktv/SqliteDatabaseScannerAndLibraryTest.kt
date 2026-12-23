package com.winktv

import com.winktv.data.db.ArtistDao
import com.winktv.data.db.ArtistEntity
import com.winktv.data.db.FavoriteEntity
import com.winktv.data.db.FavoriteListEntity
import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.QueueEntryEntity
import com.winktv.data.db.SongArtistEntity
import com.winktv.data.db.SongEntity
import com.winktv.data.db.SqlQueryEscaper
import com.winktv.data.db.SungHistoryEntity
import com.winktv.data.settings.KtvSettingsSnapshot
import com.winktv.data.settings.KtvSettingsStore
import com.winktv.data.songmgr.SongMgrSchemaMigration
import com.winktv.data.songmgr.SongMgrSingerRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.data.storage.StorageRoot
import com.winktv.data.storage.StorageVolumeProvider
import com.winktv.data.storage.WindowsStorageVolumeProvider
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.SongIdHasher
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.player.PlaybackMode
import com.winktv.domain.scan.CleanupScope
import com.winktv.domain.scan.LibraryEnvironment
import com.winktv.domain.scan.LibraryManager
import com.winktv.domain.scan.MediaLibraryScanner
import com.winktv.domain.scan.ScanOptions
import com.winktv.domain.scan.UsbImporter
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class SqliteDatabaseScannerAndLibraryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class FakeVolumeProvider(
        private val localDirs: List<File>,
        private val importDir: File,
        var usbRoots: List<StorageRoot> = emptyList()
    ) : StorageVolumeProvider {
        override fun mountedRoots(): List<StorageRoot> {
            val locals = localDirs.mapIndexed { idx, dir ->
                StorageRoot("local_$idx", dir, "本機$idx", removable = false, mounted = true)
            }
            return locals + usbRoots
        }

        override fun localDirectories(): List<File> = localDirs
        override fun importTargetDirectory(): File = importDir
        override fun rootFromMediaPath(path: String?): File? = null
    }

    @Test
    fun scansMultiLocalFoldersAndSidecarsAndDeduplicatesUsbWithoutCascadeWipe() = runBlocking {
        val dbFile = temp.newFile("ktv.db")
        val local1 = temp.newFolder("Songs")
        val local2 = temp.newFolder("CustomDisk")
        val imported = temp.newFolder("Imported")
        val usbDir = temp.newFolder("UsbDrive")

        val song1 = File(local1, "周杰倫 - 晴天.mpg").apply { writeBytes(ByteArray(1200) { 1 }) }
        File(local1, "周杰倫 - 晴天.lrc").writeText("[00:05.00]故事的小黃花")
        File(local1, "周杰倫 - 晴天_伴唱.mp3").writeBytes(ByteArray(300) { 2 })
        File(local2, "張惠妹 - 聽海.mkv").writeBytes(ByteArray(1500) { 3 })

        // USB 上有與本機重複（同名同大小）與全新曲目各一首
        File(usbDir, "周杰倫 - 晴天.mpg").writeBytes(ByteArray(1200) { 1 })
        val usbNew = File(usbDir, "1001_國_女_蔡依林_日不落.mp4").apply { writeBytes(ByteArray(2000) { 4 }) }

        val usbRoot = StorageRoot("usb_e", usbDir, "USB (E:)", removable = true, mounted = true)
        val provider = FakeVolumeProvider(listOf(local1, local2, imported), imported, listOf(usbRoot))

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)

            val localSum = scanner.scanLocal(deactivateRemovable = true)
            assertEquals(2, localSum.scannedFiles)

            val usbSum = scanner.scanRemovable()
            assertEquals(1, usbSum.scannedFiles)
            assertEquals(1, usbSum.skippedDuplicateFiles)

            val allSummary = db.songDao().getAvailableSummary()
            assertEquals(3, allSummary.totalAvailable)
            assertEquals(2, allSummary.localAvailable)
            assertEquals(1, allSummary.usbAvailable)

            val sunny = db.songDao().findByPath(song1.canonicalPath)!!
            assertNotNull(sunny.lyricsPath)
            assertNotNull(sunny.accompanimentPath)

            // 對 USB 歌曲加入收藏、待播與已唱歷史，拔除 USB 後應僅停用 (available=0)，絕不因級聯刪除毀損紀錄
            val jolin = db.songDao().findByPath(usbNew.canonicalPath)!!
            db.favoriteDao().ensureDefaultList()
            db.favoriteDao().insert(FavoriteEntity(FavoriteListEntity.DEFAULT_LIST_ID, jolin.id, 100L))
            db.queueDao().insert(QueueEntryEntity("q1", jolin.id, 0, 100L, false, true))
            db.sungHistoryDao().insert(SungHistoryEntity(songId = jolin.id, playedAt = 100L))

            provider.usbRoots = emptyList()
            scanner.markUnmounted(usbDir.absolutePath, removeQueueItems = false)

            assertFalse(db.songDao().findById(jolin.id)!!.available)
            assertTrue(db.favoriteDao().isFavorite(jolin.id))
            assertEquals(1, db.sungHistoryDao().count())
            assertEquals(1, db.queueDao().count())
        }
    }

    @Test
    fun usbImporterChecksReservedSpaceAndAvoidsDuplicates() = runBlocking {
        val dbFile = temp.newFile("import.db")
        val songsDir = temp.newFolder("Songs2")
        val importDir = temp.newFolder("Imported2")
        val usbDir = temp.newFolder("Usb2")

        val usbSong = File(usbDir, "陳奕迅 - 十年.mpg").apply { writeBytes(ByteArray(1024) { 7 }) }
        val usbLrc = File(usbDir, "陳奕迅 - 十年.lrc").apply { writeText("[00:01.00]十年") }
        val usbRoot = StorageRoot("usb_f", usbDir, "USB (F:)", removable = true, mounted = true)
        val provider = FakeVolumeProvider(listOf(songsDir, importDir), importDir, listOf(usbRoot))

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            scanner.scanLocal(deactivateRemovable = true)
            scanner.scanRemovable()
            val usbEntity = db.songDao().findByPath(usbSong.canonicalPath)!!
            assertEquals(usbLrc.canonicalPath, usbEntity.lyricsPath)

            val mgr = LibraryManager(db, provider)
            val res = mgr.importFromUsb(
                songs = listOf(usbEntity),
                reservedSpaceMb = 128L,
                defaultChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
                excludedPaths = emptySet()
            )
            assertEquals(1, res.importedCount)
            assertTrue(File(importDir, usbSong.name).isFile)
            assertTrue(File(importDir, usbLrc.name).isFile)
            // 匯入後自動停用對應 USB 重複項，總可用曲庫數維持 1 首而非 2 首
            assertEquals(1, db.songDao().countAvailable())

            // 若剩餘空間不足保留下限，應停止匯入且不複製
            val lowSpaceEnv = object : LibraryEnvironment {
                override fun hasReadWritePermission() = true
                override fun importTargetDirectory() = importDir
                override fun availableBytes(dir: File) = 100L * 1024L * 1024L
                override suspend fun scanAndVerifyImported(
                    targetDir: File,
                    importedVideoPaths: List<String>,
                    defaultChannelMap: ChannelMap,
                    excludedPaths: Set<String>
                ) = throw AssertionError("Should not scan")
            }
            val extraFile = File(usbDir, "林俊傑 - 江南.mp4").apply { writeBytes(ByteArray(2048) { 9 }) }
            val lowRes = UsbImporter(lowSpaceEnv).importSongs(
                songs = listOf(usbEntity.copy(id = "extra", path = extraFile.absolutePath, fileName = extraFile.name, lyricsPath = null, accompanimentPath = null)),
                reservedSpaceMb = 512L,
                defaultChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
                excludedPaths = emptySet()
            )
            assertTrue(lowRes.stoppedForSpace)
            assertEquals(0, lowRes.importedCount)

            // 測試 cleanup 僅清索引不動實體檔
            val cleanMsg = mgr.cleanup(CleanupScope.RESET_ALL_LIBRARY_METADATA)
            assertTrue(cleanMsg.contains("保留未動"))
            assertTrue(File(importDir, usbSong.name).isFile)
            assertEquals(0, db.songDao().countAll())
        }
    }

    @Test
    fun settingsStorePersistsJsonAndPreservesLiveVolume() {
        val file = File(temp.root, "settings.json")
        val store = KtvSettingsStore(file)
        val initial = KtvSettingsSnapshot(
            localLibraryFolders = listOf("D:\\KTV_Songs"),
            dualScreenEnabled = true,
            audioDevice = "wasapi/test",
            maxAppVolume = 90,
            lastAppVolume = 85,
            serverPort = 8899,
            lanPin = "1234",
            playbackMode = PlaybackMode.LOOP_SINGLE
        )
        store.save(initial, preserveLiveAppVolume = false)
        store.saveLastAppVolume(62)

        // 模擬使用者編輯其他設定但草稿仍含舊音量 85，儲存時應保留即時調整的 62
        store.save(initial.copy(serverPort = 9001, lastAppVolume = 85), preserveLiveAppVolume = true)
        val loaded = store.load()
        assertEquals(listOf("D:\\KTV_Songs"), loaded.localLibraryFolders)
        assertTrue(loaded.dualScreenEnabled)
        assertEquals("wasapi/test", loaded.audioDevice)
        assertEquals(62, loaded.lastAppVolume)
        assertEquals(9001, loaded.serverPort)
        assertEquals("1234", loaded.lanPin)
        assertEquals(PlaybackMode.LOOP_SINGLE, loaded.playbackMode)
    }

    @Test
    fun customLocalFoldersAreScannedImmediatelyAfterSavingSettings() = runBlocking {
        val dbFile = temp.newFile("custom.db")
        val settingsFile = File(temp.root, "custom-settings.json")
        val defaultSongs = temp.newFolder("DefaultSongs")
        val defaultImported = temp.newFolder("DefaultImported")
        val customFolder = temp.newFolder("MyKtvLibrary")
        File(customFolder, "五月天 - 突然好想你.webm").writeBytes(ByteArray(512) { 5 })
        File(customFolder, "江蕙 - 家後.rmvb").writeBytes(ByteArray(512) { 6 })

        val store = KtvSettingsStore(settingsFile)
        val provider = com.winktv.data.storage.WindowsStorageVolumeProvider(
            customLocalFoldersProvider = { store.load().localLibraryFolders },
            defaultDirsProvider = { listOf(defaultSongs, defaultImported) },
            importDirProvider = { defaultImported }
        )

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            assertEquals(0, scanner.scanLocal(deactivateRemovable = false).scannedFiles)

            // 模擬在設定頁新增自訂資料夾並儲存後立即點擊「重新掃描本機」
            store.save(store.load().copy(localLibraryFolders = listOf(customFolder.absolutePath)))
            val rescan = scanner.scanLocal(deactivateRemovable = false)
            assertEquals(2, rescan.scannedFiles)
            assertEquals(2, db.songDao().countLocalAvailable())
            assertTrue(provider.mountedRoots().any { !it.removable && it.root.canonicalPath.equals(customFolder.canonicalPath, ignoreCase = true) })
        }
    }

    @Test
    fun cascadeDeleteNotifiesQueueFavoritesHistoryAndWordCountTenPlus() = runBlocking {
        val dbFile = temp.newFile("cascade.db")
        val songsDir = temp.newFolder("CascadeSongs")
        File(songsDir, "歌手 - 一二三四五六七八九十.mpg").apply { writeBytes(ByteArray(128)) }
        File(songsDir, "歌手 - 一二三四五六七八九十一二.mpg").apply { writeBytes(ByteArray(128)) }
        val f3 = File(songsDir, "歌手 - 一二三.mpg").apply { writeBytes(ByteArray(128)) }
        val importedDir = temp.newFolder("CascadeImported")
        val provider = FakeVolumeProvider(listOf(songsDir, importedDir), importedDir)

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            scanner.scanLocal(deactivateRemovable = false)

            val tenPlus = db.songDao().browseExtended("", null, null, null, 10, false, 20, 0, wordCountAtLeast = true)
            assertEquals(2, tenPlus.size)
            assertEquals(2, db.songDao().countBrowseExtended("", null, null, null, 10, false, wordCountAtLeast = true))

            val s3 = db.songDao().findByPath(f3.canonicalPath)!!
            db.queueDao().insert(QueueEntryEntity("q1", s3.id, 0, 1L, false, true))
            db.favoriteDao().insert(FavoriteEntity(FavoriteListEntity.DEFAULT_LIST_ID, s3.id, 1L))
            db.sungHistoryDao().insert(SungHistoryEntity(songId = s3.id, playedAt = 1L))

            val queueReady = CompletableDeferred<Unit>()
            val favReady = CompletableDeferred<Unit>()
            val histReady = CompletableDeferred<Unit>()
            val queueEvents = mutableListOf<Int>()
            val favEvents = mutableListOf<Int>()
            val histEvents = mutableListOf<Int>()
            withTimeout(10_000) {
                coroutineScope {
                    val j1 = launch {
                        db.queueDao().observeQueue()
                            .onEach { if (!queueReady.isCompleted) queueReady.complete(Unit) }
                            .take(2)
                            .toList()
                            .forEach { queueEvents.add(it.size) }
                    }
                    val j2 = launch {
                        db.favoriteDao().observeIds()
                            .onEach { if (!favReady.isCompleted) favReady.complete(Unit) }
                            .take(2)
                            .toList()
                            .forEach { favEvents.add(it.size) }
                    }
                    val j3 = launch {
                        db.sungHistoryDao().observeCount()
                            .onEach { if (!histReady.isCompleted) histReady.complete(Unit) }
                            .take(2)
                            .toList()
                            .forEach { histEvents.add(it) }
                    }
                    queueReady.await()
                    favReady.await()
                    histReady.await()
                    db.songDao().deleteById(s3.id)
                    j1.join(); j2.join(); j3.join()
                }
            }
            assertEquals(listOf(1, 0), queueEvents)
            assertEquals(listOf(1, 0), favEvents)
            assertEquals(listOf(1, 0), histEvents)
        }
    }

    @Test
    fun detectsSsaSidecarReusesPathCaseRowAndPrunesNestedLocalFolders() = runBlocking {
        val dbFile = temp.newFile("ssa.db")
        val parentDir = temp.newFolder("ParentSongs")
        val nestedDir = File(parentDir, "Mandarin").apply { mkdirs() }
        val importedDir = temp.newFolder("ImportedSsa")

        val songFile = File(nestedDir, "張學友 - 吻別.mkv").apply { writeBytes(ByteArray(256)) }
        val ssaFile = File(nestedDir, "張學友 - 吻別.ssa").apply { writeText("[Script Info]\nTitle: test") }

        val provider = com.winktv.data.storage.WindowsStorageVolumeProvider(
            customLocalFoldersProvider = { listOf(parentDir.absolutePath, nestedDir.absolutePath) },
            defaultDirsProvider = { listOf(importedDir) },
            importDirProvider = { importedDir }
        )
        assertEquals(2, provider.localDirectories().size)

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            scanner.scanLocal(deactivateRemovable = false)
            val stored = db.songDao().findByPath(songFile.canonicalPath)!!
            assertEquals(ssaFile.canonicalPath, stored.lyricsPath)

            // 模擬舊資料中 path 大小寫不一致，重掃應直接更新既有紀錄而非失敗或重複
            val wrongCasePath = songFile.canonicalPath.uppercase()
            db.songDao().refreshScannedMetadata(
                stored.id, wrongCasePath, stored.volumeId, stored.fileName, stored.title,
                stored.sizeBytes, stored.modifiedAt, stored.language, stored.category,
                stored.wordCount, stored.pinyinInitial, stored.bopomofoInitial,
                stored.channelMap, stored.channelMapSource, stored.performanceType,
                stored.parseSucceeded, stored.lastSeenScanId, stored.accompanimentPath,
                stored.lyricsPath, stored.songCode
            )
            val rescan = scanner.scanLocal(deactivateRemovable = false)
            assertEquals(1, rescan.changedFiles)
            assertEquals(0, rescan.failedFiles)
            assertEquals(songFile.canonicalPath, db.songDao().findById(stored.id)!!.path)
        }
    }

    @Test
    fun settingsStoreCachesAndBacksUpCorruptFile() {
        val file = File(temp.root, "corrupt-settings.json")
        file.writeText("{not valid json", Charsets.UTF_8)
        val store = KtvSettingsStore(file)
        val loaded = store.load()
        assertEquals(KtvSettingsSnapshot.DEFAULT_PORT, loaded.serverPort)
        val backups = temp.root.listFiles { _, name -> name.startsWith("corrupt-settings.json.corrupt.") }
        assertTrue("Expected corrupt settings backup file", backups != null && backups.isNotEmpty())
    }

    @Test
    fun concurrentUsbImportsDoNotDeleteEachOthersPartFiles() = runBlocking {
        val dbFile = temp.newFile("concurrent-import.db")
        val songsDir = temp.newFolder("ConSongs")
        val importDir = temp.newFolder("ConImported")
        val usbDir = temp.newFolder("ConUsb")
        val f1 = File(usbDir, "歌手A - 第一首.mpg").apply { writeBytes(ByteArray(1024) { 1 }) }
        val f2 = File(usbDir, "歌手B - 第二首.mpg").apply { writeBytes(ByteArray(1024) { 2 }) }
        val usbRoot = StorageRoot("usb_con", usbDir, "USB", removable = true, mounted = true)
        val provider = FakeVolumeProvider(listOf(songsDir, importDir), importDir, listOf(usbRoot))

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            scanner.scanRemovable()
            val s1 = db.songDao().findByPath(f1.canonicalPath)!!
            val s2 = db.songDao().findByPath(f2.canonicalPath)!!
            val slowCopier = com.winktv.domain.scan.FileCopier { src, tmp ->
                Thread.sleep(80)
                UsbImporter.DEFAULT_FILE_COPIER.copy(src, tmp)
            }
            val mgr = LibraryManager(db, provider, fileCopier = slowCopier)
            val (r1, r2) = coroutineScope {
                val d1 = async { mgr.importFromUsb(listOf(s1), 128L, ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL, emptySet()) }
                val d2 = async { mgr.importFromUsb(listOf(s2), 128L, ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL, emptySet()) }
                d1.await() to d2.await()
            }
            assertEquals(1, r1.importedCount)
            assertEquals(1, r2.importedCount)
            assertEquals(0, r1.failedCount)
            assertEquals(0, r2.failedCount)
        }
    }

    @Test
    fun scanRemovableDirectoryScansOnlyChosenFolderAndPreservesSiblings() = runBlocking {
        val dbFile = temp.newFile("usb-subdir.db")
        val songsDir = temp.newFolder("SubSongs")
        val importDir = temp.newFolder("SubImported")
        val usbDrive = temp.newFolder("UsbRoot")
        val folderA = File(usbDrive, "國語").apply { mkdirs() }
        val folderB = File(usbDrive, "台語").apply { mkdirs() }
        val fileA = File(folderA, "張學友 - 吻別.mpg").apply { writeBytes(ByteArray(512)) }
        val fileB = File(folderB, "江蕙 - 家後.mpg").apply { writeBytes(ByteArray(512)) }

        val usbRoot = StorageRoot("usb_sub_1", usbDrive, "USB", removable = true, mounted = true)
        val provider = FakeVolumeProvider(listOf(songsDir, importDir), importDir, listOf(usbRoot))

        KtvDatabase(dbFile).use { db ->
            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            val sumA = scanner.scanRemovableDirectory(folderA)
            assertEquals(1, sumA.scannedFiles)
            assertEquals(1, sumA.changedFiles)
            assertTrue(db.songDao().findByPath(fileA.canonicalPath)?.available == true)
            assertEquals(null, db.songDao().findByPath(fileB.canonicalPath))

            // 接著只掃描 folderB，folderA 的歌曲應繼續保持 available = true
            val sumB = scanner.scanRemovableDirectory(folderB)
            assertEquals(1, sumB.scannedFiles)
            assertTrue(db.songDao().findByPath(fileA.canonicalPath)?.available == true)
            assertTrue(db.songDao().findByPath(fileB.canonicalPath)?.available == true)
        }
    }

    @Test
    fun withTransactionRestoresAutoCommitOnRollbackAndSongMgrSongsIntegrateWithMainScanner() = runBlocking {
        val dbFile = temp.newFile("p0-consistency.db")
        val songsDir = temp.newFolder("ConsistentSongs")
        val importedDir = temp.newFolder("ConsistentImported")
        val mediaFile = File(songsDir, "周杰倫 - 晴天.mp4").apply { writeBytes(ByteArray(512) { 7 }) }
        val provider = FakeVolumeProvider(listOf(songsDir, importedDir), importedDir)

        KtvDatabase(dbFile).use { db ->
            // 1. withTransaction 拋出例外回滾後，autoCommit 必須回復 true，後續寫入不可卡在未提交狀態
            var failedTx: Boolean
            try {
                db.withTransaction {
                    db.songDao().insertIfNew(
                        SongEntity(
                            id = "yt_rollback",
                            path = "https://youtube.com/watch?v=test",
                            volumeId = "youtube",
                            fileName = "Mr.Test",
                            title = "Rollback Test",
                            sizeBytes = 0L,
                            modifiedAt = 1L,
                            durationMs = 1000L,
                            language = "國語",
                            category = null,
                            wordCount = 2,
                            pinyinInitial = "RT",
                            bopomofoInitial = "RT",
                            channelMap = ChannelMap.STEREO_VOCAL_CANCEL.name,
                            performanceType = null,
                            available = true,
                            parseSucceeded = true,
                            addedAt = 1L
                        )
                    )
                    throw IllegalStateException("simulated tx error")
                }
            } catch (_: IllegalStateException) {
                failedTx = true
            }
            assertTrue(failedTx)
            assertEquals(null, db.songDao().findById("yt_rollback"))

            // 後續正常單筆寫入應立即提交成功
            db.songDao().insertIfNew(
                SongEntity(
                    id = "yt_ok",
                    path = "https://youtube.com/watch?v=ok",
                    volumeId = "youtube",
                    fileName = "Mr.Uploader",
                    title = "YouTube OK",
                    sizeBytes = 0L,
                    modifiedAt = 1L,
                    durationMs = 1000L,
                    language = "國語",
                    category = null,
                    wordCount = 2,
                    pinyinInitial = "YO",
                    bopomofoInitial = "YO",
                    channelMap = ChannelMap.STEREO_VOCAL_CANCEL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 1L
                )
            )
            assertNotNull(db.songDao().findById("yt_ok"))

            // 2. SongMgr 寫入的歌曲（local_songmgr）主鍵雜湊應與掃描器一致，且能出現在本機統計與清單，也不會被重掃覆寫或重複建立
            val songMgrRepo = SongMgrSongRepository(db)
            val saved = songMgrRepo.upsert(
                ManagedSong(
                    songCode = "10888",
                    title = "自訂晴天標題",
                    singers = listOf("周杰倫"),
                    language = "國語",
                    singerType = "男歌手",
                    vocalTrack = VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL,
                    channelMapSource = ChannelMapSource.MANUAL,
                    filePath = mediaFile.canonicalPath,
                    fileName = mediaFile.name,
                    sizeBytes = mediaFile.length(),
                    modifiedAt = mediaFile.lastModified()
                )
            )
            assertEquals(SongIdHasher.stableSongId(mediaFile.canonicalPath), saved.id)
            assertEquals(1, db.songDao().countLocalAll())
            assertEquals(1, db.songDao().countLocalAvailable())
            assertEquals(1, db.songDao().browseLocalFiles(null, "", 20, 0).size)
            assertEquals(1, db.songDao().listAvailableLocalFileIdentities().size)

            val scanner = MediaLibraryScanner(db, FileNameParser(TinyPinyinInitials()), provider)
            scanner.scanLocal(deactivateRemovable = false)

            assertEquals(1, db.songDao().countLocalAll())
            val afterScan = db.songDao().findById(saved.id)!!
            assertEquals("自訂晴天標題", afterScan.title)
            assertEquals(ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL.name, afterScan.channelMap)
            assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL.code, afterScan.vocalTrack)
        }
    }

    @Test
    fun recentPopularFavoritesWordCountAtLeastAndHistorySearchFilterCorrectly() = runBlocking {
        val dbFile = temp.newFile("p1-wordcount-history.db")
        KtvDatabase(dbFile).use { db ->
            val songs = listOf(
                SongEntity(
                    id = "wc-2",
                    path = "D:\\KTV\\晴天.mpg",
                    volumeId = "local_0",
                    fileName = "晴天.mpg",
                    title = "晴天",
                    sizeBytes = 100L,
                    modifiedAt = 1L,
                    durationMs = 1000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 2,
                    pinyinInitial = "QT",
                    bopomofoInitial = "ㄑㄊ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 100L,
                    playCount = 5L,
                    songCode = "10001"
                ),
                SongEntity(
                    id = "wc-10",
                    path = "D:\\KTV\\十個字歌名測試專用曲.mpg",
                    volumeId = "local_0",
                    fileName = "十個字歌名測試專用曲.mpg",
                    title = "一二三四五六七八九十",
                    sizeBytes = 100L,
                    modifiedAt = 2L,
                    durationMs = 1000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 10,
                    pinyinInitial = "YESSWLQBJ",
                    bopomofoInitial = "ㄧ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 200L,
                    playCount = 10L,
                    songCode = "10002"
                ),
                SongEntity(
                    id = "wc-12",
                    path = "D:\\KTV\\十二字歌名測試專用曲目.mpg",
                    volumeId = "local_0",
                    fileName = "十二字歌名測試專用曲目.mpg",
                    title = "一二三四五六七八九十一二",
                    sizeBytes = 100L,
                    modifiedAt = 3L,
                    durationMs = 1000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 12,
                    pinyinInitial = "YESSWLQB",
                    bopomofoInitial = "ㄧ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 300L,
                    playCount = 15L,
                    songCode = "10003"
                )
            )
            songs.forEach { db.songDao().insertIfNew(it) }

            assertEquals(listOf("wc-10"), db.songDao().recentSearch("", null, 10, 20, 0, wordCountAtLeast = false).map { it.id })
            assertEquals(listOf("wc-12", "wc-10"), db.songDao().recentSearch("", null, 10, 20, 0, wordCountAtLeast = true).map { it.id })
            assertEquals(listOf("wc-12", "wc-10"), db.songDao().popularSearch("", null, 10, 20, 0, wordCountAtLeast = true).map { it.id })

            db.favoriteDao().insert(FavoriteEntity(FavoriteListEntity.DEFAULT_LIST_ID, "wc-2", 10L))
            db.favoriteDao().insert(FavoriteEntity(FavoriteListEntity.DEFAULT_LIST_ID, "wc-10", 20L))
            db.favoriteDao().insert(FavoriteEntity(FavoriteListEntity.DEFAULT_LIST_ID, "wc-12", 30L))
            assertEquals(
                listOf("wc-12", "wc-10"),
                db.favoriteDao().searchPageSongs(null, "", null, 10, 20, 0, wordCountAtLeast = true).map { it.id }
            )
            assertEquals(2, db.favoriteDao().countSearchSongs(null, "", null, 10, wordCountAtLeast = true))

            db.sungHistoryDao().insert(SungHistoryEntity(songId = "wc-2", playedAt = 1000L))
            db.sungHistoryDao().insert(SungHistoryEntity(songId = "wc-10", playedAt = 2000L))
            val pat = SqlQueryEscaper.toLikePattern("晴天")
            assertEquals(1, db.sungHistoryDao().countSearch(pat))
            val hist = db.sungHistoryDao().searchPageRecent(pat, 20, 0)
            assertEquals(1, hist.size)
            assertEquals("wc-2", hist[0].songId)
            assertEquals(2, db.sungHistoryDao().countSearch(""))
        }
    }

    @Test
    fun songAndHistorySearchMatchArtistAliasSetViaSongMgr() = runBlocking {
        val dbFile = temp.newFile("p2-artist-alias.db")
        val mediaFile = temp.newFile("張惠妹_聽海.mpg").apply { writeBytes(ByteArray(128)) }

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val singerRepo = SongMgrSingerRepository(db)
            val saved = songRepo.upsert(
                ManagedSong(
                    title = "聽海",
                    singers = listOf("張惠妹"),
                    language = "國語",
                    singerType = "女歌手",
                    filePath = mediaFile.canonicalPath,
                    fileName = mediaFile.name,
                    sizeBytes = mediaFile.length(),
                    modifiedAt = mediaFile.lastModified()
                )
            )
            singerRepo.upsert(
                ManagedSinger(
                    name = "張惠妹",
                    aliases = listOf("阿妹", "aMei"),
                    type = "女歌手"
                )
            )

            val pat = SqlQueryEscaper.toLikePattern("阿妹")
            assertEquals(listOf(saved.id), db.songDao().browseExtended(pat, null, null, null, null, false, 20, 0).map { it.id })
            assertEquals(1, db.songDao().countBrowseExtended(pat, null, null, null, null, false))
            assertEquals(listOf(saved.id), db.songDao().recentSearch(pat, null, null, 20, 0).map { it.id })
            assertEquals(listOf(saved.id), db.songDao().popularSearch(pat, null, null, 20, 0).map { it.id })

            db.favoriteDao().insert(FavoriteEntity(FavoriteListEntity.DEFAULT_LIST_ID, saved.id, 100L))
            assertEquals(listOf(saved.id), db.favoriteDao().searchPageSongs(null, pat, null, null, 20, 0).map { it.id })
            assertEquals(1, db.favoriteDao().countSearchSongs(null, pat, null, null))

            db.sungHistoryDao().insert(SungHistoryEntity(songId = saved.id, playedAt = 5000L))
            assertEquals(listOf(saved.id), db.sungHistoryDao().searchPageRecent(pat, 20, 0).map { it.songId })
            assertEquals(1, db.sungHistoryDao().countSearch(pat))
        }
    }

    @Test
    fun detectsCrossProcessPragmaDataVersionChangesAndComputesSerialBasedUsbVolumeIds() = runBlocking {
        val dbFile = temp.newFile("cross-process-dv.db")
        KtvDatabase(dbFile).use { db1 ->
            KtvDatabase(dbFile).use { db2 ->
                val initialEpoch = db1.songsCacheEpoch
                assertFalse(db1.pollExternalChanges())

                // db1 自己寫入不應觸發「外部」資料版本變更
                db1.withTransaction {
                    db1.songDao().insertIfNew(
                        SongEntity(
                            id = "dv-self",
                            path = "D:\\KTV\\self.mpg",
                            volumeId = "local_0",
                            fileName = "self.mpg",
                            title = "本進程曲目",
                            sizeBytes = 100L,
                            modifiedAt = 1L,
                            durationMs = 1000L,
                            language = "國語",
                            category = "男歌手",
                            wordCount = 4,
                            pinyinInitial = "BJCM",
                            bopomofoInitial = "ㄅ",
                            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                            performanceType = null,
                            available = true,
                            parseSucceeded = true,
                            addedAt = 1L
                        )
                    )
                }
                assertFalse("In-process writes must not trigger pollExternalChanges()", db1.pollExternalChanges())

                // 模擬另一支進程（例如 SongMgr.exe）透過 db2 寫入歌曲
                db2.withTransaction {
                    db2.songDao().insertIfNew(
                        SongEntity(
                            id = "dv-ext",
                            path = "D:\\KTV\\ext.mpg",
                            volumeId = "local_songmgr",
                            fileName = "ext.mpg",
                            title = "外部進程新增曲目",
                            sizeBytes = 200L,
                            modifiedAt = 2L,
                            durationMs = 1000L,
                            language = "國語",
                            category = "女歌手",
                            wordCount = 7,
                            pinyinInitial = "WBJCXZQ",
                            bopomofoInitial = "ㄨ",
                            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                            performanceType = null,
                            available = true,
                            parseSucceeded = true,
                            addedAt = 2L
                        )
                    )
                }
                assertTrue("External write on db2 must be detected via PRAGMA data_version", db1.pollExternalChanges())
                assertTrue(db1.songsCacheEpoch > initialEpoch)
                assertFalse("Subsequent poll without new writes must return false", db1.pollExternalChanges())
            }
        }

        // 外接 USB 磁碟序號優先於磁碟代號，換槽不改 volumeId；並能區分 BusTypeUsb (7) 與 SATA (11)
        assertEquals(
            WindowsStorageVolumeProvider.buildUsbVolumeId("E:", 0x1A2B3C4D),
            WindowsStorageVolumeProvider.buildUsbVolumeId("F:", 0x1A2B3C4D)
        )
        assertEquals("usb:sn_1a2b3c4d", WindowsStorageVolumeProvider.buildUsbVolumeId("E:", 0x1A2B3C4D))

        val usbBuf = ByteArray(40).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(28, WindowsStorageVolumeProvider.BUS_TYPE_USB)
        }
        val sataBuf = ByteArray(40).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(28, 11)
        }
        assertTrue(WindowsStorageVolumeProvider.isUsbBusDescriptor(usbBuf, 40))
        assertFalse(WindowsStorageVolumeProvider.isUsbBusDescriptor(sataBuf, 40))
        assertFalse(WindowsStorageVolumeProvider.isUsbBusDescriptor(usbBuf, 16))
    }

    @Test
    fun searchBySongCodePrioritizesExactThenPrefixAndArtistUncategorizedFilterWorks() = runBlocking {
        val dbFile = temp.newFile("songcode-and-artist.db")
        KtvDatabase(dbFile).use { db ->
            fun makeSong(id: String, title: String, code: String?, vol: String = "local_0") = SongEntity(
                id = id,
                path = "D:\\KTV\\$id.mpg",
                volumeId = vol,
                fileName = "$id.mpg",
                title = title,
                sizeBytes = 100L,
                modifiedAt = 1L,
                durationMs = 1000L,
                language = "國語",
                category = "男歌手",
                wordCount = title.length,
                pinyinInitial = "T",
                bopomofoInitial = "ㄊ",
                channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                performanceType = null,
                available = true,
                parseSucceeded = true,
                addedAt = 1L,
                songCode = code
            )

            db.songDao().insertIfNew(makeSong("s-sub", "含碼曲", "2100"))
            db.songDao().insertIfNew(makeSong("s-pre-big", "前綴大", "10012"))
            db.songDao().insertIfNew(makeSong("s-pre-small", "前綴小", "1002"))
            db.songDao().insertIfNew(makeSong("s-exact", "精準曲", "100"))
            db.songDao().insertIfNew(makeSong("s-null", "無曲號", null))
            db.songDao().insertIfNew(makeSong("s-blank", "空曲號", ""))
            db.songDao().insertIfNew(makeSong("s-yt", "YT曲", "100", vol = "youtube"))

            assertEquals(4, db.songDao().countBySongCode(""))
            assertEquals(4, db.songDao().countBySongCode("100"))
            val results = db.songDao().searchBySongCode("100", limit = 10, offset = 0)
            assertEquals(listOf("s-exact", "s-pre-small", "s-pre-big", "s-sub"), results.map { it.id })

            val allCodes = db.songDao().searchBySongCode("", limit = 10, offset = 0)
            assertEquals(listOf("s-exact", "s-pre-small", "s-sub", "s-pre-big"), allCodes.map { it.id })

            // Artist uncategorized filter
            db.artistDao().insertArtists(
                listOf(
                    ArtistEntity("a-male", "男歌星A", "男歌星a", "N", "ㄋ", "男歌手"),
                    ArtistEntity("a-null", "未分類B", "未分類b", "W", "ㄨ", null),
                    ArtistEntity("a-empty", "空分類C", "空分類c", "K", "ㄎ", "")
                )
            )
            db.artistDao().insertLinks(
                listOf(
                    SongArtistEntity("s-exact", "a-male", 0),
                    SongArtistEntity("s-pre-small", "a-null", 0),
                    SongArtistEntity("s-pre-big", "a-empty", 0)
                )
            )
            assertEquals(2, db.artistDao().countUncategorized())
            assertEquals(2, db.artistDao().countByCategory("", ArtistDao.UNCATEGORIZED_CATEGORY))
            val uncat = db.artistDao().searchByCategory("", ArtistDao.UNCATEGORIZED_CATEGORY, 10, 0)
            assertEquals(setOf("a-null", "a-empty"), uncat.map { it.id }.toSet())
            val males = db.artistDao().searchByCategory("", "男歌手", 10, 0)
            assertEquals(listOf("a-male"), males.map { it.id })
        }
    }
}
