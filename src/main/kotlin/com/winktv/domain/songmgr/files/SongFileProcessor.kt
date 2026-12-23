package com.winktv.domain.songmgr.files

import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.NameInitials
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.songmgr.idgen.SongIdGenerator
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.SongDuplicateMatcher
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.ChineseScriptConverter
import com.winktv.domain.songmgr.parser.OpenCcScriptConverter
import com.winktv.domain.songmgr.parser.SongFileNameEngine
import com.winktv.domain.songmgr.parser.SongParseResult
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 檔案入庫持久化介面，保持 Core 檔案處理器與資料庫實作完全解耦。 */
interface SongImportPersistence {
    suspend fun listAllUsedSongCodes(): Set<String>
    suspend fun existsByPath(path: String): Boolean
    suspend fun existsBySongCode(songCode: String): Boolean
    suspend fun saveSong(song: ManagedSong): ManagedSong
    suspend fun listExistingSongsForDuplicateCheck(): List<ManagedSong> = emptyList()
}

/** 目標檔案已存在時的處理原則（預設絕不靜默覆蓋）。 */
enum class ConflictResolution(val displayLabel: String) {
    SKIP("略過衝突檔案（安全預設）"),
    RENAME_WITH_SUFFIX("自動附加序號保留兩者")
}

/** 邏輯重複歌曲（同語系+歌手+歌名）處理原則。 */
enum class DuplicateSongPolicy(val displayLabel: String) {
    WARN_ONLY("標記提醒（仍可手動入庫）"),
    SKIP_DUPLICATE("自動略過邏輯重複歌曲"),
    REPLACE_IF_LARGER("新檔容量較大時升級取代")
}

/** Dry Run 預覽與執行結果狀態。 */
enum class ImportItemStatus(val displayLabel: String) {
    READY("就緒"),
    NEEDS_REVIEW("建議確認欄位"),
    UNSUPPORTED_EXTENSION("不支援的副檔名"),
    DUPLICATE_IN_DB("資料庫已存在"),
    DUPLICATE_LOGICAL("邏輯重複歌曲"),
    TARGET_CONFLICT("目標檔案已存在"),
    SOURCE_MISSING("來源檔案遺失"),
    SKIPPED("已略過"),
    SUCCEEDED("入庫成功"),
    FAILED("處理失敗");

    val canExecute: Boolean
        get() = this == READY || this == NEEDS_REVIEW
}

enum class SidecarKind { LYRICS, ACCOMPANIMENT }

/** 主影音檔連帶處理的側掛檔案計畫（歌詞或外掛伴唱音軌）。 */
data class SidecarPlan(
    val sourceFile: File,
    val targetFile: File,
    val kind: SidecarKind,
    val suffixWithExt: String = ""
)

/** 升級取代舊紀錄時，舊實體檔案的處理選項（預設安全保留）。 */
enum class ReplacedFileAction(val displayLabel: String) {
    KEEP("保留舊檔於原處（安全預設）"),
    MOVE_TO_TRASH("將舊檔移至資源回收筒"),
    DELETE_PERMANENTLY("直接刪除舊檔")
}

/** 偵測到邏輯重複時，既有歌曲（或同批另一筆）的完整對照資訊。 */
data class DuplicateMatchInfo(
    val isFromDatabase: Boolean,
    val existingSongId: String?,
    val songCode: String?,
    val title: String,
    val singers: List<String>,
    val language: String?,
    val versionCategory: String?,
    val vocalTrack: VocalTrackSetting,
    val filePath: String,
    val sizeBytes: Long
)

/** 單筆加歌 Dry Run 預覽項目（可由 UI 直接編輯後再執行）。 */
data class DryRunImportItem(
    val sourceFile: File,
    val mode: AddSongMode,
    val parseResult: SongParseResult,
    val assignedSongCode: String?,
    val title: String,
    val singers: List<String>,
    val language: String?,
    val singerType: String?,
    val versionCategory: String?,
    val vocalTrack: VocalTrackSetting,
    val targetFile: File?,
    val sidecars: List<SidecarPlan> = emptyList(),
    val status: ImportItemStatus,
    val messages: List<String> = emptyList(),
    val duplicateSongId: String? = null,
    val replaceExistingSongId: String? = null,
    val replaceExistingFilePath: String? = null,
    val duplicateSummary: String? = null,
    val duplicateMatch: DuplicateMatchInfo? = null,
    val replacedFileAction: ReplacedFileAction = ReplacedFileAction.KEEP
)

/** 批次加歌 Dry Run 預覽清單。 */
data class DryRunImportPlan(
    val mode: AddSongMode,
    val items: List<DryRunImportItem>,
    val generatedAt: Long = System.currentTimeMillis()
) {
    val readyCount: Int get() = items.count { it.status == ImportItemStatus.READY }
    val reviewCount: Int get() = items.count { it.status == ImportItemStatus.NEEDS_REVIEW }
    val conflictCount: Int
        get() = items.count {
            it.status == ImportItemStatus.TARGET_CONFLICT ||
                it.status == ImportItemStatus.DUPLICATE_IN_DB ||
                it.status == ImportItemStatus.DUPLICATE_LOGICAL
        }
    val errorCount: Int
        get() = items.count {
            it.status == ImportItemStatus.UNSUPPORTED_EXTENSION ||
                it.status == ImportItemStatus.SOURCE_MISSING ||
                it.status == ImportItemStatus.FAILED
        }
}

/** 單筆執行紀錄（供 Log 匯出與錯誤追蹤）。 */
data class ImportLogEntry(
    val timestamp: Long,
    val sourcePath: String,
    val targetPath: String?,
    val songCode: String?,
    val status: ImportItemStatus,
    val message: String,
    val errorDetail: String? = null
)

/** 批次加歌執行結果報告。 */
data class ImportExecutionReport(
    val mode: AddSongMode,
    val succeededCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val importedSongs: List<ManagedSong>,
    val logs: List<ImportLogEntry>
) {
    fun formatLogText(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        return buildString {
            appendLine("=== Modern SongMgr 加歌執行紀錄（模式：${mode.displayLabel}）===")
            appendLine("統計：成功 $succeededCount 筆、略過 $skippedCount 筆、失敗 $failedCount 筆")
            appendLine()
            for (entry in logs) {
                val time = fmt.format(Date(entry.timestamp))
                append("[$time] [${entry.status.displayLabel}] ")
                if (!entry.songCode.isNullOrBlank()) append("[編號:${entry.songCode}] ")
                append("${entry.sourcePath}")
                if (!entry.targetPath.isNullOrBlank() && entry.targetPath != entry.sourcePath) {
                    append(" -> ${entry.targetPath}")
                }
                append(" | ${entry.message}")
                if (!entry.errorDetail.isNullOrBlank()) {
                    append("（詳細：${entry.errorDetail}）")
                }
                appendLine()
            }
        }
    }

    fun writeLogTo(file: File) {
        file.parentFile?.mkdirs()
        file.writeText(formatLogText(), StandardCharsets.UTF_8)
    }
}

/**
 * Modern SongMgr 核心檔案處理器：
 * 支援 `AUTO_MOVE`、`AUTO_COPY`、`IN_PLACE` 與 `WATCH_FOLDER` 單檔入庫，
 * 全面強制先產生 Dry Run 預覽清單，執行時絕不靜默覆蓋既有檔案並提供完整錯誤 Log。
 */
