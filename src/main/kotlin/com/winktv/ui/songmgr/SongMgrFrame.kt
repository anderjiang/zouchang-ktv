package com.winktv.ui.songmgr

import com.winktv.data.db.KtvDatabase
import com.winktv.data.songmgr.SongMgrImportPersistenceAdapter
import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.data.songmgr.SongMgrSingerRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.data.storage.AppPaths
import com.winktv.domain.songmgr.files.SongFileProcessor
import com.winktv.domain.songmgr.parser.OpenCcScriptConverter
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.services.songmgr.LibraryBackupExportService
import com.winktv.services.songmgr.MediaIntegrityService
import com.winktv.services.songmgr.OrphanFileScannerService
import com.winktv.services.songmgr.ReplayGainVolumeService
import com.winktv.ui.KtvButton
import com.winktv.ui.KtvGradientPanel
import com.winktv.ui.KtvRoundedPanel
import com.winktv.ui.KtvTheme
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GraphicsEnvironment
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.EmptyBorder
import kotlin.system.exitProcess

/**
 * Modern SongMgr 主視窗（可從 winKTV 主畫面開啟，或以 `--songmgr` 獨立管理模式啟動）。
 */
class SongMgrFrame(
    private val database: KtvDatabase,
    defaultLibraryRoot: String = AppPaths.defaultSongsDir().absolutePath,
    private val exitOnClose: Boolean = false
) : JFrame("Modern SongMgr — KTV 歌庫管理系統") {

    private val uiExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        System.err.println("[SongMgrFrame] Uncaught coroutine exception: ${throwable.message}")
        throwable.printStackTrace()
        SwingUtilities.invokeLater {
            if (isDisplayable) {
                showToast("背景作業發生未預期錯誤：${throwable.message ?: throwable.javaClass.simpleName}")
            }
        }
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Swing + uiExceptionHandler)

    private val settingsRepo = SongMgrSettingsRepository(database, defaultLibraryRoot)
    private val songRepo = SongMgrSongRepository(database)
    private val singerRepo = SongMgrSingerRepository(database)
    private val persistenceAdapter = SongMgrImportPersistenceAdapter(songRepo)
    private val fileProcessor = SongFileProcessor(persistenceAdapter)
    private val integrityService = MediaIntegrityService()
    private val replayGainService = ReplayGainVolumeService()
    private val orphanScannerService = OrphanFileScannerService()
    private val backupService = LibraryBackupExportService(songRepo, singerRepo, settingsRepo, database)

    private val toastLabel = KtvTheme.label("就緒", 13, KtvTheme.C_CYAN)
    private val toastResetTimer = Timer(4500) {
        toastLabel.text = "就緒"
        toastLabel.foreground = KtvTheme.C_MUTED
    }.apply { isRepeats = false }

    private val tabs = SongMgrUiTheme.styleTabbedPane(JTabbedPane())
    private val addSongPanel: AddSongWorkspacePanel
    private val songLibraryPanel: SongLibraryPanel
    private val singerPanel: SingerManagementPanel
    private val settingsPanel: SongMgrSettingsPanel
    private val maintenancePanel: MaintenanceAndBackupPanel

    init {
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        minimumSize = Dimension(880, 600)
        val maxBounds = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        val initW = 1320.coerceAtMost((maxBounds.width - 16).coerceAtLeast(880))
        val initH = 820.coerceAtMost((maxBounds.height - 16).coerceAtLeast(600))
        size = Dimension(initW, initH)
        setLocationRelativeTo(null)

        // 於背景執行緒預熱 OpenCC4J 簡繁字典，避免切入頁籤或在 EDT 首次解析時短暫停頓
        uiScope.launch(Dispatchers.IO) {
            runCatching { OpenCcScriptConverter().convert("简", ScriptConversionMode.TO_TRADITIONAL) }
        }

        val root = KtvGradientPanel().apply { layout = BorderLayout() }
        contentPane = root

        songLibraryPanel = SongLibraryPanel(
            songRepo = songRepo,
            uiScope = uiScope,
            onLibraryChanged = ::refreshSingerPanel,
            onToast = ::showToast
        )

        singerPanel = SingerManagementPanel(
            singerRepo = singerRepo,
            uiScope = uiScope,
            onSingersChanged = { songLibraryPanel.refresh() },
            onToast = ::showToast
        )

        addSongPanel = AddSongWorkspacePanel(
            settingsRepo = settingsRepo,
            processor = fileProcessor,
            uiScope = uiScope,
            onImportCompleted = {
                songLibraryPanel.refresh()
                singerPanel.refresh()
            },
            onToast = ::showToast
        )

        settingsPanel = SongMgrSettingsPanel(
            settingsRepo = settingsRepo,
            uiScope = uiScope,
            onSettingsSaved = {
                addSongPanel.reloadSettings()
                refreshMaintenanceFfprobeStatus()
            },
            onToast = ::showToast
        )

        maintenancePanel = MaintenanceAndBackupPanel(
            songRepo = songRepo,
            settingsRepo = settingsRepo,
            integrityService = integrityService,
            backupService = backupService,
            uiScope = uiScope,
            onLibraryMutated = {
                songLibraryPanel.refresh()
                singerPanel.refresh()
                settingsPanel.loadSettingsToUi()
            },
            onToast = ::showToast,
            replayGainService = replayGainService,
            orphanScannerService = orphanScannerService,
            onSendFilesToAddWorkspace = { files ->
                tabs.selectedIndex = 0
                addSongPanel.enqueueFiles(files)
            }
        )

        tabs.addTab("1. 加歌工作區", addSongPanel)
        tabs.addTab("2. 歌庫查詢與批次管理", songLibraryPanel)
        tabs.addTab("3. 歌手管理", singerPanel)
        tabs.addTab("4. 設定與命名規則", settingsPanel)
        tabs.addTab("5. 維護與備份轉移", maintenancePanel)

        root.add(buildHeader(), BorderLayout.NORTH)
        root.add(tabs, BorderLayout.CENTER)

        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                shutdownAndClose()
            }
        })
    }

    private fun buildHeader(): JPanel = KtvRoundedPanel(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, 0).apply {
        layout = BorderLayout(10, 0)
        border = EmptyBorder(10, 16, 10, 16)

        val left = JPanel(FlowLayout(FlowLayout.LEFT, 12, 2)).apply {
            isOpaque = false
            add(KtvTheme.label("Modern SongMgr — 歌庫管理系統", 17, KtvTheme.C_TEXT, true))
            add(toastLabel)
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 2)).apply {
            isOpaque = false
            add(KtvButton("重新整理資料", fontSize = 12).apply {
                addActionListener {
                    songLibraryPanel.refresh()
                    singerPanel.refresh()
                    settingsPanel.loadSettingsToUi()
                    showToast("已重新整理歌庫與歌手資料")
                }
            })
        }
        add(left, BorderLayout.WEST)
        add(right, BorderLayout.EAST)
    }

    private fun refreshSingerPanel() = singerPanel.refresh()

    private fun refreshMaintenanceFfprobeStatus() = maintenancePanel.refreshFfprobeStatus()

    fun showToast(message: String) {
        toastLabel.text = message
        toastLabel.foreground = KtvTheme.C_CYAN
        toastResetTimer.restart()
    }

    fun shutdownAndClose() {
        toastResetTimer.stop()
        runCatching { addSongPanel.dispose() }
        runCatching { songLibraryPanel.dispose() }
        runCatching { maintenancePanel.dispose() }
        uiScope.cancel()
        dispose()
        if (exitOnClose) {
            runCatching { database.close() }
            exitProcess(0)
        }
    }
}
