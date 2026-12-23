package com.winktv.ui.songmgr

import com.winktv.domain.songmgr.files.DryRunImportItem
import com.winktv.domain.songmgr.files.DryRunImportPlan
import com.winktv.domain.songmgr.files.ImportItemStatus
import com.winktv.domain.songmgr.files.ReplacedFileAction
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.parser.SongFileNameEngine
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import java.util.Locale
import javax.swing.table.AbstractTableModel

/**
 * 加歌工作區 Dry Run 預覽表格模型（支援直接在表格內人工修正與缺欄檢查，完全可 Headless 測試）。
 */
class ImportPreviewTableModel : AbstractTableModel() {

    enum class PreviewFilter(val label: String) {
        ALL("全部"),
        NEEDS_ATTENTION("需處理"),
        DUPLICATES("疑似重複"),
        MISSING_FIELDS("缺欄位"),
        PROBLEMS("衝突/異常"),
        READY("就緒")
    }

    data class PreviewRow(
        var selected: Boolean,
        var item: DryRunImportItem
    )

    private val columns = arrayOf(
        "入庫", "狀態", "編號", "歌名", "歌手", "語系",
        "分類/版本", "伴唱聲道", "來源檔案 / 命中規則", "目標路徑 (Dry Run)"
    )

    private val rows = ArrayList<PreviewRow>()

    /** 當使用者於表格直接編輯欄位（編號、歌名、歌手、語系、分類、聲道）後觸發，供面板重新計算目標路徑。 */
    var onItemEdited: ((rowIndex: Int, editedItem: DryRunImportItem) -> Unit)? = null

    fun setPlan(plan: DryRunImportPlan) {
        rows.clear()
        for (item in plan.items) {
            rows.add(PreviewRow(selected = item.status.canExecute, item = item))
        }
        fireTableDataChanged()
    }

    fun appendItems(newItems: List<DryRunImportItem>): Int {
        val existingKeys = rows.mapTo(HashSet()) { normalizePathKey(it.item.sourceFile.absolutePath) }
        var added = 0
        val startRow = rows.size
        for (item in newItems) {
            val key = normalizePathKey(item.sourceFile.absolutePath)
            if (key !in existingKeys) {
                existingKeys.add(key)
                rows.add(PreviewRow(selected = item.status.canExecute, item = item))
                added++
            }
        }
        if (added > 0) {
            fireTableRowsInserted(startRow, rows.size - 1)
        }
        return added
    }

    fun updateItem(rowIndex: Int, updated: DryRunImportItem) {
        if (rowIndex !in rows.indices) return
        val row = rows[rowIndex]
        row.item = updated
        if (!updated.status.canExecute) {
            row.selected = false
        }
        fireTableRowsUpdated(rowIndex, rowIndex)
    }

    fun updateItemWithSelection(rowIndex: Int, updated: DryRunImportItem, selected: Boolean) {
        if (rowIndex !in rows.indices) return
        val row = rows[rowIndex]
        row.item = updated
        row.selected = selected && updated.status.canExecute
        fireTableRowsUpdated(rowIndex, rowIndex)
    }

    fun removeRows(modelRows: IntArray) {
        val sortedDesc = modelRows.filter { it in rows.indices }.distinct().sortedDescending()
        if (sortedDesc.isEmpty()) return
        for (idx in sortedDesc) {
            rows.removeAt(idx)
        }
        fireTableDataChanged()
    }

    fun clear() {
        if (rows.isEmpty()) return
        rows.clear()
        fireTableDataChanged()
    }

    fun rowAt(modelRow: Int): PreviewRow? = rows.getOrNull(modelRow)

    fun allItems(): List<DryRunImportItem> = rows.map { it.item }

    fun selectedItems(): List<DryRunImportItem> = rows.filter { it.selected }.map { it.item }

    fun selectAllExecutable(selected: Boolean) {
        var changed = false
        for (row in rows) {
            val targetVal = selected && row.item.status.canExecute
            if (row.selected != targetVal) {
                row.selected = targetVal
                changed = true
            }
        }
        if (changed) fireTableDataChanged()
    }