class SongFileProcessor(
    private val persistence: SongImportPersistence,
    private val initials: NameInitials = TinyPinyinInitials(),
    private val scriptConverter: ChineseScriptConverter = OpenCcScriptConverter(),
    private val moveToTrashAction: (File) -> Boolean = ::defaultMoveToTrash
) {

    /** 產生 Dry Run 預覽清單（不會修改任何實體檔案或資料庫）。 */
    suspend fun planImport(
        sources: List<File>,
        settings: SongMgrSettings,
        modeOverride: AddSongMode? = null,
        conflictResolution: ConflictResolution = ConflictResolution.SKIP,
        duplicatePolicy: DuplicateSongPolicy = DuplicateSongPolicy.WARN_ONLY,
        reservedSongCodes: Set<String> = emptySet()
    ): DryRunImportPlan = withContext(Dispatchers.IO) {
        val cleanSettings = settings.normalized()
        val effectiveMode = modeOverride ?: cleanSettings.addSongMode
        val engine = SongFileNameEngine(cleanSettings.toParsingProfile(), initials, scriptConverter)
        val idGen = SongIdGenerator(cleanSettings.songCodeDigits, cleanSettings.languageCodeRanges)
        val usedCodes = HashSet<String>(persistence.listAllUsedSongCodes())
        reservedSongCodes.mapNotNullTo(usedCodes) { it.trim().takeIf(String::isNotEmpty) }
        val plannedTargetKeys = HashSet<String>()
        val existingIndex = buildLogicalDuplicateIndex(persistence.listExistingSongsForDuplicateCheck())
        val batchIndex = buildLogicalDuplicateIndex(emptyList())

        val expandedFiles = expandMediaFiles(sources)
        val items = ArrayList<DryRunImportItem>(expandedFiles.size)

        for (file in expandedFiles) {
            val messages = ArrayList<String>()
            if (!file.isFile || !file.canRead()) {
                val fallbackParse = engine.parse(file)
                items.add(
                    DryRunImportItem(
                        sourceFile = file,
                        mode = effectiveMode,
                        parseResult = fallbackParse,
                        assignedSongCode = null,
                        title = fallbackParse.title,
                        singers = fallbackParse.singers,
                        language = fallbackParse.language,
                        singerType = fallbackParse.singerType,
                        versionCategory = fallbackParse.category,
                        vocalTrack = fallbackParse.vocalTrack,
                        targetFile = null,
                        status = ImportItemStatus.SOURCE_MISSING,
                        messages = listOf("來源檔案不存在或無法讀取")
                    )
                )
                continue
            }

            val parseResult = engine.parse(file)
            messages.addAll(parseResult.warnings)

            if (!parseResult.extensionSupported) {
                items.add(
                    DryRunImportItem(
                        sourceFile = file,
                        mode = effectiveMode,
                        parseResult = parseResult,
                        assignedSongCode = null,
                        title = parseResult.title,
                        singers = parseResult.singers,
                        language = parseResult.language,
                        singerType = parseResult.singerType,
                        versionCategory = parseResult.category,
                        vocalTrack = parseResult.vocalTrack,
                        targetFile = null,
                        status = ImportItemStatus.UNSUPPORTED_EXTENSION,
                        messages = messages
                    )
                )
                continue
            }

            val baseItemWithoutCode = DryRunImportItem(
                sourceFile = file,
                mode = effectiveMode,
                parseResult = parseResult,
                assignedSongCode = null,
                title = parseResult.title,
                singers = parseResult.singers,
                language = parseResult.language,
                singerType = parseResult.singerType,
                versionCategory = parseResult.category,
                vocalTrack = parseResult.vocalTrack,
                targetFile = null,
                status = if (parseResult.needsManualReview) ImportItemStatus.NEEDS_REVIEW else ImportItemStatus.READY,
                messages = messages
            )

            val duplicateChecked = applyLogicalDuplicatePolicy(
                item = baseItemWithoutCode,
                duplicatePolicy = duplicatePolicy,
                existingIndex = existingIndex,
                batchIndex = batchIndex
            )

            val allocatedCode = if (duplicateChecked.replaceExistingSongId != null && !duplicateChecked.assignedSongCode.isNullOrBlank()) {
                duplicateChecked.assignedSongCode
            } else if (duplicateChecked.status == ImportItemStatus.DUPLICATE_LOGICAL) {
                null
            } else {
                val codeMessages = duplicateChecked.messages.toMutableList()
                val newCode = allocateSongCode(parseResult.songCode, parseResult.language, idGen, usedCodes, codeMessages)
                if (newCode != null) {
                    usedCodes.add(newCode)
                }
                newCode?.also {
                    // 回填 allocateSongCode 產生的訊息
                }.let {
                    if (codeMessages.size != duplicateChecked.messages.size) {
                        messages.clear()
                        messages.addAll(codeMessages)
                    }
                    it
                }
            }

            val itemWithCode = duplicateChecked.copy(
                assignedSongCode = allocatedCode,
                messages = if (messages.size > duplicateChecked.messages.size) messages.distinct() else duplicateChecked.messages
            )

            val resolvedItem = resolveTargetAndStatus(
                item = itemWithCode,
                settings = cleanSettings,
                conflictResolution = conflictResolution,
                plannedTargetKeys = plannedTargetKeys
            )
            resolvedItem.targetFile?.let { plannedTargetKeys.add(normalizePathKey(it)) }
            if (resolvedItem.status.canExecute) {
                registerInLogicalIndex(batchIndex, resolvedItem)
            }
            items.add(resolvedItem)
        }

        DryRunImportPlan(mode = effectiveMode, items = items)
    }

    /** 供 UI 編輯預覽欄位（歌名、歌手、語系、編號）後，即時重新計算目標路徑與狀態。 */
    suspend fun recomputeTargetForItem(
        item: DryRunImportItem,
        settings: SongMgrSettings,
        conflictResolution: ConflictResolution = ConflictResolution.SKIP,
        reservedTargetPaths: Set<String> = emptySet(),
        duplicatePolicy: DuplicateSongPolicy = DuplicateSongPolicy.WARN_ONLY
    ): DryRunImportItem = withContext(Dispatchers.IO) {
        val cleanSettings = settings.normalized()
        val existingIndex = buildLogicalDuplicateIndex(persistence.listExistingSongsForDuplicateCheck())
        val cleanedMessages = item.messages.filterNot {
            it.startsWith(MSG_PREFIX_DUP_WARN) ||
                it.startsWith(MSG_PREFIX_DUP_REPLACE) ||
                it.startsWith(MSG_PREFIX_DUP_SKIP) ||
                it.startsWith(MSG_PREFIX_PATH_CONFLICT) ||
                it.startsWith(MSG_PREFIX_DB_PATH_DUP)
        }
        val baseStatus = when (item.status) {
            ImportItemStatus.SOURCE_MISSING, ImportItemStatus.UNSUPPORTED_EXTENSION -> item.status
            else -> if (isItemMissingReviewFields(item)) ImportItemStatus.NEEDS_REVIEW else ImportItemStatus.READY
        }
        val resetItem = item.copy(
            status = baseStatus,
            messages = cleanedMessages,
            duplicateSongId = null,
            replaceExistingSongId = null,
            replaceExistingFilePath = null,
            duplicateSummary = null,
            duplicateMatch = null,
            replacedFileAction = ReplacedFileAction.KEEP
        )
        val duplicateChecked = if (baseStatus == ImportItemStatus.SOURCE_MISSING || baseStatus == ImportItemStatus.UNSUPPORTED_EXTENSION) {
            resetItem
        } else {
            applyLogicalDuplicatePolicy(
                item = resetItem,
                duplicatePolicy = duplicatePolicy,
                existingIndex = existingIndex,
                batchIndex = null
            )
        }
        resolveTargetAndStatus(
            item = duplicateChecked,
            settings = cleanSettings,
            conflictResolution = conflictResolution,
            plannedTargetKeys = reservedTargetPaths.mapTo(HashSet()) { it.replace('\\', '/').lowercase(Locale.ROOT) }
        )
    }

    /** 供使用者在重複比對視窗中手動確認「以新檔取代既有歌曲」後，重算歌號、狀態與目標路徑。 */
    suspend fun applyManualReplacement(
        item: DryRunImportItem,
        settings: SongMgrSettings,
        conflictResolution: ConflictResolution = ConflictResolution.SKIP,
        reservedTargetPaths: Set<String> = emptySet(),
        oldFileAction: ReplacedFileAction = ReplacedFileAction.KEEP
    ): DryRunImportItem = withContext(Dispatchers.IO) {
        val match = item.duplicateMatch
        if (match == null || !match.isFromDatabase || match.existingSongId.isNullOrBlank()) {
            return@withContext item
        }
        val cleanSettings = settings.normalized()
        val reusedCode = match.songCode?.takeIf { it.isNotBlank() } ?: item.assignedSongCode
        val cleanedMessages = item.messages.filterNot {
            it.startsWith(MSG_PREFIX_DUP_WARN) ||
                it.startsWith(MSG_PREFIX_DUP_REPLACE) ||
                it.startsWith(MSG_PREFIX_DUP_SKIP) ||
                it.startsWith(MSG_PREFIX_PATH_CONFLICT) ||
                it.startsWith(MSG_PREFIX_DB_PATH_DUP)
        }.toMutableList()
        cleanedMessages.add("${MSG_PREFIX_DUP_REPLACE}手動確認取代：${item.duplicateSummary.orEmpty()}（${oldFileAction.displayLabel}）")
        val nextStatus = when (item.status) {
            ImportItemStatus.SOURCE_MISSING, ImportItemStatus.UNSUPPORTED_EXTENSION -> item.status
            else -> if (isItemMissingReviewFields(item)) ImportItemStatus.NEEDS_REVIEW else ImportItemStatus.READY
        }
        val updated = item.copy(
            assignedSongCode = reusedCode,
            status = nextStatus,
            messages = cleanedMessages.distinct(),
            duplicateSongId = match.existingSongId,
            replaceExistingSongId = match.existingSongId,
            replaceExistingFilePath = match.filePath,
            replacedFileAction = oldFileAction
        )
        resolveTargetAndStatus(
            item = updated,
            settings = cleanSettings,
            conflictResolution = conflictResolution,
            plannedTargetKeys = reservedTargetPaths.mapTo(HashSet()) { it.replace('\\', '/').lowercase(Locale.ROOT) }
        )
    }

    /** 依據預覽清單執行實際檔案搬移／複製／原地入庫與資料庫寫入，全程紀錄 Log。 */
    suspend fun executeImport(
        plan: DryRunImportPlan,
        conflictResolution: ConflictResolution = ConflictResolution.SKIP,
        allowNeedsReview: Boolean = true
    ): ImportExecutionReport = withContext(Dispatchers.IO) {
        val logs = ArrayList<ImportLogEntry>(plan.items.size)
        val importedSongs = ArrayList<ManagedSong>()
        var succeeded = 0
        var skipped = 0
        var failed = 0

        for (item in plan.items) {
            val shouldRun = when (item.status) {
                ImportItemStatus.READY -> true
                ImportItemStatus.NEEDS_REVIEW -> allowNeedsReview
                else -> false
            }

            if (!shouldRun) {
                skipped++
                logs.add(
                    ImportLogEntry(
                        timestamp = System.currentTimeMillis(),
                        sourcePath = item.sourceFile.absolutePath,
                        targetPath = item.targetFile?.absolutePath,
                        songCode = item.assignedSongCode,
                        status = ImportItemStatus.SKIPPED,
                        message = item.messages.firstOrNull() ?: "狀態為「${item.status.displayLabel}」，略過執行"
                    )
                )
                continue
            }

            val outcome = executeSingleItem(item, conflictResolution)
            logs.add(outcome.log)
            when (outcome.log.status) {
                ImportItemStatus.SUCCEEDED -> {
                    succeeded++
                    outcome.savedSong?.let { importedSongs.add(it) }
                }
                ImportItemStatus.SKIPPED, ImportItemStatus.TARGET_CONFLICT, ImportItemStatus.DUPLICATE_IN_DB -> skipped++
                else -> failed++
            }
        }

        ImportExecutionReport(
            mode = plan.mode,
            succeededCount = succeeded,
            skippedCount = skipped,
            failedCount = failed,
            importedSongs = importedSongs,
            logs = logs
        )
    }

    private suspend fun executeSingleItem(
        item: DryRunImportItem,
        conflictResolution: ConflictResolution
    ): SingleExecutionOutcome {
        val source = item.sourceFile
        if (!source.isFile || !source.canRead()) {
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = item.targetFile?.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.SOURCE_MISSING,
                    message = "執行前檢查失敗：來源檔案遺失或無法讀取"
                )
            )
        }

        val target = item.targetFile ?: return SingleExecutionOutcome(
            log = ImportLogEntry(
                timestamp = System.currentTimeMillis(),
                sourcePath = source.absolutePath,
                targetPath = null,
                songCode = item.assignedSongCode,
                status = ImportItemStatus.FAILED,
                message = item.messages.firstOrNull() ?: "缺少目標檔案路徑，無法執行入庫"
            )
        )

        val assignedCode = item.assignedSongCode?.takeIf { it.isNotBlank() }
        if (assignedCode != null && item.replaceExistingSongId == null && persistence.existsBySongCode(assignedCode)) {
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = target.absolutePath,
                    songCode = assignedCode,
                    status = ImportItemStatus.FAILED,
                    message = "歌曲編號衝突：編號「$assignedCode」已被其他入庫歌曲使用，請重新產生 Dry Run 預覽後再試"
                )
            )
        }

        return when (item.mode) {
            AddSongMode.IN_PLACE, AddSongMode.WATCH_FOLDER -> executeInPlace(item, source, target)
            AddSongMode.AUTO_COPY -> executeCopy(item, source, target, conflictResolution)
            AddSongMode.AUTO_MOVE -> executeMove(item, source, target, conflictResolution)
        }
    }

    private suspend fun executeInPlace(
        item: DryRunImportItem,
        source: File,
        target: File
    ): SingleExecutionOutcome {
        val canonicalTarget = canonicalFile(target)
        if (persistence.existsByPath(canonicalTarget.absolutePath)) {
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = canonicalTarget.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.DUPLICATE_IN_DB,
                    message = "資料庫已存在相同路徑紀錄，已略過"
                )
            )
        }

        val accompaniment = item.sidecars.firstOrNull { it.kind == SidecarKind.ACCOMPANIMENT }?.sourceFile?.let {
            canonicalFile(it).absolutePath
        }
        val lyrics = item.sidecars.firstOrNull { it.kind == SidecarKind.LYRICS }?.sourceFile?.let {
            canonicalFile(it).absolutePath
        }

        return try {
            val saved = persistence.saveSong(buildManagedSong(item, canonicalTarget, accompaniment, lyrics))
            val upgradeNote = handleReplacedOldFile(item, canonicalTarget)
            SingleExecutionOutcome(
                savedSong = saved,
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = canonicalTarget.absolutePath,
                    songCode = saved.songCode,
                    status = ImportItemStatus.SUCCEEDED,
                    message = "原地入庫成功（未搬移檔案）$upgradeNote"
                )
            )
        } catch (ex: Exception) {
            SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = canonicalTarget.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.FAILED,
                    message = "寫入資料庫失敗",
                    errorDetail = ex.message
                )
            )
        }
    }

    private suspend fun executeCopy(
        item: DryRunImportItem,
        source: File,
        plannedTarget: File,
        conflictResolution: ConflictResolution
    ): SingleExecutionOutcome {
        val resolvedTargets = ensureNonOverwritingTargets(plannedTarget, item.sidecars, conflictResolution)
            ?: return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = plannedTarget.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.TARGET_CONFLICT,
                    message = "執行時偵測到目標檔案已存在，已略過以避免覆蓋"
                )
            )

        val (targetMain, targetSidecars) = resolvedTargets
        if (persistence.existsByPath(targetMain.absolutePath)) {
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = targetMain.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.DUPLICATE_IN_DB,
                    message = "目標路徑已存在於資料庫，略過入庫"
                )
            )
        }

        val createdFiles = ArrayList<File>()
        try {
            targetMain.parentFile?.mkdirs()
            copyAtomicallyNoOverwrite(source, targetMain)
            createdFiles.add(targetMain)

            var accPath: String? = null
            var lrcPath: String? = null
            for (sc in targetSidecars) {
                if (sc.sourceFile.isFile) {
                    copyAtomicallyNoOverwrite(sc.sourceFile, sc.targetFile)
                    createdFiles.add(sc.targetFile)
                    when (sc.kind) {
                        SidecarKind.ACCOMPANIMENT -> if (accPath == null) accPath = sc.targetFile.absolutePath
                        SidecarKind.LYRICS -> if (lrcPath == null) lrcPath = sc.targetFile.absolutePath
                    }
                }
            }

            val saved = persistence.saveSong(buildManagedSong(item, targetMain, accPath, lrcPath))
            val upgradeNote = handleReplacedOldFile(item, targetMain)
            return SingleExecutionOutcome(
                savedSong = saved,
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = targetMain.absolutePath,
                    songCode = saved.songCode,
                    status = ImportItemStatus.SUCCEEDED,
                    message = "自動複製並入庫成功$upgradeNote"
                )
            )
        } catch (ex: Exception) {
            createdFiles.forEach { runCatching { it.delete() } }
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = targetMain.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.FAILED,
                    message = "自動複製或寫入資料庫失敗，已清除未完成目標檔",
                    errorDetail = ex.message
                )
            )
        }
    }

    private suspend fun executeMove(
        item: DryRunImportItem,
        source: File,
        plannedTarget: File,
        conflictResolution: ConflictResolution
    ): SingleExecutionOutcome {
        val samePhysicalFile = isSamePath(source, plannedTarget)
        if (samePhysicalFile) {
            return executeInPlace(item, source, plannedTarget)
        }

        val resolvedTargets = ensureNonOverwritingTargets(plannedTarget, item.sidecars, conflictResolution)
            ?: return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = plannedTarget.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.TARGET_CONFLICT,
                    message = "執行時偵測到目標檔案已存在，已略過以避免覆蓋"
                )
            )

        val (targetMain, targetSidecars) = resolvedTargets
        if (persistence.existsByPath(targetMain.absolutePath)) {
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = targetMain.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.DUPLICATE_IN_DB,
                    message = "目標路徑已存在於資料庫，略過搬移"
                )
            )
        }

        val movedPairs = ArrayList<Pair<File, File>>()
        try {
            targetMain.parentFile?.mkdirs()
            moveSafelyNoOverwrite(source, targetMain)
            movedPairs.add(source to targetMain)

            var accPath: String? = null
            var lrcPath: String? = null
            for (sc in targetSidecars) {
                if (sc.sourceFile.isFile) {
                    moveSafelyNoOverwrite(sc.sourceFile, sc.targetFile)
                    movedPairs.add(sc.sourceFile to sc.targetFile)
                    when (sc.kind) {
                        SidecarKind.ACCOMPANIMENT -> if (accPath == null) accPath = sc.targetFile.absolutePath
                        SidecarKind.LYRICS -> if (lrcPath == null) lrcPath = sc.targetFile.absolutePath
                    }
                }
            }

            val saved = persistence.saveSong(buildManagedSong(item, targetMain, accPath, lrcPath))
            val upgradeNote = handleReplacedOldFile(item, targetMain)
            return SingleExecutionOutcome(
                savedSong = saved,
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = targetMain.absolutePath,
                    songCode = saved.songCode,
                    status = ImportItemStatus.SUCCEEDED,
                    message = "自動搬移並入庫成功$upgradeNote"
                )
            )
        } catch (ex: Exception) {
            // 盡力回滾已搬移的檔案回原位置
            val rollbackErrors = ArrayList<String>()
            for ((origSrc, movedDst) in movedPairs.asReversed()) {
                runCatching {
                    if (movedDst.exists() && !origSrc.exists()) {
                        moveSafelyNoOverwrite(movedDst, origSrc)
                    }
                }.onFailure { rbEx ->
                    rollbackErrors.add("回滾失敗 (${movedDst.name}): ${rbEx.message}")
                }
            }
            val combinedError = buildString {
                if (!ex.message.isNullOrBlank()) append(ex.message)
                if (rollbackErrors.isNotEmpty()) {
                    if (isNotEmpty()) append(" | ")
                    append(rollbackErrors.joinToString("; "))
                }
            }.ifEmpty { null }
            return SingleExecutionOutcome(
                log = ImportLogEntry(
                    timestamp = System.currentTimeMillis(),
                    sourcePath = source.absolutePath,
                    targetPath = targetMain.absolutePath,
                    songCode = item.assignedSongCode,
                    status = ImportItemStatus.FAILED,
                    message = if (rollbackErrors.isEmpty()) "自動搬移或寫入資料庫失敗，已嘗試還原檔案位置" else "自動搬移失敗且部分回滾未完成",
                    errorDetail = combinedError
                )
            )
        }
    }

    private suspend fun resolveTargetAndStatus(
        item: DryRunImportItem,
        settings: SongMgrSettings,
        conflictResolution: ConflictResolution,
        plannedTargetKeys: Set<String>
    ): DryRunImportItem {
        val messages = item.messages.toMutableList()
        val source = item.sourceFile
        val sourceSidecars = findSourceSidecars(source)

        if (item.mode == AddSongMode.IN_PLACE || item.mode == AddSongMode.WATCH_FOLDER) {
            val canonicalSource = canonicalFile(source)
            val sidecarPlans = sourceSidecars.map { sc ->
                SidecarPlan(sc.file, canonicalFile(sc.file), sc.kind, sc.suffixWithExt)
            }
            val existsInDb = persistence.existsByPath(canonicalSource.absolutePath)
            val status = when {
                existsInDb -> {
                    messages.add("${MSG_PREFIX_DB_PATH_DUP}資料庫中已存在此路徑歌曲")
                    ImportItemStatus.DUPLICATE_IN_DB
                }
                item.status == ImportItemStatus.DUPLICATE_LOGICAL -> ImportItemStatus.DUPLICATE_LOGICAL
                item.status == ImportItemStatus.NEEDS_REVIEW || isItemMissingReviewFields(item) -> ImportItemStatus.NEEDS_REVIEW
                else -> ImportItemStatus.READY
            }
            return item.copy(
                targetFile = canonicalSource,
                sidecars = sidecarPlans,
                status = status,
                messages = messages.distinct()
            )
        }

        if (settings.libraryRootPath.isBlank()) {
            messages.add("未設定歌庫根目錄路徑，無法規劃搬移或複製目標")
            return item.copy(
                targetFile = null,
                sidecars = emptyList(),
                status = ImportItemStatus.FAILED,
                messages = messages.distinct()
            )
        }

        val rootDir = canonicalFile(File(settings.libraryRootPath))
        val targetFolder = buildTargetFolder(rootDir, item, settings.targetFolderTemplate)
        val ext = TagNormalizer.splitFileExtension(source.name).second
        val baseStem = buildTargetFileStem(item, settings.targetFileNameTemplate)
            .ifBlank { sanitizePathSegment(source.nameWithoutExtension).ifBlank { "song" } }

        val candidateMainName = if (ext.isNotEmpty()) "$baseStem.$ext" else baseStem
        var candidateMain = canonicalFile(File(targetFolder, candidateMainName))
        var candidateSidecars = sourceSidecars.map { sc ->
            SidecarPlan(
                sc.file,
                canonicalFile(File(targetFolder, "$baseStem${sc.suffixWithExt}")),
                sc.kind,
                sc.suffixWithExt
            )
        }

        val isSameAsSource = item.mode == AddSongMode.AUTO_MOVE && isSamePath(source, candidateMain)
        val hasConflict = !isSameAsSource && (
            candidateMain.exists() ||
                normalizePathKey(candidateMain) in plannedTargetKeys ||
                candidateSidecars.any { it.targetFile.exists() || normalizePathKey(it.targetFile) in plannedTargetKeys }
            )

        if (hasConflict) {
            if (conflictResolution == ConflictResolution.SKIP) {
                messages.add("${MSG_PREFIX_PATH_CONFLICT}目標路徑已存在同名檔案：${candidateMain.absolutePath}")
                return item.copy(
                    targetFile = candidateMain,
                    sidecars = candidateSidecars,
                    status = ImportItemStatus.TARGET_CONFLICT,
                    messages = messages.distinct()
                )
            } else {
                val allocated = allocateUniqueTargetWithSidecars(
                    targetFolder = targetFolder,
                    baseStem = baseStem,
                    ext = ext,
                    sourceSidecars = sourceSidecars,
                    plannedTargetKeys = plannedTargetKeys
                )
                candidateMain = allocated.first
                candidateSidecars = allocated.second
                messages.add("目標檔名衝突，已自動重新命名為：${candidateMain.name}")
            }
        }

        val existsInDb = persistence.existsByPath(candidateMain.absolutePath)
        val status = when {
            existsInDb -> {
                messages.add("${MSG_PREFIX_DB_PATH_DUP}資料庫中已存在相同目標路徑紀錄")
                ImportItemStatus.DUPLICATE_IN_DB
            }
            item.status == ImportItemStatus.DUPLICATE_LOGICAL -> ImportItemStatus.DUPLICATE_LOGICAL
            item.status == ImportItemStatus.NEEDS_REVIEW || isItemMissingReviewFields(item) -> ImportItemStatus.NEEDS_REVIEW
            else -> ImportItemStatus.READY
        }

        return item.copy(
            targetFile = candidateMain,
            sidecars = candidateSidecars,
            status = status,
            messages = messages.distinct()
        )
    }

    private suspend fun allocateSongCode(
        parsedCode: String?,
        language: String?,
        idGen: SongIdGenerator,
        usedCodes: Set<String>,
        messages: MutableList<String>
    ): String? {
        if (!parsedCode.isNullOrBlank() && idGen.isValidCode(parsedCode)) {
            if (parsedCode !in usedCodes && !persistence.existsBySongCode(parsedCode)) {
                return parsedCode
            }
            messages.add("檔名編號「$parsedCode」已被佔用，已自動重新配號")
        }
        return try {
            val allocated = idGen.nextCode(language, usedCodes)
            if (allocated.filledGap) {
                messages.add("已自動填補空號並分配編號：${allocated.code}")
            }
            allocated.code
        } catch (ex: Exception) {
            messages.add(ex.message ?: "編號分配失敗")
            null
        }
    }

    private fun buildManagedSong(
        item: DryRunImportItem,
        targetMain: File,
        accompanimentPath: String?,
        lyricsPath: String?
    ): ManagedSong {
        val cleanTitle = item.title.trim().ifBlank { targetMain.nameWithoutExtension }
        val cleanSingers = item.singers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return ManagedSong(
            id = item.replaceExistingSongId.orEmpty(),
            songCode = item.assignedSongCode,
            title = cleanTitle,
            singers = cleanSingers,
            language = item.language?.trim()?.ifEmpty { null },
            singerType = item.singerType?.trim()?.ifEmpty { null },
            versionCategory = item.versionCategory?.trim()?.ifEmpty { null },
            vocalTrack = item.vocalTrack,
            channelMapSource = if (item.vocalTrack != VocalTrackSetting.UNSPECIFIED) {
                ChannelMapSource.FILENAME
            } else {
                item.parseResult.vocalTrackSource
            },
            filePath = targetMain.absolutePath,
            fileName = targetMain.name,
            fileFormat = TagNormalizer.splitFileExtension(targetMain.name).second,
            sizeBytes = targetMain.length(),
            modifiedAt = targetMain.lastModified(),
            wordCount = FileNameParser.countWords(cleanTitle),
            pinyinInitial = initials.pinyin(cleanTitle),
            bopomofoInitial = initials.bopomofo(cleanTitle),
            parseSucceeded = item.parseResult.parseSucceeded,
            accompanimentPath = accompanimentPath,
            lyricsPath = lyricsPath
        )
    }

    private fun ensureNonOverwritingTargets(
        plannedMain: File,
        plannedSidecars: List<SidecarPlan>,
        resolution: ConflictResolution
    ): Pair<File, List<SidecarPlan>>? {
        val anyExists = plannedMain.exists() || plannedSidecars.any { it.targetFile.exists() }
        if (!anyExists) return plannedMain to plannedSidecars
        if (resolution == ConflictResolution.SKIP) return null

        val parentDir = plannedMain.parentFile ?: return null
        val ext = TagNormalizer.splitFileExtension(plannedMain.name).second
        val stem = if (ext.isNotEmpty()) plannedMain.name.dropLast(ext.length + 1) else plannedMain.name
        val sourceSidecars = plannedSidecars.map { sc ->
            val suffix = if (sc.suffixWithExt.isNotBlank()) {
                sc.suffixWithExt
            } else {
                val origStem = sc.sourceFile.nameWithoutExtension
                if (sc.sourceFile.name.startsWith(origStem, ignoreCase = true)) {
                    sc.sourceFile.name.substring(origStem.length)
                } else {
                    ".${sc.sourceFile.extension}"
                }
            }
            SourceSidecar(sc.sourceFile, suffix, sc.kind)
        }
        return allocateUniqueTargetWithSidecars(parentDir, stem, ext, sourceSidecars, emptySet())
    }

    private fun allocateUniqueTargetWithSidecars(
        targetFolder: File,
        baseStem: String,
        ext: String,
        sourceSidecars: List<SourceSidecar>,
        plannedTargetKeys: Set<String>
    ): Pair<File, List<SidecarPlan>> {
        var idx = 2
        while (true) {
            val candidateStem = "$baseStem ($idx)"
            val candidateName = if (ext.isNotEmpty()) "$candidateStem.$ext" else candidateStem
            val candidateMain = canonicalFile(File(targetFolder, candidateName))
            val candidateSidecars = sourceSidecars.map { sc ->
                SidecarPlan(
                    sc.file,
                    canonicalFile(File(targetFolder, "$candidateStem${sc.suffixWithExt}")),
                    sc.kind,
                    sc.suffixWithExt
                )
            }
            val collision = candidateMain.exists() ||
                partFileFor(candidateMain).exists() ||
                normalizePathKey(candidateMain) in plannedTargetKeys ||
                candidateSidecars.any { sc ->
                    sc.targetFile.exists() ||
                        partFileFor(sc.targetFile).exists() ||
                        normalizePathKey(sc.targetFile) in plannedTargetKeys
                }
            if (!collision) {
                return candidateMain to candidateSidecars
            }
            idx++
        }
    }

    private fun buildTargetFolder(rootDir: File, item: DryRunImportItem, template: String): File {
        val rawSegments = template.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
        var current = rootDir
        for (rawSeg in rawSegments) {
            val expanded = expandTemplateTokens(rawSeg, item, forFolder = true)
            val sanitized = sanitizePathSegment(expanded)
            if (sanitized.isNotEmpty()) {
                current = File(current, sanitized)
            }
        }
        val canonicalRoot = canonicalFile(rootDir)
        val canonicalCurrent = canonicalFile(current)
        val rootNio = canonicalRoot.toPath().toAbsolutePath().normalize()
        val curNio = canonicalCurrent.toPath().toAbsolutePath().normalize()
        if (!curNio.startsWith(rootNio)) {
            return canonicalRoot
        }
        return canonicalCurrent
    }

    private fun buildTargetFileStem(item: DryRunImportItem, template: String): String {
        val expanded = expandTemplateTokens(template, item, forFolder = false)
        return sanitizePathSegment(expanded)
    }

    private fun expandTemplateTokens(template: String, item: DryRunImportItem, forFolder: Boolean): String {
        val codeVal = item.assignedSongCode ?: "00000"
        val langVal = item.language?.takeIf { it.isNotBlank() } ?: "未分類語系"
        val typeVal = item.singerType?.takeIf { it.isNotBlank() } ?: "未分類"
        val singerVal = item.singers.joinToString(" & ").ifBlank { "未知" }
        val titleVal = item.title.ifBlank { item.sourceFile.nameWithoutExtension }
        val versionVal = item.versionCategory.orEmpty()
        val vocalVal = if (item.vocalTrack == VocalTrackSetting.UNSPECIFIED) "" else item.vocalTrack.displayLabel

        var out = template
            .replace("{code}", codeVal)
            .replace("{language}", langVal)
            .replace("{singer_type}", typeVal)
            .replace("{singer}", singerVal)
            .replace("{title}", titleVal)
            .replace("{version}", versionVal)
            .replace("{vocal}", vocalVal)

        if (!forFolder) {
            out = out.replace(Regex("[_\\-]+$"), "").replace(Regex("[_]{2,}"), "_")
        }
        return out.trim()
    }

    private fun sanitizePathSegment(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.code < 0x20 || ch in INVALID_WINDOWS_CHARS) {
                sb.append('_')
            } else {
                sb.append(ch)
            }
        }
        val cleaned = sb.toString()
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', ' ')
        return if (cleaned == "." || cleaned == "..") "_" else cleaned
    }

    private fun expandMediaFiles(sources: List<File>): List<File> {
        val collected = ArrayList<File>()
        val seenKeys = HashSet<String>()
        val visitedDirs = HashSet<String>()
        val dirStack = java.util.ArrayDeque<File>()
        val directFiles = ArrayList<File>()

        for (src in sources) {
            if (src.isDirectory) {
                val canonicalDir = canonicalFile(src)
                if (visitedDirs.add(normalizePathKey(canonicalDir))) {
                    dirStack.add(canonicalDir)
                }
            } else {
                directFiles.add(src)
            }
        }

        while (!dirStack.isEmpty()) {
            val dir = dirStack.removeLast()
            val children = dir.listFiles() ?: continue
            val videoStems = HashSet<String>()
            for (child in children) {
                if (child.isFile) {
                    val (_, ext) = TagNormalizer.splitFileExtension(child.name)
                    if (ext in TagNormalizer.VIDEO_EXTENSIONS) {
                        videoStems.add(child.nameWithoutExtension.lowercase(Locale.ROOT))
                    }
                }
            }
            for (child in children.sortedBy { it.name.lowercase(Locale.ROOT) }) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    if (child.name.lowercase(Locale.ROOT) in IGNORED_SCAN_DIRS) continue
                    val isSymlink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                    if (isSymlink) continue
                    val canonicalChild = canonicalFile(child)
                    if (visitedDirs.add(normalizePathKey(canonicalChild))) {
                        dirStack.add(canonicalChild)
                    }
                } else if (child.isFile && isCandidateSongFile(child, videoStems)) {
                    val key = normalizePathKey(child)
                    if (seenKeys.add(key)) {
                        collected.add(canonicalFile(child))
                    }
                }
            }
        }

        for (file in directFiles) {
            if (file.name.startsWith(".")) continue
            val key = normalizePathKey(file)
            if (seenKeys.add(key)) {
                collected.add(if (file.exists()) canonicalFile(file) else file.absoluteFile)
            }
        }

        return collected
    }

    private fun isCandidateSongFile(file: File, siblingVideoStems: Set<String>): Boolean {
        val lowerName = file.name.lowercase(Locale.ROOT)
        if (lowerName in IGNORED_SYSTEM_FILES) return false
        if (lowerName.endsWith(PART_SUFFIX) || lowerName.endsWith(".tmp")) return false
        val (_, ext) = TagNormalizer.splitFileExtension(file.name)
        if (ext in LYRICS_EXTENSIONS) return false
        if (ext in TagNormalizer.STANDALONE_AUDIO_EXTENSIONS) {
            val lowerStem = file.nameWithoutExtension.lowercase(Locale.ROOT)
            if (lowerStem in siblingVideoStems) return false
            if (ACCOMPANIMENT_SUFFIXES.any { lowerStem.endsWith(it) }) return false
        }
        return true
    }

    private fun findSourceSidecars(mainFile: File): List<SourceSidecar> {
        val parent = mainFile.parentFile ?: return emptyList()
        val siblings = parent.listFiles() ?: return emptyList()
        val stem = mainFile.nameWithoutExtension
        val lowerStem = stem.lowercase(Locale.ROOT)
        if (lowerStem.isBlank()) return emptyList()

        val byLowerName = siblings.filter { it.isFile }.associateBy { it.name.lowercase(Locale.ROOT) }
        val result = ArrayList<SourceSidecar>()

        for (ext in LYRICS_EXTENSIONS) {
            val hit = byLowerName["$lowerStem.$ext"]
            if (hit != null && hit.canRead()) {
                result.add(SourceSidecar(hit, ".$ext", SidecarKind.LYRICS))
                break
            }
        }

        for (suffix in ACCOMPANIMENT_SUFFIXES) {
            for (ext in TagNormalizer.STANDALONE_AUDIO_EXTENSIONS) {
                val hit = byLowerName["$lowerStem$suffix.$ext"]
                if (hit != null && hit.canRead()) {
                    result.add(SourceSidecar(hit, "$suffix.$ext", SidecarKind.ACCOMPANIMENT))
                    return result
                }
            }
        }
        return result
    }

    private fun copyAtomicallyNoOverwrite(source: File, dest: File) {
        if (dest.exists()) {
            throw IllegalStateException("目標檔案已存在，禁止覆蓋：${dest.absolutePath}")
        }
        val temp = partFileFor(dest)
        var moved = false
        try {
            if (temp.exists()) temp.delete()
            FileInputStream(source).use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            if (temp.length() != source.length()) {
                throw IllegalStateException("複製後檔案大小不一致（來源 ${source.length()}、暫存 ${temp.length()}）")
            }
            if (dest.exists()) {
                throw IllegalStateException("目標檔案已存在，禁止覆蓋：${dest.absolutePath}")
            }
            Files.move(temp.toPath(), dest.toPath())
            moved = true
        } finally {
            if (!moved && temp.exists()) {
                runCatching { temp.delete() }
            }
        }
    }

    private fun moveSafelyNoOverwrite(source: File, dest: File) {
        if (dest.exists()) {
            throw IllegalStateException("目標檔案已存在，禁止覆蓋：${dest.absolutePath}")
        }
        val sameStore = runCatching {
            val destDir = dest.parentFile?.toPath() ?: dest.toPath()
            Files.getFileStore(source.toPath()) == Files.getFileStore(destDir)
        }.getOrDefault(false)

        try {
            Files.move(source.toPath(), dest.toPath())
            return
        } catch (moveEx: Exception) {
            if (sameStore) {
                throw IllegalStateException(
                    "無法搬移檔案（可能正被播放程式或其他程式鎖定）：${source.absolutePath}",
                    moveEx
                )
            }
        }

        copyAtomicallyNoOverwrite(source, dest)
        if (!dest.isFile || dest.length() != source.length()) {
            runCatching { dest.delete() }
            throw IllegalStateException("跨磁碟搬移驗證失敗，已保留來源檔案")
        }
        if (!source.delete()) {
            runCatching { dest.delete() }
            throw IllegalStateException("跨磁碟搬移時無法刪除來源檔案，已清除暫存目的檔並保留來源：${source.absolutePath}")
        }
    }

    private fun partFileFor(dest: File): File = File(dest.parentFile, "${dest.name}$PART_SUFFIX")

    private fun canonicalFile(file: File): File =
        try { file.canonicalFile } catch (_: Exception) { file.absoluteFile }

    private fun normalizePathKey(file: File): String =
        canonicalFile(file).absolutePath.replace('\\', '/').lowercase(Locale.ROOT)

    private fun isSamePath(a: File, b: File): Boolean =
        normalizePathKey(a) == normalizePathKey(b)

    private fun isItemMissingReviewFields(item: DryRunImportItem): Boolean {
        val missingTitle = item.title.isBlank()
        val missingSinger = item.singers.isEmpty() ||
            (item.singers.size == 1 && item.singers[0] == SongFileNameEngine.UNKNOWN_SINGER)
        val missingLang = item.language.isNullOrBlank()
        return missingTitle || missingSinger || missingLang
    }

    private fun buildLogicalDuplicateIndex(songs: List<ManagedSong>): LogicalDuplicateIndex {
        val idx = LogicalDuplicateIndex()
        for (song in songs) {
            if (!hasIdentifiableMetadata(song.title, song.singers)) continue
            val exactKey = SongDuplicateMatcher.exactLogicalKey(
                song.language, song.singers, song.title, song.versionCategory
            )
            val looseKey = SongDuplicateMatcher.looseLogicalKey(
                song.language, song.singers, song.title
            )
            idx.put(exactKey, looseKey, song)
        }
        return idx
    }

    private fun registerInLogicalIndex(idx: LogicalDuplicateIndex, item: DryRunImportItem) {
        if (!hasIdentifiableMetadata(item.title, item.singers)) return
        val pseudo = ManagedSong(
            id = item.replaceExistingSongId ?: "batch:${normalizePathKey(item.sourceFile)}",
            songCode = item.assignedSongCode,
            title = item.title,
            singers = item.singers,
            language = item.language,
            versionCategory = item.versionCategory,
            filePath = item.sourceFile.absolutePath,
            sizeBytes = item.sourceFile.length()
        )
        val exactKey = SongDuplicateMatcher.exactLogicalKey(item.language, item.singers, item.title, item.versionCategory)
        val looseKey = SongDuplicateMatcher.looseLogicalKey(item.language, item.singers, item.title)
        idx.put(exactKey, looseKey, pseudo)
    }

    private fun hasIdentifiableMetadata(title: String, singers: List<String>): Boolean =
        title.isNotBlank() && singers.any { it.isNotBlank() && it != SongFileNameEngine.UNKNOWN_SINGER }

    private fun applyLogicalDuplicatePolicy(
        item: DryRunImportItem,
        duplicatePolicy: DuplicateSongPolicy,
        existingIndex: LogicalDuplicateIndex,
        batchIndex: LogicalDuplicateIndex?
    ): DryRunImportItem {
        if (!hasIdentifiableMetadata(item.title, item.singers)) return item
        val srcKey = normalizePathKey(item.sourceFile)
        val exactKey = SongDuplicateMatcher.exactLogicalKey(item.language, item.singers, item.title, item.versionCategory)
        val looseKey = SongDuplicateMatcher.looseLogicalKey(item.language, item.singers, item.title)

        val dbMatch = existingIndex.find(exactKey, looseKey, srcKey)
        val batchMatch = if (dbMatch == null) batchIndex?.find(exactKey, looseKey, srcKey) else null
        val match = dbMatch ?: batchMatch ?: return item
        val isFromDb = dbMatch != null

        val newSize = item.sourceFile.length()
        val oldSize = match.sizeBytes
        val codeHint = match.songCode?.takeIf { it.isNotBlank() }?.let { "編號 $it / " }.orEmpty()
        val summary = "${match.singerDisplay} - ${match.title}（${codeHint}舊檔 ${SongDuplicateMatcher.formatFileSize(oldSize)} vs 新檔 ${SongDuplicateMatcher.formatFileSize(newSize)}）"
        val matchInfo = DuplicateMatchInfo(
            isFromDatabase = isFromDb,
            existingSongId = if (isFromDb) match.id else null,
            songCode = match.songCode,
            title = match.title,
            singers = match.singers,
            language = match.language,
            versionCategory = match.versionCategory,
            vocalTrack = match.vocalTrack,
            filePath = match.filePath,
            sizeBytes = match.sizeBytes
        )
        val messages = item.messages.toMutableList()

        return when (duplicatePolicy) {
            DuplicateSongPolicy.WARN_ONLY -> {
                messages.add("${MSG_PREFIX_DUP_WARN}$summary")
                val nextStatus = if (item.status == ImportItemStatus.READY) ImportItemStatus.NEEDS_REVIEW else item.status
                item.copy(
                    status = nextStatus,
                    messages = messages.distinct(),
                    duplicateSongId = if (isFromDb) match.id else null,
                    duplicateSummary = summary,
                    duplicateMatch = matchInfo
                )
            }
            DuplicateSongPolicy.SKIP_DUPLICATE -> {
                messages.add("${MSG_PREFIX_DUP_SKIP}$summary")
                item.copy(
                    status = ImportItemStatus.DUPLICATE_LOGICAL,
                    messages = messages.distinct(),
                    duplicateSongId = if (isFromDb) match.id else null,
                    duplicateSummary = summary,
                    duplicateMatch = matchInfo
                )
            }
            DuplicateSongPolicy.REPLACE_IF_LARGER -> {
                if (isFromDb && newSize > oldSize) {
                    val reusedCode = match.songCode?.takeIf { it.isNotBlank() } ?: item.assignedSongCode
                    messages.add("${MSG_PREFIX_DUP_REPLACE}$summary（保留舊檔不刪除）")
                    item.copy(
                        assignedSongCode = reusedCode,
                        messages = messages.distinct(),
                        duplicateSongId = match.id,
                        replaceExistingSongId = match.id,
                        replaceExistingFilePath = match.filePath,
                        duplicateSummary = "升級取代：$summary",
                        duplicateMatch = matchInfo
                    )
                } else {
                    messages.add("${MSG_PREFIX_DUP_SKIP}資料庫已有較大或同容量版本：$summary")
                    item.copy(
                        status = ImportItemStatus.DUPLICATE_LOGICAL,
                        messages = messages.distinct(),
                        duplicateSongId = if (isFromDb) match.id else null,
                        duplicateSummary = summary,
                        duplicateMatch = matchInfo
                    )
                }
            }
        }
    }

    private fun handleReplacedOldFile(item: DryRunImportItem, newTargetFile: File): String {
        val oldPath = item.replaceExistingFilePath?.takeIf { it.isNotBlank() } ?: return ""
        if (item.replaceExistingSongId.isNullOrBlank()) return ""
        val oldFile = File(oldPath)
        if (isSamePath(oldFile, newTargetFile)) {
            return "；已升級取代舊紀錄（新舊檔案路徑相同，未異動實體檔）"
        }
        return when (item.replacedFileAction) {
            ReplacedFileAction.KEEP ->
                "；已升級取代舊紀錄（舊檔保留：${oldFile.absolutePath}）"
            ReplacedFileAction.MOVE_TO_TRASH -> {
                if (!oldFile.exists()) {
                    "；已升級取代舊紀錄（舊檔已不存在，無需移至資源回收筒：${oldFile.absolutePath}）"
                } else if (runCatching { moveToTrashAction(oldFile) }.getOrDefault(false)) {
                    "；已升級取代舊紀錄（舊檔已移至資源回收筒：${oldFile.absolutePath}）"
                } else {
                    "；已升級取代舊紀錄（移至資源回收筒失敗，舊檔已保留：${oldFile.absolutePath}）"
                }
            }
            ReplacedFileAction.DELETE_PERMANENTLY -> {
                if (!oldFile.exists()) {
                    "；已升級取代舊紀錄（舊檔已不存在，無需刪除：${oldFile.absolutePath}）"
                } else {
                    runCatching { Files.deleteIfExists(oldFile.toPath()) }
                        .fold(
                            onSuccess = { "；已升級取代舊紀錄（已永久刪除舊檔：${oldFile.absolutePath}）" },
                            onFailure = { ex -> "；已升級取代舊紀錄（刪除舊檔失敗，請手動處理：${oldFile.absolutePath}，原因：${ex.message}）" }
                        )
                }
            }
        }
    }

    private class LogicalDuplicateIndex {
        private val byExact = HashMap<String, ManagedSong>()
        private val byLoose = HashMap<String, ManagedSong>()

        fun put(exactKey: String, looseKey: String, song: ManagedSong) {
            val prevExact = byExact[exactKey]
            if (prevExact == null || song.sizeBytes > prevExact.sizeBytes) {
                byExact[exactKey] = song
            }
            val prevLoose = byLoose[looseKey]
            if (prevLoose == null || song.sizeBytes > prevLoose.sizeBytes) {
                byLoose[looseKey] = song
            }
        }

        fun find(exactKey: String, looseKey: String, excludePathKey: String): ManagedSong? {
            val hitExact = byExact[exactKey]
            if (hitExact != null && SongDuplicateMatcher.normalizePathKey(hitExact.filePath) != excludePathKey) {
                return hitExact
            }
            val hitLoose = byLoose[looseKey]
            if (hitLoose != null && SongDuplicateMatcher.normalizePathKey(hitLoose.filePath) != excludePathKey) {
                return hitLoose
            }
            return null
        }
    }

    private data class SourceSidecar(val file: File, val suffixWithExt: String, val kind: SidecarKind)
    private data class SingleExecutionOutcome(val log: ImportLogEntry, val savedSong: ManagedSong? = null)

    companion object {
        private const val PART_SUFFIX = ".part"
        private const val MSG_PREFIX_DUP_WARN = "偵測到邏輯重複："
        private const val MSG_PREFIX_DUP_SKIP = "偵測到邏輯重複已略過："
        private const val MSG_PREFIX_DUP_REPLACE = "將以較大新檔升級取代："
        private const val MSG_PREFIX_PATH_CONFLICT = "目標路徑衝突："
        private const val MSG_PREFIX_DB_PATH_DUP = "資料庫路徑重複："
        private val INVALID_WINDOWS_CHARS = setOf('<', '>', ':', '"', '/', '\\', '|', '?', '*')
        private val LYRICS_EXTENSIONS = listOf("lrc", "srt", "ass", "ssa")
        private val ACCOMPANIMENT_SUFFIXES = listOf(".accompaniment", "_伴唱", "_伴奏", ".inst", "_inst")
        private val IGNORED_SCAN_DIRS = setOf("@eadir", "\$recycle.bin", "system volume information", ".thumbnails")
        private val IGNORED_SYSTEM_FILES = setOf("thumbs.db", "desktop.ini", ".ds_store")

        private fun defaultMoveToTrash(file: File): Boolean = runCatching {
            if (!Desktop.isDesktopSupported()) return false
            val desktop = Desktop.getDesktop()
            if (!desktop.isSupported(Desktop.Action.MOVE_TO_TRASH)) return false
            desktop.moveToTrash(file)
        }.getOrDefault(false)
    }
}
