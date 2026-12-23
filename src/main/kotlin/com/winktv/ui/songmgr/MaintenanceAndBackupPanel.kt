package com.winktv.ui.songmgr

import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.PathReplacementPreview
import com.winktv.domain.songmgr.model.SongDuplicateMatcher
import com.winktv.domain.songmgr.model.SongQueryFilter
import com.winktv.services.songmgr.IntegrityIssueItem
import com.winktv.services.songmgr.IntegrityScanReport
import com.winktv.services.songmgr.LibraryBackupExportService
import com.winktv.services.songmgr.MediaHealthStatus
import com.winktv.services.songmgr.MediaIntegrityService
import com.winktv.services.songmgr.OrphanFileItem
import com.winktv.services.songmgr.OrphanFileScannerService
import com.winktv.services.songmgr.OrphanScanReport
import com.winktv.services.songmgr.ReplayGainBatchReport
import com.winktv.services.songmgr.ReplayGainItemResult
import com.winktv.services.songmgr.ReplayGainStatus
import com.winktv.services.songmgr.ReplayGainVolumeService
import com.winktv.ui.KtvButton
import com.winktv.ui.KtvRoundedPanel
import com.winktv.ui.KtvTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JCheckBox
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JTabbedPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.table.AbstractTableModel

/**
 * Phase 3+ — 維護與備份轉移頁籤（分為 4 個子頁籤）：
 * 1. FFprobe 歌庫檔案完整性掃描（遺失幽靈、0 Bytes、無法解碼、缺音軌）
 * 2. FFmpeg ReplayGain 自動音量平衡（Dry Run 量測 dB → 一鍵套用至資料庫 / 重置）
 * 3. 磁碟未入庫孤兒檔與空資料夾反向掃描（一鍵送至加歌工作區 Dry Run / CSV 匯出 / 清理空資料夾）
 * 4. 歌庫完整 JSON 備份／還原、CSV 清冊匯出與硬碟根目錄路徑取代。
 */
