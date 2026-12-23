package com.winktv.ui.songmgr

import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.domain.songmgr.files.ConflictResolution
import com.winktv.domain.songmgr.files.DryRunImportItem
import com.winktv.domain.songmgr.files.DryRunImportPlan
import com.winktv.domain.songmgr.files.DuplicateSongPolicy
import com.winktv.domain.songmgr.files.ImportExecutionReport
import com.winktv.domain.songmgr.files.ImportItemStatus
import com.winktv.domain.songmgr.files.ReplacedFileAction
import com.winktv.domain.songmgr.files.SongFileProcessor
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.services.songmgr.WatchFolderService
import com.winktv.ui.KtvButton
import com.winktv.ui.KtvRoundedPanel
import com.winktv.ui.KtvTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.net.URI
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultCellEditor
import javax.swing.DefaultListCellRenderer
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.RowFilter
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import javax.swing.border.EmptyBorder
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableRowSorter

/**
 * Phase 2 — 加歌工作區：
 * 支援檔案／資料夾拖放、WatchFolder 即時監控、Dry Run 預覽表格內直接人工修正（缺欄標紅提示），
 * 以及按下「確認入庫」後才執行資料庫寫入與檔案搬移／複製。
 */
class AddSongWorkspacePanel(
    private val settingsRepo: SongMgrSettingsRepository,
    private val processor: SongFileProcessor,
    private val uiScope: CoroutineScope,
    private val onImportCompleted: () -> Unit,
    private val onToast: (String) -> Unit
) : JPanel(BorderLayout(10, 10)) {

    private var currentSettings: SongMgrSettings = SongMgrSettings()
    private val tableModel = ImportPreviewTableModel()
    private val previewTable = JTable(tableModel)
    private val tableSorter = TableRowSorter(tableModel).apply {
        sortsOnUpdates = false
        setComparator(ImportPreviewTableModel.COL_STATUS) { a: Any?, b: Any? ->
            ImportPreviewTableModel.statusDisplayPriority(a?.toString().orEmpty())
                .compareTo(ImportPreviewTableModel.statusDisplayPriority(b?.toString().orEmpty()))
        }
        sortKeys = listOf(RowSorter.SortKey(ImportPreviewTableModel.COL_STATUS, SortOrder.ASCENDING))
    }
    private var activeFilter: ImportPreviewTableModel.PreviewFilter = ImportPreviewTableModel.PreviewFilter.ALL
    private val filterButtons = LinkedHashMap<ImportPreviewTableModel.PreviewFilter, KtvButton>()
    private val compareDupBtn = KtvButton("比對重複歌曲…", fontSize = 12).apply { isEnabled = false }

    private val modeCombo = SongMgrUiTheme.styleComboBox(JComboBox(AddSongMode.entries.toTypedArray())).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                lbl.text = (value as? AddSongMode)?.displayLabel ?: value?.toString().orEmpty()
                lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                lbl.border = EmptyBorder(4, 8, 4, 8)
                return lbl
            }
        }
    }

    private val conflictCombo = SongMgrUiTheme.styleComboBox(JComboBox(ConflictResolution.entries.toTypedArray())).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                lbl.text = (value as? ConflictResolution)?.displayLabel ?: value?.toString().orEmpty()
                lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                lbl.border = EmptyBorder(4, 8, 4, 8)
                return lbl
            }
        }
    }

    private val duplicateCombo = SongMgrUiTheme.styleComboBox(JComboBox(DuplicateSongPolicy.entries.toTypedArray())).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                lbl.text = (value as? DuplicateSongPolicy)?.displayLabel ?: value?.toString().orEmpty()
                lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                lbl.border = EmptyBorder(4, 8, 4, 8)
                return lbl
            }
        }
    }

    private val watchBtn = KtvButton("啟動資料夾監控", fontSize = 12)
    private val confirmImportBtn = KtvButton("確認入庫 (Dry Run 執行)", primary = true, fontSize = 13)
    private val exportLastLogBtn = KtvButton("匯出最近 Log…", fontSize = 12).apply { isEnabled = false }
    private val summaryLabel = KtvTheme.label("尚未載入待入庫檔案，請拖放檔案或資料夾至此工作區", 13, KtvTheme.C_MUTED)
    private val selectedHintLabel = KtvTheme.label(DEFAULT_HINT_TEXT, 12, KtvTheme.C_MUTED)
    private val watchStatusLabel = KtvTheme.label("監控狀態：未啟動", 12, KtvTheme.C_MUTED)

    private var watchService: WatchFolderService? = null
    private var lastReport: ImportExecutionReport? = null

    private var dropBannerPanel: JPanel? = null
    private var previewScrollPane: JScrollPane? = null
    private var bottomBarPanel: JPanel? = null

    private val uriListFlavor: DataFlavor? = runCatching {
        DataFlavor("text/uri-list;class=java.lang.String")
    }.getOrNull()

    private val fileDropHandler = object : TransferHandler() {
        override fun canImport(support: TransferSupport): Boolean {
            val supported = support.isDataFlavorSupported(DataFlavor.javaFileListFlavor) ||
                (uriListFlavor != null && support.isDataFlavorSupported(uriListFlavor))
            if (!supported) return false
            if (support.isDrop) {
                support.setShowDropLocation(false)
                if ((COPY and support.sourceDropActions) == COPY) {
                    support.dropAction = COPY
                }
            }
            return true
        }

        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            val files = extractDroppedFiles(support.transferable)
            if (files.isEmpty()) return false
            enqueueFiles(files)
            return true
        }
    }

    init {
        isOpaque = false
        border = EmptyBorder(10, 12, 10, 12)

        add(buildTopControls(), BorderLayout.NORTH)
        add(buildCenterTable().also { previewScrollPane = it }, BorderLayout.CENTER)
        add(buildBottomBar().also { bottomBarPanel = it }, BorderLayout.SOUTH)

        installDropSupport()
        setupTableEditorsAndRenderers()
        reloadSettings()
    }

    fun reloadSettings() {
        uiScope.launch {
            val loaded = withContext(Dispatchers.IO) { settingsRepo.load() }
            currentSettings = loaded
            modeCombo.selectedItem = loaded.addSongMode
            updateSummary()
        }
    }

    fun dispose() {
        stopWatchService()
    }

    private fun buildTopControls(): JPanel {
        val primaryRow = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            add(KtvButton("加入檔案…", fontSize = 12).apply { addActionListener { chooseFiles() } })
            add(KtvButton("加入資料夾…", fontSize = 12).apply { addActionListener { chooseFolder() } })
            add(KtvTheme.label("加歌模式：", 12, KtvTheme.C_MUTED))
            add(modeCombo)
            add(KtvTheme.label("衝突處理：", 12, KtvTheme.C_MUTED))
            add(conflictCombo)
            add(KtvTheme.label("重複歌：", 12, KtvTheme.C_MUTED))
            add(duplicateCombo)
        }

        val toolsRow = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            watchBtn.addActionListener { toggleWatchFolder() }
            add(watchBtn)
            compareDupBtn.addActionListener { openDuplicateCompareForSelectionOrFirst() }
            add(compareDupBtn)
            add(KtvButton("重新解析全部", fontSize = 12).apply { addActionListener { reparseAllItems() } })
            add(KtvButton("全選可入庫", fontSize = 12).apply {
                addActionListener {
                    tableModel.selectAllExecutable(true)
                    updateSummary()
                }
            })
            add(KtvButton("移除所選", fontSize = 12).apply { addActionListener { removeSelectedRows() } })
            add(KtvButton("清空清單", danger = true, fontSize = 12).apply {
                addActionListener {
                    tableModel.clear()
                    updateSummary()
                }
            })
        }

        val filterRow = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 6, 4).apply {
            add(KtvTheme.label("快速篩選：", 12, KtvTheme.C_MUTED))
            for (filter in ImportPreviewTableModel.PreviewFilter.entries) {
                val btn = KtvButton("${filter.label} (0)", primary = filter == activeFilter, fontSize = 12).apply {
                    addActionListener { setPreviewFilter(filter) }
                }
                filterButtons[filter] = btn
                add(btn)
            }
            add(KtvButton("異常/重複置頂", fontSize = 12).apply {
                addActionListener {
                    tableSorter.sortKeys = listOf(RowSorter.SortKey(ImportPreviewTableModel.COL_STATUS, SortOrder.ASCENDING))
                    tableSorter.sort()
                }
            })
        }

        val actionBar = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
            layout = BorderLayout()
            border = EmptyBorder(8, 12, 8, 12)
            add(SongMgrUiTheme.verticalRowsPanel(primaryRow, toolsRow, filterRow, gap = 2), BorderLayout.CENTER)
        }

        val dropBanner = KtvRoundedPanel(Color(0x10, 0x29, 0x62, 220), KtvTheme.C_CYAN, 12).apply {
            layout = BorderLayout(10, 0)
            border = EmptyBorder(8, 14, 8, 14)
            add(
                KtvTheme.label(
                    "拖放 KTV 影音檔案或資料夾至下方預覽表即可智慧解析（異常與重複自動置頂；缺欄紅底格點兩下補填）",
                    12,
                    KtvTheme.C_CYAN,
                    true
                ),
                BorderLayout.CENTER
            )
            add(watchStatusLabel, BorderLayout.EAST)
            transferHandler = fileDropHandler
        }.also { dropBannerPanel = it }

        modeCombo.addActionListener {
            if (tableModel.rowCount > 0) {
                reparseAllItems()
            }
        }
        conflictCombo.addActionListener {
            if (tableModel.rowCount > 0) {
                reparseAllItems()
            }
        }
        duplicateCombo.addActionListener {
            if (tableModel.rowCount > 0) {
                reparseAllItems()
            }
        }

        return SongMgrUiTheme.verticalRowsPanel(actionBar, dropBanner, gap = 8)
    }

    private fun buildCenterTable(): JScrollPane {
        SongMgrUiTheme.styleTable(previewTable)
        previewTable.rowSorter = tableSorter
        previewTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        previewTable.autoResizeMode = JTable.AUTO_RESIZE_OFF

        val widths = intArrayOf(55, 165, 75, 190, 150, 118, 95, 155, 220, 320)
        for (i in widths.indices) {
            previewTable.columnModel.getColumn(i).preferredWidth = widths[i]
        }

        val scroll = SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(previewTable))
        return scroll
    }

    private fun buildBottomBar(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(10, 0)
        border = EmptyBorder(10, 14, 10, 14)

        val left = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            summaryLabel.alignmentX = LEFT_ALIGNMENT
            selectedHintLabel.alignmentX = LEFT_ALIGNMENT
            add(summaryLabel)
            add(Box.createVerticalStrut(3))
            add(selectedHintLabel)
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 2)).apply {
            isOpaque = false
            exportLastLogBtn.addActionListener { exportLastExecutionLog() }
            confirmImportBtn.addActionListener { executeCheckedImport() }
            add(exportLastLogBtn)
            add(confirmImportBtn)
        }
        add(left, BorderLayout.CENTER)
        add(right, BorderLayout.EAST)
    }

    private fun setupTableEditorsAndRenderers() {
        val codeEditor = DefaultCellEditor(KtvTheme.textField("", 13)).apply { clickCountToStart = 2 }
        previewTable.columnModel.getColumn(ImportPreviewTableModel.COL_CODE).cellEditor = codeEditor
        val titleEditor = DefaultCellEditor(KtvTheme.textField("", 13)).apply { clickCountToStart = 2 }
        previewTable.columnModel.getColumn(ImportPreviewTableModel.COL_TITLE).cellEditor = titleEditor
        val singerEditor = DefaultCellEditor(KtvTheme.textField("", 13)).apply { clickCountToStart = 2 }
        previewTable.columnModel.getColumn(ImportPreviewTableModel.COL_SINGER).cellEditor = singerEditor

        val langCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.LANGUAGE_OPTIONS)).apply {
            isEditable = true
        }
        previewTable.columnModel.getColumn(ImportPreviewTableModel.COL_LANGUAGE).cellEditor =
            DefaultCellEditor(langCombo)

        val versionCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.VERSION_CATEGORY_OPTIONS)).apply {
            isEditable = true
        }
        previewTable.columnModel.getColumn(ImportPreviewTableModel.COL_VERSION).cellEditor =
            DefaultCellEditor(versionCombo)

        val vocalCombo = SongMgrUiTheme.styleComboBox(JComboBox(VocalTrackSetting.entries.toTypedArray())).apply {
            renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
                ): Component {
                    val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    lbl.text = (value as? VocalTrackSetting)?.displayLabel ?: value?.toString().orEmpty()
                    lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                    lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                    lbl.border = EmptyBorder(4, 8, 4, 8)
                    return lbl
                }
            }
        }
        previewTable.columnModel.getColumn(ImportPreviewTableModel.COL_VOCAL).cellEditor =
            DefaultCellEditor(vocalCombo)

        val customRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable,
                value: Any?,
                isSelected: Boolean,
                hasFocus: Boolean,
                row: Int,
                column: Int
            ): Component {
                val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column) as JLabel
                comp.border = EmptyBorder(0, 8, 0, 8)
                val modelRow = table.convertRowIndexToModel(row)
                val previewRow = tableModel.rowAt(modelRow)
                val item = previewRow?.item

                if (column == ImportPreviewTableModel.COL_VOCAL && value is VocalTrackSetting) {
                    comp.text = value.displayLabel
                }
                val isMissingCell = tableModel.isCellMissing(modelRow, column)
                tableModel.missingPlaceholder(modelRow, column)?.let { placeholder ->
                    comp.text = placeholder
                }
                comp.toolTipText = tableModel.rowDetailHint(modelRow).ifBlank {
                    item?.messages?.takeIf { it.isNotEmpty() }?.joinToString("；")
                }

                if (isMissingCell) {
                    if (isSelected) {
                        comp.background = Color(0x70, 0x1A, 0x38)
                        comp.foreground = Color(0xFF, 0xD6, 0xD6)
                        comp.border = BorderFactory.createCompoundBorder(
                            BorderFactory.createLineBorder(KtvTheme.C_DANGER, 1),
                            EmptyBorder(0, 7, 0, 7)
                        )
                    } else {
                        comp.background = KtvTheme.C_DANGER_FILL
                        comp.foreground = KtvTheme.C_DANGER
                    }
                    return comp
                }

                if (isSelected) {
                    comp.background = KtvTheme.C_PURPLE_FILL
                    comp.foreground = Color.WHITE
                    return comp
                }

                comp.background = if (row % 2 == 0) KtvTheme.C_SURFACE else Color(0x0E, 0x1B, 0x47)
                comp.foreground = when {
                    column == ImportPreviewTableModel.COL_STATUS && item != null -> when {
                        item.replaceExistingSongId != null && item.status.canExecute -> KtvTheme.C_CYAN
                        item.status == ImportItemStatus.READY || item.status == ImportItemStatus.SUCCEEDED -> KtvTheme.C_SUCCESS
                        item.status == ImportItemStatus.NEEDS_REVIEW || item.status == ImportItemStatus.DUPLICATE_LOGICAL -> KtvTheme.C_WARN
                        else -> KtvTheme.C_DANGER
                    }
                    else -> KtvTheme.C_TEXT
                }
                return comp
            }
        }

        for (col in 1 until tableModel.columnCount) {
            previewTable.columnModel.getColumn(col).cellRenderer = customRenderer
        }

        previewTable.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) {
                updateSelectedRowHint()
            }
        }

        previewTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !SwingUtilities.isLeftMouseButton(e)) return
                val viewRow = previewTable.rowAtPoint(e.point)
                val viewCol = previewTable.columnAtPoint(e.point)
                if (viewRow < 0 || viewCol < 0) return
                val modelRow = previewTable.convertRowIndexToModel(viewRow)
                val modelCol = previewTable.convertColumnIndexToModel(viewCol)
                if (modelCol in setOf(
                        ImportPreviewTableModel.COL_STATUS,
                        ImportPreviewTableModel.COL_SOURCE,
                        ImportPreviewTableModel.COL_TARGET
                    ) && tableModel.isDuplicateRow(modelRow)
                ) {
                    openDuplicateCompareDialog(modelRow)
                }
            }
        })

        DesktopFileActions.installTableContextMenu(previewTable) { modelRow ->
            val item = tableModel.rowAt(modelRow)?.item ?: return@installTableContextMenu null
            SongMgrUiTheme.createDarkPopupMenu().apply {
                if (tableModel.isDuplicateRow(modelRow)) {
                    add(SongMgrUiTheme.createDarkMenuItem("比對重複歌曲與試播…") {
                        openDuplicateCompareDialog(modelRow)
                    })
                    addSeparator()
                }
                add(SongMgrUiTheme.createDarkMenuItem("開啟來源檔案所在資料夾") {
                    DesktopFileActions.openInFileExplorer(item.sourceFile.absolutePath)
                        .onSuccess { onToast(it) }
                        .onFailure { onToast(it.message ?: "開啟資料夾失敗") }
                })
                add(SongMgrUiTheme.createDarkMenuItem("複製來源檔案路徑") {
                    if (DesktopFileActions.copyToClipboard(item.sourceFile.absolutePath)) {
                        onToast("已複製路徑：${item.sourceFile.absolutePath}")
                    }
                })
                add(SongMgrUiTheme.createDarkMenuItem("從清單移除所選列") {
                    removeSelectedRows()
                })
            }
        }

        tableModel.onItemEdited = { _, editedItem ->
            val editedPathKey = editedItem.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT)
            uiScope.launch {
                val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
                currentSettings = settings
                val selectedConflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP
                val selectedDuplicatePolicy = (duplicateCombo.selectedItem as? DuplicateSongPolicy) ?: DuplicateSongPolicy.WARN_ONLY
                val currentItems = tableModel.allItems()
                val currentRow = currentItems.indexOfFirst {
                    it.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT) == editedPathKey
                }
                if (currentRow < 0) return@launch
                val otherTargets = currentItems
                    .filterIndexed { idx, _ -> idx != currentRow }
                    .mapNotNull { it.targetFile?.absolutePath }
                    .toSet()
                val recomputed = processor.recomputeTargetForItem(
                    item = editedItem,
                    settings = settings,
                    conflictResolution = selectedConflict,
                    reservedTargetPaths = otherTargets,
                    duplicatePolicy = selectedDuplicatePolicy
                )
                val latestRow = tableModel.allItems().indexOfFirst {
                    it.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT) == editedPathKey
                }
                if (latestRow >= 0) {
                    tableModel.updateItem(latestRow, recomputed)
                    updateSummary()
                }
            }
        }
    }

    private fun installDropSupport() {
        val targets = listOfNotNull<JComponent>(
            this,
            dropBannerPanel,
            previewScrollPane,
            previewScrollPane?.viewport,
            previewTable,
            previewTable.tableHeader,
            bottomBarPanel
        )
        for (comp in targets) {
            comp.transferHandler = fileDropHandler
        }
    }

    private fun extractDroppedFiles(transferable: Transferable): List<File> {
        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val list = runCatching {
                @Suppress("UNCHECKED_CAST")
                transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>
            }.getOrNull()
            val files = list?.mapNotNull { it as? File }?.filter { it.exists() }.orEmpty()
            if (files.isNotEmpty()) return files
        }
        val uriFlavor = uriListFlavor
        if (uriFlavor != null && transferable.isDataFlavorSupported(uriFlavor)) {
            val raw = runCatching { transferable.getTransferData(uriFlavor) as? String }.getOrNull().orEmpty()
            val files = raw.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .mapNotNull { line ->
                    runCatching { File(URI(line)) }.getOrNull()?.takeIf { it.exists() }
                }
                .toList()
            if (files.isNotEmpty()) return files
        }
        return emptyList()
    }

    private fun chooseFiles() {
        val chooser = JFileChooser().apply {
            dialogTitle = "選擇要加入歌庫的影音檔案"
            isMultiSelectionEnabled = true
            fileSelectionMode = JFileChooser.FILES_ONLY
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            val selected = chooser.selectedFiles.toList()
            if (selected.isNotEmpty()) enqueueFiles(selected)
        }
    }

    private fun chooseFolder() {
        val chooser = JFileChooser().apply {
            dialogTitle = "選擇要掃描入庫的資料夾"
            isMultiSelectionEnabled = true
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            val selected = chooser.selectedFiles.toList()
            if (selected.isNotEmpty()) enqueueFiles(selected)
        }
    }

    fun enqueueFiles(files: List<File>) {
        if (files.isEmpty()) return
        val mode = (modeCombo.selectedItem as? AddSongMode) ?: currentSettings.addSongMode
        val conflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP
        val duplicatePolicy = (duplicateCombo.selectedItem as? DuplicateSongPolicy) ?: DuplicateSongPolicy.WARN_ONLY
        val reservedCodes = tableModel.allItems()
            .mapNotNull { it.assignedSongCode?.takeIf(String::isNotBlank) }
            .toSet()
        summaryLabel.text = "正在解析與產生 Dry Run 預覽清單…"

        uiScope.launch {
            val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
            currentSettings = settings
            val plan = processor.planImport(
                sources = files,
                settings = settings,
                modeOverride = mode,
                conflictResolution = conflict,
                duplicatePolicy = duplicatePolicy,
                reservedSongCodes = reservedCodes
            )
            val added = tableModel.appendItems(plan.items)
            tableSorter.sort()
            updateSummary()
            onToast("已加入並解析 $added 筆檔案（共掃描 ${plan.items.size} 筆）")
        }
    }

    private fun reparseAllItems() {
        val sources = tableModel.allItems().map { it.sourceFile }
        if (sources.isEmpty()) return
        val mode = (modeCombo.selectedItem as? AddSongMode) ?: currentSettings.addSongMode
        val conflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP
        val duplicatePolicy = (duplicateCombo.selectedItem as? DuplicateSongPolicy) ?: DuplicateSongPolicy.WARN_ONLY
        summaryLabel.text = "正在依目前模式重新解析…"

        uiScope.launch {
            val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
            currentSettings = settings
            val plan = processor.planImport(
                sources = sources,
                settings = settings,
                modeOverride = mode,
                conflictResolution = conflict,
                duplicatePolicy = duplicatePolicy
            )
            tableModel.setPlan(plan)
            tableSorter.sort()
            updateSummary()
            onToast("已重新產生 ${plan.items.size} 筆 Dry Run 預覽")
        }
    }

    private fun removeSelectedRows() {
        val selectedView = previewTable.selectedRows
        if (selectedView.isEmpty()) return
        val modelRows = selectedView.map { previewTable.convertRowIndexToModel(it) }.toIntArray()
        tableModel.removeRows(modelRows)
        updateSummary()
    }

    private fun executeCheckedImport() {
        if (previewTable.isEditing) {
            previewTable.cellEditor?.stopCellEditing()
        }
        val mode = (modeCombo.selectedItem as? AddSongMode) ?: currentSettings.addSongMode
        val conflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP
        val plan = tableModel.buildExecutablePlan(mode)
        if (plan.items.isEmpty()) {
            JOptionPane.showMessageDialog(this, "請先勾選至少一筆可入庫的歌曲。", "提示", JOptionPane.INFORMATION_MESSAGE)
            return
        }

        if ((mode == AddSongMode.AUTO_MOVE || mode == AddSongMode.AUTO_COPY) && currentSettings.libraryRootPath.isBlank()) {
            JOptionPane.showMessageDialog(
                this,
                "目前選擇「${mode.displayLabel}」，請先至「4. 設定與命名規則」設定歌庫根目錄路徑。",
                "尚未設定歌庫目錄",
                JOptionPane.WARNING_MESSAGE
            )
            return
        }

        val reviewCount = plan.items.count { it.status == ImportItemStatus.NEEDS_REVIEW }
        val upgradeCount = plan.items.count { it.replaceExistingSongId != null }
        val trashOldCount = plan.items.count {
            it.replaceExistingSongId != null && it.replacedFileAction == ReplacedFileAction.MOVE_TO_TRASH
        }
        val deleteOldCount = plan.items.count {
            it.replaceExistingSongId != null && it.replacedFileAction == ReplacedFileAction.DELETE_PERMANENTLY
        }
        val keepOldCount = upgradeCount - trashOldCount - deleteOldCount
        val previewMsg = buildString {
            appendLine("即將執行入庫操作（絕不靜默覆蓋既有檔案）：")
            appendLine("• 加歌模式：${mode.displayLabel}")
            appendLine("• 衝突處理：${conflict.displayLabel}")
            appendLine("• 本次預計入庫：${plan.items.size} 首")
            if (upgradeCount > 0) {
                val parts = buildList {
                    if (keepOldCount > 0) add("保留舊檔 $keepOldCount")
                    if (trashOldCount > 0) add("移至資源回收筒 $trashOldCount")
                    if (deleteOldCount > 0) add("永久刪除舊檔 $deleteOldCount")
                }
                appendLine("• 其中升級取代既有紀錄：共 $upgradeCount 首（${parts.joinToString("、")}）")
            }
            if (deleteOldCount > 0) {
                appendLine("• ⚠️ 警告：有 $deleteOldCount 首的舊實體檔將於入庫成功後被永久刪除，無法復原！")
            }
            if (reviewCount > 0) {
                appendLine("• 注意：其中有 $reviewCount 首仍標記待確認／缺欄位（仍可入庫或取消後修正）")
            }
            appendLine()
            append("確定要開始執行嗎？")
        }

        val confirm = JOptionPane.showConfirmDialog(
            this,
            previewMsg,
            "確認入庫（Dry Run 確認）",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.QUESTION_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        confirmImportBtn.isEnabled = false
        summaryLabel.text = "正在執行入庫中，請稍候…"

        uiScope.launch {
            try {
                val report = processor.executeImport(plan, conflictResolution = conflict, allowNeedsReview = true)
                lastReport = report
                exportLastLogBtn.isEnabled = true

                // 移除已成功入庫的列，將失敗／略過保留於列表
                val succeededPaths = report.logs
                    .filter { it.status == ImportItemStatus.SUCCEEDED }
                    .mapTo(HashSet()) { it.sourcePath.replace('\\', '/').lowercase(Locale.ROOT) }
                val rowsToRemove = tableModel.allItems().indices.filter { idx ->
                    val pathKey = tableModel.allItems()[idx].sourceFile.absolutePath
                        .replace('\\', '/').lowercase(Locale.ROOT)
                    pathKey in succeededPaths
                }.toIntArray()
                tableModel.removeRows(rowsToRemove)

                updateSummary()
                onImportCompleted()
                onToast("入庫完成：成功 ${report.succeededCount} 首、略過 ${report.skippedCount} 首、失敗 ${report.failedCount} 首")

                val resultMsg = buildString {
                    appendLine("入庫處理完成！")
                    appendLine("• 成功入庫：${report.succeededCount} 首")
                    appendLine("• 略過衝突/重複：${report.skippedCount} 首")
                    appendLine("• 失敗：${report.failedCount} 首")
                    if (report.failedCount > 0 || report.skippedCount > 0) {
                        appendLine()
                        appendLine("未入庫的項目已保留在列表，可點擊「匯出最近 Log…」查看詳細原因。")
                    }
                }
                JOptionPane.showMessageDialog(this@AddSongWorkspacePanel, resultMsg, "加歌結果", JOptionPane.INFORMATION_MESSAGE)
            } finally {
                confirmImportBtn.isEnabled = true
                updateSummary()
            }
        }
    }

    private fun exportLastExecutionLog() {
        val report = lastReport ?: return
        val chooser = JFileChooser().apply {
            dialogTitle = "匯出加歌執行紀錄 Log"
            selectedFile = File("songmgr_import_${System.currentTimeMillis()}.log")
            fileFilter = FileNameExtensionFilter("紀錄檔 (*.log, *.txt)", "log", "txt")
        }
        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            val outFile = chooser.selectedFile
            uiScope.launch {
                withContext(Dispatchers.IO) { report.writeLogTo(outFile) }
                onToast("已匯出執行紀錄：${outFile.name}")
            }
        }
    }

    private fun toggleWatchFolder() {
        if (watchService?.isRunning() == true) {
            stopWatchService()
            onToast("已停止監控資料夾")
            return
        }

        val configuredDir = currentSettings.watchFolderPath.takeIf { it.isNotBlank() }?.let(::File)
        val targetDir = if (configuredDir != null && configuredDir.isDirectory) {
            configuredDir
        } else {
            val chooser = JFileChooser().apply {
                dialogTitle = "選擇要持續監控的新歌資料夾"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            }
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
            chooser.selectedFile
        }

        val service = WatchFolderService(
            watchDir = targetDir,
            settingsProvider = { currentSettings },
            onEvent = { ev ->
                val snapshot = withContext(Dispatchers.Swing) { readWatchPlanSnapshot() }
                val plan = processor.planImport(
                    sources = listOf(ev.file),
                    settings = snapshot.settings,
                    modeOverride = AddSongMode.WATCH_FOLDER,
                    conflictResolution = snapshot.conflict,
                    duplicatePolicy = snapshot.duplicatePolicy,
                    reservedSongCodes = snapshot.reservedCodes
                )
                uiScope.launch {
                    val added = tableModel.appendItems(plan.items)
                    if (added > 0) {
                        updateSummary()
                        onToast("監控偵測新歌：${ev.file.name}")
                    }
                }
            },
            onError = { msg, _ ->
                uiScope.launch { onToast(msg) }
            }
        )
        service.start(scanExistingOnStart = false)
        watchService = service
        watchBtn.text = "停止資料夾監控"
        watchStatusLabel.text = "監控中：${targetDir.name}"
        watchStatusLabel.foreground = KtvTheme.C_SUCCESS
        onToast("已啟動資料夾監控：${targetDir.absolutePath}")
    }

    private fun stopWatchService() {
        runCatching { watchService?.close() }
        watchService = null
        watchBtn.text = "啟動資料夾監控"
        watchStatusLabel.text = "監控狀態：未啟動"
        watchStatusLabel.foreground = KtvTheme.C_MUTED
    }

    private fun setPreviewFilter(filter: ImportPreviewTableModel.PreviewFilter) {
        activeFilter = filter
        tableSorter.rowFilter = if (filter == ImportPreviewTableModel.PreviewFilter.ALL) {
            null
        } else {
            object : RowFilter<ImportPreviewTableModel, Int>() {
                override fun include(entry: Entry<out ImportPreviewTableModel, out Int>): Boolean =
                    entry.model.matchesFilter(entry.identifier, filter)
            }
        }
        updateFilterButtons()
        updateSelectedRowHint()
    }

    private fun updateFilterButtons() {
        for ((filter, btn) in filterButtons) {
            val count = tableModel.countByFilter(filter)
            btn.text = "${filter.label} ($count)"
            btn.setAccent(primary = (filter == activeFilter))
        }
    }

    private fun openDuplicateCompareForSelectionOrFirst() {
        val selectedView = previewTable.selectedRow
        if (selectedView >= 0) {
            val modelRow = previewTable.convertRowIndexToModel(selectedView)
            if (tableModel.isDuplicateRow(modelRow)) {
                openDuplicateCompareDialog(modelRow)
                return
            }
        }
        val firstDupModelRow = (0 until tableModel.rowCount).firstOrNull { tableModel.isDuplicateRow(it) }
        if (firstDupModelRow == null) {
            onToast("目前清單中沒有疑似重複歌曲")
            return
        }
        val viewRow = previewTable.convertRowIndexToView(firstDupModelRow)
        if (viewRow >= 0) {
            previewTable.setRowSelectionInterval(viewRow, viewRow)
            previewTable.scrollRectToVisible(previewTable.getCellRect(viewRow, 0, true))
        }
        openDuplicateCompareDialog(firstDupModelRow)
    }

    private fun openDuplicateCompareDialog(modelRow: Int) {
        val row = tableModel.rowAt(modelRow) ?: return
        val item = row.item
        val match = item.duplicateMatch
        if (match == null) {
            onToast("此列沒有可比對的重複歌曲詳細資料")
            return
        }
        val owner = SwingUtilities.getWindowAncestor(this)
        val dialog = DuplicateCompareDialog(
            owner = owner,
            item = item,
            match = match,
            currentlySelected = row.selected,
            uiScope = uiScope,
            onToast = onToast
        )
        dialog.isVisible = true
        val decision = dialog.decision ?: return
        val pathKey = item.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT)

        when (decision) {
            is DuplicateCompareDecision.SkipNew -> {
                if (decision.removeFromList) {
                    tableModel.removeRows(intArrayOf(modelRow))
                    updateSummary()
                    onToast("已從待入庫清單移除：${item.title.ifBlank { item.sourceFile.name }}")
                } else {
                    val skipped = item.copy(
                        replaceExistingSongId = null,
                        replaceExistingFilePath = null,
                        replacedFileAction = ReplacedFileAction.KEEP
                    )
                    tableModel.updateItemWithSelection(modelRow, skipped, selected = false)
                    updateSummary()
                    onToast("已設為略過新檔（保留舊檔）：${item.title.ifBlank { item.sourceFile.name }}")
                }
            }
            is DuplicateCompareDecision.ReplaceExisting -> {
                uiScope.launch {
                    val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
                    currentSettings = settings
                    val selectedConflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP
                    val currentItems = tableModel.allItems()
                    val currentRow = currentItems.indexOfFirst {
                        it.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT) == pathKey
                    }
                    if (currentRow < 0) return@launch
                    val otherTargets = currentItems
                        .filterIndexed { idx, _ -> idx != currentRow }
                        .mapNotNull { it.targetFile?.absolutePath }
                        .toSet()
                    val replaced = processor.applyManualReplacement(
                        item = currentItems[currentRow],
                        settings = settings,
                        conflictResolution = selectedConflict,
                        reservedTargetPaths = otherTargets,
                        oldFileAction = decision.oldFileAction
                    )
                    val latestRow = tableModel.allItems().indexOfFirst {
                        it.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT) == pathKey
                    }
                    if (latestRow >= 0) {
                        tableModel.updateItemWithSelection(latestRow, replaced, selected = true)
                        updateSummary()
                        onToast("已設定以新檔取代舊檔（${decision.oldFileAction.displayLabel}）")
                    }
                }
            }
            is DuplicateCompareDecision.KeepBoth -> {
                val base = item.copy(
                    versionCategory = decision.newVersionCategory,
                    replaceExistingSongId = null,
                    replaceExistingFilePath = null,
                    replacedFileAction = ReplacedFileAction.KEEP
                )
                uiScope.launch {
                    val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
                    currentSettings = settings
                    val selectedConflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP
                    val currentItems = tableModel.allItems()
                    val currentRow = currentItems.indexOfFirst {
                        it.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT) == pathKey
                    }
                    if (currentRow < 0) return@launch
                    val otherTargets = currentItems
                        .filterIndexed { idx, _ -> idx != currentRow }
                        .mapNotNull { it.targetFile?.absolutePath }
                        .toSet()
                    val recomputed = processor.recomputeTargetForItem(
                        item = base,
                        settings = settings,
                        conflictResolution = selectedConflict,
                        reservedTargetPaths = otherTargets,
                        duplicatePolicy = DuplicateSongPolicy.WARN_ONLY
                    )
                    val latestRow = tableModel.allItems().indexOfFirst {
                        it.sourceFile.absolutePath.replace('\\', '/').lowercase(Locale.ROOT) == pathKey
                    }
                    if (latestRow >= 0) {
                        val hasMissing = tableModel.hasMissingFields(latestRow)
                        val note = buildString {
                            append("使用者確認兩首並存")
                            if (!decision.newVersionCategory.isNullOrBlank()) {
                                append("（版本：${decision.newVersionCategory}）")
                            }
                        }
                        val nextStatus = when {
                            !recomputed.status.canExecute && recomputed.status != ImportItemStatus.DUPLICATE_LOGICAL -> recomputed.status
                            hasMissing -> ImportItemStatus.NEEDS_REVIEW
                            else -> ImportItemStatus.READY
                        }
                        val finalItem = recomputed.copy(
                            status = nextStatus,
                            messages = (recomputed.messages.filterNot { it.startsWith("偵測到邏輯重複") } + note).distinct()
                        )
                        tableModel.updateItemWithSelection(latestRow, finalItem, selected = finalItem.status.canExecute)
                        updateSummary()
                        onToast("已設為兩首並存：${finalItem.title.ifBlank { finalItem.sourceFile.name }}")
                    }
                }
            }
        }
    }

    private fun updateSummary() {
        val all = tableModel.allItems()
        updateFilterButtons()
        val hasAnyDup = all.indices.any { tableModel.isDuplicateRow(it) }
        compareDupBtn.isEnabled = hasAnyDup

        if (all.isEmpty()) {
            summaryLabel.text = "尚未載入待入庫檔案，請拖放檔案或資料夾至此工作區"
            summaryLabel.foreground = KtvTheme.C_MUTED
            updateSelectedRowHint()
            return
        }
        val checked = tableModel.selectedItems().size
        val missingCount = all.indices.count { tableModel.hasMissingFields(it) }
        val dupPendingCount = all.indices.count {
            tableModel.isDuplicateRow(it) && all[it].replaceExistingSongId == null
        }
        val upgradeCount = all.count { it.replaceExistingSongId != null && it.status.canExecute }
        val problems = all.count { !it.status.canExecute }

        val parts = buildList {
            add("共 ${all.size} 筆")
            add("已勾選入庫：$checked 筆")
            if (dupPendingCount > 0) add("疑似重複：$dupPendingCount 筆（點兩下狀態欄或按「比對重複歌曲…」）")
            if (missingCount > 0) add("缺欄位：$missingCount 筆（點兩下紅底格補填）")
            if (upgradeCount > 0) add("升級取代：$upgradeCount 筆")
            if (problems > 0) add("衝突/異常：$problems 筆")
        }
        summaryLabel.text = parts.joinToString(" | ")
        summaryLabel.foreground = if (dupPendingCount > 0 || missingCount > 0 || problems > 0) {
            KtvTheme.C_WARN
        } else {
            KtvTheme.C_CYAN
        }
        updateSelectedRowHint()
    }

    private fun updateSelectedRowHint() {
        val viewRow = previewTable.selectedRow
        if (viewRow < 0 || tableModel.rowCount == 0) {
            selectedHintLabel.text = DEFAULT_HINT_TEXT
            selectedHintLabel.foreground = KtvTheme.C_MUTED
            return
        }
        val modelRow = previewTable.convertRowIndexToModel(viewRow)
        val item = tableModel.rowAt(modelRow)?.item ?: return
        selectedHintLabel.text = tableModel.rowDetailHint(modelRow)
        selectedHintLabel.foreground = when {
            item.replaceExistingSongId != null && item.status.canExecute -> KtvTheme.C_CYAN
            item.status == ImportItemStatus.READY || item.status == ImportItemStatus.SUCCEEDED -> KtvTheme.C_SUCCESS
            item.status == ImportItemStatus.NEEDS_REVIEW || item.status == ImportItemStatus.DUPLICATE_LOGICAL -> KtvTheme.C_WARN
            else -> KtvTheme.C_DANGER
        }
    }

    private fun readWatchPlanSnapshot(): WatchPlanSnapshot = WatchPlanSnapshot(
        settings = currentSettings,
        conflict = (conflictCombo.selectedItem as? ConflictResolution) ?: ConflictResolution.SKIP,
        duplicatePolicy = (duplicateCombo.selectedItem as? DuplicateSongPolicy) ?: DuplicateSongPolicy.WARN_ONLY,
        reservedCodes = tableModel.allItems()
            .mapNotNull { it.assignedSongCode?.takeIf(String::isNotBlank) }
            .toSet()
    )

    private data class WatchPlanSnapshot(
        val settings: SongMgrSettings,
        val conflict: ConflictResolution,
        val duplicatePolicy: DuplicateSongPolicy,
        val reservedCodes: Set<String>
    )

    companion object {
        private const val DEFAULT_HINT_TEXT =
            "提示：異常與疑似重複已自動排至上方；缺欄紅底格可點兩下補填，疑似重複可點兩下「狀態」欄或按「比對重複歌曲…」並排試播"
    }
}
