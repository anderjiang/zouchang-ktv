package com.winktv

import com.winktv.data.db.KtvDatabase
import com.winktv.data.songmgr.SongMgrImportPersistenceAdapter
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.songmgr.files.ConflictResolution
import com.winktv.domain.songmgr.files.DuplicateSongPolicy
import com.winktv.domain.songmgr.files.ImportItemStatus
import com.winktv.domain.songmgr.files.ReplacedFileAction
import com.winktv.domain.songmgr.files.SongFileProcessor
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.services.songmgr.WatchFolderEvent
import com.winktv.services.songmgr.WatchFolderService
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

class SongFileProcessorAndWatchTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun supportsInPlaceAutoCopyAndAutoMoveWithSidecarsAndDryRunEdit() = runBlocking {
        val dbFile = tempFolder.newFile("processor.db")
        val inboxDir = tempFolder.newFolder("inbox")
        val libRoot = tempFolder.newFolder("ktv_lib")

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val adapter = SongMgrImportPersistenceAdapter(songRepo)
            val processor = SongFileProcessor(adapter)
            val settings = SongMgrSettings(
                libraryRootPath = libRoot.absolutePath,
                addSongMode = AddSongMode.AUTO_COPY,
                targetFolderTemplate = "{language}/{singer}",
                targetFileNameTemplate = "{code}_{singer}_{title}"
            )

            // 1. InPlace：不搬移實體檔，忽略側掛 .lrc 與不支援檔案警告
            val inPlaceFile = File(inboxDir, "江蕙_家後(台語)(左伴唱).mpg").apply { writeText("video-in-place") }
            val inPlaceLrc = File(inboxDir, "江蕙_家後(台語)(左伴唱).lrc").apply { writeText("[00:01.00]家後") }
            File(inboxDir, "readme.txt").writeText("ignore me")

            val inPlacePlan = processor.planImport(
                sources = listOf(inboxDir),
                settings = settings,
                modeOverride = AddSongMode.IN_PLACE
            )
            assertEquals(2, inPlacePlan.items.size)
            val badItem = inPlacePlan.items.first { it.sourceFile.name == "readme.txt" }
            assertEquals(ImportItemStatus.UNSUPPORTED_EXTENSION, badItem.status)

            val inPlaceReport = processor.executeImport(inPlacePlan)
            assertEquals(1, inPlaceReport.succeededCount)
            assertEquals(1, inPlaceReport.skippedCount)
            assertTrue(inPlaceFile.exists())
            assertTrue(inPlaceLrc.exists())
            val savedInPlace = songRepo.findBySongCode("50000")
            assertNotNull(savedInPlace)
            assertEquals(inPlaceFile.canonicalPath, savedInPlace!!.filePath)
            assertEquals(inPlaceLrc.canonicalPath, savedInPlace.lyricsPath)

            // 2. AutoCopy：複製簡體歌與歌詞至目標目錄並保留原檔，同時測試 Dry Run 後人工修正歌名
            val copyInbox = tempFolder.newFolder("copy_inbox")
            val copySrc = File(copyInbox, "周杰伦 - 晴天 [国语].mp4").apply { writeText("video-copy-content") }
            val copyLrc = File(copyInbox, "周杰伦 - 晴天 [国语].lrc").apply { writeText("[00:00.00]晴天") }

            val copyPlan = processor.planImport(
                sources = listOf(copySrc),
                settings = settings,
                modeOverride = AddSongMode.AUTO_COPY
            )
            assertEquals(1, copyPlan.items.size)
            assertEquals("10000", copyPlan.items[0].assignedSongCode)

            // 模擬使用者在 Dry Run 預覽表修改歌名並重新計算目標路徑
            val editedItem = processor.recomputeTargetForItem(
                copyPlan.items[0].copy(title = "晴天 (Live精選)"),
                settings
            )
            val copyReport = processor.executeImport(copyPlan.copy(items = listOf(editedItem)))
            assertEquals(1, copyReport.succeededCount)
            assertTrue("AutoCopy 必須保留原始檔案", copySrc.exists())
            assertTrue(copyLrc.exists())

            val copiedTarget = File(libRoot, "國語/周杰倫/10000_周杰倫_晴天 (Live精選).mp4")
            val copiedLrcTarget = File(libRoot, "國語/周杰倫/10000_周杰倫_晴天 (Live精選).lrc")
            assertTrue(copiedTarget.isFile)
            assertTrue(copiedLrcTarget.isFile)
            assertEquals("video-copy-content", copiedTarget.readText())