    fun buildExecutablePlan(mode: AddSongMode): DryRunImportPlan =
        DryRunImportPlan(
            mode = mode,
            items = rows.filter { it.selected }.map { it.item }
        )

    /** 判斷指定儲存格是否缺少關鍵欄位（歌名、歌手、語系），供 Renderer 標紅提醒人工修正。 */
    fun isCellMissing(rowIndex: Int, columnIndex: Int): Boolean {
        val item = rows.getOrNull(rowIndex)?.item ?: return false
        return when (columnIndex) {
            COL_TITLE -> item.title.isBlank()
            COL_SINGER -> item.singers.isEmpty() ||
                (item.singers.size == 1 && item.singers[0] == SongFileNameEngine.UNKNOWN_SINGER)
            COL_LANGUAGE -> item.language.isNullOrBlank()
            else -> false
        }
    }

    fun hasMissingFields(rowIndex: Int): Boolean =
        isCellMissing(rowIndex, COL_TITLE) ||
            isCellMissing(rowIndex, COL_SINGER) ||
            isCellMissing(rowIndex, COL_LANGUAGE)

    fun isDuplicateRow(rowIndex: Int): Boolean {
        val item = rows.getOrNull(rowIndex)?.item ?: return false
        return item.duplicateSongId != null ||
            item.duplicateSummary != null ||
            item.duplicateMatch != null ||
            item.status == ImportItemStatus.DUPLICATE_LOGICAL ||
            item.status == ImportItemStatus.DUPLICATE_IN_DB
    }

    fun matchesFilter(rowIndex: Int, filter: PreviewFilter): Boolean {
        val item = rows.getOrNull(rowIndex)?.item ?: return false
        val isDup = isDuplicateRow(rowIndex)
        val hasMissing = hasMissingFields(rowIndex)
        return when (filter) {
            PreviewFilter.ALL -> true
            PreviewFilter.NEEDS_ATTENTION ->
                !item.status.canExecute ||
                    item.status == ImportItemStatus.NEEDS_REVIEW ||
                    (isDup && item.replaceExistingSongId == null) ||
                    hasMissing
            PreviewFilter.DUPLICATES -> isDup
            PreviewFilter.MISSING_FIELDS -> hasMissing
            PreviewFilter.PROBLEMS -> !item.status.canExecute
            PreviewFilter.READY ->
                item.status == ImportItemStatus.READY &&
                    item.replaceExistingSongId == null &&
                    !isDup &&
                    !hasMissing
        }
    }

    fun countByFilter(filter: PreviewFilter): Int =
        rows.indices.count { matchesFilter(it, filter) }

    fun missingFieldLabels(rowIndex: Int): List<String> = buildList {
        if (isCellMissing(rowIndex, COL_TITLE)) add("歌名")
        if (isCellMissing(rowIndex, COL_SINGER)) add("歌手")
        if (isCellMissing(rowIndex, COL_LANGUAGE)) add("語系")
    }

    fun statusDisplayText(rowIndex: Int): String {
        val item = rows.getOrNull(rowIndex)?.item ?: return ""
        val missing = missingFieldLabels(rowIndex)
        val isDup = isDuplicateRow(rowIndex)
        return when {
            item.replaceExistingSongId != null && item.status.canExecute -> {
                val extras = buildList {
                    when (item.replacedFileAction) {
                        ReplacedFileAction.KEEP -> Unit
                        ReplacedFileAction.MOVE_TO_TRASH -> add("舊檔移回收筒")
                        ReplacedFileAction.DELETE_PERMANENTLY -> add("刪舊檔")
                    }
                    if (missing.isNotEmpty()) {
                        add("缺${missing.joinToString("/")}")
                    }
                }
                if (extras.isEmpty()) "升級取代" else "升級取代（${extras.joinToString("・")}）"
            }
            item.status == ImportItemStatus.NEEDS_REVIEW -> when {
                missing.isNotEmpty() && isDup -> "缺${missing.joinToString("/")}・疑似重複"
                missing.isNotEmpty() -> "缺${missing.joinToString("、")}"
                isDup -> "疑似重複"
                else -> "待確認"
            }
            else -> item.status.displayLabel
        }
    }

