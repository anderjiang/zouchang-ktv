package com.winktv.ui.songmgr

import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.ui.KtvTheme
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.Rectangle
import java.awt.RenderingHints
import javax.swing.SwingUtilities
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.border.EmptyBorder
import javax.swing.plaf.basic.BasicComboBoxUI
import javax.swing.plaf.basic.BasicComboPopup
import javax.swing.plaf.basic.BasicMenuItemUI
import javax.swing.plaf.basic.BasicTabbedPaneUI
import javax.swing.plaf.basic.ComboPopup
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * Modern SongMgr UI 共用樣式與資料模型（沿用 `KtvTheme` 深色舞台視覺風格）。
 */
object SongMgrUiTheme {

    fun wrapPanel(align: Int = FlowLayout.LEFT, hgap: Int = 8, vgap: Int = 4): JPanel =
        JPanel(WrapLayout(align, hgap, vgap)).apply { isOpaque = false }

    /** 將多列元件依序由上至下撐滿全寬靠左排列，避免 BoxLayout 置中縮排或高度快取裁切。 */
    fun verticalRowsPanel(vararg rows: Component, gap: Int = 4): JPanel = JPanel(GridBagLayout()).apply {
        isOpaque = false
        val gbc = GridBagConstraints().apply {
            gridx = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.WEST
        }
        rows.forEachIndexed { idx, row ->
            gbc.gridy = idx
            gbc.insets = Insets(0, 0, if (idx < rows.lastIndex) gap else 0, 0)
            add(row, gbc)
        }
    }

    /** 可隨容器寬度自動換行並回報正確多列高度的 FlowLayout，避免 1024×768 等窄螢幕工具列重疊。 */
    class WrapLayout(
        align: Int = LEFT,
        hgap: Int = 8,
        vgap: Int = 4
    ) : FlowLayout(align, hgap, vgap) {

        private var lastLaidOutWidth: Int = -1

        override fun layoutContainer(target: Container) {
            super.layoutContainer(target)
            val w = target.width
            if (w > 0 && w != lastLaidOutWidth) {
                lastLaidOutWidth = w
                SwingUtilities.invokeLater {
                    target.revalidate()
                    var p = target.parent
                    while (p != null) {
                        p.revalidate()
                        if (p is JComponent && p.parent == null) break
                        p = p.parent
                    }
                }
            }
        }

        override fun preferredLayoutSize(target: Container): Dimension = layoutSize(target, preferred = true)

        override fun minimumLayoutSize(target: Container): Dimension {
            val min = layoutSize(target, preferred = false)
            min.width -= (hgap + 1)
            return min
        }

        private fun layoutSize(target: Container, preferred: Boolean): Dimension {
            synchronized(target.treeLock) {
                var targetWidth = target.size.width
                var container: Container? = target
                while (targetWidth <= 0 && container?.parent != null) {
                    container = container.parent
                    targetWidth = container.size.width
                }
                if (targetWidth <= 0) {
                    targetWidth = Int.MAX_VALUE
                }

                val hgap = hgap
                val vgap = vgap
                val insets = target.insets
                val horizontalInsetsAndGap = insets.left + insets.right + hgap * 2
                val maxWidth = (targetWidth - horizontalInsetsAndGap).coerceAtLeast(120)

                val dim = Dimension(0, 0)
                var rowWidth = 0
                var rowHeight = 0

                val nmembers = target.componentCount
                for (i in 0 until nmembers) {
                    val m = target.getComponent(i)
                    if (!m.isVisible) continue
                    val d = if (preferred) m.preferredSize else m.minimumSize
                    if (rowWidth > 0 && rowWidth + d.width > maxWidth) {
                        addRow(dim, rowWidth, rowHeight)
                        rowWidth = 0
                        rowHeight = 0
                    }
                    if (rowWidth != 0) rowWidth += hgap
                    rowWidth += d.width
                    rowHeight = maxOf(rowHeight, d.height)
                }
                addRow(dim, rowWidth, rowHeight)

                dim.width += horizontalInsetsAndGap
                dim.height += insets.top + insets.bottom + vgap * 2

                val scrollPane = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, target)
                if (scrollPane != null && target.isValid) {
                    dim.width -= (hgap + 1)
                }
                return dim
            }
        }

