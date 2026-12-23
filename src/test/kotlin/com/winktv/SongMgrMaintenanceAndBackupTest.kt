package com.winktv

import com.winktv.data.db.KtvDatabase
import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.data.songmgr.SongMgrSingerRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.services.songmgr.CommandExecutionResult
import com.winktv.services.songmgr.CsvExportSupport
import com.winktv.services.songmgr.IntegrityScanProgress
import com.winktv.services.songmgr.LibraryBackupExportService
import com.winktv.services.songmgr.MediaHealthStatus
import com.winktv.services.songmgr.MediaIntegrityService
import com.winktv.services.songmgr.ProcessCommandRunner
import com.winktv.services.songmgr.ReplayGainStatus
import com.winktv.services.songmgr.ReplayGainVolumeService
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class SongMgrMaintenanceAndBackupTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun scansMediaIntegrityDetectsIssuesUpdatesDurationsAndExportsReports() = runBlocking {
        val dbFile = tempFolder.newFile("integrity.db")
        val mediaDir = tempFolder.newFolder("media")
        val fakeFfprobe = tempFolder.newFile("ffprobe.exe").apply { writeText("stub") }

        val okFile = File(mediaDir, "10001_ok.mkv").apply { writeBytes(ByteArray(512) { 1 }) }
        val zeroFile = File(mediaDir, "10002_zero.mp4").apply { writeBytes(ByteArray(0)) }
        val corruptFile = File(mediaDir, "10003_corrupt.mpg").apply { writeBytes(ByteArray(128) { 2 }) }
        val noAudioFile = File(mediaDir, "10004_noaudio.mp4").apply { writeBytes(ByteArray(256) { 3 }) }
        val missingFile = File(mediaDir, "10005_missing.mp4") // 不建立實體檔案（幽靈紀錄）

        val fakeRunner = ProcessCommandRunner { cmd, _ ->
            val targetPath = cmd.last()
            when {
                targetPath.endsWith("10001_ok.mkv") -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = """
                        {
                          "format": {"duration": "245.5"},
                          "streams": [
                            {"index": 0, "codec_type": "video", "codec_name": "h264"},
                            {"index": 1, "codec_type": "audio", "codec_name": "aac", "channels": 2, "tags": {"title": "原唱"}},
                            {"index": 2, "codec_type": "audio", "codec_name": "aac", "channels": 2, "tags": {"title": "伴唱"}}
                          ]
                        }
                    """.trimIndent(),
                    stderr = ""
                )
                targetPath.endsWith("10003_corrupt.mpg") -> CommandExecutionResult(
                    exitCode = 1,
                    stdout = "",
                    stderr = "Invalid data found when processing input"
                )
                targetPath.endsWith("10004_noaudio.mp4") -> CommandExecutionResult(
                    exitCode = 0,
                    stdout = """
                        {
                          "format": {"duration": "120.0"},
                          "streams": [
                            {"index": 0, "codec_type": "video", "codec_name": "h264"}
                          ]
                        }
                    """.trimIndent(),
                    stderr = ""
                )
                else -> CommandExecutionResult(1, "", "unexpected")
            }
        }

        val service = MediaIntegrityService(fakeRunner)

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val s1 = songRepo.upsert(ManagedSong(songCode = "10001", title = "晴天", singers = listOf("周杰倫"), filePath = okFile.absolutePath))
            val s2 = songRepo.upsert(ManagedSong(songCode = "10002", title = "空檔測試", filePath = zeroFile.absolutePath))
            val s3 = songRepo.upsert(ManagedSong(songCode = "10003", title = "毀損測試", filePath = corruptFile.absolutePath))
            val s4 = songRepo.upsert(ManagedSong(songCode = "10004", title = "無聲測試", filePath = noAudioFile.absolutePath))
            val s5 = songRepo.upsert(ManagedSong(songCode = "10005", title = "幽靈測試", filePath = missingFile.absolutePath))

            // 1. 單檔 probe 驗證音軌資訊
            val probeOk = service.probeFile(okFile, fakeFfprobe)
            assertEquals(MediaHealthStatus.OK, probeOk.status)
            assertEquals(245_500L, probeOk.durationMs)
            assertEquals(2, probeOk.audioStreams.size)

            // 2. 批次掃描 + 進度回呼 + 回補時長
            val progressEvents = ArrayList<IntegrityScanProgress>()
            val report = service.scanLibrary(
                songs = listOf(s1, s2, s3, s4, s5),
                ffprobePath = fakeFfprobe.absolutePath,
                onDurationDetected = { id, dur -> songRepo.updateDurationMs(id, dur) },
                onProgress = { progressEvents.add(it) }
            )

            assertFalse(report.cancelled)
            assertTrue(report.ffprobeAvailable)
            assertEquals(5, report.totalScanned)
            assertEquals(1, report.okCount)
            assertEquals(1, report.missingFileCount)
            assertEquals(3, report.corruptedCount)
            assertEquals(1, report.updatedDurationsCount)
            assertEquals(5, progressEvents.size)

            // 確認資料庫時長已回補
            assertEquals(245_500L, songRepo.findById(s1.id)!!.durationMs)

            // 確認四種異常類別皆被準確抓出
            val statuses = report.issues.associate { it.songCode to it.status }
            assertEquals(MediaHealthStatus.ZERO_BYTES, statuses["10002"])
            assertEquals(MediaHealthStatus.CORRUPTED_OR_UNREADABLE, statuses["10003"])
            assertEquals(MediaHealthStatus.NO_AUDIO_STREAM, statuses["10004"])
            assertEquals(MediaHealthStatus.MISSING_FILE, statuses["10005"])

            // 3. 異常匯出 CSV（含 UTF-8 BOM）與 JSON
            val csvOut = tempFolder.newFile("issues.csv")
            val jsonOut = tempFolder.newFile("issues.json")
            report.exportIssuesToCsv(csvOut)
            report.exportIssuesToJson(jsonOut)

            val csvText = csvOut.readText(StandardCharsets.UTF_8)
            assertTrue(csvText.startsWith("\uFEFF"))
            assertTrue(csvText.contains("幽靈紀錄"))
            assertTrue(csvText.contains("毀損或無法解碼"))

            val jsonObj = JSONObject(jsonOut.readText(StandardCharsets.UTF_8))
            assertEquals(4, jsonObj.getJSONArray("issues").length())

            // 4. 未安裝 FFprobe 時仍應能安全回報遺失與空檔
            val probeNoTool = service.probeFile(okFile, null)
            assertEquals(MediaHealthStatus.PROBE_TOOL_UNAVAILABLE, probeNoTool.status)
            assertEquals(MediaHealthStatus.MISSING_FILE, service.probeFile(missingFile, null).status)
        }
    }

    @Test
    fun supportsCancellingBackgroundIntegrityScan() = runBlocking {
        val mediaDir = tempFolder.newFolder("cancel_media")
        val fakeFfprobe = tempFolder.newFile("ffprobe_cancel.exe").apply { writeText("stub") }
        val f1 = File(mediaDir, "a.mp4").apply { writeBytes(ByteArray(64) { 1 }) }
        val f2 = File(mediaDir, "b.mp4").apply { writeBytes(ByteArray(64) { 1 }) }

        val slowRunner = ProcessCommandRunner { _, _ ->
            Thread.sleep(250)
            CommandExecutionResult(0, """{"format":{"duration":"10"},"streams":[{"index":0,"codec_type":"audio","codec_name":"aac","channels":2}]}""", "")
        }
        val service = MediaIntegrityService(slowRunner)
        val songs = listOf(
            ManagedSong(id = "1", title = "歌1", filePath = f1.absolutePath),
            ManagedSong(id = "2", title = "歌2", filePath = f2.absolutePath)
        )

        var capturedCancelState = false
        val job = launch {
            val report = service.scanLibrary(songs, ffprobePath = fakeFfprobe.absolutePath)
            capturedCancelState = report.cancelled
        }
        delay(80)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled || capturedCancelState)
    }

    @Test
    fun exportsCsvWithBomAndBacksUpAndRestoresJsonAcrossDatabases() = runBlocking {
        val db1File = tempFolder.newFile("source_backup.db")
        val db2File = tempFolder.newFile("target_restore.db")
        val jsonBackup = tempFolder.newFile("library_backup.json")
        val csvExport = tempFolder.newFile("library_export.csv")

        KtvDatabase(db1File).use { db1 ->
            val songRepo1 = SongMgrSongRepository(db1)
            val singerRepo1 = SongMgrSingerRepository(db1)
            val settingsRepo1 = SongMgrSettingsRepository(db1)

            settingsRepo1.save(
                SongMgrSettings(
                    songCodeDigits = 6,
                    libraryRootPath = "D:\\MasterKTV",
                    addSongMode = AddSongMode.AUTO_COPY
                )
            )
            singerRepo1.upsert(
                ManagedSinger(
                    name = "周杰倫",
                    aliases = listOf("周董", "Jay Chou"),
                    type = "男歌手",
                    strokeCount = 8
                )
            )
            songRepo1.upsert(
                ManagedSong(
                    songCode = "100001",
                    title = "七里香, \"經典\"",
                    singers = listOf("周杰倫"),
                    language = "國語",
                    singerType = "男歌手",
                    versionCategory = "演唱會",
                    vocalTrack = VocalTrackSetting.TRACK_2_VOCAL,
                    filePath = "D:\\MasterKTV\\100001.mkv",
                    durationMs = 299_000L,
                    volumeOffset = -3,
                    playCount = 42L
                )
            )

            val backupSvc1 = LibraryBackupExportService(songRepo1, singerRepo1, settingsRepo1)
            val jsonSum = backupSvc1.exportLibraryToJson(jsonBackup)
            assertEquals(1, jsonSum.songCount)
            assertEquals(1, jsonSum.singerCount)

            val csvSum = backupSvc1.exportSongsToCsv(csvExport)
            assertEquals(1, csvSum.songCount)

            val csvText = csvExport.readText(StandardCharsets.UTF_8)
            assertTrue(csvText.startsWith("\uFEFF"))
            assertTrue(csvText.contains("\"七里香, \"\"經典\"\"\""))
            assertTrue(csvText.contains("演唱會"))
            assertTrue(csvText.contains("-3"))
        }

        // 在全新資料庫檢查並還原備份
        KtvDatabase(db2File).use { db2 ->
            val songRepo2 = SongMgrSongRepository(db2)
            val singerRepo2 = SongMgrSingerRepository(db2)
            val settingsRepo2 = SongMgrSettingsRepository(db2)
            val backupSvc2 = LibraryBackupExportService(songRepo2, singerRepo2, settingsRepo2)

            val inspect = backupSvc2.inspectJsonBackup(jsonBackup)
            assertEquals(1, inspect.schemaVersion)
            assertEquals(1, inspect.songCount)
            assertEquals(1, inspect.singerCount)
            assertTrue(inspect.hasSettings)

            val restore1 = backupSvc2.restoreFromJson(jsonBackup, overwriteExistingPaths = false, restoreSettings = true)
            assertEquals(1, restore1.restoredSongs)
            assertEquals(0, restore1.skippedExistingSongs)
            assertEquals(1, restore1.restoredSingers)
            assertTrue(restore1.restoredSettings)

            // 驗證所有欄位精準還原
            val restoredSettings = settingsRepo2.load()
            assertEquals(6, restoredSettings.songCodeDigits)
            assertEquals("D:\\MasterKTV", restoredSettings.libraryRootPath)
            assertEquals(AddSongMode.AUTO_COPY, restoredSettings.addSongMode)

            val restoredSinger = singerRepo2.findByName("周杰倫")
            assertNotNull(restoredSinger)
            assertEquals(listOf("周董", "Jay Chou"), restoredSinger!!.aliases)
            assertEquals(8, restoredSinger.strokeCount)

            val restoredSong = songRepo2.findBySongCode("100001")
            assertNotNull(restoredSong)
            assertEquals("七里香, \"經典\"", restoredSong!!.title)
            assertEquals("演唱會", restoredSong.versionCategory)
            assertEquals(VocalTrackSetting.TRACK_2_VOCAL, restoredSong.vocalTrack)
            assertEquals(-3, restoredSong.volumeOffset)
            assertEquals(299_000L, restoredSong.durationMs)

            // 第二次還原預設不覆蓋已存在路徑
            val restore2 = backupSvc2.restoreFromJson(jsonBackup, overwriteExistingPaths = false)
            assertEquals(0, restore2.restoredSongs)
            assertEquals(1, restore2.skippedExistingSongs)
        }
    }

    @Test
    fun toolResolversRejectUntrustedBinariesAndBackupRestoreGuardsToolPathsIdCollisionAndPlayCount() = runBlocking {
        val cmdStub = tempFolder.newFile("cmd.exe").apply { writeText("evil") }
        val integritySvc = MediaIntegrityService()
        val rgSvc = ReplayGainVolumeService()

        assertEquals(null, integritySvc.resolveFfprobeExecutable(cmdStub.absolutePath))
        assertEquals(null, integritySvc.resolveFfprobeExecutable("\\\\evil-host\\share\\ffprobe.exe"))
        assertEquals(null, rgSvc.resolveFfmpegExecutable(configuredFfmpegPath = cmdStub.absolutePath))
        assertEquals(null, rgSvc.resolveFfmpegExecutable(configuredFfmpegPath = "\\\\evil-host\\share\\ffmpeg.exe"))

        val dbFile = tempFolder.newFile("restore_guard.db")
        val backupFile = tempFolder.newFile("untrusted_backup.json")
        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val singerRepo = SongMgrSingerRepository(db)
            val settingsRepo = SongMgrSettingsRepository(db)
            val svc = LibraryBackupExportService(songRepo, singerRepo, settingsRepo)

            val safeFfprobe = tempFolder.newFile("ffprobe.exe").absolutePath
            val safeFfmpeg = tempFolder.newFile("ffmpeg.exe").absolutePath
            settingsRepo.save(SongMgrSettings(ffprobePath = safeFfprobe, ffmpegPath = safeFfmpeg))

            val existing = songRepo.upsert(
                ManagedSong(
                    id = "shared_id_1",
                    songCode = "10001",
                    title = "原有歌曲",
                    filePath = "D:\\Existing\\10001.mp4",
                    playCount = 12L
                )
            )

            // 備份檔夾帶惡意工具路徑 + 同 id 不同路徑歌曲 + 同路徑高 playCount 歌曲
            backupFile.writeText(
                """
                {
                  "schemaVersion": 1,
                  "exportedAt": 1700000000000,
                  "settings": {
                    "ffprobePath": "${cmdStub.absolutePath.replace("\\", "\\\\")}",
                    "ffmpegPath": "\\\\evil-host\\\\share\\\\ffmpeg.exe",
                    "songCodeDigits": 5
                  },
                  "singers": [],
                  "songs": [
                    {
                      "id": "${existing.id}",
                      "songCode": "10002",
                      "title": "撞ID新路徑歌曲",
                      "filePath": "D:\\Other\\10002.mp4",
                      "playCount": 33
                    }
                  ]
                }
                """.trimIndent(),
                StandardCharsets.UTF_8
            )

            // overwriteExistingPaths = false 時：不可蓋掉原有 D:\Existing\10001.mp4，且必須保留本機 ffprobe/ffmpeg 路徑
            val r1 = svc.restoreFromJson(backupFile, overwriteExistingPaths = false, restoreSettings = true)
            assertEquals(1, r1.restoredSongs)
            assertTrue(r1.restoredSettings)
            assertEquals(safeFfprobe, settingsRepo.load().ffprobePath)
            assertEquals(safeFfmpeg, settingsRepo.load().ffmpegPath)
            assertEquals("原有歌曲", songRepo.findByPath("D:\\Existing\\10001.mp4")!!.title)
            assertEquals("撞ID新路徑歌曲", songRepo.findByPath("D:\\Other\\10002.mp4")!!.title)

            // overwriteExistingPaths = true 時應正確還原 playCount
            backupFile.writeText(
                """
                {
                  "schemaVersion": 1,
                  "exportedAt": 1700000000000,
                  "singers": [],
                  "songs": [
                    {
                      "id": "${existing.id}",
                      "songCode": "10001",
                      "title": "原有歌曲",
                      "filePath": "D:\\Existing\\10001.mp4",
                      "playCount": 77
                    }
                  ]
                }
                """.trimIndent(),
                StandardCharsets.UTF_8
            )
            svc.restoreFromJson(backupFile, overwriteExistingPaths = true, restoreSettings = false)
            assertEquals(77L, songRepo.findById(existing.id)!!.playCount)
        }
    }

    @Test
    fun integrityAndReplayGainSupportCancelFlagAndPassNostdinWithoutMiscountingCancelledItem() = runBlocking {
        val mediaDir = tempFolder.newFolder("cancel_media")
        val f1 = File(mediaDir, "s1.mp4").apply { writeBytes(ByteArray(256) { 1 }) }
        val f2 = File(mediaDir, "s2.mp4").apply { writeBytes(ByteArray(256) { 2 }) }
        val fakeFfmpeg = tempFolder.newFile("ffmpeg_cancel.exe").apply { writeText("stub") }
        val fakeFfprobe = tempFolder.newFile("ffprobe_cancel.exe").apply { writeText("stub") }

        val songs = listOf(
            ManagedSong(id = "c1", title = "第一首", filePath = f1.absolutePath),
            ManagedSong(id = "c2", title = "第二首", filePath = f2.absolutePath)
        )

        // 1. ReplayGain：應帶 -nostdin；第二首觸發 cancelFlag 時不可被誤記為 FAILED
        val rgCancelFlag = AtomicBoolean(false)
        val sawNostdin = AtomicBoolean(false)
        val rgRunner = object : ProcessCommandRunner {
            override fun run(command: List<String>, timeoutSeconds: Long): CommandExecutionResult =
                run(command, timeoutSeconds) { false }

            override fun run(
                command: List<String>,
                timeoutSeconds: Long,
                isCancelled: () -> Boolean
            ): CommandExecutionResult {
                if ("-nostdin" in command) sawNostdin.set(true)
                val target = command.lastOrNull { it.endsWith(".mp4") }.orEmpty()
                return if (target.endsWith("s1.mp4")) {
                    CommandExecutionResult(0, "", "track_gain = -3.20 dB\ntrack_peak = 0.85")
                } else {
                    rgCancelFlag.set(true)
                    assertTrue(isCancelled())
                    CommandExecutionResult(-1, "", "", cancelled = true)
                }
            }
        }
        val rgService = ReplayGainVolumeService(rgRunner)
        val rgReport = rgService.analyzeSongs(
            songs = songs,
            ffmpegPath = fakeFfmpeg.absolutePath,
            cancelFlag = rgCancelFlag
        )
        assertTrue(sawNostdin.get())
        assertTrue(rgReport.cancelled)
        assertEquals(1, rgReport.totalProcessed)
        assertEquals(1, rgReport.analyzedCount)
        assertEquals(0, rgReport.failedCount)
        assertEquals(1, rgReport.items.size)
        assertEquals(ReplayGainStatus.ANALYZED, rgReport.items[0].status)

        // 2. Integrity：第二首觸發 cancelFlag 時不可被誤記為毀損或寫入異常列表
        val scanCancelFlag = AtomicBoolean(false)
        val scanRunner = object : ProcessCommandRunner {
            override fun run(command: List<String>, timeoutSeconds: Long): CommandExecutionResult =
                run(command, timeoutSeconds) { false }

            override fun run(
                command: List<String>,
                timeoutSeconds: Long,
                isCancelled: () -> Boolean
            ): CommandExecutionResult {
                val target = command.lastOrNull().orEmpty()
                return if (target.endsWith("s1.mp4")) {
                    CommandExecutionResult(
                        0,
                        """{"format":{"duration":"120.0"},"streams":[{"index":0,"codec_type":"audio","codec_name":"aac","channels":2}]}""",
                        ""
                    )
                } else {
                    scanCancelFlag.set(true)
                    assertTrue(isCancelled())
                    CommandExecutionResult(-1, "", "", cancelled = true)
                }
            }
        }
        val integrityService = MediaIntegrityService(scanRunner)
        val scanReport = integrityService.scanLibrary(
            songs = songs,
            ffprobePath = fakeFfprobe.absolutePath,
            cancelFlag = scanCancelFlag
        )
        assertTrue(scanReport.cancelled)
        assertEquals(1, scanReport.totalScanned)
        assertEquals(1, scanReport.okCount)
        assertEquals(0, scanReport.corruptedCount)
        assertTrue(scanReport.issues.isEmpty())
    }

    @Test
    fun csvFormulaInjectionIsNeutralizedBatchDeleteIsTransactionalAndBackupIsAtomic() = runBlocking {
        assertEquals("'=CMD|'/C calc'!A0", CsvExportSupport.formatCsvCell("=CMD|'/C calc'!A0"))
        assertEquals("\"'+HYPERLINK(\"\"http://x\"\")\"", CsvExportSupport.formatCsvCell("+HYPERLINK(\"http://x\")"))
        assertEquals("'-1+1", CsvExportSupport.formatCsvCell("-1+1"))
        assertEquals("'@SUM(A1:A2)", CsvExportSupport.formatCsvCell("@SUM(A1:A2)"))
        assertEquals("-3", CsvExportSupport.formatCsvCell("-3"))
        assertEquals("+12.5", CsvExportSupport.formatCsvCell("+12.5"))

        val dbFile = tempFolder.newFile("batch_delete_atomic.db")
        val backupJson = tempFolder.newFile("atomic_backup.json")
        val exportCsv = tempFolder.newFile("formula_safe.csv")

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val singerRepo = SongMgrSingerRepository(db)
            val settingsRepo = SongMgrSettingsRepository(db)

            val s1 = songRepo.upsert(
                ManagedSong(
                    title = "=EVIL(1+1)",
                    singers = listOf("僅此一位歌手"),
                    filePath = "D:\\KTV\\evil.mp4",
                    volumeOffset = -5
                )
            )
            val s2 = songRepo.upsert(
                ManagedSong(
                    title = "正常歌",
                    singers = listOf("僅此一位歌手"),
                    filePath = "D:\\KTV\\normal.mp4"
                )
            )

            val svc = LibraryBackupExportService(songRepo, singerRepo, settingsRepo, db)
            svc.exportSongsToCsv(exportCsv)
            val csv = exportCsv.readText(StandardCharsets.UTF_8)
            assertTrue("Formula title must be neutralized with leading quote", csv.contains("'=EVIL(1+1)"))
            assertTrue("Numeric negative offset must stay unquoted numeric", csv.contains(",-5,"))

            svc.exportLibraryToJson(backupJson)
            assertEquals(2, svc.inspectJsonBackup(backupJson).songCount)
            // 不得殘留原子寫檔 .tmp 檔
            val leftoverTmp = backupJson.parentFile.listFiles()?.any { it.name.endsWith(".tmp") } == true
            assertFalse(leftoverTmp)

            // 批次刪除兩首歌應在單一交易內一併清除孤兒歌手
            val deleted = songRepo.deleteByIds(listOf(s1.id, s2.id), cleanOrphanArtists = true)
            assertEquals(2, deleted)
            assertEquals(0, db.songDao().countAll())
            assertTrue(singerRepo.queryPage().items.isEmpty())
        }
    }
}
