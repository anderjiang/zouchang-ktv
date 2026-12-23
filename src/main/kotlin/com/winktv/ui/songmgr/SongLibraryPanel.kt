package com.winktv.ui.songmgr

import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.songmgr.model.BatchSongPatch
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.PatchValue
import com.winktv.domain.songmgr.model.SongAnomalyFilter
import com.winktv.domain.songmgr.model.SongQueryFilter
import com.winktv.domain.songmgr.model.SongSortField
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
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
import javax.swing.BoxLayout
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
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/**
 * Phase 2 — 歌庫查詢與批次管理：
 * 支援依編號、歌名、歌手、語系、副檔名、分類與缺欄位條件分頁篩選，
 * 並支援多選歌曲批次修改（語系／歌手類別／版本分類／聲道／音量微調）與單筆編輯。
 */
class SongLibraryPanel(
    private val songRepo: SongMgrSongRepository,
    private val uiScope: CoroutineScope,
    private val onLibraryChanged: () -> Unit,
    private val onToast: (String) -> Unit
) : JPanel(BorderLayout(10, 10)) {

    private val tableModel = SongLibraryTableModel()
    private val table = JTable(tableModel)

    // 篩選控制項
    private val keywordField = KtvTheme.textField("搜尋歌名、編號、歌手、別名或拼音…", 13).apply {
        preferredSize = Dimension(210, 32)
    }
    private val songCodeField = KtvTheme.textField("編號", 13).apply { preferredSize = Dimension(90, 32) }
    private val singerField = KtvTheme.textField("歌手", 13).apply { preferredSize = Dimension(120, 32) }
    private val languageCombo = SongMgrUiTheme.styleComboBox(
        JComboBox(arrayOf("全部語系") + SongMgrUiTheme.LANGUAGE_OPTIONS)
    )
    private val formatCombo = SongMgrUiTheme.styleComboBox(
        JComboBox(SongMgrUiTheme.EXTENSION_FILTER_OPTIONS)
    )
    private val versionField = KtvTheme.textField("分類/版本", 13).apply { preferredSize = Dimension(100, 32) }
    private val sortCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongSortOption.entries.toTypedArray()))
    private val descendingCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("降冪", false))
    private val anomalyCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongAnomalyFilter.entries.toTypedArray())).apply {
        preferredSize = Dimension(240, 30)
    }

    // 分頁與操作按鈕
    private var currentPage = 1
    private var totalPages = 0
    private var totalCount = 0
    private val pageSizeCombo = SongMgrUiTheme.styleComboBox(JComboBox(arrayOf(50, 100, 200)))
    private val pageInfoLabel = KtvTheme.label("共 0 首", 13, KtvTheme.C_CYAN, true)
    private val prevPageBtn = KtvButton("◀ 上一頁", fontSize = 12)
    private val nextPageBtn = KtvButton("下一頁 ▶", fontSize = 12)

    private val editSingleBtn = KtvButton("編輯單筆…", fontSize = 12).apply { isEnabled = false }
    private val batchUpdateBtn = KtvButton("批次修改所選…", primary = true, fontSize = 12).apply { isEnabled = false }
    private val deleteSelectedBtn = KtvButton("刪除所選紀錄…", danger = true, fontSize = 12).apply { isEnabled = false }

    private val previewPanel = SongPreviewPlayerPanel(
        songRepo = songRepo,
        uiScope = uiScope,
        onSongVocalSaved = {
            refresh()
            onLibraryChanged()
        },
        onToast = onToast
    )

    init {
        isOpaque = false
        border = EmptyBorder(10, 12, 10, 12)

        val splitPane = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, buildTablePane(), previewPanel).apply {
            isOpaque = false
            border = null
            resizeWeight = 0.68
            dividerSize = 8
            isContinuousLayout = true
        }

        add(buildFilterBar(), BorderLayout.NORTH)
        add(splitPane, BorderLayout.CENTER)
        add(buildBottomBar(), BorderLayout.SOUTH)

        installListeners()
        refresh()
    }

    fun dispose() {
        previewPanel.dispose()
    }

    fun refresh(resetPage: Boolean = false) {
        if (resetPage) currentPage = 1
        val filter = buildCurrentFilter()
        val pageSize = (pageSizeCombo.selectedItem as? Int) ?: 50

        uiScope.launch {
            var result = withContext(Dispatchers.IO) {
                songRepo.queryPage(filter = filter, page = currentPage, pageSize = pageSize)
            }
            if (currentPage > result.totalPages && result.totalPages > 0) {
                currentPage = result.totalPages
                result = withContext(Dispatchers.IO) {
                    songRepo.queryPage(filter = filter, page = currentPage, pageSize = pageSize)
                }
            }
            totalCount = result.totalCount
            totalPages = result.totalPages
            tableModel.setSongs(result.items)
            updatePaginationUi()
            updateSelectionButtons()
        }
    }

    private fun buildFilterBar(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout()
        border = EmptyBorder(8, 12, 8, 12)

        val row1 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            add(KtvTheme.label("關鍵字：", 12, KtvTheme.C_MUTED))
            add(keywordField)
            add(KtvTheme.label("編號：", 12, KtvTheme.C_MUTED))
            add(songCodeField)
            add(KtvTheme.label("歌手：", 12, KtvTheme.C_MUTED))
            add(singerField)
            add(KtvTheme.label("語系：", 12, KtvTheme.C_MUTED))
            add(languageCombo)
            add(KtvTheme.label("副檔名：", 12, KtvTheme.C_MUTED))
            add(formatCombo)
        }

        val row2 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            add(KtvTheme.label("分類/版本：", 12, KtvTheme.C_MUTED))
            add(versionField)
            add(KtvTheme.label("排序：", 12, KtvTheme.C_MUTED))
            add(sortCombo)
            add(descendingCheck)
            add(KtvTheme.label("異常/重複：", 12, KtvTheme.C_MUTED))
            add(anomalyCombo)
            add(KtvButton("查詢", primary = true, fontSize = 12).apply { addActionListener { refresh(resetPage = true) } })
            add(KtvButton("重設條件", fontSize = 12).apply { addActionListener { resetFilters() } })
        }

        add(SongMgrUiTheme.verticalRowsPanel(row1, row2, gap = 2), BorderLayout.CENTER)
    }

    private fun buildTablePane(): JScrollPane {
        SongMgrUiTheme.styleTable(table)
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        table.autoResizeMode = JTable.AUTO_RESIZE_OFF

        val widths = intArrayOf(75, 200, 150, 70, 85, 95, 160, 65, 60, 60, 320)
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

        editSingleBtn.addActionListener { openEditSingleDialog() }
        batchUpdateBtn.addActionListener { openBatchUpdateDialog() }
        deleteSelectedBtn.addActionListener { deleteSelectedSongs() }
        add(editSingleBtn)
        add(batchUpdateBtn)
        add(deleteSelectedBtn)

        add(KtvTheme.label("│ 每頁：", 12, KtvTheme.C_MUTED))
        add(pageSizeCombo)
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
        val enterSearch = { refresh(resetPage = true) }
        keywordField.addActionListener { enterSearch() }
        songCodeField.addActionListener { enterSearch() }
        singerField.addActionListener { enterSearch() }
        versionField.addActionListener { enterSearch() }

        languageCombo.addActionListener { refresh(resetPage = true) }
        formatCombo.addActionListener { refresh(resetPage = true) }
        sortCombo.addActionListener { refresh(resetPage = true) }
        descendingCheck.addActionListener { refresh(resetPage = true) }
        anomalyCombo.addActionListener { refresh(resetPage = true) }
        pageSizeCombo.addActionListener { refresh(resetPage = true) }

        table.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) updateSelectionButtons()
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && table.selectedRow >= 0) {
                    openEditSingleDialog()
                }
            }
        })
        DesktopFileActions.installTableContextMenu(table) { modelRow ->
            val song = tableModel.songAt(modelRow) ?: return@installTableContextMenu null
            SongMgrUiTheme.createDarkPopupMenu().apply {
                add(SongMgrUiTheme.createDarkMenuItem("開啟檔案所在資料夾") {
                    val res = DesktopFileActions.openInFileExplorer(song.filePath)
                    res.onSuccess { onToast(it) }.onFailure { onToast(it.message ?: "開啟資料夾失敗") }
                })
                val firstSinger = song.singers.firstOrNull()?.takeIf { it.isNotBlank() && it != "未知" }
                if (firstSinger != null) {
                    add(SongMgrUiTheme.createDarkMenuItem("查詢歌手「$firstSinger」所有歌曲") {
                        singerField.text = firstSinger
                        anomalyCombo.selectedItem = SongAnomalyFilter.ALL
                        refresh(resetPage = true)
                    })
                }
                add(SongMgrUiTheme.createDarkMenuItem("編輯此歌曲資訊…") { openEditSingleDialog() })
                add(SongMgrUiTheme.createDarkMenuItem("複製檔案路徑") {
                    if (DesktopFileActions.copyToClipboard(song.filePath)) {
                        onToast("已複製路徑：${song.filePath}")
                    }
                })
            }
        }
    }

    private fun buildCurrentFilter(): SongQueryFilter {
        val langSel = languageCombo.selectedItem?.toString()
        val formatSel = formatCombo.selectedItem?.toString()
        val sortOpt = (sortCombo.selectedItem as? SongSortOption) ?: SongSortOption.SONG_CODE
        val anomaly = (anomalyCombo.selectedItem as? SongAnomalyFilter) ?: SongAnomalyFilter.ALL
        return SongQueryFilter(
            keyword = keywordField.text.trim(),
            songCode = songCodeField.text.trim().ifEmpty { null },
            language = langSel?.takeIf { it != "全部語系" },
            singerName = singerField.text.trim().ifEmpty { null },
            fileFormat = formatSel?.takeIf { it != "全部格式" },
            versionCategory = versionField.text.trim().ifEmpty { null },
            anomalyFilter = anomaly,
            sortBy = sortOpt.field,
            ascending = !descendingCheck.isSelected
        )
    }

    private fun resetFilters() {
        keywordField.text = ""
        songCodeField.text = ""
        singerField.text = ""
        versionField.text = ""
        languageCombo.selectedIndex = 0
        formatCombo.selectedIndex = 0
        sortCombo.selectedIndex = 0
        descendingCheck.isSelected = false
        anomalyCombo.selectedItem = SongAnomalyFilter.ALL
        refresh(resetPage = true)
    }

    private fun selectedSongs(): List<ManagedSong> {
        val modelRows = table.selectedRows.map { table.convertRowIndexToModel(it) }.toIntArray()
        return tableModel.songsAt(modelRows)
    }

    private fun updateSelectionButtons() {
        val selected = selectedSongs()
        val count = selected.size
        editSingleBtn.isEnabled = count == 1
        batchUpdateBtn.isEnabled = count >= 1
        batchUpdateBtn.text = if (count > 0) "批次修改所選 ($count 首)…" else "批次修改所選…"
        deleteSelectedBtn.isEnabled = count >= 1
        previewPanel.selectSong(if (count == 1) selected.firstOrNull() else selected.firstOrNull())
    }

    private fun updatePaginationUi() {
        val displayPage = if (totalPages == 0) 0 else currentPage
        pageInfoLabel.text = "第 $displayPage / $totalPages 頁（共 $totalCount 首）"
        prevPageBtn.isEnabled = currentPage > 1
        nextPageBtn.isEnabled = currentPage < totalPages
    }

    private fun openEditSingleDialog() {
        val song = selectedSongs().firstOrNull() ?: return
        val owner: Window? = SwingUtilities.getWindowAncestor(this)
        val dialog = JDialog(owner, "編輯歌曲資訊 — ${song.title}", Dialog.ModalityType.APPLICATION_MODAL)

        val codeField = KtvTheme.textField().apply { text = song.songCode.orEmpty() }
        val titleField = KtvTheme.textField().apply { text = song.title }
        val singerEditField = KtvTheme.textField().apply { text = song.singers.joinToString(" & ") }
        val langCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.LANGUAGE_OPTIONS)).apply {
            isEditable = true
            selectedItem = song.language.orEmpty()
        }
        val typeCombo = SongMgrUiTheme.styleComboBox(JComboBox(arrayOf("") + SongMgrUiTheme.SINGER_TYPE_OPTIONS)).apply {
            isEditable = true
            selectedItem = song.singerType.orEmpty()
        }
        val verCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.VERSION_CATEGORY_OPTIONS)).apply {
            isEditable = true
            selectedItem = song.versionCategory.orEmpty()
        }
        val vocalCombo = createVocalCombo(song.vocalTrack)
        val volSpinner = JSpinner(SpinnerNumberModel(song.volumeOffset.coerceIn(-20, 20), -20, 20, 1))
        val playCountSpinner = JSpinner(
            SpinnerNumberModel(song.playCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), 0, Int.MAX_VALUE, 1)
        )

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
            addRow(0, "歌曲編號：", codeField)
            addRow(1, "歌名：", titleField)
            addRow(2, "歌手（多歌手以 & 分隔）：", singerEditField)
            addRow(3, "語系：", langCombo)
            addRow(4, "歌手類別：", typeCombo)
            addRow(5, "歌曲分類/版本：", verCombo)
            addRow(6, "伴唱聲道/音軌：", vocalCombo)
            addRow(7, "音量微調 (-20 ~ +20)：", volSpinner)
            addRow(8, "點播次數：", playCountSpinner)
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = false
            add(KtvButton("取消", fontSize = 12).apply { addActionListener { dialog.dispose() } })
            add(KtvButton("儲存變更", primary = true, fontSize = 12).apply {
                addActionListener {
                    val newTitle = titleField.text.trim()
                    if (newTitle.isEmpty()) {
                        JOptionPane.showMessageDialog(dialog, "歌名不可空白。", "欄位驗證", JOptionPane.WARNING_MESSAGE)
                        return@addActionListener
                    }
                    val newPlayCount = ((playCountSpinner.value as? Number)?.toLong() ?: song.playCount).coerceAtLeast(0L)
                    val newVocal = (vocalCombo.selectedItem as? VocalTrackSetting) ?: VocalTrackSetting.UNSPECIFIED
                    val titleChanged = newTitle != song.title
                    val updated = song.copy(
                        songCode = codeField.text.trim().ifEmpty { null },
                        title = newTitle,
                        singers = TagNormalizer.splitSingers(singerEditField.text),
                        language = langCombo.editor.item?.toString()?.trim()?.ifEmpty { null },
                        singerType = typeCombo.editor.item?.toString()?.trim()?.ifEmpty { null },
                        versionCategory = verCombo.editor.item?.toString()?.trim()?.ifEmpty { null },
                        vocalTrack = newVocal,
                        channelMapSource = if (newVocal != song.vocalTrack) ChannelMapSource.MANUAL else song.channelMapSource,
                        volumeOffset = (volSpinner.value as? Int) ?: 0,
                        playCount = newPlayCount,
                        wordCount = if (titleChanged) 0 else song.wordCount,
                        pinyinInitial = if (titleChanged) "" else song.pinyinInitial,
                        bopomofoInitial = if (titleChanged) "" else song.bopomofoInitial
                    )
                    dialog.dispose()
                    uiScope.launch {
                        withContext(Dispatchers.IO) {
                            songRepo.upsert(updated, updatePlayCountOnConflict = true)
                        }
                        refresh()
                        onLibraryChanged()
                        onToast("已儲存歌曲「${updated.title}」")
                    }
                }
            })
        }

        dialog.contentPane = KtvGradientPanel().apply {
            layout = BorderLayout()
            add(form, BorderLayout.CENTER)
            add(btnRow, BorderLayout.SOUTH)
        }
        dialog.minimumSize = Dimension(520, 460)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }

    private fun openBatchUpdateDialog() {
        val selected = selectedSongs()
        if (selected.isEmpty()) return

        val owner: Window? = SwingUtilities.getWindowAncestor(this)
        val dialog = JDialog(owner, "批次修改所選歌曲（共 ${selected.size} 首）", Dialog.ModalityType.APPLICATION_MODAL)

        val chkLang = SongMgrUiTheme.styleCheckBox(JCheckBox("套用語系：", false))
        val langCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.LANGUAGE_OPTIONS)).apply { isEditable = true }

        val chkType = SongMgrUiTheme.styleCheckBox(JCheckBox("套用歌手類別：", false))
        val typeCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.SINGER_TYPE_OPTIONS)).apply { isEditable = true }

        val chkVersion = SongMgrUiTheme.styleCheckBox(JCheckBox("套用歌曲分類/版本：", false))
        val verCombo = SongMgrUiTheme.styleComboBox(JComboBox(SongMgrUiTheme.VERSION_CATEGORY_OPTIONS)).apply { isEditable = true }

        val chkVocal = SongMgrUiTheme.styleCheckBox(JCheckBox("套用伴唱聲道/音軌：", false))
        val vocalCombo = createVocalCombo(VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL)

        val chkVol = SongMgrUiTheme.styleCheckBox(JCheckBox("套用音量微調：", false))
        val volSpinner = JSpinner(SpinnerNumberModel(0, -20, 20, 1))

        val chkPlayCount = SongMgrUiTheme.styleCheckBox(JCheckBox("套用點播次數：", false))
        val playCountSpinner = JSpinner(SpinnerNumberModel(0, 0, Int.MAX_VALUE, 1))

        val form = JPanel(GridBagLayout()).apply {
            isOpaque = false
            border = EmptyBorder(16, 18, 12, 18)
            val gbc = GridBagConstraints().apply {
                insets = Insets(6, 6, 6, 6)
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.WEST
            }
            fun addPatchRow(row: Int, check: JCheckBox, comp: Component) {
                gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0.0
                add(check, gbc)
                gbc.gridx = 1; gbc.weightx = 1.0
                add(comp, gbc)
            }
            addPatchRow(0, chkLang, langCombo)
            addPatchRow(1, chkType, typeCombo)
            addPatchRow(2, chkVersion, verCombo)
            addPatchRow(3, chkVocal, vocalCombo)
            addPatchRow(4, chkVol, volSpinner)
            addPatchRow(5, chkPlayCount, playCountSpinner)
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = false
            add(KtvButton("取消", fontSize = 12).apply { addActionListener { dialog.dispose() } })
            add(KtvButton("套用批次修改", primary = true, fontSize = 12).apply {
                addActionListener {
                    if (!chkLang.isSelected && !chkType.isSelected && !chkVersion.isSelected && !chkVocal.isSelected && !chkVol.isSelected && !chkPlayCount.isSelected) {
                        JOptionPane.showMessageDialog(dialog, "請至少勾選一項要批次修改的欄位。", "提示", JOptionPane.INFORMATION_MESSAGE)
                        return@addActionListener
                    }
                    val confirm = JOptionPane.showConfirmDialog(
                        dialog,
                        "確定要對已選取的 ${selected.size} 首歌曲套用批次修改嗎？",
                        "確認批次修改",
                        JOptionPane.YES_NO_OPTION
                    )
                    if (confirm != JOptionPane.YES_OPTION) return@addActionListener

                    val patch = BatchSongPatch(
                        language = if (chkLang.isSelected) {
                            PatchValue.Set(langCombo.editor.item?.toString()?.trim()?.ifEmpty { null })
                        } else PatchValue.Unchanged,
                        singerType = if (chkType.isSelected) {
                            PatchValue.Set(typeCombo.editor.item?.toString()?.trim()?.ifEmpty { null })
                        } else PatchValue.Unchanged,
                        versionCategory = if (chkVersion.isSelected) {
                            PatchValue.Set(verCombo.editor.item?.toString()?.trim()?.ifEmpty { null })
                        } else PatchValue.Unchanged,
                        vocalTrack = if (chkVocal.isSelected) {
                            PatchValue.Set((vocalCombo.selectedItem as? VocalTrackSetting) ?: VocalTrackSetting.UNSPECIFIED)
                        } else PatchValue.Unchanged,
                        volumeOffset = if (chkVol.isSelected) {
                            PatchValue.Set((volSpinner.value as? Int) ?: 0)
                        } else PatchValue.Unchanged,
                        playCount = if (chkPlayCount.isSelected) {
                            PatchValue.Set(((playCountSpinner.value as? Number)?.toLong() ?: 0L).coerceAtLeast(0L))
                        } else PatchValue.Unchanged
                    )
                    val ids = selected.map { it.id }
                    dialog.dispose()
                    uiScope.launch {
                        val updated = withContext(Dispatchers.IO) { songRepo.batchUpdate(ids, patch) }
                        refresh()
                        onLibraryChanged()
                        onToast("已完成批次修改：共更新 $updated 首歌曲")
                    }
                }
            })
        }

        dialog.contentPane = KtvGradientPanel().apply {
            layout = BorderLayout()
            add(KtvTheme.label("  僅會更新您勾選啟用的欄位，未勾選欄位將維持原值：", 13, KtvTheme.C_CYAN, true).apply {
                border = EmptyBorder(12, 12, 0, 12)
            }, BorderLayout.NORTH)
            add(form, BorderLayout.CENTER)
            add(btnRow, BorderLayout.SOUTH)
        }
        dialog.minimumSize = Dimension(500, 340)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }

    private fun deleteSelectedSongs() {
        val selected = selectedSongs()
        if (selected.isEmpty()) return
        val confirm = JOptionPane.showConfirmDialog(
            this,
            "確定要移除這 ${selected.size} 筆歌曲的資料庫紀錄嗎？\n（注意：僅移除資料庫索引，硬碟內的影音實體檔案將完整保留不會刪除）",
            "確認移除資料庫紀錄",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                songRepo.deleteByIds(selected.map { it.id }, cleanOrphanArtists = true)
            }
            refresh()
            onLibraryChanged()
            onToast("已從資料庫移除 $deleted 筆歌曲紀錄（實體檔案已保留）")
        }
    }

    private fun createVocalCombo(initial: VocalTrackSetting): JComboBox<VocalTrackSetting> =
        SongMgrUiTheme.styleComboBox(JComboBox(VocalTrackSetting.entries.toTypedArray())).apply {
            selectedItem = initial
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

    private enum class SongSortOption(val field: SongSortField, val label: String) {
        SONG_CODE(SongSortField.SONG_CODE, "歌曲編號"),
        TITLE(SongSortField.TITLE, "歌名"),
        CREATED_AT(SongSortField.CREATED_AT, "入庫時間"),
        PLAY_COUNT(SongSortField.PLAY_COUNT, "點播次數"),
        LANGUAGE(SongSortField.LANGUAGE, "語系"),
        FILE_FORMAT(SongSortField.FILE_FORMAT, "副檔名");

        override fun toString(): String = label
    }
}
