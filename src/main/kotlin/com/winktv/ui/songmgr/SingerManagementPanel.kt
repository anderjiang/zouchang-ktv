package com.winktv.ui.songmgr

import com.winktv.data.songmgr.SongMgrSingerRepository
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.SingerSortField
import com.winktv.ui.KtvButton
import com.winktv.ui.KtvGradientPanel
import com.winktv.ui.KtvRoundedPanel
import com.winktv.ui.KtvTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListCellRenderer
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTable
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/**
 * Phase 2 — 歌手管理介面：
 * 支援歌手 CRUD（含別名／簡體對應、筆畫數、類別）、分頁排序查詢，
 * 以及多選重複歌手進行 Dry Run 預覽與安全合併（同步更新 `songs` 關聯）。
 */
class SingerManagementPanel(
    private val singerRepo: SongMgrSingerRepository,
    private val uiScope: CoroutineScope,
    private val onSingersChanged: () -> Unit,
    private val onToast: (String) -> Unit
) : JPanel(BorderLayout(10, 10)) {

    private val tableModel = SingerTableModel()
    private val table = JTable(tableModel)

    private val keywordField = KtvTheme.textField("搜尋歌手名稱、別名或注音拼音…", 13).apply {
        preferredSize = Dimension(230, 32)
    }
    private val typeCombo = SongMgrUiTheme.styleComboBox(
        JComboBox(arrayOf("全部類別") + SongMgrUiTheme.SINGER_TYPE_OPTIONS)
    )
    private val sortCombo = SongMgrUiTheme.styleComboBox(JComboBox(SingerSortOption.entries.toTypedArray()))
    private val descendingCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("降冪", false))

    private var currentPage = 1
    private var totalPages = 0
    private var totalCount = 0
    private val pageInfoLabel = KtvTheme.label("共 0 位歌手", 13, KtvTheme.C_CYAN, true)
    private val prevPageBtn = KtvButton("◀ 上一頁", fontSize = 12)
    private val nextPageBtn = KtvButton("下一頁 ▶", fontSize = 12)

    private val editBtn = KtvButton("編輯歌手…", fontSize = 12).apply { isEnabled = false }
    private val mergeBtn = KtvButton("合併重複歌手…", primary = true, fontSize = 12).apply { isEnabled = false }
    private val deleteBtn = KtvButton("刪除所選…", danger = true, fontSize = 12).apply { isEnabled = false }

    init {
        isOpaque = false
        border = EmptyBorder(10, 12, 10, 12)

        add(buildFilterBar(), BorderLayout.NORTH)
        add(buildTablePane(), BorderLayout.CENTER)
        add(buildBottomBar(), BorderLayout.SOUTH)

        installListeners()
        refresh()
    }

    fun refresh(resetPage: Boolean = false) {
        if (resetPage) currentPage = 1
        val keyword = keywordField.text.trim()
        val typeSel = typeCombo.selectedItem?.toString()?.takeIf { it != "全部類別" }
        val sortOpt = (sortCombo.selectedItem as? SingerSortOption) ?: SingerSortOption.STROKE_COUNT
        val asc = !descendingCheck.isSelected

        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                singerRepo.queryPage(
                    keyword = keyword,
                    singerType = typeSel,
                    sortBy = sortOpt.field,
                    ascending = asc,
                    page = currentPage,
                    pageSize = PAGE_SIZE
                )
            }
            totalCount = result.totalCount
            totalPages = result.totalPages
            if (currentPage > totalPages && totalPages > 0) currentPage = totalPages
            tableModel.setSingers(result.items)
            updatePaginationUi()
            updateSelectionButtons()
        }
    }

    private fun buildFilterBar(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = SongMgrUiTheme.WrapLayout(FlowLayout.LEFT, 10, 4)
        border = EmptyBorder(6, 12, 6, 12)

        add(KtvTheme.label("關鍵字：", 12, KtvTheme.C_MUTED))
        add(keywordField)
        add(KtvTheme.label("類別：", 12, KtvTheme.C_MUTED))
        add(typeCombo)
        add(KtvTheme.label("排序：", 12, KtvTheme.C_MUTED))
        add(sortCombo)
        add(descendingCheck)
        add(KtvButton("查詢", primary = true, fontSize = 12).apply { addActionListener { refresh(resetPage = true) } })
        add(KtvButton("重設", fontSize = 12).apply { addActionListener { resetFilters() } })
    }

    private fun buildTablePane(): JScrollPane {
        SongMgrUiTheme.styleTable(table)
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)

        val widths = intArrayOf(180, 280, 100, 80, 110, 80)
        val renderer = SongMgrUiTheme.darkCellRenderer()
        for (i in widths.indices) {
            val col = table.columnModel.getColumn(i)
            col.preferredWidth = widths[i]
            col.cellRenderer = renderer
        }

        return SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(table))
    }

    private fun buildBottomBar(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = SongMgrUiTheme.WrapLayout(FlowLayout.LEFT, 10, 4)
        border = EmptyBorder(8, 12, 8, 12)

        add(KtvButton("新增歌手…", fontSize = 12).apply { addActionListener { openSingerFormDialog(null) } })
        editBtn.addActionListener { selectedSingers().firstOrNull()?.let { openSingerFormDialog(it) } }
        mergeBtn.addActionListener { openMergeDialog() }
        deleteBtn.addActionListener { deleteSelectedSingers() }
        add(editBtn)
        add(mergeBtn)
        add(deleteBtn)

        add(KtvTheme.label("│", 12, KtvTheme.C_MUTED))
        prevPageBtn.addActionListener {
            if (currentPage > 1) {
                currentPage--
                refresh()
            }
        }
        nextPageBtn.addActionListener {
            if (currentPage < totalPages) {
                currentPage++
                refresh()
            }
        }
        add(prevPageBtn)
        add(pageInfoLabel)
        add(nextPageBtn)
    }

    private fun installListeners() {
        keywordField.addActionListener { refresh(resetPage = true) }
        typeCombo.addActionListener { refresh(resetPage = true) }
        sortCombo.addActionListener { refresh(resetPage = true) }
        descendingCheck.addActionListener { refresh(resetPage = true) }

        table.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) updateSelectionButtons()
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && table.selectedRow >= 0) {
                    selectedSingers().firstOrNull()?.let { openSingerFormDialog(it) }
                }
            }
        })
    }

    private fun resetFilters() {
        keywordField.text = ""
        typeCombo.selectedIndex = 0
        sortCombo.selectedIndex = 0
        descendingCheck.isSelected = false
        refresh(resetPage = true)
    }

    private fun selectedSingers(): List<ManagedSinger> {
        val modelRows = table.selectedRows.map { table.convertRowIndexToModel(it) }.toIntArray()
        return tableModel.singersAt(modelRows)
    }

    private fun updateSelectionButtons() {
        val count = table.selectedRowCount
        editBtn.isEnabled = count == 1
        mergeBtn.isEnabled = count >= 2
        mergeBtn.text = if (count >= 2) "合併重複歌手 ($count 位)…" else "合併重複歌手…"
        deleteBtn.isEnabled = count >= 1
    }

    private fun updatePaginationUi() {
        val displayPage = if (totalPages == 0) 0 else currentPage
        pageInfoLabel.text = "第 $displayPage / $totalPages 頁（共 $totalCount 位）"
        prevPageBtn.isEnabled = currentPage > 1
        nextPageBtn.isEnabled = currentPage < totalPages
    }

    private fun openSingerFormDialog(existing: ManagedSinger?) {
        val owner: Window? = SwingUtilities.getWindowAncestor(this)
        val titleText = if (existing == null) "新增歌手" else "編輯歌手 — ${existing.name}"
        val dialog = JDialog(owner, titleText, Dialog.ModalityType.APPLICATION_MODAL)

        val nameField = KtvTheme.textField().apply { text = existing?.name.orEmpty() }
        val aliasField = KtvTheme.textField("多筆別名請以 | 或逗號分隔").apply {
            text = existing?.aliases?.joinToString(" | ").orEmpty()
        }
        val typeSelect = SongMgrUiTheme.styleComboBox(JComboBox(arrayOf("") + SongMgrUiTheme.SINGER_TYPE_OPTIONS)).apply {
            isEditable = true
            selectedItem = existing?.type.orEmpty()
        }
        val strokeSpinner = JSpinner(SpinnerNumberModel((existing?.strokeCount ?: 0).coerceAtLeast(0), 0, 100, 1))

        val form = JPanel(GridBagLayout()).apply {
            isOpaque = false
            border = EmptyBorder(16, 18, 12, 18)
            val gbc = GridBagConstraints().apply {
                insets = Insets(6, 6, 6, 6)
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.WEST
            }
            fun addRow(row: Int, label: String, comp: Component) {
                gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0.0
                add(KtvTheme.label(label, 13, KtvTheme.C_MUTED), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0
                add(comp, gbc)
            }
            addRow(0, "歌手名稱：", nameField)
            addRow(1, "別名 / 簡體對應（以 | 分隔）：", aliasField)
            addRow(2, "歌手類別：", typeSelect)
            addRow(3, "首字筆畫數（0 表示未設定）：", strokeSpinner)
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = false
            add(KtvButton("取消", fontSize = 12).apply { addActionListener { dialog.dispose() } })
            add(KtvButton("儲存", primary = true, fontSize = 12).apply {
                addActionListener {
                    val cleanName = nameField.text.trim()
                    if (cleanName.isEmpty()) {
                        JOptionPane.showMessageDialog(dialog, "歌手名稱不可空白。", "欄位驗證", JOptionPane.WARNING_MESSAGE)
                        return@addActionListener
                    }
                    val aliases = aliasField.text.split('|', ',', '，', '、')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                    val singer = ManagedSinger(
                        id = existing?.id.orEmpty(),
                        name = cleanName,
                        aliases = aliases,
                        type = typeSelect.editor.item?.toString()?.trim()?.ifEmpty { null },
                        strokeCount = (strokeSpinner.value as? Int) ?: 0
                    )
                    dialog.dispose()
                    uiScope.launch {
                        try {
                            withContext(Dispatchers.IO) { singerRepo.upsert(singer) }
                            refresh()
                            onSingersChanged()
                            onToast("已儲存歌手「${singer.name}」")
                        } catch (ex: Exception) {
                            JOptionPane.showMessageDialog(
                                this@SingerManagementPanel,
                                "儲存歌手失敗（可能名稱與現有歌手重複）：${ex.message}",
                                "錯誤",
                                JOptionPane.ERROR_MESSAGE
                            )
                        }
                    }
                }
            })
        }

        dialog.contentPane = KtvGradientPanel().apply {
            layout = BorderLayout()
            add(form, BorderLayout.CENTER)
            add(btnRow, BorderLayout.SOUTH)
        }
        dialog.minimumSize = Dimension(480, 290)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }

    private fun openMergeDialog() {
        val selected = selectedSingers()
        if (selected.size < 2) return

        val owner: Window? = SwingUtilities.getWindowAncestor(this)
        val dialog = JDialog(owner, "合併重複歌手（Dry Run 預覽）", Dialog.ModalityType.APPLICATION_MODAL)

        val targetCombo = SongMgrUiTheme.styleComboBox(JComboBox(selected.toTypedArray())).apply {
            renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
                ): Component {
                    val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    val s = value as? ManagedSinger
                    lbl.text = if (s != null) "${s.name}（曲數：${s.songCount}）" else value?.toString().orEmpty()
                    lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                    lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                    lbl.border = EmptyBorder(4, 8, 4, 8)
                    return lbl
                }
            }
        }

        val previewArea = JTextArea(8, 42).apply {
            isEditable = false
            font = KtvTheme.font(13)
            background = KtvTheme.C_SURFACE
            foreground = KtvTheme.C_TEXT
            border = EmptyBorder(8, 10, 8, 10)
        }
        val confirmMergeBtn = KtvButton("確認執行合併", primary = true, fontSize = 12)

        fun updatePreview() {
            val target = (targetCombo.selectedItem as? ManagedSinger) ?: return
            val sourceIds = selected.filter { it.id != target.id }.map { it.id }
            previewArea.text = "正在產生合併預覽…"
            confirmMergeBtn.isEnabled = false
            uiScope.launch {
                val preview = withContext(Dispatchers.IO) {
                    singerRepo.previewMerge(sourceIds, target.id)
                }
                previewArea.text = buildString {
                    appendLine("【保留主歌手】${preview.targetSinger.name}")
                    appendLine("【將併入並移除的來源歌手】${preview.sourceSingers.joinToString("、") { it.name }}")
                    appendLine("【受影響並同步更新的歌曲關聯數】${preview.affectedSongCount} 首")
                    appendLine("【合併後累積別名清單】${if (preview.mergedAliases.isEmpty()) "（無）" else preview.mergedAliases.joinToString(" | ")}")
                }
                confirmMergeBtn.isEnabled = true
            }
        }

        targetCombo.addActionListener { updatePreview() }

        confirmMergeBtn.addActionListener {
            val target = (targetCombo.selectedItem as? ManagedSinger) ?: return@addActionListener
            val sourceIds = selected.filter { it.id != target.id }.map { it.id }
            dialog.dispose()
            uiScope.launch {
                val result = withContext(Dispatchers.IO) { singerRepo.mergeSingers(sourceIds, target.id) }
                refresh()
                onSingersChanged()
                onToast("合併完成：已將 ${result.mergedSourceCount} 位歌手併入「${target.name}」，同步更新 ${result.updatedSongLinks} 首歌曲")
            }
        }

        val topPanel = JPanel(FlowLayout(FlowLayout.LEFT, 10, 10)).apply {
            isOpaque = false
            add(KtvTheme.label("請選擇要保留為主歌手的對象：", 13, KtvTheme.C_CYAN, true))
            add(targetCombo)
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = false
            add(KtvButton("取消", fontSize = 12).apply { addActionListener { dialog.dispose() } })
            add(confirmMergeBtn)
        }

        dialog.contentPane = KtvGradientPanel().apply {
            layout = BorderLayout(8, 8)
            add(topPanel, BorderLayout.NORTH)
            add(SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(previewArea)).apply {
                border = EmptyBorder(0, 12, 0, 12)
            }, BorderLayout.CENTER)
            add(btnRow, BorderLayout.SOUTH)
        }
        dialog.minimumSize = Dimension(540, 320)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        updatePreview()
        dialog.isVisible = true
    }

    private fun deleteSelectedSingers() {
        val selected = selectedSingers()
        if (selected.isEmpty()) return
        val confirm = JOptionPane.showConfirmDialog(
            this,
            "確定要從資料庫刪除這 ${selected.size} 位歌手紀錄嗎？（歌曲與實體檔案皆會保留，僅解除歌手關聯）",
            "確認刪除歌手",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            var deleted = 0
            withContext(Dispatchers.IO) {
                for (s in selected) {
                    if (singerRepo.deleteById(s.id)) deleted++
                }
            }
            refresh()
            onSingersChanged()
            onToast("已刪除 $deleted 位歌手紀錄")
        }
    }

    private enum class SingerSortOption(val field: SingerSortField, val label: String) {
        STROKE_COUNT(SingerSortField.STROKE_COUNT, "筆畫數"),
        NAME(SingerSortField.NAME, "歌手名稱"),
        SONG_COUNT(SingerSortField.SONG_COUNT, "歌曲數量"),
        BOPOMOFO(SingerSortField.BOPOMOFO, "注音首碼");

        override fun toString(): String = label
    }

    companion object {
        private const val PAGE_SIZE = 50
    }
}