        private fun addRow(dim: Dimension, rowWidth: Int, rowHeight: Int) {
            dim.width = maxOf(dim.width, rowWidth)
            if (dim.height > 0) dim.height += vgap
            dim.height += rowHeight
        }
    }

    val LANGUAGE_OPTIONS: Array<String> = arrayOf(
        "國語", "台語", "粵語", "英語", "日語", "韓語", "客語", "兒歌", "其他"
    )

    val SINGER_TYPE_OPTIONS: Array<String> = arrayOf(
        "男歌手", "女歌手", "團體", "合唱"
    )

    val VERSION_CATEGORY_OPTIONS: Array<String> = arrayOf(
        "", "原版", "演唱會", "DJ版", "伴奏版", "翻唱", "教唱", "組曲", "影視原聲"
    )

    val EXTENSION_FILTER_OPTIONS: Array<String> = arrayOf(
        "全部格式", "mp4", "mkv", "mpg", "avi", "dat", "vob", "ts", "wmv", "mp3"
    )

    fun styleTable(table: JTable) {
        table.font = KtvTheme.font(13)
        table.background = KtvTheme.C_SURFACE
        table.foreground = KtvTheme.C_TEXT
        table.selectionBackground = KtvTheme.C_PURPLE_FILL
        table.selectionForeground = Color.WHITE
        table.gridColor = Color(0x28, 0x42, 0x8C)
        table.rowHeight = 30
        table.showHorizontalLines = true
        table.showVerticalLines = false
        table.fillsViewportHeight = true
        table.autoCreateRowSorter = false

        table.tableHeader.apply {
            font = KtvTheme.font(12, bold = true)
            background = KtvTheme.C_BG_MID
            foreground = KtvTheme.C_CYAN
            preferredSize = Dimension(preferredSize.width, 34)
            reorderingAllowed = false
            defaultRenderer = object : DefaultTableCellRenderer() {
                override fun getTableCellRendererComponent(
                    t: JTable?,
                    value: Any?,
                    isSelected: Boolean,
                    hasFocus: Boolean,
                    row: Int,
                    column: Int
                ): Component {
                    val lbl = super.getTableCellRendererComponent(t, value, isSelected, hasFocus, row, column) as JLabel
                    lbl.isOpaque = true
                    lbl.background = KtvTheme.C_BG_MID
                    lbl.foreground = KtvTheme.C_CYAN
                    lbl.font = KtvTheme.font(12, bold = true)
                    lbl.horizontalAlignment = SwingConstants.LEFT
                    lbl.border = BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(0, 0, 1, 1, Color(0x28, 0x42, 0x8C)),
                        EmptyBorder(0, 8, 0, 8)
                    )
                    return lbl
                }
            }
        }
    }

    fun <T> styleComboBox(combo: JComboBox<T>): JComboBox<T> = combo.apply {
        isOpaque = true
        font = KtvTheme.font(13)
        background = KtvTheme.C_SURFACE
        foreground = KtvTheme.C_TEXT
        border = BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1)
        setUI(DarkComboBoxUI())
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean
            ): Component {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                c.isOpaque = true
                c.font = KtvTheme.font(13)
                c.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                c.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                c.border = EmptyBorder(4, 8, 4, 8)
                return c
            }
        }
    }

    fun styleCheckBox(check: JCheckBox): JCheckBox = check.apply {
        isOpaque = false
        font = KtvTheme.font(13)
        foreground = KtvTheme.C_TEXT
    }

    fun styleTabbedPane(tabs: JTabbedPane): JTabbedPane = tabs.apply {
        font = KtvTheme.font(14, bold = true)
        isOpaque = false
        background = KtvTheme.C_BG
        foreground = KtvTheme.C_TEXT
        setUI(DarkTabbedPaneUI())
    }

    private class DarkTabbedPaneUI : BasicTabbedPaneUI() {
        override fun installDefaults() {
            super.installDefaults()
            tabInsets = Insets(8, 16, 8, 16)
            selectedTabPadInsets = Insets(0, 0, 0, 0)
            tabAreaInsets = Insets(8, 12, 0, 12)
            contentBorderInsets = Insets(2, 0, 0, 0)
            tabRunOverlay = 0
        }

        override fun paintTabArea(g: Graphics, tabPlacement: Int, selectedIndex: Int) {
            val g2 = g.create() as Graphics2D
            val areaHeight = calculateTabAreaHeight(tabPlacement, runCount, maxTabHeight)
            g2.color = KtvTheme.C_BG
            g2.fillRect(0, 0, tabPane.width, areaHeight)
            g2.color = KtvTheme.C_BORDER
            g2.fillRect(0, (areaHeight - 1).coerceAtLeast(0), tabPane.width, 1)
            g2.dispose()
            super.paintTabArea(g, tabPlacement, selectedIndex)
        }

        override fun paintTabBackground(
            g: Graphics,
            tabPlacement: Int,
            tabIndex: Int,
            x: Int,
            y: Int,
            w: Int,
            h: Int,
            isSelected: Boolean
        ) {
            val g2 = g.create() as Graphics2D
            g2.clipRect(x, y, w, h)
            g2.color = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
            g2.fillRect(x, y, w, h)
            if (isSelected) {
                g2.color = KtvTheme.C_CYAN
                g2.fillRect(x, y + h - 3, w, 3)
            }
            g2.dispose()
        }

        override fun paintTabBorder(
            g: Graphics,
            tabPlacement: Int,
            tabIndex: Int,
            x: Int,
            y: Int,
            w: Int,
            h: Int,
            isSelected: Boolean
        ) {
            val g2 = g.create() as Graphics2D
            g2.clipRect(x, y, w, h)
            g2.color = if (isSelected) KtvTheme.C_PURPLE_GLOW else KtvTheme.C_BORDER
            g2.drawRect(x, y, w - 1, h - 1)
            g2.dispose()
        }

        override fun paintText(
            g: Graphics,
            tabPlacement: Int,
            font: Font,
            metrics: FontMetrics,
            tabIndex: Int,
            title: String,
            textRect: Rectangle,
            isSelected: Boolean
        ) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.font = font
            g2.color = when {
                !tabPane.isEnabled || !tabPane.isEnabledAt(tabIndex) -> KtvTheme.C_MUTED
                isSelected -> Color.WHITE
                else -> Color(0xDC, 0xE6, 0xFA)
            }
            g2.drawString(title, textRect.x, textRect.y + metrics.ascent)
            g2.dispose()
        }

        override fun paintContentBorder(g: Graphics, tabPlacement: Int, selectedIndex: Int) {
            val top = calculateTabAreaHeight(tabPlacement, runCount, maxTabHeight)
            g.color = KtvTheme.C_BORDER
            g.fillRect(0, (top - 2).coerceAtLeast(0), tabPane.width, 2)
        }

        override fun paintFocusIndicator(
            g: Graphics,
            tabPlacement: Int,
            rects: Array<Rectangle>,
            tabIndex: Int,
            iconRect: Rectangle,
            textRect: Rectangle,
            isSelected: Boolean
        ) {
            // 不繪製原生虛線焦點框
        }

        override fun getTabLabelShiftX(tabPlacement: Int, tabIndex: Int, isSelected: Boolean): Int = 0

        override fun getTabLabelShiftY(tabPlacement: Int, tabIndex: Int, isSelected: Boolean): Int = 0
    }

    private class DarkComboBoxUI : BasicComboBoxUI() {
        override fun createArrowButton(): JButton = object : JButton() {
            init {
                isBorderPainted = false
                isContentAreaFilled = false
                isFocusPainted = false
                isOpaque = false
                preferredSize = Dimension(24, 24)
            }

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = when {
                    !isEnabled -> KtvTheme.C_SURFACE
                    model.isPressed || model.isRollover -> KtvTheme.C_PURPLE_FILL
                    else -> KtvTheme.C_CARD_SOLID
                }
                g2.fillRect(0, 0, width, height)
                g2.color = KtvTheme.C_BORDER
                g2.drawLine(0, 0, 0, height - 1)

                val cx = width / 2
                val cy = height / 2
                val xs = intArrayOf(cx - 4, cx + 4, cx)
                val ys = intArrayOf(cy - 2, cy - 2, cy + 3)
                g2.color = if (isEnabled) KtvTheme.C_CYAN else KtvTheme.C_MUTED
                g2.fillPolygon(xs, ys, 3)
                g2.dispose()
            }
        }

        override fun paintCurrentValueBackground(g: Graphics, bounds: Rectangle, hasFocus: Boolean) {
            g.color = if (hasFocus) KtvTheme.C_BG_MID else KtvTheme.C_SURFACE
            g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height)
        }

        override fun paintCurrentValue(g: Graphics, bounds: Rectangle, hasFocus: Boolean) {
            val renderer = comboBox.renderer
            val c = renderer.getListCellRendererComponent(listBox, comboBox.selectedItem, -1, false, false)
            c.font = comboBox.font
            c.background = if (hasFocus) KtvTheme.C_BG_MID else KtvTheme.C_SURFACE
            c.foreground = if (comboBox.isEnabled) KtvTheme.C_TEXT else KtvTheme.C_MUTED
            (c as? JComponent)?.isOpaque = true
            val shouldValidate = c is JPanel
            currentValuePane.paintComponent(g, c, comboBox, bounds.x, bounds.y, bounds.width, bounds.height, shouldValidate)
        }

        override fun createPopup(): ComboPopup = object : BasicComboPopup(comboBox) {
            override fun configurePopup() {
                super.configurePopup()
                border = BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1)
                background = KtvTheme.C_SURFACE
            }

            override fun configureList() {
                super.configureList()
                list.background = KtvTheme.C_SURFACE
                list.foreground = KtvTheme.C_TEXT
                list.selectionBackground = KtvTheme.C_PURPLE_FILL
                list.selectionForeground = Color.WHITE
            }
        }

        override fun configureEditor() {
            super.configureEditor()
            (editor as? JTextField)?.apply {
                background = KtvTheme.C_SURFACE
                foreground = KtvTheme.C_TEXT
                caretColor = KtvTheme.C_CYAN
                selectionColor = KtvTheme.C_PURPLE
                selectedTextColor = Color.WHITE
                border = EmptyBorder(2, 8, 2, 6)
                font = KtvTheme.font(13)
                isOpaque = true
            }
        }
    }

    fun styleScrollPaneWithBorder(scroll: JScrollPane): JScrollPane = KtvTheme.styleScrollPane(scroll).apply {
        border = BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1, true)
        viewport.background = KtvTheme.C_SURFACE
    }

    fun createDarkPopupMenu(): JPopupMenu = JPopupMenu().apply {
        isOpaque = true
        background = KtvTheme.C_SURFACE
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1),
            EmptyBorder(4, 2, 4, 2)
        )
    }

    fun createDarkMenuItem(text: String, onClick: () -> Unit): JMenuItem = JMenuItem(text).apply {
        isOpaque = true
        font = KtvTheme.font(13)
        background = KtvTheme.C_SURFACE
        foreground = KtvTheme.C_TEXT
        border = EmptyBorder(6, 14, 6, 18)
        setUI(object : BasicMenuItemUI() {
            override fun installDefaults() {
                super.installDefaults()
                selectionBackground = KtvTheme.C_PURPLE_FILL
                selectionForeground = Color.WHITE
                acceleratorForeground = KtvTheme.C_MUTED
                acceleratorSelectionForeground = Color.WHITE
            }
        })
        addActionListener { onClick() }
    }

    fun darkCellRenderer(): DefaultTableCellRenderer = object : DefaultTableCellRenderer() {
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
            if (!isSelected) {
                comp.background = if (row % 2 == 0) KtvTheme.C_SURFACE else Color(0x0E, 0x1B, 0x47)
                comp.foreground = KtvTheme.C_TEXT
            } else {
                comp.background = KtvTheme.C_PURPLE_FILL
                comp.foreground = Color.WHITE
            }
            return comp
        }
    }
}

