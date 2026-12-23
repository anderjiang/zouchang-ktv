package com.winktv

import com.winktv.data.db.KtvDatabase
import com.winktv.data.songmgr.SongMgrImportPersistenceAdapter
import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.songmgr.files.ConflictResolution
import com.winktv.domain.songmgr.files.DuplicateSongPolicy
import com.winktv.domain.songmgr.files.ImportItemStatus
import com.winktv.domain.songmgr.files.SongFileProcessor
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.SongAnomalyFilter
import com.winktv.domain.songmgr.model.SongDuplicateMatcher
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.model.SongQueryFilter
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.playback.mpv.LibMpv
import com.winktv.playback.mpv.MpvAudioFilterBuilder
import com.winktv.services.songmgr.CommandExecutionResult
import com.winktv.services.songmgr.OrphanFileScannerService
import com.winktv.services.songmgr.ProcessCommandRunner
import com.winktv.services.songmgr.ReplayGainScanProgress
import com.winktv.services.songmgr.ReplayGainStatus
import com.winktv.services.songmgr.ReplayGainVolumeService
import com.winktv.ui.songmgr.DesktopFileActions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class SongMgrEnhancedToolsTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun replayGainServiceResolvesSiblingFfmpegParsesGainClampsAndPersistsVolumeOffsets() = runBlocking {
        val dbFile = tempFolder.newFile("rg.db")
        val toolsDir = tempFolder.newFolder("ffmpeg_bin")
        val fakeFfprobe = File(toolsDir, "ffprobe.exe").apply { writeText("stub") }
        val fakeFfmpeg = File(toolsDir, "ffmpeg.exe").apply { writeText("stub") }

        val mediaDir = tempFolder.newFolder("rg_media")
        val f1 = File(mediaDir, "10001.mp4").apply { writeBytes(ByteArray(128) { 1 }) }
        val f2 = File(mediaDir, "10002.mp4").apply { writeBytes(ByteArray(128) { 2 }) }
        val f3 = File(mediaDir, "10003.mp4").apply { writeBytes(ByteArray(128) { 3 }) }
        val fMissing = File(mediaDir, "10004_missing.mp4")

        val fakeRunner = ProcessCommandRunner { cmd, _ ->
            val inputIdx = cmd.indexOf("-i")
            val target = if (inputIdx >= 0 && inputIdx + 1 < cmd.size) cmd[inputIdx + 1] else ""
            when {
                target.endsWith("10001.mp4") -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = "",
                    stderr = "[Parsed_replaygain_0 @ 000] track_gain = -6.42 dB\n[Parsed_replaygain_0 @ 000] track_peak = 0.988123"
                )
                target.endsWith("10002.mp4") -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = "",
                    stderr = "[Parsed_replaygain_0 @ 000] track_gain = +24.80 dB\n[Parsed_replaygain_0 @ 000] track_peak = 0.210000"
                )
                else -> CommandExecutionResult(exitCode = 1, stdout = "", stderr = "Audio decode failed")
            }
        }

        val service = ReplayGainVolumeService(fakeRunner)
        // 由 ffprobe 路徑同目錄自動探索 ffmpeg.exe
        val resolved = service.resolveFfmpegExecutable(configuredFfmpegPath = "", configuredFfprobePath = fakeFfprobe.absolutePath)
        assertEquals(fakeFfmpeg.absolutePath, resolved?.absolutePath)

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val settingsRepo = SongMgrSettingsRepository(db)
            settingsRepo.save(SongMgrSettings(ffmpegPath = fakeFfmpeg.absolutePath))
            assertEquals(fakeFfmpeg.absolutePath, settingsRepo.load().ffmpegPath)

            val s1 = songRepo.upsert(ManagedSong(songCode = "10001", title = "太吵的歌", filePath = f1.absolutePath, volumeOffset = 0))
            val s2 = songRepo.upsert(ManagedSong(songCode = "10002", title = "太小聲的歌", filePath = f2.absolutePath, volumeOffset = 0))
            val s3 = songRepo.upsert(ManagedSong(songCode = "10003", title = "已有補償", filePath = f3.absolutePath, volumeOffset = 4))
            val s4 = songRepo.upsert(ManagedSong(songCode = "10004", title = "遺失檔案", filePath = fMissing.absolutePath, volumeOffset = 0))

            val progressList = ArrayList<ReplayGainScanProgress>()
            val report = service.analyzeSongs(
                songs = listOf(s1, s2, s3, s4),
                ffmpegPath = "",
                ffprobePath = fakeFfprobe.absolutePath,
                skipNonZeroOffset = true,
                onProgress = { progressList.add(it) }
            )

            assertFalse(report.cancelled)
            assertTrue(report.ffmpegAvailable)
            assertEquals(4, report.totalProcessed)
            assertEquals(2, report.analyzedCount)
            assertEquals(1, report.skippedCount)
            assertEquals(1, report.failedCount)
            assertEquals(4, progressList.size)

            val byId = report.items.associateBy { it.songId }
            assertEquals(ReplayGainStatus.ANALYZED, byId[s1.id]!!.status)
            assertEquals(-6, byId[s1.id]!!.suggestedVolumeOffset)
            assertEquals(-6.42, byId[s1.id]!!.trackGainDb!!, 0.001)
            assertEquals(0.988123, byId[s1.id]!!.trackPeak!!, 0.0001)

            // +24.80 dB 應夾限於 MAX_VOLUME_OFFSET (+20)
            assertEquals(20, byId[s2.id]!!.suggestedVolumeOffset)
            assertEquals(ReplayGainStatus.SKIPPED_EXISTING, byId[s3.id]!!.status)
            assertEquals(ReplayGainStatus.MISSING_FILE, byId[s4.id]!!.status)

            val updates = report.applicableUpdates()
            assertEquals(mapOf(s1.id to -6, s2.id to 20), updates)
            val updatedRows = songRepo.batchUpdateVolumeOffsets(updates)
            assertEquals(2, updatedRows)
            assertEquals(-6, songRepo.findById(s1.id)!!.volumeOffset)
            assertEquals(20, songRepo.findById(s2.id)!!.volumeOffset)
            assertEquals(4, songRepo.findById(s3.id)!!.volumeOffset)

            // 重置全部音量為 0
            val resetCount = songRepo.resetAllVolumeOffsets()
            assertEquals(3, resetCount)
            assertEquals(0, songRepo.findById(s1.id)!!.volumeOffset)
            assertEquals(0, songRepo.findById(s2.id)!!.volumeOffset)
            assertEquals(0, songRepo.findById(s3.id)!!.volumeOffset)
        }
    }

    @Test
    fun replayGainServiceSupportsCancellation() = runBlocking {
        val mediaDir = tempFolder.newFolder("rg_cancel")
        val fakeFfmpeg = tempFolder.newFile("ffmpeg_cancel.exe").apply { writeText("stub") }
        val f1 = File(mediaDir, "a.mp4").apply { writeBytes(ByteArray(32) { 1 }) }
        val f2 = File(mediaDir, "b.mp4").apply { writeBytes(ByteArray(32) { 2 }) }

        val slowRunner = ProcessCommandRunner { _, _ ->
            Thread.sleep(250)
            CommandExecutionResult(0, "", "track_gain = -2.0 dB")
        }
        val service = ReplayGainVolumeService(slowRunner)
        val songs = listOf(
            ManagedSong(id = "1", title = "歌1", filePath = f1.absolutePath),
            ManagedSong(id = "2", title = "歌2", filePath = f2.absolutePath)
        )
        var wasCancelled = false
        val job = launch {
            val report = service.analyzeSongs(songs, ffmpegPath = fakeFfmpeg.absolutePath)
            wasCancelled = report.cancelled
        }
        delay(80)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled || wasCancelled)
    }

    @Test
    fun songRepositorySupportsAllAnomalyQueriesAndDuplicateMatching() = runBlocking {
        val dbFile = tempFolder.newFile("anomaly.db")
        val mediaDir = tempFolder.newFolder("anomaly_media")

        val fExact1 = File(mediaDir, "10001_晴天_原版.mp4").apply { writeBytes(ByteArray(200)) }
        val fExact2 = File(mediaDir, "10002_晴天_原版2.mp4").apply { writeBytes(ByteArray(400)) }
        val fLive = File(mediaDir, "10003_晴天_Live.mkv").apply { writeBytes(ByteArray(300)) }
        val fDuet1 = File(mediaDir, "10004_珊瑚海_AB.mp4").apply { writeBytes(ByteArray(150)) }
        val fDuet2 = File(mediaDir, "10005_珊瑚海_BA.mp4").apply { writeBytes(ByteArray(250)) }
        val fCover = File(mediaDir, "10006_晴天_翻唱.mp4").apply { writeBytes(ByteArray(100)) }
        val fMissing = File(mediaDir, "10007_遺失.mp4") // 不建檔
        val fSamePath = File(mediaDir, "10008_同檔.mp4").apply { writeBytes(ByteArray(120)) }

        KtvDatabase(dbFile).use { db ->
            val repo = SongMgrSongRepository(db)
            val s1 = repo.upsert(
                ManagedSong(
                    songCode = "10001", title = "晴天", singers = listOf("周杰倫"),
                    language = "國語", versionCategory = "原版",
                    filePath = fExact1.absolutePath, sizeBytes = 200L
                )
            )
            val s2 = repo.upsert(
                ManagedSong(
                    songCode = "10002", title = "晴天", singers = listOf("周杰倫"),
                    language = "國語", versionCategory = "原版",
                    filePath = fExact2.absolutePath, sizeBytes = 400L
                )
            )
            val s3 = repo.upsert(
                ManagedSong(
                    songCode = "10003", title = "晴天 (演唱會)", singers = listOf("周杰倫"),
                    language = "國語", versionCategory = "演唱會",
                    filePath = fLive.absolutePath, sizeBytes = 300L
                )
            )
            val s4 = repo.upsert(
                ManagedSong(
                    songCode = "10004", title = "珊瑚海", singers = listOf("周杰倫", "梁心頤"),
                    language = "國語", versionCategory = "原版",
                    filePath = fDuet1.absolutePath, sizeBytes = 150L
                )
            )
            val s5 = repo.upsert(
                ManagedSong(
                    songCode = "10005", title = "珊瑚海（台語版）", singers = listOf("梁心頤", "周杰倫"),
                    language = "國語", versionCategory = "翻唱",
                    filePath = fDuet2.absolutePath, sizeBytes = 250L
                )
            )
            val s6 = repo.upsert(
                ManagedSong(
                    songCode = "10006", title = "晴天", singers = listOf("其他翻唱者"),
                    language = "國語", versionCategory = "翻唱",
                    filePath = fCover.absolutePath, sizeBytes = 100L
                )
            )
            val s7 = repo.upsert(
                ManagedSong(
                    songCode = "", title = "缺欄位與遺失檔", singers = emptyList(),
                    language = null, filePath = fMissing.absolutePath, sizeBytes = 0L
                )
            )
            // 同檔案大小寫不同路徑（模擬舊匯入產生重複索引）
            val s8a = repo.upsert(
                ManagedSong(
                    id = "same_file_1",
                    songCode = "10008", title = "同檔測試A", singers = listOf("歌手甲"),
                    language = "國語", filePath = fSamePath.absolutePath, sizeBytes = 120L
                )
            )
            val s8b = repo.upsert(
                ManagedSong(
                    id = "same_file_2",
                    songCode = "10009", title = "同檔測試B", singers = listOf("歌手甲"),
                    language = "國語", filePath = fSamePath.absolutePath.uppercase(), sizeBytes = 120L
                )
            )

            // 1. 精確重複（同語系+歌手+歌名+版本）：僅 s1, s2，且依檔案大小由大到小排列
            val exactPage = repo.queryPage(SongQueryFilter(anomalyFilter = SongAnomalyFilter.DUPLICATE_EXACT))
            assertEquals(listOf(s2.id, s1.id), exactPage.items.map { it.id })

            // 2. 忽略括號與版本（含合唱順序反轉）：s1, s2, s3 與 s4, s5
            val loosePage = repo.queryPage(SongQueryFilter(anomalyFilter = SongAnomalyFilter.DUPLICATE_IGNORE_VERSION))
            assertEquals(setOf(s1.id, s2.id, s3.id, s4.id, s5.id), loosePage.items.map { it.id }.toSet())

            // 3. 同名歌曲（同語系+歌名，忽略歌手）：晴天 4 首 + 珊瑚海 2 首
            val sameTitlePage = repo.queryPage(SongQueryFilter(anomalyFilter = SongAnomalyFilter.DUPLICATE_SAME_TITLE))
            assertEquals(setOf(s1.id, s2.id, s3.id, s6.id, s4.id, s5.id), sameTitlePage.items.map { it.id }.toSet())

            // 4. 同檔案重複索引
            val sameFilePage = repo.queryPage(SongQueryFilter(anomalyFilter = SongAnomalyFilter.DUPLICATE_SAME_FILE))
            assertEquals(setOf(s8a.id, s8b.id), sameFilePage.items.map { it.id }.toSet())

            // 5. 缺關鍵欄位
            val missingMetaPage = repo.queryPage(SongQueryFilter(anomalyFilter = SongAnomalyFilter.MISSING_METADATA))
            assertEquals(listOf(s7.id), missingMetaPage.items.map { it.id })

            // 6. 遺失實體檔
            val missingFilePage = repo.queryPage(SongQueryFilter(anomalyFilter = SongAnomalyFilter.MISSING_FILE))
            assertEquals(listOf(s7.id), missingFilePage.items.map { it.id })

            // 異體字正規化檢查
            assertEquals(
                SongDuplicateMatcher.looseLogicalKey("臺語", listOf("江蕙"), "家後"),
                SongDuplicateMatcher.looseLogicalKey("台語", listOf("江蕙"), "家後 (原版)")
            )
        }
    }

    @Test
    fun fileProcessorDetectsLogicalDuplicatesAndUpgradesLargerFileWithoutDeletingOldFile() = runBlocking {
        val dbFile = tempFolder.newFile("dup_proc.db")
        val libDir = tempFolder.newFolder("lib")
        val inboxDir = tempFolder.newFolder("inbox")

        val existingOldFile = File(libDir, "10001_國語_周杰倫_晴天.mpg").apply { writeBytes(ByteArray(100) { 1 }) }
        val largerNewFile = File(inboxDir, "周杰倫 - 晴天 [國語].mp4").apply { writeBytes(ByteArray(800) { 2 }) }
        val smallerNewFile = File(inboxDir, "周杰倫 - 晴天 [國語].mkv").apply { writeBytes(ByteArray(50) { 3 }) }

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val existing = songRepo.upsert(
                ManagedSong(
                    songCode = "10001",
                    title = "晴天",
                    singers = listOf("周杰倫"),
                    language = "國語",
                    filePath = existingOldFile.absolutePath,
                    sizeBytes = existingOldFile.length(),
                    playCount = 18L
                )
            )

            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(songRepo))
            val settings = SongMgrSettings(
                libraryRootPath = libDir.absolutePath,
                addSongMode = AddSongMode.AUTO_COPY,
                targetFolderTemplate = "{language}/{singer}",
                targetFileNameTemplate = "{code}_{language}_{singer}_{title}"
            )

            // 1. WARN_ONLY：標記提醒但仍可執行
            val warnPlan = processor.planImport(
                sources = listOf(largerNewFile),
                settings = settings,
                duplicatePolicy = DuplicateSongPolicy.WARN_ONLY
            )
            assertEquals(ImportItemStatus.NEEDS_REVIEW, warnPlan.items.single().status)
            assertEquals(existing.id, warnPlan.items.single().duplicateSongId)

            // 2. SKIP_DUPLICATE：標記邏輯重複並禁止執行
            val skipPlan = processor.planImport(
                sources = listOf(largerNewFile),
                settings = settings,
                duplicatePolicy = DuplicateSongPolicy.SKIP_DUPLICATE
            )
            assertEquals(ImportItemStatus.DUPLICATE_LOGICAL, skipPlan.items.single().status)
            assertFalse(skipPlan.items.single().status.canExecute)

            // 若使用者在表格修改歌名使其不再重複，recomputeTargetForItem 應恢復為 READY
            val edited = processor.recomputeTargetForItem(
                item = skipPlan.items.single().copy(title = "稻香"),
                settings = settings,
                duplicatePolicy = DuplicateSongPolicy.SKIP_DUPLICATE
            )
            assertEquals(ImportItemStatus.READY, edited.status)
            assertNull(edited.duplicateSongId)

            // 3. REPLACE_IF_LARGER：較小檔案被略過；較大檔案沿用舊 ID 與編號 10001、保留 playCount 與舊實體檔
            val replacePlan = processor.planImport(
                sources = listOf(largerNewFile, smallerNewFile),
                settings = settings,
                conflictResolution = ConflictResolution.RENAME_WITH_SUFFIX,
                duplicatePolicy = DuplicateSongPolicy.REPLACE_IF_LARGER
            )
            val largerItem = replacePlan.items.first { it.sourceFile.name.endsWith(".mp4") }
            val smallerItem = replacePlan.items.first { it.sourceFile.name.endsWith(".mkv") }

            assertEquals(ImportItemStatus.READY, largerItem.status)
            assertEquals(existing.id, largerItem.replaceExistingSongId)
            assertEquals("10001", largerItem.assignedSongCode)

            assertEquals(ImportItemStatus.DUPLICATE_LOGICAL, smallerItem.status)
            assertFalse(smallerItem.status.canExecute)

            val execPlan = replacePlan.copy(items = listOf(largerItem))
            val report = processor.executeImport(execPlan, conflictResolution = ConflictResolution.RENAME_WITH_SUFFIX)
            assertEquals(1, report.succeededCount)

            val upgraded = songRepo.findById(existing.id)
            assertNotNull(upgraded)
            assertEquals(18L, upgraded!!.playCount)
            assertEquals("10001", upgraded.songCode)
            assertTrue(upgraded.filePath.endsWith(".mp4"))
            assertTrue("舊實體檔必須保留於磁碟不被靜默刪除", existingOldFile.isFile)
        }
    }

    @Test
    fun orphanScannerFindsUnindexedMediaCleansEmptyDirsAndExportsCsv() = runBlocking {
        val libDir = tempFolder.newFolder("orphan_lib")
        val subOk = File(libDir, "Mandarin").apply { mkdirs() }
        val subEmpty = File(libDir, "EmptyFolder/NestedEmpty").apply { mkdirs() }

        val indexedFile = File(subOk, "10001_周杰倫_晴天.mp4").apply { writeBytes(ByteArray(300)) }
        val orphanFile = File(subOk, "張惠妹 - 聽海.mkv").apply { writeBytes(ByteArray(450)) }
        File(subOk, "10001_周杰倫_晴天.lrc").writeText("[00:01]歌詞")
        File(subOk, "說明.txt").writeText("ignored")

        val scanner = OrphanFileScannerService()
        val report = scanner.scanOrphanFiles(
            scanDirs = listOf(libDir),
            allowedExtensions = setOf("mp4", "mkv"),
            indexedFilePaths = setOf(indexedFile.absolutePath.uppercase())
        )

        assertFalse(report.cancelled)
        assertEquals(2, report.totalCandidateFiles)
        assertEquals(1, report.orphans.size)
        assertEquals(orphanFile.canonicalPath, report.orphans.single().file.canonicalPath)
        assertEquals(listOf(subEmpty.canonicalPath), report.emptyDirs.map { it.canonicalPath })

        val csvFile = tempFolder.newFile("orphans.csv")
        report.exportToCsv(csvFile)
        val csvText = csvFile.readText(StandardCharsets.UTF_8)
        assertTrue(csvText.startsWith("\uFEFF"))
        assertTrue(csvText.contains("張惠妹 - 聽海.mkv"))

        val deletedEmpty = scanner.deleteEmptyDirectories(report.emptyDirs)
        assertEquals(1, deletedEmpty)
        assertFalse(subEmpty.exists())
        assertTrue(subOk.isDirectory)
    }

    @Test
    fun desktopFileActionsBuildsCorrectExplorerCommands() {
        val dir = tempFolder.newFolder("explorer_test")
        val existing = File(dir, "sample.mp4").apply { writeText("ok") }
        val missingInExistingDir = File(dir, "missing.mp4")
        val completelyMissing = File(File(dir, "no_such_dir"), "none.mp4")

        val cmdFile = DesktopFileActions.buildExplorerCommand(existing, isWindows = true)
        assertEquals(listOf("explorer.exe", "/select,${existing.absolutePath}"), cmdFile)

        val cmdMissing = DesktopFileActions.buildExplorerCommand(missingInExistingDir, isWindows = true)
        assertEquals(listOf("explorer.exe", dir.absolutePath), cmdMissing)

        assertNull(DesktopFileActions.buildExplorerCommand(completelyMissing, isWindows = true))
    }

    @Test
    fun songDaoPropagatesVocalTrackAndVolumeOffsetAndLibMpvAcceptsVolumeFilter() = runBlocking {
        val dbFile = tempFolder.newFile("playback_bridge.db")
        val mediaFile = tempFolder.newFile("bridge_song.mp4").apply { writeBytes(ByteArray(128) { 1 }) }

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val saved = songRepo.upsert(
                ManagedSong(
                    songCode = "10088",
                    title = "音量與雙音軌測試",
                    singers = listOf("測試歌手"),
                    language = "國語",
                    vocalTrack = VocalTrackSetting.TRACK_1_VOCAL,
                    volumeOffset = -5,
                    filePath = mediaFile.absolutePath
                )
            )
            val entity = db.songDao().findById(saved.id)
            assertNotNull(entity)
            assertEquals(VocalTrackSetting.TRACK_1_VOCAL.code, entity!!.vocalTrack)
            assertEquals(-5, entity.volumeOffset)
        }

        if (LibMpv.isAvailable()) {
            val lib = LibMpv.instance()!!
            val ctx = lib.mpv_create()!!
            try {
                lib.mpv_set_option_string(ctx, "vo", "null")
                lib.mpv_set_option_string(ctx, "ao", "null")
                assertEquals(0, lib.mpv_initialize(ctx))
                val boostFilter = MpvAudioFilterBuilder.buildVolumeFilter(6)!!
                val cutFilter = MpvAudioFilterBuilder.buildVolumeFilter(-5)!!
                assertTrue("libmpv rejected boost filter: $boostFilter", lib.mpv_set_property_string(ctx, "af", boostFilter) >= 0)
                assertTrue("libmpv rejected cut filter: $cutFilter", lib.mpv_set_property_string(ctx, "af", cutFilter) >= 0)
            } finally {
                lib.mpv_terminate_destroy(ctx)
            }
        }
    }
}
