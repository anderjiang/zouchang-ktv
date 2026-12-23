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
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.ui.KtvTheme
import com.winktv.ui.songmgr.AddSongWorkspacePanel
import com.winktv.ui.songmgr.ImportPreviewTableModel
import com.winktv.ui.songmgr.SingerTableModel
import com.winktv.ui.songmgr.SongLibraryTableModel
import com.winktv.ui.songmgr.SongMgrUiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.DefaultListCellRenderer
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import javax.swing.UIManager
import javax.swing.plaf.basic.BasicComboBoxUI
import javax.swing.plaf.basic.BasicTabbedPaneUI

class SongMgrUiModelsTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun importPreviewTableModelHighlightsMissingFieldsAllowsInlineEditAndExecutesImport() = runBlocking {
        val dbFile = tempFolder.newFile("ui_model.db")
        val srcDir = tempFolder.newFolder("Songs")
        val libRoot = tempFolder.newFolder("ui_lib")

        val missingLangFile = File(srcDir, "林俊傑 - 江南.mp4").apply { writeText("jj-video") }
        val unknownFile = File(srcDir, "神秘老歌.mpg").apply { writeText("mystery-video") }
        val badExtFile = File(srcDir, "notes.txt").apply { writeText("not-video") }

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(songRepo))
            val settings = SongMgrSettings(
                libraryRootPath = libRoot.absolutePath,
                addSongMode = AddSongMode.AUTO_COPY,
                targetFolderTemplate = "{language}/{singer}",
                targetFileNameTemplate = "{code}_{singer}_{title}"
            )

            val plan = processor.planImport(
                sources = listOf(missingLangFile, unknownFile, badExtFile),
                settings = settings,
                modeOverride = AddSongMode.AUTO_COPY,
                conflictResolution = ConflictResolution.SKIP
            )

            val model = ImportPreviewTableModel()
            var editedCallbackCount = 0
            model.onItemEdited = { _, _ -> editedCallbackCount++ }
            model.setPlan(plan)

            assertEquals(3, model.rowCount)
            // 林俊傑 - 江南：缺語系，可編輯
            val jjRow = (0 until model.rowCount).first { model.rowAt(it)!!.item.sourceFile.name == "林俊傑 - 江南.mp4" }
            assertFalse(model.isCellMissing(jjRow, ImportPreviewTableModel.COL_TITLE))
            assertFalse(model.isCellMissing(jjRow, ImportPreviewTableModel.COL_SINGER))
            assertTrue(model.isCellMissing(jjRow, ImportPreviewTableModel.COL_LANGUAGE))
            assertTrue(model.rowAt(jjRow)!!.selected)

            // 神秘老歌：缺歌手與缺語系
            val unkRow = (0 until model.rowCount).first { model.rowAt(it)!!.item.sourceFile.name == "神秘老歌.mpg" }
            assertTrue(model.isCellMissing(unkRow, ImportPreviewTableModel.COL_SINGER))
            assertTrue(model.isCellMissing(unkRow, ImportPreviewTableModel.COL_LANGUAGE))

            // notes.txt：不支援副檔名，預設不勾選且不可勾選
            val badRow = (0 until model.rowCount).first { model.rowAt(it)!!.item.sourceFile.name == "notes.txt" }
            assertFalse(model.rowAt(badRow)!!.selected)
            assertFalse(model.isCellEditable(badRow, ImportPreviewTableModel.COL_CHECK))

            // 在表格內直接修正「林俊傑 - 江南」的語系、分類與聲道，並取消勾選「神秘老歌」
            model.setValueAt("國語", jjRow, ImportPreviewTableModel.COL_LANGUAGE)
            model.setValueAt("原版", jjRow, ImportPreviewTableModel.COL_VERSION)
            model.setValueAt(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, jjRow, ImportPreviewTableModel.COL_VOCAL)
            model.setValueAt(false, unkRow, ImportPreviewTableModel.COL_CHECK)

            assertEquals(3, editedCallbackCount)
            assertFalse(model.isCellMissing(jjRow, ImportPreviewTableModel.COL_LANGUAGE))
            assertEquals(ImportItemStatus.READY, model.rowAt(jjRow)!!.item.status)

            // 重算目標路徑後建立執行計畫並入庫
            val updatedItem = processor.recomputeTargetForItem(model.rowAt(jjRow)!!.item, settings)
            model.updateItem(jjRow, updatedItem)

            val execPlan = model.buildExecutablePlan(AddSongMode.AUTO_COPY)
            assertEquals(1, execPlan.items.size)

            val report = processor.executeImport(execPlan)
            assertEquals(1, report.succeededCount)

            val saved = songRepo.findByPath(File(libRoot, "國語/林俊傑/${updatedItem.assignedSongCode}_林俊傑_江南.mp4").canonicalPath)
            assertNotNull(saved)
            assertEquals("國語", saved!!.language)
            assertEquals("原版", saved.versionCategory)
            assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, saved.vocalTrack)
        }
    }

    @Test
    fun songLibraryAndSingerTableModelsFormatAndSelectCorrectly() {
        val songModel = SongLibraryTableModel()
        val songs = listOf(
            ManagedSong(
                id = "s1",
                songCode = "10001",
                title = "晴天",
                singers = listOf("周杰倫"),
                language = "國語",
                singerType = "男歌手",
                versionCategory = "原版",
                vocalTrack = VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL,
                filePath = "D:\\KTV\\10001.mp4",
                fileFormat = "mp4",
                volumeOffset = 3,
                playCount = 12
            ),
            ManagedSong(
                id = "s2",
                songCode = null,
                title = "無名歌",
                singers = emptyList(),
                language = null,
                filePath = "D:\\KTV\\unknown.mkv",
                fileFormat = "mkv",
                volumeOffset = -2
            )
        )
        songModel.setSongs(songs)
        assertEquals(2, songModel.rowCount)
        assertEquals("10001", songModel.getValueAt(0, 0))
        assertEquals("+3", songModel.getValueAt(0, 8))
        assertEquals("MP4", songModel.getValueAt(0, 7))
        assertEquals("—", songModel.getValueAt(1, 0))
        assertEquals("-2", songModel.getValueAt(1, 8))
        assertEquals(listOf("s1", "s2"), songModel.songsAt(intArrayOf(0, 1)).map { it.id })

        val singerModel = SingerTableModel()
        singerModel.setSingers(
            listOf(
                ManagedSinger(
                    id = "a1",
                    name = "周杰倫",
                    aliases = listOf("周杰伦", "Jay"),
                    type = "男歌手",
                    strokeCount = 8,
                    bopomofoInitial = "ㄓㄐㄌ",
                    songCount = 25
                )
            )
        )
        assertEquals(1, singerModel.rowCount)
        assertEquals("周杰倫", singerModel.getValueAt(0, 0))
        assertEquals("周杰伦 | Jay", singerModel.getValueAt(0, 1))
        assertEquals("8", singerModel.getValueAt(0, 3))
        assertEquals("25", singerModel.getValueAt(0, 5))
    }

    @Test
    fun darkThemeOverridesNativeLafForTabsCombosAndTableHeader() {
        val prevLaf = UIManager.getLookAndFeel()
        try {
            SwingUtilities.invokeAndWait {
                runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }

                // 1. 頁籤必須使用深色 BasicTabbedPaneUI 且繪製結果為深色底
                val tabs = SongMgrUiTheme.styleTabbedPane(JTabbedPane()).apply {
                    addTab("1. 加歌工作區", JPanel())
                    addTab("2. 歌庫查詢", JPanel())
                    setSize(480, 120)
                    doLayout()
                }
                assertTrue(tabs.ui is BasicTabbedPaneUI)
                val tabImg = BufferedImage(480, 120, BufferedImage.TYPE_INT_ARGB)
                val gTabs = tabImg.createGraphics()
                tabs.paint(gTabs)
                gTabs.dispose()
                val tabBgRgb = Color(tabImg.getRGB(4, 4))
                assertTrue(
                    "Expected dark tab area background, got $tabBgRgb",
                    tabBgRgb.red < 60 && tabBgRgb.green < 60 && tabBgRgb.blue < 100
                )

                // 2. 下拉選單即使事後更換 renderer 仍維持深色底，且可編輯模式為深底亮字
                val combo = SongMgrUiTheme.styleComboBox(JComboBox(arrayOf("原地入庫 (InPlace)", "自動搬移"))).apply {
                    renderer = object : DefaultListCellRenderer() {
                        override fun getListCellRendererComponent(
                            list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
                        ): Component {
                            val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                            lbl.text = value?.toString().orEmpty()
                            return lbl
                        }
                    }
                    setSize(240, 36)
                    doLayout()
                }
                assertTrue(combo.ui is BasicComboBoxUI)
                val comboImg = BufferedImage(240, 36, BufferedImage.TYPE_INT_ARGB)
                val gCombo = comboImg.createGraphics()
                combo.paint(gCombo)
                gCombo.dispose()
                val comboBgRgb = Color(comboImg.getRGB(6, 6))
                assertEquals(KtvTheme.C_SURFACE, comboBgRgb)

                val editableCombo = SongMgrUiTheme.styleComboBox(JComboBox(arrayOf("國語", "台語"))).apply {
                    isEditable = true
                }
                val editorComp = editableCombo.editor.editorComponent as JTextField
                assertEquals(KtvTheme.C_SURFACE, editorComp.background)
                assertEquals(KtvTheme.C_TEXT, editorComp.foreground)

                // 3. 表格標頭必須回傳不透明深色元件
                val table = JTable(SongLibraryTableModel())
                SongMgrUiTheme.styleTable(table)
                val headerComp = table.tableHeader.defaultRenderer.getTableCellRendererComponent(
                    table, "歌名", false, false, -1, 1
                ) as JLabel
                assertTrue(headerComp.isOpaque)
                assertEquals(KtvTheme.C_BG_MID, headerComp.background)
                assertEquals(KtvTheme.C_CYAN, headerComp.foreground)
            }
        } finally {
            SwingUtilities.invokeAndWait {
                runCatching { UIManager.setLookAndFeel(prevLaf) }
            }
        }
    }

    @Test
    fun addSongWorkspacePanelInstallsNonNullFileDropHandlerForFolders() {
        val dbFile = tempFolder.newFile("drop_ui.db")
        val dropFolder = tempFolder.newFolder("drop_songs")
        File(dropFolder, "周杰倫 - 晴天 [國語].mp4").writeBytes(ByteArray(64) { 1 })

        KtvDatabase(dbFile).use { db ->
            val settingsRepo = SongMgrSettingsRepository(db, dropFolder.absolutePath)
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(SongMgrSongRepository(db)))
            val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
            var panelRef: AddSongWorkspacePanel? = null
            try {
                SwingUtilities.invokeAndWait {
                    val panel = AddSongWorkspacePanel(
                        settingsRepo = settingsRepo,
                        processor = processor,
                        uiScope = uiScope,
                        onImportCompleted = {},
                        onToast = {}
                    )
                    panelRef = panel

                    assertNotNull("panel.transferHandler must not be null", panel.transferHandler)

                    fun collectComponents(root: Container, out: MutableList<Component>) {
                        for (c in root.components) {
                            out.add(c)
                            if (c is Container) collectComponents(c, out)
                        }
                    }
                    val all = ArrayList<Component>()
                    collectComponents(panel, all)
                    val dropReceivers = all.filter { it is JTable || it is JScrollPane || it is JViewport }
                    assertTrue(dropReceivers.isNotEmpty())
                    for (comp in dropReceivers) {
                        val jc = comp as javax.swing.JComponent
                        assertNotNull("${jc.javaClass.simpleName} must have non-null transferHandler", jc.transferHandler)
                    }

                    val transferable = object : Transferable {
                        override fun getTransferDataFlavors(): Array<DataFlavor> =
                            arrayOf(DataFlavor.javaFileListFlavor)

                        override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean =
                            flavor == DataFlavor.javaFileListFlavor

                        override fun getTransferData(flavor: DataFlavor?): Any =
                            listOf(dropFolder)
                    }
                    assertTrue(
                        panel.transferHandler.canImport(TransferHandler.TransferSupport(panel, transferable))
                    )
                    assertTrue(
                        panel.transferHandler.importData(TransferHandler.TransferSupport(panel, transferable))
                    )
                }
            } finally {
                SwingUtilities.invokeAndWait {
                    runCatching { panelRef?.dispose() }
                }
                uiScope.cancel()
            }
        }
    }

    @Test
    fun importPreviewTableModelShowsSpecificMissingFieldStatusPlaceholdersAndDetailHint() = runBlocking {
        val dbFile = tempFolder.newFile("hint_ui.db")
        val srcDir = tempFolder.newFolder("hint_root", "Songs")
        val libRoot = tempFolder.newFolder("hint_lib")

        val existingFile = File(libRoot, "10001_國語_周杰倫_晴天.mp4").apply { writeBytes(ByteArray(128)) }
        val missingLang = File(srcDir, "林俊傑 - 江南.mp4").apply { writeBytes(ByteArray(64)) }
        val missingSingerAndLang = File(srcDir, "神秘老歌.mpg").apply { writeBytes(ByteArray(64)) }
        val dupWarning = File(srcDir, "周杰倫 - 晴天 [國語].mkv").apply { writeBytes(ByteArray(64)) }

        KtvDatabase(dbFile).use { db ->
            val songRepo = SongMgrSongRepository(db)
            songRepo.upsert(
                ManagedSong(
                    songCode = "10001",
                    title = "晴天",
                    singers = listOf("周杰倫"),
                    language = "國語",
                    filePath = existingFile.absolutePath,
                    sizeBytes = existingFile.length()
                )
            )
            val processor = SongFileProcessor(SongMgrImportPersistenceAdapter(songRepo))
            val settings = SongMgrSettings(libraryRootPath = libRoot.absolutePath, addSongMode = AddSongMode.IN_PLACE)
            val plan = processor.planImport(
                sources = listOf(missingLang, missingSingerAndLang, dupWarning),
                settings = settings,
                duplicatePolicy = DuplicateSongPolicy.WARN_ONLY
            )

            val model = ImportPreviewTableModel()
            model.setPlan(plan)

            val rowLang = (0 until model.rowCount).first { model.rowAt(it)!!.item.sourceFile.name == "林俊傑 - 江南.mp4" }
            assertEquals("缺語系", model.statusDisplayText(rowLang))
            assertEquals("缺語系", model.getValueAt(rowLang, ImportPreviewTableModel.COL_STATUS))
            assertEquals("（點兩下選語系）", model.missingPlaceholder(rowLang, ImportPreviewTableModel.COL_LANGUAGE))
            assertTrue(model.rowDetailHint(rowLang).contains("缺 語系"))
            assertTrue(model.rowDetailHint(rowLang).contains("點兩下"))

            val rowBoth = (0 until model.rowCount).first { model.rowAt(it)!!.item.sourceFile.name == "神秘老歌.mpg" }
            assertEquals("缺歌手、語系", model.statusDisplayText(rowBoth))
            assertEquals("（點兩下填歌手）", model.missingPlaceholder(rowBoth, ImportPreviewTableModel.COL_SINGER))

            val rowDup = (0 until model.rowCount).first { model.rowAt(it)!!.item.sourceFile.name == "周杰倫 - 晴天 [國語].mkv" }
            assertEquals("疑似重複", model.statusDisplayText(rowDup))
            assertTrue(model.isDuplicateRow(rowDup))
            assertFalse(model.hasMissingFields(rowDup))
            assertFalse("無缺欄的疑似重複列不應提示點兩下紅底格", model.rowDetailHint(rowDup).contains("紅底"))
            assertTrue(model.rowDetailHint(rowDup).contains("比對重複歌曲"))

            // 驗證篩選與計數
            assertEquals(3, model.countByFilter(ImportPreviewTableModel.PreviewFilter.ALL))
            assertEquals(3, model.countByFilter(ImportPreviewTableModel.PreviewFilter.NEEDS_ATTENTION))
            assertEquals(1, model.countByFilter(ImportPreviewTableModel.PreviewFilter.DUPLICATES))
            assertEquals(2, model.countByFilter(ImportPreviewTableModel.PreviewFilter.MISSING_FIELDS))
            assertEquals(0, model.countByFilter(ImportPreviewTableModel.PreviewFilter.PROBLEMS))
            assertEquals(0, model.countByFilter(ImportPreviewTableModel.PreviewFilter.READY))

            // 驗證優先排序權重：衝突/異常 < 疑似重複 < 缺欄位 < 升級取代 < 就緒
            assertTrue(
                ImportPreviewTableModel.statusDisplayPriority("目標檔案已存在") <
                    ImportPreviewTableModel.statusDisplayPriority("疑似重複")
            )
            assertTrue(
                ImportPreviewTableModel.statusDisplayPriority("疑似重複") <
                    ImportPreviewTableModel.statusDisplayPriority("缺語系")
            )
            assertTrue(
                ImportPreviewTableModel.statusDisplayPriority("缺語系") <
                    ImportPreviewTableModel.statusDisplayPriority("升級取代（舊檔移回收筒）")
            )
            assertTrue(
                ImportPreviewTableModel.statusDisplayPriority("升級取代（舊檔移回收筒）") <
                    ImportPreviewTableModel.statusDisplayPriority("就緒")
            )

            // 補齊語系後應恢復就緒並清除佔位文字
            model.setValueAt("國語", rowLang, ImportPreviewTableModel.COL_LANGUAGE)
            assertEquals("就緒", model.statusDisplayText(rowLang))
            assertEquals(null, model.missingPlaceholder(rowLang, ImportPreviewTableModel.COL_LANGUAGE))
            assertEquals(1, model.countByFilter(ImportPreviewTableModel.PreviewFilter.READY))
            assertEquals(2, model.countByFilter(ImportPreviewTableModel.PreviewFilter.NEEDS_ATTENTION))
        }
    }
}