/** 歌庫查詢與批次管理表格模型（支援多選與 Headless 測試）。 */
class SongLibraryTableModel : AbstractTableModel() {
    private val columns = arrayOf(
        "編號", "歌名", "歌手", "語系", "歌手類別", "分類/版本",
        "伴唱聲道", "格式", "音量", "點播", "檔案路徑"
    )
    private var rows: List<ManagedSong> = emptyList()

    fun setSongs(songs: List<ManagedSong>) {
        rows = songs.toList()
        fireTableDataChanged()
    }

    fun allSongs(): List<ManagedSong> = rows

    fun songAt(modelRow: Int): ManagedSong? = rows.getOrNull(modelRow)

    fun songsAt(modelRows: IntArray): List<ManagedSong> =
        buildList { for (r in modelRows) rows.getOrNull(r)?.let(::add) }

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = columns.size
    override fun getColumnName(column: Int): String = columns[column]
    override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = false

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val s = rows[rowIndex]
        return when (columnIndex) {
            0 -> s.songCode ?: "—"
            1 -> s.title
            2 -> s.singerDisplay
            3 -> s.language ?: "—"
            4 -> s.singerType ?: "—"
            5 -> s.versionCategory ?: "—"
            6 -> if (s.vocalTrack == VocalTrackSetting.UNSPECIFIED) "未指定" else s.vocalTrack.displayLabel
            7 -> s.fileFormat.uppercase()
            8 -> if (s.volumeOffset > 0) "+${s.volumeOffset}" else s.volumeOffset.toString()
            9 -> s.playCount.toString()
            10 -> s.filePath
            else -> ""
        }
    }
}

