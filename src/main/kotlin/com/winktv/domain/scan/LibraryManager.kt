package com.winktv.domain.scan

import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.SongEntity
import com.winktv.data.storage.StorageVolumeProvider
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.TinyPinyinInitials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class ImportResult(
    val importedCount: Int,
    val skippedDuplicateCount: Int,
    val failedCount: Int,
    val stoppedForSpace: Boolean,
    val message: String
)

data class DeleteFileResult(
    val deletedPhysicalFiles: List<String>,
    val failedPhysicalFiles: List<String>,
    val removedDbRecord: Boolean,
    val message: String
)

data class LibraryStats(
    val totalSongs: Int,
    val availableSongs: Int,
    val unavailableSongs: Int,
    val favoritesCount: Int,
    val historyCount: Int,
    val importDirPath: String,
    val freeSpaceMb: Long,
    val localTotalSongs: Int = 0,
    val localAvailableSongs: Int = 0,
    val usbTotalSongs: Int = 0,
    val usbAvailableSongs: Int = 0
)

enum class CleanupScope {
    HISTORY_ONLY,
    FAVORITES_ONLY,
    UNAVAILABLE_METADATA,
    RESET_ALL_LIBRARY_METADATA
}

data class ImportedScanOutcome(
    val verifiedSongCount: Int,
    val unverifiedCount: Int,
    val permissionGranted: Boolean = true,
    val scanFailedFiles: Int = 0
)

interface LibraryEnvironment {
    fun hasReadWritePermission(): Boolean
    fun importTargetDirectory(): File
    fun additionalLocalDirectories(): List<File> = emptyList()
    fun availableBytes(dir: File): Long
    suspend fun scanAndVerifyImported(
        targetDir: File,
        importedVideoPaths: List<String>,
        defaultChannelMap: ChannelMap,
        excludedPaths: Set<String>
    ): ImportedScanOutcome
}

fun interface FileCopier {
    fun copy(source: File, tempDest: File)
}

class WindowsLibraryEnvironment(
    private val database: KtvDatabase,
    private val volumeProvider: StorageVolumeProvider
) : LibraryEnvironment {
    override fun hasReadWritePermission(): Boolean = true

    override fun importTargetDirectory(): File = volumeProvider.importTargetDirectory()

    override fun additionalLocalDirectories(): List<File> {
        val importCanonical = runCatching { importTargetDirectory().canonicalPath }
            .getOrDefault(importTargetDirectory().absolutePath)
        return volumeProvider.localDirectories().filter { dir ->
            val path = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            !path.equals(importCanonical, ignoreCase = true) && dir.isDirectory
        }
    }

    override fun availableBytes(dir: File): Long = try {
        val probe = if (dir.exists()) dir else (dir.parentFile ?: dir)
        probe.usableSpace
    } catch (_: Exception) {
        0L
    }

    override suspend fun scanAndVerifyImported(
        targetDir: File,
        importedVideoPaths: List<String>,
        defaultChannelMap: ChannelMap,
        excludedPaths: Set<String>
    ): ImportedScanOutcome {
        val scanner = MediaLibraryScanner(
            database,
            FileNameParser(TinyPinyinInitials(), defaultChannelMap = defaultChannelMap),
            volumeProvider
        )
        val summary = scanner.scanPath(targetDir.absolutePath, ScanOptions(excludedPaths = excludedPaths))
        scanner.reconcileRemovableDuplicatesWithLocal()
        var verified = 0
        for (path in importedVideoPaths) {
            val row = database.songDao().findByPath(path)
            if (row != null && row.available) verified++
        }
        return ImportedScanOutcome(
            verifiedSongCount = verified,
            unverifiedCount = (importedVideoPaths.size - verified).coerceAtLeast(0),
            permissionGranted = summary.permissionGranted,
            scanFailedFiles = summary.failedFiles
        )
    }
}