    fun missingPlaceholder(rowIndex: Int, columnIndex: Int): String? {
        if (!isCellMissing(rowIndex, columnIndex)) return null
        return when (columnIndex) {
            COL_TITLE -> "（點兩下填歌名）"
            COL_SINGER -> "（點兩下填歌手）"
            COL_LANGUAGE -> "（點兩下選語系）"
            else -> null
        }
    }

    fun rowDetailHint(rowIndex: Int): String {
        val item = rows.getOrNull(rowIndex)?.item ?: return ""
        val missing = missingFieldLabels(rowIndex)
        val isDup = isDuplicateRow(rowIndex)
        val extraMsg = item.messages.joinToString("；")
        return when (item.status) {
            ImportItemStatus.NEEDS_REVIEW -> buildString {
                when {
                    missing.isNotEmpty() && isDup ->
                        append("缺 ${missing.joinToString("、")}（點兩下紅底格補填）且疑似重複（點兩下「狀態」欄或按「比對重複歌曲…」）")
                    missing.isNotEmpty() ->
                        append("缺 ${missing.joinToString("、")}：請直接點兩下紅底欄位補填（不修改亦可直接勾選入庫）")
                    isDup ->
                        append("偵測到疑似重複：點兩下「狀態」欄或按「比對重複歌曲…」可同時比對與試播兩首歌")
                    else ->
                        append("請確認此項目資訊後再入庫")
                }
                if (extraMsg.isNotEmpty()) {
                    append(" | ").append(extraMsg)
                }
            }
            ImportItemStatus.READY -> if (item.replaceExistingSongId != null) {
                "[升級取代・${item.replacedFileAction.displayLabel}] $extraMsg"
            } else {
                "[就緒] ${item.singers.joinToString(" & ")} - ${item.title}（可點兩下欄位微調，或直接按「確認入庫」）"
            }
            ImportItemStatus.DUPLICATE_LOGICAL ->
                "[邏輯重複歌曲] 點兩下「狀態」欄或按「比對重複歌曲…」可檢視舊檔並改為手動取代 | ${extraMsg.ifBlank { item.sourceFile.name }}"
            else -> "[${item.status.displayLabel}] ${extraMsg.ifBlank { item.sourceFile.name }}"
        }
    }

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = columns.size
    override fun getColumnName(column: Int): String = columns[column]

    override fun getColumnClass(columnIndex: Int): Class<*> = when (columnIndex) {
        COL_CHECK -> java.lang.Boolean::class.java
        COL_VOCAL -> VocalTrackSetting::class.java
        else -> String::class.java
    }