            // 3. AutoMove：搬移歌曲至歌庫目錄，來源檔應消失、資料庫指向新路徑
            val moveInbox = tempFolder.newFolder("move_inbox")
            val moveSrc = File(moveInbox, "陳奕迅 - 浮誇 [粵語].mkv").apply { writeText("video-move-content") }

            val movePlan = processor.planImport(
                sources = listOf(moveSrc),
                settings = settings,
                modeOverride = AddSongMode.AUTO_MOVE
            )
            val moveReport = processor.executeImport(movePlan)
            assertEquals(1, moveReport.succeededCount)
            assertFalse("AutoMove 成功後應移除來源檔案", moveSrc.exists())

            val movedTarget = File(libRoot, "粵語/陳奕迅/70000_陳奕迅_浮誇.mkv")
            assertTrue(movedTarget.isFile)
            assertEquals("video-move-content", movedTarget.readText())
            assertNotNull(songRepo.findByPath(movedTarget.canonicalPath))
        }
    }

    @Test
    fun preventsSilentOverwriteOnTargetConflictAndWritesErrorLog() = runBlocking {
        val dbFile = tempFolder.newFile("conflict.db")
        val srcDir = tempFolder.newFolder("src_conflict")
        val libRoot = tempFolder.newFolder("lib_conflict")
        val logFile = tempFolder.newFile("import.log")

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(songRepo))
            val settings = SongMgrSettings(
                libraryRootPath = libRoot.absolutePath,
                addSongMode = AddSongMode.AUTO_COPY,
                targetFolderTemplate = "{language}/{singer}",
                targetFileNameTemplate = "{singer}_{title}"
            )

            // 預先放置同名目標檔案
            val existingDir = File(libRoot, "國語/周杰倫").apply { mkdirs() }
            val existingTarget = File(existingDir, "周杰倫_晴天.mp4").apply { writeText("ORIGINAL_DO_NOT_OVERWRITE") }

            val newSrc = File(srcDir, "周杰倫 - 晴天 [國語].mp4").apply { writeText("NEW_VIDEO") }

            // 1. SKIP 模式：必須標記 TARGET_CONFLICT 且絕不覆蓋原檔
            val skipPlan = processor.planImport(listOf(newSrc), settings, conflictResolution = ConflictResolution.SKIP)
            assertEquals(1, skipPlan.conflictCount)
            assertEquals(ImportItemStatus.TARGET_CONFLICT, skipPlan.items[0].status)

            val skipReport = processor.executeImport(skipPlan, ConflictResolution.SKIP)
            assertEquals(0, skipReport.succeededCount)
            assertEquals(1, skipReport.skippedCount)
            assertEquals("ORIGINAL_DO_NOT_OVERWRITE", existingTarget.readText())

            skipReport.writeLogTo(logFile)
            val logText = logFile.readText()
            assertTrue(logText.contains("Modern SongMgr 加歌執行紀錄"))
            assertTrue(logText.contains("目標路徑已存在同名檔案"))

            // 2. RENAME_WITH_SUFFIX 模式：自動改為 (2) 並兩份並存
            val renamePlan = processor.planImport(
                listOf(newSrc),
                settings,
                conflictResolution = ConflictResolution.RENAME_WITH_SUFFIX
            )
            assertEquals(ImportItemStatus.READY, renamePlan.items[0].status)
            assertEquals("周杰倫_晴天 (2).mp4", renamePlan.items[0].targetFile!!.name)

            val renameReport = processor.executeImport(renamePlan, ConflictResolution.RENAME_WITH_SUFFIX)
            assertEquals(1, renameReport.succeededCount)
            assertEquals("ORIGINAL_DO_NOT_OVERWRITE", existingTarget.readText())
            assertEquals("NEW_VIDEO", File(existingDir, "周杰倫_晴天 (2).mp4").readText())
        }
    }

    @Test
    fun watchesFolderAndParsesNewSimplifiedMediaFileAutomatically() = runBlocking {
        val watchDir = tempFolder.newFolder("watch_inbox")
        val events = CopyOnWriteArrayList<WatchFolderEvent>()
        val settings = SongMgrSettings(openCcEnabled = true)

        val watcher = WatchFolderService(
            watchDir = watchDir,
            settingsProvider = { settings },
            settleDelayMs = 150L,
            onEvent = { ev -> events.add(ev) }
        )

        try {
            watcher.start()
            assertTrue(watcher.isRunning())

            // 寫入一個應忽略的 .txt 與一個簡體 .mp4
            File(watchDir, "notes.txt").writeText("ignored")
            File(watchDir, "张学友 - 吻别 [国语].mp4").writeBytes(ByteArray(256) { 1 })

            var waited = 0
            while (events.isEmpty() && waited < 4000) {
                delay(100)
                waited += 100
            }

            assertEquals(1, events.size)
            val ev = events[0]
            assertEquals("張學友", ev.parseResult.singers.first())
            assertEquals("吻別", ev.parseResult.title)
            assertEquals("國語", ev.parseResult.language)
        } finally {
            watcher.close()
        }
        assertFalse(watcher.isRunning())
    }

    @Test
    fun autoMoveDoesNotCopyOrLeakOrphanFileWhenSourceLockedOnSameDrive() = runBlocking {
        val dbFile = tempFolder.newFile("locked_move.db")
        val inboxDir = tempFolder.newFolder("locked_inbox")
        val libRoot = tempFolder.newFolder("locked_lib")

        val sourceFile = File(inboxDir, "周杰倫 - 稻香.mp4").apply { writeBytes(ByteArray(4096) { 9 }) }

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(songRepo))
            val settings = SongMgrSettings(
                libraryRootPath = libRoot.absolutePath,
                addSongMode = AddSongMode.AUTO_MOVE,
                targetFolderTemplate = "{language}/{singer}",
                targetFileNameTemplate = "{code}_{singer}_{title}"
            )
            val plan = processor.planImport(
                sources = listOf(sourceFile),
                settings = settings,
                modeOverride = AddSongMode.AUTO_MOVE,
                conflictResolution = ConflictResolution.SKIP
            )
            assertEquals(1, plan.items.size)
            val plannedTarget = plan.items[0].targetFile!!

            // 持有來源檔案控制代碼（模擬 winKTV 播放鎖檔），使同磁碟 Files.move 失敗
            RandomAccessFile(sourceFile, "rw").use { raf ->
                raf.channel.lock().use {
                    val result = processor.executeImport(plan)
                    assertEquals(1, result.failedCount)
                    assertEquals(ImportItemStatus.FAILED, result.logs[0].status)
                    assertTrue("來源檔案應保留", sourceFile.exists())
                    assertFalse("同磁碟鎖檔不可複製並殘留孤兒目的檔", plannedTarget.exists())
                }
            }
        }
    }

    @Test
    fun autoCopyConflictRenamePreservesSidecarAccompanimentSuffix() = runBlocking {
        val dbFile = tempFolder.newFile("sidecar_conflict.db")
        val inboxDir = tempFolder.newFolder("sidecar_inbox")
        val libRoot = tempFolder.newFolder("sidecar_lib")

        val mainFile = File(inboxDir, "張學友 - 吻別 [國語].mp4").apply { writeBytes(ByteArray(1024) { 1 }) }
        File(inboxDir, "張學友 - 吻別 [國語]_伴唱.mp3").apply { writeBytes(ByteArray(512) { 2 }) }
        File(inboxDir, "張學友 - 吻別 [國語].lrc").apply { writeText("[00:01.00] 吻別") }

        KtvDatabase(dbFile).use { db ->
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(SongMgrSongRepository(db)))
            val settings = SongMgrSettings(
                libraryRootPath = libRoot.absolutePath,
                addSongMode = AddSongMode.AUTO_COPY,
                targetFolderTemplate = "{language}/{singer}",
                targetFileNameTemplate = "{code}_{singer}_{title}"
            )
            val plan = processor.planImport(
                sources = listOf(mainFile),
                settings = settings,
                modeOverride = AddSongMode.AUTO_COPY,
                conflictResolution = ConflictResolution.SKIP
            )
            assertEquals(1, plan.items.size)
            val plannedMain = plan.items[0].targetFile!!
            plannedMain.parentFile!!.mkdirs()
            // 執行前製造同名目標衝突，觸發 ensureNonOverwritingTargets 自動重新命名
            plannedMain.writeBytes(ByteArray(64) { 7 })

            val report = processor.executeImport(plan, conflictResolution = ConflictResolution.RENAME_WITH_SUFFIX)
            assertEquals(1, report.succeededCount)
            assertEquals(1, report.importedSongs.size)
            val imported = report.importedSongs[0]
            val targetMain = File(imported.filePath)
            assertTrue(targetMain.name.contains(" (2).mp4"))
            val accFile = File(imported.accompanimentPath!!)
            assertTrue("伴唱側掛檔應保留 _伴唱.mp3 後綴：${accFile.name}", accFile.name.endsWith(" (2)_伴唱.mp3"))
            assertTrue(accFile.isFile)
            val lrcFile = File(imported.lyricsPath!!)
            assertTrue("歌詞側掛檔應保留 .lrc 後綴：${lrcFile.name}", lrcFile.name.endsWith(" (2).lrc"))
            assertTrue(lrcFile.isFile)
        }
    }

    @Test
    fun planImportHonorsReservedSongCodesAndExecuteImportRejectsDuplicateSongCode() = runBlocking {
        val dbFile = tempFolder.newFile("reserved_code.db")
        val inboxDir = tempFolder.newFolder("code_inbox")
        val f1 = File(inboxDir, "周杰倫 - 七里香 [國語].mp4").apply { writeBytes(ByteArray(256)) }
        val f2 = File(inboxDir, "周杰倫 - 擱淺 [國語].mp4").apply { writeBytes(ByteArray(256)) }

        KtvDatabase(dbFile).use { db ->
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(SongMgrSongRepository(db)))
            val settings = SongMgrSettings(
                libraryRootPath = inboxDir.absolutePath,
                addSongMode = AddSongMode.IN_PLACE
            )
            val plan1 = processor.planImport(listOf(f1), settings, modeOverride = AddSongMode.IN_PLACE)
            val code1 = plan1.items[0].assignedSongCode!!

            // 傳入 reservedSongCodes 時不可再重複配發 code1
            val plan2Reserved = processor.planImport(
                sources = listOf(f2),
                settings = settings,
                modeOverride = AddSongMode.IN_PLACE,
                reservedSongCodes = setOf(code1)
            )
            assertTrue(plan2Reserved.items[0].assignedSongCode != code1)

            // 若未保留編號使兩份計畫都配發 code1，執行第二份應被 existsBySongCode 攔截
            val plan2Colliding = processor.planImport(listOf(f2), settings, modeOverride = AddSongMode.IN_PLACE)
            assertEquals(code1, plan2Colliding.items[0].assignedSongCode)
            assertEquals(1, processor.executeImport(plan1).succeededCount)
            val res2 = processor.executeImport(plan2Colliding)
            assertEquals(1, res2.failedCount)
            assertEquals(ImportItemStatus.FAILED, res2.logs[0].status)
        }
    }

    @Test
    fun watchFolderStartFailureResetsRunningFlagAndAllowsRecovery() {
        val watchDir = File(tempFolder.root, "missing_watch_dir")
        val watcher = WatchFolderService(
            watchDir = watchDir,
            settingsProvider = { SongMgrSettings() },
            onEvent = {}
        )
        try {
            val failed = runCatching { watcher.start() }
            assertTrue(failed.isFailure)
            assertFalse("啟動失敗後必須重設 running 旗標", watcher.isRunning())

            assertTrue(watchDir.mkdirs())
            watcher.start()
            assertTrue(watcher.isRunning())
        } finally {
            watcher.close()
        }
    }

    @Test
    fun duplicateMatchAndManualReplacementSupportOptionalOldFileDisposal() = runBlocking {
        val dbFile = tempFolder.newFile("dup_replace.db")
        val libRoot = tempFolder.newFolder("dup_lib")
        val inboxDir = tempFolder.newFolder("dup_inbox")

        val oldKeep = File(libRoot, "10001_國語_周杰倫_晴天.mp4").apply { writeBytes(ByteArray(100)) }
        val oldTrash = File(libRoot, "10002_國語_林俊傑_江南.mp4").apply { writeBytes(ByteArray(100)) }
        val oldDelete = File(libRoot, "10003_國語_張學友_吻別.mp4").apply { writeBytes(ByteArray(100)) }
        val oldTrashFail = File(libRoot, "10004_國語_陳奕迅_十年.mp4").apply { writeBytes(ByteArray(100)) }

        val newKeep = File(inboxDir, "周杰倫 - 晴天 [國語].mkv").apply { writeBytes(ByteArray(200)) }
        val newTrash = File(inboxDir, "林俊傑 - 江南 [國語].mkv").apply { writeBytes(ByteArray(200)) }
        val newDelete = File(inboxDir, "張學友 - 吻別 [國語].mkv").apply { writeBytes(ByteArray(200)) }
        val newTrashFail = File(inboxDir, "陳奕迅 - 十年 [國語].mkv").apply { writeBytes(ByteArray(200)) }

        val trashedPaths = CopyOnWriteArrayList<String>()

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val s1 = songRepo.upsert(ManagedSong(songCode = "10001", title = "晴天", singers = listOf("周杰倫"), language = "國語", filePath = oldKeep.absolutePath, sizeBytes = oldKeep.length()))
            val s2 = songRepo.upsert(ManagedSong(songCode = "10002", title = "江南", singers = listOf("林俊傑"), language = "國語", filePath = oldTrash.absolutePath, sizeBytes = oldTrash.length()))
            val s3 = songRepo.upsert(ManagedSong(songCode = "10003", title = "吻別", singers = listOf("張學友"), language = "國語", filePath = oldDelete.absolutePath, sizeBytes = oldDelete.length()))
            val s4 = songRepo.upsert(ManagedSong(songCode = "10004", title = "十年", singers = listOf("陳奕迅"), language = "國語", filePath = oldTrashFail.absolutePath, sizeBytes = oldTrashFail.length()))

            val processor = SongFileProcessor(
                persistence = SongMgrImportPersistenceAdapter(songRepo),
                moveToTrashAction = { file ->
                    if (file.absolutePath == oldTrash.absolutePath) {
                        trashedPaths.add(file.absolutePath)
                        file.delete()
                    } else {
                        false
                    }
                }
            )
            val settings = SongMgrSettings(libraryRootPath = libRoot.absolutePath, addSongMode = AddSongMode.IN_PLACE)

            val plan = processor.planImport(
                sources = listOf(newKeep, newTrash, newDelete, newTrashFail),
                settings = settings,
                duplicatePolicy = DuplicateSongPolicy.WARN_ONLY
            )
            assertEquals(4, plan.items.size)

            val itemKeep = plan.items.first { it.sourceFile == newKeep }
            assertNotNull(itemKeep.duplicateMatch)
            assertTrue(itemKeep.duplicateMatch!!.isFromDatabase)
            assertEquals("10001", itemKeep.duplicateMatch!!.songCode)
            assertEquals(s1.id, itemKeep.duplicateMatch!!.existingSongId)
            assertEquals(oldKeep.absolutePath, itemKeep.duplicateMatch!!.filePath)
            assertEquals(100L, itemKeep.duplicateMatch!!.sizeBytes)
            assertEquals(ReplacedFileAction.KEEP, itemKeep.replacedFileAction)

            val replacedKeep = processor.applyManualReplacement(itemKeep, settings, oldFileAction = ReplacedFileAction.KEEP)
            val replacedTrash = processor.applyManualReplacement(plan.items.first { it.sourceFile == newTrash }, settings, oldFileAction = ReplacedFileAction.MOVE_TO_TRASH)
            val replacedDelete = processor.applyManualReplacement(plan.items.first { it.sourceFile == newDelete }, settings, oldFileAction = ReplacedFileAction.DELETE_PERMANENTLY)
            val replacedTrashFail = processor.applyManualReplacement(plan.items.first { it.sourceFile == newTrashFail }, settings, oldFileAction = ReplacedFileAction.MOVE_TO_TRASH)

            assertEquals(s2.id, replacedTrash.replaceExistingSongId)
            assertEquals("10002", replacedTrash.assignedSongCode)
            assertEquals(s3.id, replacedDelete.replaceExistingSongId)
            assertEquals(s4.id, replacedTrashFail.replaceExistingSongId)

            val report = processor.executeImport(plan.copy(items = listOf(replacedKeep, replacedTrash, replacedDelete, replacedTrashFail)))
            assertEquals(4, report.succeededCount)
            assertTrue("KEEP 必須保留舊檔", oldKeep.exists())
            assertTrue("MOVE_TO_TRASH 應呼叫移至回收筒", trashedPaths.contains(oldTrash.absolutePath))
            assertFalse("模擬回收筒移動後舊檔不應留在原處", oldTrash.exists())
            assertFalse("DELETE_PERMANENTLY 應永久刪除舊檔", oldDelete.exists())
            assertTrue("回收筒移動失敗時絕不可改為永久刪除舊檔", oldTrashFail.exists())
        }
    }
}