/** 安全的 USB 匯入實作：保留空間檢查、側掛檔一致性、同名衝突保護、暫存清理與掃描驗證。 */
class UsbImporter(
    private val environment: LibraryEnvironment,
    private val fileCopier: FileCopier = DEFAULT_FILE_COPIER
) {
    suspend fun importSongs(
        songs: List<SongEntity>,
        reservedSpaceMb: Long,
        defaultChannelMap: ChannelMap,
        excludedPaths: Set<String>
    ): ImportResult = withContext(Dispatchers.IO) {
        if (!environment.hasReadWritePermission()) {
            return@withContext ImportResult(0, 0, songs.size, false, "缺少儲存空間讀寫權限，無法匯入 USB 歌曲")
        }
        val targetDir = environment.importTargetDirectory()
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return@withContext ImportResult(0, 0, songs.size, false, "無法建立本機匯入資料夾：${targetDir.absolutePath}")
        }
        cleanLeftoverPartFiles(targetDir)

        val additionalLocalByIdentity = indexFilesByIdentity(environment.additionalLocalDirectories())
        val reservedBytes = reservedSpaceMb.coerceAtLeast(64L) * 1024L * 1024L
        val copiedVideoPaths = ArrayList<String>()
        var skipped = 0
        var failed = 0
        var stoppedForSpace = false

        for (song in songs) {
            val source = File(song.path)
            if (!source.isFile || !source.canRead()) {
                failed++
                continue
            }

            val declaredSidecars = listOfNotNull(
                song.accompanimentPath?.takeIf { it.isNotBlank() },
                song.lyricsPath?.takeIf { it.isNotBlank() }
            )
            val sourceSidecars = ArrayList<SidecarSource>()
            var missingRequiredSidecar = false
            val sourceStem = source.nameWithoutExtension
            for (sidePath in declaredSidecars) {
                val sideFile = File(sidePath)
                if (!sideFile.isFile || !sideFile.canRead()) {
                    missingRequiredSidecar = true
                    break
                }
                val suffixWithExt = if (sourceStem.isNotEmpty() && sideFile.name.startsWith(sourceStem, ignoreCase = true)) {
                    sideFile.name.substring(sourceStem.length)
                } else {
                    ".${sideFile.extension}"
                }
                sourceSidecars.add(SidecarSource(sideFile, suffixWithExt))
            }
            if (missingRequiredSidecar) {
                failed++
                continue
            }

            if (existsIdenticallyInAdditionalLocal(source, sourceSidecars, additionalLocalByIdentity)) {
                skipped++
                continue
            }

            val plan = planDestination(source, sourceSidecars, targetDir)
            if (plan.skipAsIdentical) {
                skipped++
                continue
            }

            val requiredBytes = plan.copyPairs.sumOf { it.first.length() }
            val freeBytes = environment.availableBytes(targetDir)
            if (freeBytes - requiredBytes < reservedBytes) {
                stoppedForSpace = true
                break
            }

            val createdFiles = ArrayList<File>(plan.copyPairs.size)
            var songCopyOk = true
            try {
                for ((src, dst) in plan.copyPairs) {
                    if (!copyAtomically(src, dst)) {
                        songCopyOk = false
                        break
                    }
                    createdFiles.add(dst)
                }
            } catch (cancel: CancellationException) {
                createdFiles.forEach { runCatching { it.delete() } }
                throw cancel
            } catch (_: Exception) {
                songCopyOk = false
            }

            if (!songCopyOk) {
                createdFiles.forEach { runCatching { it.delete() } }
                failed++
                continue
            }

            copiedVideoPaths.add(canonicalPath(plan.mainDest))
        }

        var imported = 0
        if (copiedVideoPaths.isNotEmpty()) {
            val scanOutcome = environment.scanAndVerifyImported(
                targetDir = targetDir,
                importedVideoPaths = copiedVideoPaths,
                defaultChannelMap = defaultChannelMap,
                excludedPaths = excludedPaths
            )
            imported = scanOutcome.verifiedSongCount
            failed += scanOutcome.unverifiedCount
        }

        val summary = buildString {
            append("匯入完成：成功 $imported 首")
            if (skipped > 0) append("、略過重複 $skipped 首")
            if (failed > 0) append("、失敗 $failed 首")
            if (stoppedForSpace) append("（已達保留空間上限 ${reservedSpaceMb} MB 而停止）")
        }
        ImportResult(imported, skipped, failed, stoppedForSpace, summary)
    }

    private fun indexFilesByIdentity(dirs: List<File>): Map<String, List<File>> {
        if (dirs.isEmpty()) return emptyMap()
        val result = HashMap<String, MutableList<File>>()
        val visited = HashSet<String>()
        val stack = java.util.ArrayDeque<File>()
        dirs.forEach { if (it.isDirectory) stack.add(it) }
        while (!stack.isEmpty()) {
            val dir = stack.removeLast()
            val dirPath = canonicalPath(dir).lowercase()
            if (!visited.add(dirPath)) continue
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory && !child.name.startsWith(".")) {
                    stack.add(child)
                } else if (child.isFile) {
                    val key = MediaLibraryScanner.fileIdentity(child.name, child.length())
                    result.getOrPut(key) { ArrayList() }.add(child)
                }
            }
        }
        return result
    }

    private fun existsIdenticallyInAdditionalLocal(
        source: File,
        sidecars: List<SidecarSource>,
        localByIdentity: Map<String, List<File>>
    ): Boolean {
        if (localByIdentity.isEmpty()) return false
        val candidates = localByIdentity[MediaLibraryScanner.fileIdentity(source.name, source.length())] ?: return false
        return candidates.any { candidate ->
            if (!filesHaveIdenticalContent(source, candidate)) return@any false
            val parent = candidate.parentFile ?: return@any sidecars.isEmpty()
            sidecars.all { sidecar ->
                val sibling = File(parent, sidecar.file.name)
                sibling.isFile && filesHaveIdenticalContent(sidecar.file, sibling)
            }
        }
    }

    private fun planDestination(
        source: File,
        sidecars: List<SidecarSource>,
        targetDir: File
    ): DestinationPlan {
        val defaultMain = File(targetDir, source.name)
        val defaultSidecarPairs = sidecars.map { it.file to File(targetDir, it.file.name) }

        val mainExists = defaultMain.exists()
        val mainMatches = mainExists && filesHaveIdenticalContent(source, defaultMain)

        if (mainExists && !mainMatches) {
            return allocateUniqueStemPlan(source, sidecars, targetDir)
        }

        val conflictingExistingSidecar = defaultSidecarPairs.any { (src, dst) ->
            dst.exists() && !filesHaveIdenticalContent(src, dst)
        }
        if (conflictingExistingSidecar) {
            return allocateUniqueStemPlan(source, sidecars, targetDir)
        }

        val pairsToCopy = ArrayList<Pair<File, File>>()
        if (!mainExists) pairsToCopy.add(source to defaultMain)
        for ((src, dst) in defaultSidecarPairs) {
            if (!dst.exists()) pairsToCopy.add(src to dst)
        }

        return if (pairsToCopy.isEmpty()) {
            DestinationPlan(mainDest = defaultMain, copyPairs = emptyList(), skipAsIdentical = true)
        } else {
            DestinationPlan(mainDest = defaultMain, copyPairs = pairsToCopy, skipAsIdentical = false)
        }
    }

    private fun allocateUniqueStemPlan(
        source: File,
        sidecars: List<SidecarSource>,
        targetDir: File
    ): DestinationPlan {
        val stem = source.nameWithoutExtension.ifEmpty { source.name }
        val ext = source.extension
        var index = 2
        while (true) {
            val candidateStem = "$stem ($index)"
            val candidateMainName = if (ext.isNotEmpty()) "$candidateStem.$ext" else candidateStem
            val candidateMain = File(targetDir, candidateMainName)
            val candidateSidecars = sidecars.map { it.file to File(targetDir, "$candidateStem${it.suffixWithExt}") }
            val anyCollision = candidateMain.exists() ||
                partFileFor(candidateMain).exists() ||
                candidateSidecars.any { (_, dst) -> dst.exists() || partFileFor(dst).exists() }
            if (!anyCollision) {
                val allPairs = buildList {
                    add(source to candidateMain)
                    addAll(candidateSidecars)
                }
                return DestinationPlan(mainDest = candidateMain, copyPairs = allPairs, skipAsIdentical = false)
            }
            index++
        }
    }

    private fun filesHaveIdenticalContent(a: File, b: File): Boolean {
        if (!a.isFile || !b.isFile) return false
        if (a.length() != b.length()) return false
        return try {
            FileInputStream(a).use { inA ->
                FileInputStream(b).use { inB ->
                    val bufA = ByteArray(64 * 1024)
                    val bufB = ByteArray(64 * 1024)
                    var match = true
                    while (true) {
                        val readA = inA.read(bufA)
                        if (readA < 0) {
                            match = inB.read() < 0
                            break
                        }
                        var offsetB = 0
                        while (offsetB < readA) {
                            val r = inB.read(bufB, offsetB, readA - offsetB)
                            if (r < 0) {
                                match = false
                                break
                            }
                            offsetB += r
                        }
                        if (!match) break
                        for (i in 0 until readA) {
                            if (bufA[i] != bufB[i]) {
                                match = false
                                break
                            }
                        }
                        if (!match) break
                    }
                    match
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun cleanLeftoverPartFiles(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(PART_SUFFIX)) {
                runCatching { file.delete() }
            }
        }
    }

    private fun copyAtomically(source: File, dest: File): Boolean {
        val temp = partFileFor(dest)
        var renamed = false
        return try {
            if (temp.exists()) temp.delete()
            fileCopier.copy(source, temp)
            if (dest.exists()) {
                temp.delete()
                return false
            }
            renamed = temp.renameTo(dest)
            renamed
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        } finally {
            if (!renamed && temp.exists()) {
                runCatching { temp.delete() }
            }
        }
    }

    private fun partFileFor(dest: File): File = File(dest.parentFile, "${dest.name}$PART_SUFFIX")

    private fun canonicalPath(file: File): String =
        try { file.canonicalPath } catch (_: Exception) { file.absolutePath }

    private data class SidecarSource(val file: File, val suffixWithExt: String)
    private data class DestinationPlan(
        val mainDest: File,
        val copyPairs: List<Pair<File, File>>,
        val skipAsIdentical: Boolean
    )

    companion object {
        private const val PART_SUFFIX = ".part"

        val DEFAULT_FILE_COPIER = FileCopier { source, tempDest ->
            FileInputStream(source).use { input ->
                FileOutputStream(tempDest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
        }
    }
}

/** 曲庫資料管理：USB 匯入、保留空間檢查、索引重建、選擇性清理與實體檔案刪除。 */
class LibraryManager(
    private val database: KtvDatabase,
    volumeProvider: StorageVolumeProvider,
    private val environment: LibraryEnvironment = WindowsLibraryEnvironment(database, volumeProvider),
    private val fileCopier: FileCopier = UsbImporter.DEFAULT_FILE_COPIER
) {
    private val importMutex = Mutex()
    private val importingFlag = AtomicBoolean(false)

    val isImporting: Boolean
        get() = importingFlag.get()

    fun importTargetDirectory(): File = environment.importTargetDirectory()

    fun availableSpaceMb(dir: File = importTargetDirectory()): Long =
        environment.availableBytes(dir) / (1024L * 1024L)

    suspend fun stats(): LibraryStats = withContext(Dispatchers.IO) {
        val songDao = database.songDao()
        val importDir = importTargetDirectory()
        LibraryStats(
            totalSongs = songDao.countAll(),
            availableSongs = songDao.countAvailable(),
            unavailableSongs = songDao.countUnavailable(),
            favoritesCount = database.favoriteDao().count(),
            historyCount = database.sungHistoryDao().count(),
            importDirPath = importDir.absolutePath,
            freeSpaceMb = availableSpaceMb(importDir),
            localTotalSongs = songDao.countLocalAll(),
            localAvailableSongs = songDao.countLocalAvailable(),
            usbTotalSongs = songDao.countUsbAll(),
            usbAvailableSongs = songDao.countUsbAvailable()
        )
    }

    suspend fun listRemovableSongs(limit: Int = 10_000): List<SongEntity> = withContext(Dispatchers.IO) {
        val targetLimit = limit.coerceAtLeast(1)
        val songDao = database.songDao()
        val localIdentities = songDao.listAvailableLocalFileIdentities()
            .mapTo(HashSet()) { MediaLibraryScanner.fileIdentity(it.fileName, it.sizeBytes) }
        if (localIdentities.isEmpty()) {
            return@withContext songDao.listRemovableSongs(targetLimit, 0)
        }
        val pageSize = targetLimit.coerceAtLeast(200)
        val collected = ArrayList<SongEntity>(targetLimit)
        var offset = 0
        while (collected.size < targetLimit) {
            val batch = songDao.listRemovableSongs(pageSize, offset)
            if (batch.isEmpty()) break
            for (song in batch) {
                if (!MediaLibraryScanner.isDuplicateOfLocal(song.fileName, song.sizeBytes, localIdentities)) {
                    collected.add(song)
                    if (collected.size >= targetLimit) break
                }
            }
            if (batch.size < pageSize) break
            offset += batch.size
        }
        collected
    }

    suspend fun importFromUsb(
        songs: List<SongEntity>,
        reservedSpaceMb: Long,
        defaultChannelMap: ChannelMap,
        excludedPaths: Set<String>
    ): ImportResult = importMutex.withLock {
        importingFlag.set(true)
        try {
            UsbImporter(environment, fileCopier).importSongs(
                songs = songs,
                reservedSpaceMb = reservedSpaceMb,
                defaultChannelMap = defaultChannelMap,
                excludedPaths = excludedPaths
            )
        } finally {
            importingFlag.set(false)
        }
    }

    suspend fun deleteSongAndFile(song: SongEntity, deleteSidecars: Boolean = true): DeleteFileResult = withContext(Dispatchers.IO) {
        val mainFile = File(song.path)
        val sidecarFiles = if (deleteSidecars) {
            listOfNotNull(
                song.accompanimentPath?.takeIf { it.isNotBlank() }?.let(::File),
                song.lyricsPath?.takeIf { it.isNotBlank() }?.let(::File)
            )
        } else {
            emptyList()
        }
        val (deleted, failed, mainRemoved) = deletePhysicalSongFiles(mainFile, sidecarFiles)
        var removedDb = false
        if (mainRemoved) {
            database.withTransaction {
                database.queueDao().removeSong(song.id)
                database.songDao().deleteById(song.id)
                database.artistDao().deleteOrphanArtists()
            }
            removedDb = true
        }
        val msg = when {
            removedDb && failed.isEmpty() -> "已永久刪除檔案並移除資料庫紀錄（${deleted.size} 個檔案）"
            removedDb && failed.isNotEmpty() -> "已刪除主檔與紀錄，但部分側掛檔案無法刪除：${failed.joinToString()}"
            else -> "無法刪除實體檔案（可能為唯讀或缺少寫入權限），未移除資料庫紀錄"
        }
        DeleteFileResult(deleted, failed, removedDb, msg)
    }

    companion object {
        fun deletePhysicalSongFiles(
            mainFile: File,
            sidecarFiles: List<File>,
            deleter: (File) -> Boolean = { file -> try { file.delete() } catch (_: SecurityException) { false } }
        ): Triple<List<String>, List<String>, Boolean> {
            val deleted = mutableListOf<String>()
            val failed = mutableListOf<String>()
            if (mainFile.exists()) {
                val ok = deleter(mainFile)
                if (ok && !mainFile.exists()) {
                    deleted.add(mainFile.absolutePath)
                } else {
                    failed.add(mainFile.absolutePath)
                    return Triple(deleted, failed, false)
                }
            }
            for (sidecar in sidecarFiles) {
                if (!sidecar.exists()) continue
                val ok = deleter(sidecar)
                if (ok && !sidecar.exists()) deleted.add(sidecar.absolutePath)
                else failed.add(sidecar.absolutePath)
            }
            return Triple(deleted, failed, true)
        }
    }

    suspend fun rebuildDatabaseIndexes(): String = withContext(Dispatchers.IO) {
        var orphansRemoved = 0
        database.withTransaction {
            orphansRemoved = database.artistDao().deleteOrphanArtists()
            database.queueDao().all().forEachIndexed { index, entry ->
                database.queueDao().setPosition(entry.id, index)
            }
        }
        database.reindexAndAnalyze()
        "索引重建完成（清理孤立歌星 $orphansRemoved 筆，已執行 REINDEX / ANALYZE）"
    }

    suspend fun cleanup(scope: CleanupScope): String = withContext(Dispatchers.IO) {
        when (scope) {
            CleanupScope.HISTORY_ONLY -> {
                val count = database.withTransaction {
                    val removed = database.sungHistoryDao().clearAll()
                    database.songDao().resetPlayCounts()
                    removed
                }
                "已清除已唱紀錄 $count 筆並歸零點播次數（未刪除任何媒體檔案）"
            }
            CleanupScope.FAVORITES_ONLY -> {
                val count = database.favoriteDao().clearAll()
                "已清空收藏清單 $count 筆（未刪除任何媒體檔案）"
            }
            CleanupScope.UNAVAILABLE_METADATA -> {
                val count = database.withTransaction {
                    val removed = database.songDao().deleteUnavailableSongs()
                    database.artistDao().deleteOrphanArtists()
                    removed
                }
                "已清理失效曲庫索引 $count 筆（未刪除任何實體檔案）"
            }
            CleanupScope.RESET_ALL_LIBRARY_METADATA -> {
                database.withTransaction {
                    database.queueDao().clearAll()
                    database.sungHistoryDao().clearAll()
                    database.favoriteDao().clearAll()
                    database.favoriteDao().deleteCustomLists()
                    database.favoriteDao().ensureDefaultList()
                    database.songDao().deleteAll()
                    database.artistDao().deleteAll()
                    database.storageVolumeDao().deleteAll()
                }
                "已重置全部曲庫、佇列、收藏與已唱資料庫索引（實體影片檔案均保留未動）"
            }
        }
    }
}

class CleanupCoordinator(
    private val executeCleanup: suspend (CleanupScope) -> String
) {
    fun requiresSecondConfirmation(scope: CleanupScope): Boolean =
        scope == CleanupScope.RESET_ALL_LIBRARY_METADATA

    fun resetAllConfirmationDetail(): String =
        "此操作將清空資料庫中的以下資料，且無法復原：\n" +
            "• 全部曲庫歌曲索引、歌手關聯與儲存裝置紀錄\n" +
            "• 已點待播清單\n" +
            "• 我的收藏清單\n" +
            "• 已唱紀錄與點播次數統計\n\n" +
            "實體檔案安全保障：\n" +
            "• 本機歌曲資料夾、匯入資料夾及外接 USB 隨身碟內的所有影片、伴唱與歌詞實體檔案皆會完整保留，不會被刪除。"

    suspend fun requestCleanup(scope: CleanupScope, confirmResetAll: () -> Boolean): String? {
        if (requiresSecondConfirmation(scope) && !confirmResetAll()) {
            return null
        }
        return executeCleanup(scope)
    }
}