    override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean {
        if (rowIndex !in rows.indices) return false
        val status = rows[rowIndex].item.status
        return when (columnIndex) {
            COL_CHECK -> status.canExecute
            COL_CODE, COL_TITLE, COL_SINGER, COL_LANGUAGE, COL_VERSION, COL_VOCAL ->
                status != ImportItemStatus.SOURCE_MISSING && status != ImportItemStatus.UNSUPPORTED_EXTENSION
            else -> false
        }
    }

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val row = rows[rowIndex]
        val item = row.item
        return when (columnIndex) {
            COL_CHECK -> row.selected
            COL_STATUS -> statusDisplayText(rowIndex)
            COL_CODE -> item.assignedSongCode.orEmpty()
            COL_TITLE -> item.title
            COL_SINGER -> item.singers.joinToString(" & ")
            COL_LANGUAGE -> item.language.orEmpty()
            COL_VERSION -> item.versionCategory.orEmpty()
            COL_VOCAL -> item.vocalTrack
            COL_SOURCE -> buildString {
                append(item.sourceFile.name)
                item.parseResult.matchedRuleName?.let { append("（$it）") }
            }
            COL_TARGET -> item.targetFile?.absolutePath ?: "—"
            else -> ""
        }
    }

    override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
        if (rowIndex !in rows.indices) return
        val row = rows[rowIndex]
        val current = row.item

        if (columnIndex == COL_CHECK) {
            val checked = (aValue as? Boolean) ?: false
            row.selected = checked && current.status.canExecute
            fireTableCellUpdated(rowIndex, columnIndex)
            return
        }

        val updated = when (columnIndex) {
            COL_CODE -> {
                val code = aValue?.toString()?.trim()?.ifEmpty { null }
                current.copy(assignedSongCode = code)
            }
            COL_TITLE -> {
                val title = aValue?.toString()?.trim().orEmpty()
                if (title.isEmpty()) return
                current.copy(title = title)
            }
            COL_SINGER -> {
                val raw = aValue?.toString()?.trim().orEmpty()
                val split = TagNormalizer.splitSingers(raw)
                    .ifEmpty { listOf(SongFileNameEngine.UNKNOWN_SINGER) }
                current.copy(singers = split)
            }
            COL_LANGUAGE -> {
                val raw = aValue?.toString()?.trim()?.ifEmpty { null }
                val normalized = raw?.let { TagNormalizer.normalizeLanguage(it) ?: it }
                current.copy(language = normalized)
            }
            COL_VERSION -> {
                val raw = aValue?.toString()?.trim()?.ifEmpty { null }
                current.copy(versionCategory = raw)
            }
            COL_VOCAL -> {
                val vocal = (aValue as? VocalTrackSetting) ?: VocalTrackSetting.UNSPECIFIED
                current.copy(vocalTrack = vocal)
            }
            else -> return
        }

        val refreshedStatus = refreshStatusAfterManualEdit(updated)
        row.item = refreshedStatus
        if (refreshedStatus.status.canExecute) {
            row.selected = true
        }
        fireTableRowsUpdated(rowIndex, rowIndex)
        onItemEdited?.invoke(rowIndex, refreshedStatus)
    }

    private fun refreshStatusAfterManualEdit(item: DryRunImportItem): DryRunImportItem {
        if (item.status != ImportItemStatus.NEEDS_REVIEW && item.status != ImportItemStatus.READY) {
            return item
        }
        val missingTitle = item.title.isBlank()
        val missingSinger = item.singers.isEmpty() ||
            (item.singers.size == 1 && item.singers[0] == SongFileNameEngine.UNKNOWN_SINGER)
        val missingLang = item.language.isNullOrBlank()
        val nextStatus = if (missingTitle || missingSinger || missingLang) {
            ImportItemStatus.NEEDS_REVIEW
        } else {
            ImportItemStatus.READY
        }
        return item.copy(status = nextStatus)
    }

    private fun normalizePathKey(path: String): String =
        path.replace('\\', '/').lowercase(Locale.ROOT)

    companion object {
        const val COL_CHECK = 0
        const val COL_STATUS = 1
        const val COL_CODE = 2
        const val COL_TITLE = 3
        const val COL_SINGER = 4
        const val COL_LANGUAGE = 5
        const val COL_VERSION = 6
        const val COL_VOCAL = 7
        const val COL_SOURCE = 8
        const val COL_TARGET = 9

        fun statusDisplayPriority(displayText: String): Int = when {
            displayText == ImportItemStatus.TARGET_CONFLICT.displayLabel ||
                displayText == ImportItemStatus.DUPLICATE_IN_DB.displayLabel ||
                displayText == ImportItemStatus.DUPLICATE_LOGICAL.displayLabel ||
                displayText == ImportItemStatus.SOURCE_MISSING.displayLabel ||
                displayText == ImportItemStatus.UNSUPPORTED_EXTENSION.displayLabel ||
                displayText == ImportItemStatus.FAILED.displayLabel ||
                displayText == ImportItemStatus.SKIPPED.displayLabel -> 0
            displayText.contains("疑似重複") -> 1
            displayText.startsWith("缺") -> 2
            displayText.startsWith("升級取代") -> 3
            displayText == "待確認" || displayText == ImportItemStatus.NEEDS_REVIEW.displayLabel -> 4
            displayText == ImportItemStatus.READY.displayLabel || displayText == ImportItemStatus.SUCCEEDED.displayLabel -> 5
            else -> 6
        }
    }
}