/** 歌手管理表格模型（支援多選與別名展示）。 */
class SingerTableModel : AbstractTableModel() {
    private val columns = arrayOf(
        "歌手名稱", "別名 / 簡體對應", "類別", "筆畫數", "注音首碼", "歌曲數"
    )
    private var rows: List<ManagedSinger> = emptyList()

    fun setSingers(singers: List<ManagedSinger>) {
        rows = singers.toList()
        fireTableDataChanged()
    }

    fun allSingers(): List<ManagedSinger> = rows

    fun singerAt(modelRow: Int): ManagedSinger? = rows.getOrNull(modelRow)

    fun singersAt(modelRows: IntArray): List<ManagedSinger> =
        buildList { for (r in modelRows) rows.getOrNull(r)?.let(::add) }

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = columns.size
    override fun getColumnName(column: Int): String = columns[column]
    override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = false

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val a = rows[rowIndex]
        return when (columnIndex) {
            0 -> a.name
            1 -> if (a.aliases.isEmpty()) "—" else a.aliases.joinToString(" | ")
            2 -> a.type ?: "—"
            3 -> if (a.strokeCount > 0) a.strokeCount.toString() else "—"
            4 -> a.bopomofoInitial.ifBlank { "—" }
            5 -> a.songCount.toString()
            else -> ""
        }
    }
}