class MaintenanceAndBackupPanel(
    private val songRepo: SongMgrSongRepository,
    private val settingsRepo: SongMgrSettingsRepository,
    private val integrityService: MediaIntegrityService,
    private val backupService: LibraryBackupExportService,
    private val uiScope: CoroutineScope,
    private val onLibraryMutated: () -> Unit,
    private val onToast: (String) -> Unit,
    private val replayGainService: ReplayGainVolumeService = ReplayGainVolumeService(),
    private val orphanScannerService: OrphanFileScannerService = OrphanFileScannerService(),
    private val onSendFilesToAddWorkspace: (List<File>) -> Unit = {}
) : JPanel(BorderLayout(10, 10)) {

    private val subTabs = SongMgrUiTheme.styleTabbedPane(JTabbedPane())

    // 1. FFprobe 完整性維護區
    private val ffprobeStatusLabel = KtvTheme.label("正在偵測 FFprobe…", 12, KtvTheme.C_MUTED)
    private val scanProgressBar = JProgressBar(0, 100).apply {
        isStringPainted = true
        string = "尚未掃描"
        preferredSize = Dimension(260, 24)
    }
    private val scanSummaryLabel = KtvTheme.label("點擊「開始完整性掃描」以檢查遺失或毀損的媒體檔案", 12, KtvTheme.C_MUTED)
    private val startScanBtn = KtvButton("開始完整性掃描", primary = true, fontSize = 12)
    private val cancelScanBtn = KtvButton("中斷掃描", danger = true, fontSize = 12).apply { isEnabled = false }
    private val exportIssuesCsvBtn = KtvButton("匯出異常 (CSV)…", fontSize = 12).apply { isEnabled = false }
    private val exportIssuesJsonBtn = KtvButton("匯出異常 (JSON)…", fontSize = 12).apply { isEnabled = false }
    private val cleanMissingBtn = KtvButton("清理幽靈紀錄…", danger = true, fontSize = 12).apply { isEnabled = false }
    private val issueTableModel = IntegrityIssueTableModel()
    private val issueTable = JTable(issueTableModel)
    private var lastScanReport: IntegrityScanReport? = null
    private var scanJob: Job? = null
    private var scanCancelFlag = AtomicBoolean(false)
    private var scanRunSeq = 0L

    // 2. FFmpeg ReplayGain 自動音量平衡區
    private val ffmpegStatusLabel = KtvTheme.label("正在偵測 FFmpeg…", 12, KtvTheme.C_MUTED)
    private val rgProgressBar = JProgressBar(0, 100).apply {
        isStringPainted = true
        string = "尚未分析"
        preferredSize = Dimension(250, 24)
    }
    private val rgSummaryLabel = KtvTheme.label("使用 ffmpeg -af replaygain 量測每首歌的響度差異，預覽確認後套用至音量微調", 12, KtvTheme.C_MUTED)
    private val skipNonZeroVolCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("略過已有音量補償的歌曲", false))
    private val startRgBtn = KtvButton("1. 開始 ReplayGain 分析 (Dry Run)", primary = true, fontSize = 12)
    private val cancelRgBtn = KtvButton("中斷", danger = true, fontSize = 12).apply { isEnabled = false }
    private val applyRgBtn = KtvButton("2. 套用建議音量至資料庫", primary = true, fontSize = 12).apply { isEnabled = false }
    private val resetAllVolBtn = KtvButton("全部音量歸零…", danger = true, fontSize = 12)
    private val rgTableModel = ReplayGainTableModel()
    private val rgTable = JTable(rgTableModel)
    private var lastReplayGainReport: ReplayGainBatchReport? = null
    private var replayGainJob: Job? = null
    private var replayGainCancelFlag = AtomicBoolean(false)
    private var replayGainRunSeq = 0L

    // 3. 磁碟未入庫孤兒檔掃描區
    private val orphanDirField = KtvTheme.textField("請選擇或輸入要檢查的歌庫資料夾", 13).apply {
        preferredSize = Dimension(380, 30)
    }
    private val orphanSummaryLabel = KtvTheme.label("比對磁碟資料夾與資料庫紀錄，找出尚未入庫的影音檔案與空子資料夾", 12, KtvTheme.C_MUTED)
    private val startOrphanScanBtn = KtvButton("開始掃描孤兒檔", primary = true, fontSize = 12)
    private val cancelOrphanScanBtn = KtvButton("中斷", danger = true, fontSize = 12).apply { isEnabled = false }
    private val sendSelectedOrphansBtn = KtvButton("送所選至加歌工作區 (Dry Run)", primary = true, fontSize = 12).apply { isEnabled = false }
    private val sendAllOrphansBtn = KtvButton("全部送至加歌工作區", fontSize = 12).apply { isEnabled = false }
    private val cleanEmptyDirsBtn = KtvButton("清理空資料夾 (0)", danger = true, fontSize = 12).apply { isEnabled = false }
    private val exportOrphansCsvBtn = KtvButton("匯出 CSV…", fontSize = 12).apply { isEnabled = false }
    private val orphanTableModel = OrphanFileTableModel()
    private val orphanTable = JTable(orphanTableModel)
    private var lastOrphanReport: OrphanScanReport? = null
    private var orphanScanJob: Job? = null
    private var orphanCancelFlag = AtomicBoolean(false)
    private var orphanRunSeq = 0L

    // 4. 根目錄路徑取代與備份區
    private val oldRootField = KtvTheme.textField("舊根目錄，例如 D:\\KTV", 13)
    private val newRootField = KtvTheme.textField("新根目錄，例如 E:\\KTV", 13)
    private var previewedOldRoot: String = ""
    private var previewedNewRoot: String = ""
    private val applyReplaceBtn = KtvButton("2. 確認執行取代", danger = true, fontSize = 12).apply { isEnabled = false }
    private val pathStatusLabel = KtvTheme.label("變更硬碟代號時，請先執行 Dry Run 預覽確認無衝突後再套用", 12, KtvTheme.C_MUTED)
    private val pathPreviewModel = PathReplacementTableModel()
    private val pathPreviewTable = JTable(pathPreviewModel)

    init {
        isOpaque = false
        border = EmptyBorder(10, 12, 10, 12)

        subTabs.addTab("完整性檢測 (FFprobe)", buildIntegritySection())
        subTabs.addTab("音量平衡 (ReplayGain)", buildReplayGainSection())
        subTabs.addTab("磁碟未入庫孤兒檔", buildOrphanScannerSection())
        subTabs.addTab("備份還原與路徑轉移", buildBackupAndTransferSection())

        add(subTabs, BorderLayout.CENTER)
        refreshFfprobeStatus()
    }

    fun refreshFfprobeStatus() {
        uiScope.launch {
            val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
            val probeExe = withContext(Dispatchers.IO) {
                integrityService.resolveFfprobeExecutable(settings.ffprobePath)
            }
            if (probeExe != null) {
                ffprobeStatusLabel.text = "FFprobe 就緒：${probeExe.absolutePath}"
                ffprobeStatusLabel.foreground = KtvTheme.C_SUCCESS
            } else {
                ffprobeStatusLabel.text = "未偵測到 ffprobe.exe（可按右側指定路徑，未指定時僅檢查檔案存在與大小）"
                ffprobeStatusLabel.foreground = KtvTheme.C_WARN
            }

            val ffmpegExe = withContext(Dispatchers.IO) {
                replayGainService.resolveFfmpegExecutable(settings.ffmpegPath, settings.ffprobePath)
            }
            if (ffmpegExe != null) {
                ffmpegStatusLabel.text = "FFmpeg 就緒：${ffmpegExe.absolutePath}"
                ffmpegStatusLabel.foreground = KtvTheme.C_SUCCESS
            } else {
                ffmpegStatusLabel.text = "未偵測到 ffmpeg.exe（請按右側指定或加入環境變數 PATH）"
                ffmpegStatusLabel.foreground = KtvTheme.C_WARN
            }

            if (orphanDirField.text.isBlank() && settings.libraryRootPath.isNotBlank()) {
                orphanDirField.text = settings.libraryRootPath
            }
        }
    }

    fun dispose() {
        scanCancelFlag.set(true)
        scanJob?.cancel()
        scanJob = null
        replayGainCancelFlag.set(true)
        replayGainJob?.cancel()
        replayGainJob = null
        orphanCancelFlag.set(true)
        orphanScanJob?.cancel()
        orphanScanJob = null
    }

    private fun buildIntegritySection(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(8, 8)
        border = EmptyBorder(12, 14, 12, 14)

        val row1 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            add(KtvTheme.label("FFmpeg / FFprobe 歌庫完整性檢測", 15, KtvTheme.C_CYAN, true))
            add(ffprobeStatusLabel)
            add(KtvButton("指定 ffprobe.exe…", fontSize = 11).apply { addActionListener { chooseFfprobeExe() } })
        }

        val row2 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            startScanBtn.addActionListener { startIntegrityScan() }
            cancelScanBtn.addActionListener { cancelIntegrityScan() }
            exportIssuesCsvBtn.addActionListener { exportScanIssuesCsv() }
            exportIssuesJsonBtn.addActionListener { exportScanIssuesJson() }
            cleanMissingBtn.addActionListener { cleanMissingGhostRecords() }

            add(startScanBtn)
            add(cancelScanBtn)
            add(scanProgressBar)
            add(exportIssuesCsvBtn)
            add(exportIssuesJsonBtn)
            add(cleanMissingBtn)
        }

        val row3 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 2).apply {
            add(scanSummaryLabel)
        }

        val header = SongMgrUiTheme.verticalRowsPanel(row1, row2, row3, gap = 2)

        SongMgrUiTheme.styleTable(issueTable)
        issueTable.autoResizeMode = JTable.AUTO_RESIZE_OFF
        val widths = intArrayOf(75, 180, 140, 150, 240, 360)
        val renderer = SongMgrUiTheme.darkCellRenderer()
        for (i in widths.indices) {
            issueTable.columnModel.getColumn(i).preferredWidth = widths[i]
            issueTable.columnModel.getColumn(i).cellRenderer = renderer
        }
        installPathContextMenu(issueTable) { row -> issueTableModel.itemAt(row)?.filePath }

        add(header, BorderLayout.NORTH)
        add(SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(issueTable)), BorderLayout.CENTER)
    }

    private fun buildReplayGainSection(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(8, 8)
        border = EmptyBorder(12, 14, 12, 14)

        val row1 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            add(KtvTheme.label("FFmpeg ReplayGain 自動音量平衡", 15, KtvTheme.C_CYAN, true))
            add(ffmpegStatusLabel)
            add(KtvButton("指定 ffmpeg.exe…", fontSize = 11).apply { addActionListener { chooseFfmpegExe() } })
        }

        val row2 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            startRgBtn.addActionListener { startReplayGainAnalysis() }
            cancelRgBtn.addActionListener { cancelReplayGainAnalysis() }
            applyRgBtn.addActionListener { applyReplayGainResults() }
            resetAllVolBtn.addActionListener { resetAllSongVolumes() }

            add(startRgBtn)
            add(cancelRgBtn)
            add(rgProgressBar)
            add(skipNonZeroVolCheck)
            add(applyRgBtn)
            add(resetAllVolBtn)
        }

        val row3 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 2).apply {
            add(rgSummaryLabel)
        }

        val header = SongMgrUiTheme.verticalRowsPanel(row1, row2, row3, gap = 2)

        SongMgrUiTheme.styleTable(rgTable)
        rgTable.autoResizeMode = JTable.AUTO_RESIZE_OFF
        val widths = intArrayOf(75, 190, 140, 75, 110, 85, 120, 360)
        val renderer = SongMgrUiTheme.darkCellRenderer()
        for (i in widths.indices) {
            rgTable.columnModel.getColumn(i).preferredWidth = widths[i]
            rgTable.columnModel.getColumn(i).cellRenderer = renderer
        }
        installPathContextMenu(rgTable) { row -> rgTableModel.itemAt(row)?.filePath }

        add(header, BorderLayout.NORTH)
        add(SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(rgTable)), BorderLayout.CENTER)
    }

    private fun buildOrphanScannerSection(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(8, 8)
        border = EmptyBorder(12, 14, 12, 14)

        val row1 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 2).apply {
            add(KtvTheme.label("磁碟未入庫孤兒檔與空資料夾偵測", 15, KtvTheme.C_CYAN, true))
        }

        val row2 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            startOrphanScanBtn.addActionListener { startOrphanScan() }
            cancelOrphanScanBtn.addActionListener { cancelOrphanScan() }
            add(KtvTheme.label("掃描目錄：", 12, KtvTheme.C_MUTED))
            add(orphanDirField)
            add(KtvButton("瀏覽…", fontSize = 11).apply { addActionListener { chooseRootDir(orphanDirField) } })
            add(startOrphanScanBtn)
            add(cancelOrphanScanBtn)
        }

        val row3 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            sendSelectedOrphansBtn.addActionListener { sendOrphansToWorkspace(selectedOnly = true) }
            sendAllOrphansBtn.addActionListener { sendOrphansToWorkspace(selectedOnly = false) }
            cleanEmptyDirsBtn.addActionListener { cleanEmptyDirectories() }
            exportOrphansCsvBtn.addActionListener { exportOrphansCsv() }

            add(sendSelectedOrphansBtn)
            add(sendAllOrphansBtn)
            add(cleanEmptyDirsBtn)
            add(exportOrphansCsvBtn)
        }

        val row4 = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 2).apply {
            add(orphanSummaryLabel)
        }

        val header = SongMgrUiTheme.verticalRowsPanel(row1, row2, row3, row4, gap = 2)

        SongMgrUiTheme.styleTable(orphanTable)
        orphanTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        orphanTable.autoResizeMode = JTable.AUTO_RESIZE_OFF
        val widths = intArrayOf(260, 75, 100, 560)
        val renderer = SongMgrUiTheme.darkCellRenderer()
        for (i in widths.indices) {
            orphanTable.columnModel.getColumn(i).preferredWidth = widths[i]
            orphanTable.columnModel.getColumn(i).cellRenderer = renderer
        }
        orphanTable.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) {
                sendSelectedOrphansBtn.isEnabled = orphanTable.selectedRowCount > 0
            }
        }
        DesktopFileActions.installTableContextMenu(orphanTable) { modelRow ->
            val item = orphanTableModel.itemAt(modelRow) ?: return@installTableContextMenu null
            SongMgrUiTheme.createDarkPopupMenu().apply {
                add(SongMgrUiTheme.createDarkMenuItem("開啟檔案所在資料夾") {
                    DesktopFileActions.openInFileExplorer(item.file.absolutePath)
                        .onSuccess { onToast(it) }
                        .onFailure { onToast(it.message ?: "開啟資料夾失敗") }
                })
                add(SongMgrUiTheme.createDarkMenuItem("送所選檔案至加歌工作區 (Dry Run)") {
                    sendOrphansToWorkspace(selectedOnly = true)
                })
                add(SongMgrUiTheme.createDarkMenuItem("複製完整路徑") {
                    if (DesktopFileActions.copyToClipboard(item.file.absolutePath)) {
                        onToast("已複製路徑：${item.file.absolutePath}")
                    }
                })
            }
        }

        add(header, BorderLayout.NORTH)
        add(SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(orphanTable)), BorderLayout.CENTER)
    }

    private fun buildBackupAndTransferSection(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(8, 8)
        border = EmptyBorder(12, 14, 12, 14)

        val backupBar = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            add(KtvTheme.label("歌庫備份、還原與硬碟路徑轉移", 15, KtvTheme.C_CYAN, true))
            add(KtvButton("匯出完整備份 (JSON)…", primary = true, fontSize = 12).apply { addActionListener { exportJsonBackup() } })
            add(KtvButton("匯出歌單清冊 (CSV)…", fontSize = 12).apply { addActionListener { exportSongsCsv() } })
            add(KtvButton("從 JSON 備份還原…", fontSize = 12).apply { addActionListener { restoreFromJsonBackup() } })
        }

        val pathBar = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 4).apply {
            oldRootField.preferredSize = Dimension(200, 30)
            newRootField.preferredSize = Dimension(200, 30)
            add(KtvTheme.label("舊根目錄：", 12, KtvTheme.C_MUTED))
            add(oldRootField)
            add(KtvButton("瀏覽…", fontSize = 11).apply { addActionListener { chooseRootDir(oldRootField) } })
            add(KtvTheme.label("新根目錄：", 12, KtvTheme.C_MUTED))
            add(newRootField)
            add(KtvButton("瀏覽…", fontSize = 11).apply { addActionListener { chooseRootDir(newRootField) } })
            add(KtvButton("1. Dry Run 預覽取代", primary = true, fontSize = 12).apply { addActionListener { previewRootReplacement() } })
            applyReplaceBtn.addActionListener { executeRootReplacement() }
            add(applyReplaceBtn)
        }

        val statusRow = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 8, 2).apply {
            add(pathStatusLabel)
        }

        val topContainer = SongMgrUiTheme.verticalRowsPanel(backupBar, pathBar, statusRow, gap = 2)

        SongMgrUiTheme.styleTable(pathPreviewTable)
        val widths = intArrayOf(180, 340, 340, 180)
        val renderer = SongMgrUiTheme.darkCellRenderer()
        for (i in widths.indices) {
            pathPreviewTable.columnModel.getColumn(i).preferredWidth = widths[i]
            pathPreviewTable.columnModel.getColumn(i).cellRenderer = renderer
        }
        installPathContextMenu(pathPreviewTable) { row -> pathPreviewModel.allPreviews().getOrNull(row)?.oldPath }

        add(topContainer, BorderLayout.NORTH)
        add(SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(pathPreviewTable)), BorderLayout.CENTER)
    }

    private fun installPathContextMenu(table: JTable, pathProvider: (modelRow: Int) -> String?) {
        DesktopFileActions.installTableContextMenu(table) { modelRow ->
            val path = pathProvider(modelRow)?.takeIf { it.isNotBlank() } ?: return@installTableContextMenu null
            SongMgrUiTheme.createDarkPopupMenu().apply {
                add(SongMgrUiTheme.createDarkMenuItem("開啟檔案所在資料夾") {
                    DesktopFileActions.openInFileExplorer(path)
                        .onSuccess { onToast(it) }
                        .onFailure { onToast(it.message ?: "開啟資料夾失敗") }
                })
                add(SongMgrUiTheme.createDarkMenuItem("複製檔案路徑") {
                    if (DesktopFileActions.copyToClipboard(path)) {
                        onToast("已複製路徑：$path")
                    }
                })
            }
        }
    }

    private fun chooseFfprobeExe() {
        val chooser = JFileChooser().apply {
            dialogTitle = "選擇 ffprobe.exe"
            fileSelectionMode = JFileChooser.FILES_ONLY
            fileFilter = FileNameExtensionFilter("執行檔 (ffprobe.exe)", "exe")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val chosen = chooser.selectedFile.absolutePath
        uiScope.launch {
            withContext(Dispatchers.IO) {
                val cur = settingsRepo.load()
                settingsRepo.save(cur.copy(ffprobePath = chosen))
            }
            refreshFfprobeStatus()
            onToast("已更新 FFprobe 路徑：$chosen")
        }
    }

    private fun chooseFfmpegExe() {
        val chooser = JFileChooser().apply {
            dialogTitle = "選擇 ffmpeg.exe"
            fileSelectionMode = JFileChooser.FILES_ONLY
            fileFilter = FileNameExtensionFilter("執行檔 (ffmpeg.exe)", "exe")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val chosen = chooser.selectedFile.absolutePath
        uiScope.launch {
            withContext(Dispatchers.IO) {
                val cur = settingsRepo.load()
                settingsRepo.save(cur.copy(ffmpegPath = chosen))
            }
            refreshFfprobeStatus()
            onToast("已更新 FFmpeg 路徑：$chosen")
        }
    }

    private fun startIntegrityScan() {
        if (scanJob?.isActive == true) return
        val cancelFlag = AtomicBoolean(false)
        scanCancelFlag = cancelFlag
        val runId = ++scanRunSeq

        startScanBtn.isEnabled = false
        cancelScanBtn.isEnabled = true
        exportIssuesCsvBtn.isEnabled = false
        exportIssuesJsonBtn.isEnabled = false
        cleanMissingBtn.isEnabled = false
        issueTableModel.setIssues(emptyList())
        scanProgressBar.value = 0
        scanProgressBar.string = "準備掃描…"
        scanSummaryLabel.text = "正在載入歌庫清單…"

        scanJob = uiScope.launch {
            try {
                val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
                val allSongs = withContext(Dispatchers.IO) { songRepo.listAllSongsForMaintenance() }
                if (runId != scanRunSeq) return@launch
                if (allSongs.isEmpty()) {
                    scanProgressBar.value = 100
                    scanProgressBar.string = "完成 (0 首)"
                    scanSummaryLabel.text = "歌庫目前無歌曲紀錄"
                    return@launch
                }

                val report = integrityService.scanLibrary(
                    songs = allSongs,
                    ffprobePath = settings.ffprobePath,
                    onDurationDetected = { songId, durationMs ->
                        songRepo.updateDurationMs(songId, durationMs)
                    },
                    cancelFlag = cancelFlag,
                    onProgress = { p ->
                        SwingUtilities.invokeLater {
                            if (cancelFlag.get() || runId != scanRunSeq) return@invokeLater
                            val pct = ((p.processed * 100.0) / p.total.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                            scanProgressBar.value = pct
                            scanProgressBar.string = "${p.processed} / ${p.total} ($pct%)"
                            scanSummaryLabel.text = "檢查中：${p.currentTitle}（正常 ${p.okCount}、異常 ${p.issueCount}）"
                        }
                    }
                )
                if (runId != scanRunSeq) return@launch

                lastScanReport = report
                issueTableModel.setIssues(report.issues)
                exportIssuesCsvBtn.isEnabled = report.issues.isNotEmpty()
                exportIssuesJsonBtn.isEnabled = report.issues.isNotEmpty()
                cleanMissingBtn.isEnabled = report.missingFileCount > 0

                val stateWord = if (report.cancelled) "已中斷" else "完成"
                scanSummaryLabel.text =
                    "掃描$stateWord：共檢查 ${report.totalScanned} 首 | 正常 ${report.okCount} 首 | 遺失幽靈 ${report.missingFileCount} 筆 | 毀損/無音訊 ${report.corruptedCount} 筆 | 回補時長 ${report.updatedDurationsCount} 首"
                scanSummaryLabel.foreground = if (report.issues.isEmpty()) KtvTheme.C_SUCCESS else KtvTheme.C_WARN
                onToast("完整性掃描$stateWord：發現 ${report.issues.size} 筆異常")
            } finally {
                if (runId == scanRunSeq) {
                    startScanBtn.isEnabled = true
                    cancelScanBtn.isEnabled = false
                }
            }
        }
    }

    private fun cancelIntegrityScan() {
        scanCancelFlag.set(true)
        cancelScanBtn.isEnabled = false
        onToast("正在中斷掃描…")
    }

    private fun startReplayGainAnalysis() {
        if (replayGainJob?.isActive == true) return
        val cancelFlag = AtomicBoolean(false)
        replayGainCancelFlag = cancelFlag
        val runId = ++replayGainRunSeq

        startRgBtn.isEnabled = false
        cancelRgBtn.isEnabled = true
        applyRgBtn.isEnabled = false
        rgTableModel.setItems(emptyList())
        rgProgressBar.value = 0
        rgProgressBar.string = "準備分析…"
        rgSummaryLabel.text = "正在載入歌庫清單並準備執行 FFmpeg ReplayGain 分析…"

        replayGainJob = uiScope.launch {
            try {
                val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
                val allSongs = withContext(Dispatchers.IO) { songRepo.listAllSongsForMaintenance() }
                if (runId != replayGainRunSeq) return@launch
                if (allSongs.isEmpty()) {
                    rgProgressBar.value = 100
                    rgProgressBar.string = "完成 (0 首)"
                    rgSummaryLabel.text = "歌庫目前無歌曲紀錄"
                    return@launch
                }

                val report = replayGainService.analyzeSongs(
                    songs = allSongs,
                    ffmpegPath = settings.ffmpegPath,
                    ffprobePath = settings.ffprobePath,
                    skipNonZeroOffset = skipNonZeroVolCheck.isSelected,
                    cancelFlag = cancelFlag,
                    onProgress = { p ->
                        SwingUtilities.invokeLater {
                            if (cancelFlag.get() || runId != replayGainRunSeq) return@invokeLater
                            val pct = ((p.processed * 100.0) / p.total.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                            rgProgressBar.value = pct
                            rgProgressBar.string = "${p.processed} / ${p.total} ($pct%)"
                            rgSummaryLabel.text = "分析中：${p.currentTitle}（成功 ${p.analyzedCount}、失敗 ${p.failedCount}）"
                        }
                    }
                )
                if (runId != replayGainRunSeq) return@launch

                lastReplayGainReport = report
                rgTableModel.setItems(report.items)
                val updates = report.applicableUpdates()
                applyRgBtn.isEnabled = updates.isNotEmpty()
                applyRgBtn.text = "2. 套用建議音量 (${updates.size} 首)"

                val stateWord = if (report.cancelled) "已中斷" else "完成"
                rgSummaryLabel.text =
                    "ReplayGain 分析$stateWord：共 ${report.totalProcessed} 首 | 可套用 ${report.analyzedCount} 首 | 略過 ${report.skippedCount} 首 | 失敗 ${report.failedCount} 首"
                rgSummaryLabel.foreground = if (updates.isNotEmpty()) KtvTheme.C_CYAN else KtvTheme.C_WARN
                onToast("ReplayGain 分析$stateWord：${report.analyzedCount} 首取得建議音量")
            } finally {
                if (runId == replayGainRunSeq) {
                    startRgBtn.isEnabled = true
                    cancelRgBtn.isEnabled = false
                }
            }
        }
    }

    private fun cancelReplayGainAnalysis() {
        replayGainCancelFlag.set(true)
        cancelRgBtn.isEnabled = false
        onToast("正在中斷 ReplayGain 分析…")
    }

    private fun applyReplayGainResults() {
        val report = lastReplayGainReport ?: return
        val updates = report.applicableUpdates()
        if (updates.isEmpty()) return

        val confirm = JOptionPane.showConfirmDialog(
            this,
            "即將把 ReplayGain 量測結果寫入資料庫，更新 ${updates.size} 首歌曲的「音量微調 (volumeOffset)」欄位。\n確定套用嗎？",
            "確認套用 ReplayGain 音量平衡",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.QUESTION_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            val updated = withContext(Dispatchers.IO) { songRepo.batchUpdateVolumeOffsets(updates) }
            onLibraryMutated()
            onToast("已套用 ReplayGain 音量平衡：共更新 $updated 首歌曲")
        }
    }

    private fun resetAllSongVolumes() {
        val confirm = JOptionPane.showConfirmDialog(
            this,
            "確定要將歌庫中所有歌曲的「音量微調 (volumeOffset)」重設為 0 嗎？",
            "確認全部音量歸零",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            val count = withContext(Dispatchers.IO) { songRepo.resetAllVolumeOffsets() }
            onLibraryMutated()
            onToast("已將 $count 首歌曲的音量微調歸零")
        }
    }

    private fun startOrphanScan() {
        if (orphanScanJob?.isActive == true) return
        val rawPath = orphanDirField.text.trim()
        val scanDir = File(rawPath)
        if (rawPath.isEmpty() || !scanDir.isDirectory) {
            JOptionPane.showMessageDialog(this, "請先選擇有效的歌庫掃描資料夾。", "提示", JOptionPane.INFORMATION_MESSAGE)
            return
        }

        val cancelFlag = AtomicBoolean(false)
        orphanCancelFlag = cancelFlag
        val runId = ++orphanRunSeq

        startOrphanScanBtn.isEnabled = false
        cancelOrphanScanBtn.isEnabled = true
        sendSelectedOrphansBtn.isEnabled = false
        sendAllOrphansBtn.isEnabled = false
        cleanEmptyDirsBtn.isEnabled = false
        exportOrphansCsvBtn.isEnabled = false
        orphanTableModel.setItems(emptyList())
        orphanSummaryLabel.text = "正在掃描磁碟並比對資料庫路徑…"

        orphanScanJob = uiScope.launch {
            try {
                val settings = withContext(Dispatchers.IO) { settingsRepo.load() }
                val indexedPaths = withContext(Dispatchers.IO) { songRepo.listAllIndexedFilePaths() }
                if (runId != orphanRunSeq) return@launch
                val report = orphanScannerService.scanOrphanFiles(
                    scanDirs = listOf(scanDir),
                    allowedExtensions = settings.allowedExtensions,
                    indexedFilePaths = indexedPaths,
                    cancelFlag = cancelFlag,
                    onProgress = { p ->
                        SwingUtilities.invokeLater {
                            if (cancelFlag.get() || runId != orphanRunSeq) return@invokeLater
                            orphanSummaryLabel.text =
                                "掃描中：${p.currentDirName}（已檢查 ${p.visitedFiles} 檔、未入庫 ${p.orphanCount} 檔、空資料夾 ${p.emptyDirCount} 個）"
                        }
                    }
                )
                if (runId != orphanRunSeq) return@launch

                lastOrphanReport = report
                orphanTableModel.setItems(report.orphans)
                sendAllOrphansBtn.isEnabled = report.orphans.isNotEmpty()
                exportOrphansCsvBtn.isEnabled = report.orphans.isNotEmpty()
                cleanEmptyDirsBtn.isEnabled = report.emptyDirs.isNotEmpty()
                cleanEmptyDirsBtn.text = "清理空資料夾 (${report.emptyDirs.size})"

                val stateWord = if (report.cancelled) "已中斷" else "完成"
                orphanSummaryLabel.text =
                    "掃描$stateWord：共掃描 ${report.totalCandidateFiles} 檔 | 未入庫孤兒檔 ${report.orphans.size} 個 | 空子資料夾 ${report.emptyDirs.size} 個"
                orphanSummaryLabel.foreground = if (report.orphans.isEmpty()) KtvTheme.C_SUCCESS else KtvTheme.C_WARN
                onToast("孤兒檔掃描$stateWord：發現 ${report.orphans.size} 個未入庫檔案")
            } finally {
                if (runId == orphanRunSeq) {
                    startOrphanScanBtn.isEnabled = true
                    cancelOrphanScanBtn.isEnabled = false
                }
            }
        }
    }

    private fun cancelOrphanScan() {
        orphanCancelFlag.set(true)
        cancelOrphanScanBtn.isEnabled = false
        onToast("正在中斷孤兒檔掃描…")
    }

    private fun sendOrphansToWorkspace(selectedOnly: Boolean) {
        val items = if (selectedOnly) {
            orphanTable.selectedRows.toList().mapNotNull { orphanTableModel.itemAt(orphanTable.convertRowIndexToModel(it)) }
        } else {
            orphanTableModel.allItems()
        }
        val files = items.map { it.file }.filter { it.isFile }
        if (files.isEmpty()) return
        onSendFilesToAddWorkspace(files)
        onToast("已將 ${files.size} 個未入庫檔案送至加歌工作區（Dry Run 預覽）")
    }

    private fun cleanEmptyDirectories() {
        val report = lastOrphanReport ?: return
        if (report.emptyDirs.isEmpty()) return
        val confirm = JOptionPane.showConfirmDialog(
            this,
            "確定要刪除 ${report.emptyDirs.size} 個完全空的子資料夾嗎？\n（會再次檢查確保資料夾內無任何檔案才刪除）",
            "確認清理空資料夾",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                orphanScannerService.deleteEmptyDirectories(report.emptyDirs)
            }
            lastOrphanReport = report.copy(emptyDirs = emptyList())
            cleanEmptyDirsBtn.isEnabled = false
            cleanEmptyDirsBtn.text = "清理空資料夾 (0)"
            onToast("已安全移除 $deleted 個空子資料夾")
        }
    }

    private fun exportOrphansCsv() {
        val report = lastOrphanReport ?: return
        val chooser = JFileChooser().apply {
            dialogTitle = "匯出未入庫孤兒檔清單 (CSV)"
            selectedFile = File("songmgr_orphan_files.csv")
            fileFilter = FileNameExtensionFilter("CSV 檔案 (*.csv)", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val outFile = chooser.selectedFile
        uiScope.launch {
            withContext(Dispatchers.IO) { report.exportToCsv(outFile) }
            onToast("已匯出孤兒檔清單 CSV：${outFile.name}")
        }
    }

    private fun exportScanIssuesCsv() {
        val report = lastScanReport ?: return
        val chooser = JFileChooser().apply {
            dialogTitle = "匯出異常掃描清單 (CSV)"
            selectedFile = File("songmgr_integrity_issues.csv")
            fileFilter = FileNameExtensionFilter("CSV 檔案 (*.csv)", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val outFile = chooser.selectedFile
        uiScope.launch {
            withContext(Dispatchers.IO) { report.exportIssuesToCsv(outFile) }
            onToast("已匯出異常清單 CSV：${outFile.name}")
        }
    }

    private fun exportScanIssuesJson() {
        val report = lastScanReport ?: return
        val chooser = JFileChooser().apply {
            dialogTitle = "匯出異常掃描清單 (JSON)"
            selectedFile = File("songmgr_integrity_issues.json")
            fileFilter = FileNameExtensionFilter("JSON 檔案 (*.json)", "json")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val outFile = chooser.selectedFile
        uiScope.launch {
            withContext(Dispatchers.IO) { report.exportIssuesToJson(outFile) }
            onToast("已匯出異常清單 JSON：${outFile.name}")
        }
    }

    private fun cleanMissingGhostRecords() {
        val report = lastScanReport ?: return
        val missing = report.issues.filter { it.status == MediaHealthStatus.MISSING_FILE }
        if (missing.isEmpty()) return

        val confirm = JOptionPane.showConfirmDialog(
            this,
            "即將從資料庫清理 ${missing.size} 筆「檔案已遺失」的幽靈紀錄。\n（不會對任何實體檔案做刪除操作）確定執行嗎？",
            "確認清理幽靈紀錄",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            var removed = 0
            withContext(Dispatchers.IO) {
                for (item in missing) {
                    if (songRepo.deleteById(item.songId, cleanOrphanArtists = true)) removed++
                }
            }
            val remaining = report.issues.filter { it.status != MediaHealthStatus.MISSING_FILE }
            issueTableModel.setIssues(remaining)
            cleanMissingBtn.isEnabled = false
            onLibraryMutated()
            onToast("已清理 $removed 筆遺失檔案之資料庫幽靈紀錄")
        }
    }

    private fun exportJsonBackup() {
        val chooser = JFileChooser().apply {
            dialogTitle = "匯出歌庫完整備份 (JSON)"
            selectedFile = File("songmgr_backup_${System.currentTimeMillis()}.json")
            fileFilter = FileNameExtensionFilter("JSON 備份檔 (*.json)", "json")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val outFile = chooser.selectedFile

        uiScope.launch {
            val summary = backupService.exportLibraryToJson(outFile)
            onToast("備份成功：共匯出 ${summary.songCount} 首歌曲、${summary.singerCount} 位歌手")
            JOptionPane.showMessageDialog(
                this@MaintenanceAndBackupPanel,
                "完整 JSON 備份已儲存至：\n${summary.outputFile.absolutePath}\n\n包含歌曲 ${summary.songCount} 首、歌手 ${summary.singerCount} 位與系統設定。",
                "備份完成",
                JOptionPane.INFORMATION_MESSAGE
            )
        }
    }

    private fun exportSongsCsv() {
        val chooser = JFileChooser().apply {
            dialogTitle = "匯出歌單清冊 (CSV)"
            selectedFile = File("songmgr_songs_${System.currentTimeMillis()}.csv")
            fileFilter = FileNameExtensionFilter("CSV 檔案 (*.csv)", "csv")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        val outFile = chooser.selectedFile

        uiScope.launch {
            val summary = backupService.exportSongsToCsv(outFile)
            onToast("已匯出 CSV 歌單清冊（共 ${summary.songCount} 首）")
        }
    }

    private fun restoreFromJsonBackup() {
        val chooser = JFileChooser().apply {
            dialogTitle = "選擇要還原的 SongMgr JSON 備份檔"
            fileFilter = FileNameExtensionFilter("JSON 備份檔 (*.json)", "json")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val inFile = chooser.selectedFile

        uiScope.launch {
            val inspect = runCatching { withContext(Dispatchers.IO) { backupService.inspectJsonBackup(inFile) } }
                .getOrElse { ex ->
                    JOptionPane.showMessageDialog(
                        this@MaintenanceAndBackupPanel,
                        "讀取備份檔失敗：${ex.message}",
                        "錯誤",
                        JOptionPane.ERROR_MESSAGE
                    )
                    return@launch
                }

            val overwriteCheck = JCheckBox("覆寫資料庫中已存在相同路徑的歌曲欄位", false)
            val settingsCheck = JCheckBox("一併還原系統設定與命名規則", false).apply {
                isEnabled = inspect.hasSettings
            }
            val msgPanel = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(javax.swing.JLabel("備份檔摘要：歌曲 ${inspect.songCount} 首、歌手 ${inspect.singerCount} 位"))
                add(Box.createVerticalStrut(8))
                add(overwriteCheck)
                add(settingsCheck)
            }
            val confirm = JOptionPane.showConfirmDialog(
                this@MaintenanceAndBackupPanel,
                msgPanel,
                "確認從備份還原",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE
            )
            if (confirm != JOptionPane.OK_OPTION) return@launch

            val result = backupService.restoreFromJson(
                backupFile = inFile,
                overwriteExistingPaths = overwriteCheck.isSelected,
                restoreSettings = settingsCheck.isSelected
            )
            onLibraryMutated()
            onToast("還原完成：歌曲 ${result.restoredSongs} 首（略過重複 ${result.skippedExistingSongs} 首）、歌手 ${result.restoredSingers} 位")
        }
    }

    private fun previewRootReplacement() {
        val oldRoot = oldRootField.text.trim()
        val newRoot = newRootField.text.trim()
        if (oldRoot.isEmpty() || newRoot.isEmpty()) {
            JOptionPane.showMessageDialog(this, "請同時填寫「舊根目錄」與「新根目錄」。", "提示", JOptionPane.INFORMATION_MESSAGE)
            return
        }

        uiScope.launch {
            val previews = withContext(Dispatchers.IO) {
                songRepo.previewReplaceRootPath(oldRoot, newRoot)
            }
            previewedOldRoot = oldRoot
            previewedNewRoot = newRoot
            pathPreviewModel.setPreviews(previews)
            val conflicts = previews.count { it.conflict }
            if (previews.isEmpty()) {
                pathStatusLabel.text = "找不到路徑符合「$oldRoot」開頭的歌曲紀錄"
                pathStatusLabel.foreground = KtvTheme.C_MUTED
                applyReplaceBtn.isEnabled = false
            } else if (conflicts > 0) {
                pathStatusLabel.text = "Dry Run 預覽：共 ${previews.size} 筆，但偵測到 $conflicts 筆路徑衝突，已禁止執行取代"
                pathStatusLabel.foreground = KtvTheme.C_DANGER
                applyReplaceBtn.isEnabled = false
            } else {
                pathStatusLabel.text = "Dry Run 預覽通過：共 ${previews.size} 筆可安全取代，0 筆衝突，請按「2. 確認執行取代」"
                pathStatusLabel.foreground = KtvTheme.C_SUCCESS
                applyReplaceBtn.isEnabled = true
            }
        }
    }

    private fun executeRootReplacement() {
        val oldRoot = oldRootField.text.trim()
        val newRoot = newRootField.text.trim()
        if (oldRoot != previewedOldRoot || newRoot != previewedNewRoot) {
            JOptionPane.showMessageDialog(
                this,
                "「舊根目錄」或「新根目錄」文字已修改，請先重新點擊「1. Dry Run 預覽取代」確認無衝突後再套用。",
                "請重新預覽",
                JOptionPane.WARNING_MESSAGE
            )
            return
        }
        val previews = pathPreviewModel.allPreviews()
        if (previews.isEmpty() || previews.any { it.conflict }) return

        val confirm = JOptionPane.showConfirmDialog(
            this,
            "即將把資料庫中 ${previews.size} 首歌曲的路徑前綴：\n「$oldRoot」\n取代為：\n「$newRoot」\n\n確定要執行嗎？",
            "確認批次取代根目錄路徑",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        uiScope.launch {
            val updated = withContext(Dispatchers.IO) {
                songRepo.replaceRootPath(oldRoot, newRoot)
            }
            pathPreviewModel.setPreviews(emptyList())
            applyReplaceBtn.isEnabled = false
            pathStatusLabel.text = "已成功取代 $updated 首歌曲的根目錄路徑"
            pathStatusLabel.foreground = KtvTheme.C_CYAN
            onLibraryMutated()
            onToast("已批次更新 $updated 筆歌曲路徑")
        }
    }

    private fun chooseRootDir(target: JTextField) {
        val chooser = JFileChooser().apply {
            dialogTitle = "選擇歌庫資料夾"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            target.text = chooser.selectedFile.absolutePath
        }
    }
}

private class IntegrityIssueTableModel : AbstractTableModel() {
    private val cols = arrayOf("編號", "歌名", "歌手", "異常狀態", "詳細說明", "檔案路徑")
    private var rows: List<IntegrityIssueItem> = emptyList()

    fun setIssues(items: List<IntegrityIssueItem>) {
        rows = items.toList()
        fireTableDataChanged()
    }

    fun itemAt(row: Int): IntegrityIssueItem? = rows.getOrNull(row)

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = cols.size
    override fun getColumnName(column: Int): String = cols[column]

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val item = rows[rowIndex]
        return when (columnIndex) {
            0 -> item.songCode ?: "—"
            1 -> item.title
            2 -> item.singerDisplay
            3 -> item.status.displayLabel
            4 -> item.detail
            5 -> item.filePath
            else -> ""
        }
    }
}

private class ReplayGainTableModel : AbstractTableModel() {
    private val cols = arrayOf("編號", "歌名", "歌手", "原音量", "實測增益 (dB)", "建議補償", "狀態", "說明")
    private var rows: List<ReplayGainItemResult> = emptyList()

    fun setItems(items: List<ReplayGainItemResult>) {
        rows = items.toList()
        fireTableDataChanged()
    }

    fun itemAt(row: Int): ReplayGainItemResult? = rows.getOrNull(row)

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = cols.size
    override fun getColumnName(column: Int): String = cols[column]

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val item = rows[rowIndex]
        return when (columnIndex) {
            0 -> item.songCode ?: "—"
            1 -> item.title
            2 -> item.singerDisplay
            3 -> if (item.oldVolumeOffset > 0) "+${item.oldVolumeOffset}" else item.oldVolumeOffset.toString()
            4 -> item.trackGainDb?.let { String.format(Locale.ROOT, "%+.2f dB", it) } ?: "—"
            5 -> item.suggestedVolumeOffset?.let { if (it > 0) "+$it" else it.toString() } ?: "—"
            6 -> item.status.displayLabel
            7 -> item.detail
            else -> ""
        }
    }
}

private class OrphanFileTableModel : AbstractTableModel() {
    private val cols = arrayOf("檔名", "格式", "檔案大小", "完整路徑")
    private var rows: List<OrphanFileItem> = emptyList()

    fun setItems(items: List<OrphanFileItem>) {
        rows = items.toList()
        fireTableDataChanged()
    }

    fun itemAt(row: Int): OrphanFileItem? = rows.getOrNull(row)

    fun allItems(): List<OrphanFileItem> = rows

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = cols.size
    override fun getColumnName(column: Int): String = cols[column]

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val item = rows[rowIndex]
        return when (columnIndex) {
            0 -> item.fileName
            1 -> item.extension.uppercase(Locale.ROOT)
            2 -> SongDuplicateMatcher.formatFileSize(item.sizeBytes)
            3 -> item.file.absolutePath
            else -> ""
        }
    }
}

private class PathReplacementTableModel : AbstractTableModel() {
    private val cols = arrayOf("歌名", "原檔案路徑", "取代後新路徑", "Dry Run 檢查")
    private var rows: List<PathReplacementPreview> = emptyList()

    fun setPreviews(items: List<PathReplacementPreview>) {
        rows = items.toList()
        fireTableDataChanged()
    }

    fun allPreviews(): List<PathReplacementPreview> = rows

    override fun getRowCount(): Int = rows.size
    override fun getColumnCount(): Int = cols.size
    override fun getColumnName(column: Int): String = cols[column]

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val item = rows[rowIndex]
        return when (columnIndex) {
            0 -> item.title
            1 -> item.oldPath
            2 -> item.newPath
            3 -> if (item.conflict) "[衝突] ${item.conflictReason}" else "[可安全取代]"
            else -> ""
        }
    }
}
