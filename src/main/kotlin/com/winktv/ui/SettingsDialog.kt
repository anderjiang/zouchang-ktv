package com.winktv.ui

import com.winktv.AppInfo
import com.winktv.data.settings.KtvSettingsSnapshot
import com.winktv.data.settings.PublicPlaybackSource
import com.winktv.data.settings.VolumeStartupStrategy
import com.winktv.data.storage.AppPaths
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.AudioDeviceOption
import com.winktv.domain.player.PlaybackMode
import com.winktv.domain.player.VocalMode
import com.winktv.domain.scan.CleanupCoordinator
import com.winktv.domain.scan.CleanupScope
import com.winktv.playback.mpv.LibMpv
import com.winktv.server.KtvController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JTextField
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.border.EmptyBorder
import javax.swing.plaf.basic.BasicComboBoxUI
import javax.swing.plaf.basic.BasicComboPopup
import javax.swing.plaf.basic.ComboPopup

/**
 * 系統設定對話框（草稿模式：所有修改於按下「確認儲存並套用」才實際寫入與套用）。
 * 曲庫加歌、歌手／歌曲資料編輯與維護已統一移交至獨立的 SongMgr.exe。
 */
class SettingsDialog(
    owner: JFrame,
    private val controller: KtvController,
    private val displayManager: StageDisplayManager,
    private val uiScope: CoroutineScope,
    private val onSettingsApplied: (KtvSettingsSnapshot) -> Unit,
    private val onToast: (String) -> Unit
) : JDialog(owner, "走唱 zouchang-ktv 系統設定  (${AppInfo.displayVersion})", true) {

    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)

    private var original: KtvSettingsSnapshot = controller.settingsStore.load()
    private var draft: KtvSettingsSnapshot = original.copy()
    private var isSaving = false
    private val saveBtn = KtvButton(
        "確認儲存並套用",
        primary = true,
        fontSize = KtvTheme.FONT_BODY,
        minHeight = KtvTheme.MIN_BUTTON_HEIGHT
    ).apply {
        addActionListener { saveAndApply() }
    }

    // Responsive layout tracking
    private var isNarrowLayout = false
    private val navHost = JPanel(BorderLayout()).apply { isOpaque = false }
    private val navButtons = LinkedHashMap<String, KtvButton>()
    private val formGrids = mutableListOf<JPanel>()
    private lateinit var networkTopPanel: JPanel
    private lateinit var networkLeftForm: JPanel
    private lateinit var networkRightQr: KtvRoundedPanel

    // Section 1: 播放與雙螢幕
    private val playbackModeCombo = styleCombo(JComboBox(arrayOf("順序播放", "單曲循環")))
    private val idleFullscreenCombo = styleCombo(JComboBox(arrayOf("關閉", "15 秒", "30 秒", "60 秒")))
    private val monitorCombo = styleCombo(JComboBox<MonitorChoice>())
    private val dualScreenCheck = styleCheck(JCheckBox("啟用雙螢幕延伸舞台（主螢幕點歌、副螢幕全螢幕播 MV）", draft.dualScreenEnabled))
    private val showOsdCheck = styleCheck(JCheckBox("顯示歌曲資訊橫幅與側掛同步歌詞（.lrc / .srt / .ass）", draft.showSongInfoOnOsd))

    private val ytQualityCombo = styleCombo(JComboBox(arrayOf("1080p (推薦 Win10/11)", "720p (節省頻寬)")))
    private val publicPlayCheck = styleCheck(JCheckBox("啟用閒置自動輪播（待播為空時自動背景播放）", draft.publicPlaybackEnabled))
    private val publicSourceCombo = styleCombo(JComboBox(arrayOf("排行金曲", "我的最愛", "全部曲庫")))
    private val publicVocalCombo = styleCombo(JComboBox(arrayOf("原唱（適合待機背景音樂）", "伴唱")))

    // Section 2: 聲音設定
    private val audioDeviceCombo = styleCombo(JComboBox<AudioDeviceChoice>())
    private val defaultVocalCombo = styleCombo(JComboBox(arrayOf("伴唱", "原唱")))
    private val defaultChannelCombo = styleCombo(JComboBox(arrayOf("左伴唱 / 右原唱", "左原唱 / 右伴唱", "立體聲（伴唱消人聲）")))
    private val resetKeyCheck = styleCheck(JCheckBox("切歌自動重設升降調回原調 (0)", draft.resetKeyOnTrackChange))
    private val resetVocalCheck = styleCheck(JCheckBox("切歌自動重設為預設人聲模式", draft.resetVocalOnTrackChange))

    private val volumeStrategyCombo = styleCombo(JComboBox(arrayOf("記住上次音量", "開機安全音量 80%")))
    private val maxVolSlider = JSlider(50, 100, draft.maxAppVolume.coerceIn(50, 100)).apply {
        isOpaque = false
        preferredSize = Dimension(160, 32)
    }
    private val maxVolLabel = KtvTheme.label("${draft.maxAppVolume}%", KtvTheme.FONT_ACTION, KtvTheme.C_CYAN, true)
    private val autoDetectChannelCheck = styleCheck(JCheckBox("背景自動抽樣判定未標記歌曲之左右聲道／立體聲", draft.autoDetectChannelMap))

    // Section 3: 手機遙控
    private val portField = KtvTheme.textField("8765", 17).apply {
        text = draft.serverPort.toString()
        preferredSize = Dimension(140, KtvTheme.MIN_BUTTON_HEIGHT)
        minimumSize = Dimension(120, KtvTheme.MIN_BUTTON_HEIGHT)
    }
    private val pinField = KtvTheme.textField("留空關閉，或輸入 4 位數字", 17).apply {
        text = draft.lanPin
        preferredSize = Dimension(240, KtvTheme.MIN_BUTTON_HEIGHT)
        minimumSize = Dimension(180, KtvTheme.MIN_BUTTON_HEIGHT)
    }
    private val urlLabel = KtvTheme.label("讀取中…", KtvTheme.FONT_ACTION, KtvTheme.C_CYAN, true)
    private val qrLabel = JLabel()

    // Section 4: 系統設定（應急 USB 掃描與工具）
    private val usbScanStatusLabel = KtvTheme.label("插上隨身碟後可在此臨時掃描點歌（不會寫入本機曲庫）", KtvTheme.FONT_SECONDARY, KtvTheme.C_MUTED)
    private val removeUnmountedCheck = styleCheck(JCheckBox("拔除 USB 時自動移除待播中該隨身碟曲目", draft.removeUnmountedFromQueue))

    private val tabCardLayout = CardLayout()
    private val tabCardHost = KtvRoundedPanel(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, 14).apply {
        layout = tabCardLayout
        border = EmptyBorder(6, 6, 6, 6)
    }
    private val tabSpecs = listOf(
        "playback" to ("播放與雙螢幕" to buildPlaybackTab()),
        "audio" to ("聲音設定" to buildAudioTab()),
        "remote" to ("手機遙控" to buildRemoteTab()),
        "system" to ("系統設定" to buildSystemTab())
    )

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        size = Dimension(940, 680)
        minimumSize = Dimension(680, 560)
        setLocationRelativeTo(owner)
        contentPane = KtvGradientPanel().apply {
            layout = BorderLayout(12, 12)
            border = EmptyBorder(14, 16, 14, 16)
        }

        for ((key, pair) in tabSpecs) {
            val (title, panel) = pair
            tabCardHost.add(panel, key)
            val btn = KtvButton(title, primary = (key == "playback"), fontSize = KtvTheme.FONT_ACTION, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                addActionListener { selectTab(key) }
            }
            navButtons[key] = btn
        }
        selectTab("playback")

        add(navHost, BorderLayout.WEST)
        add(tabCardHost, BorderLayout.CENTER)

        val footer = JPanel(BorderLayout(10, 0)).apply {
            isOpaque = false
            val hint = KtvTheme.label("曲庫加歌、編輯與資料庫維護請使用 SongMgr.exe", KtvTheme.FONT_SECONDARY, KtvTheme.C_MUTED)
            val btns = JPanel(FlowLayout(FlowLayout.RIGHT, 10, 4)).apply {
                isOpaque = false
                val cancelBtn = KtvButton("取消", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener { dispose() }
                }
                add(cancelBtn)
                add(saveBtn)
            }
            add(hint, BorderLayout.WEST)
            add(btns, BorderLayout.EAST)
        }
        add(footer, BorderLayout.SOUTH)

        rebuildNavLayout(narrow = false)

        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                applyResponsiveLayout()
            }
        })
        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent?) {
                dialogScope.cancel()
            }
        })
        loadInitialState()
    }

    override fun dispose() {
        dialogScope.cancel()
        super.dispose()
    }

    private fun selectTab(key: String) {
        tabCardLayout.show(tabCardHost, key)
        for ((k, btn) in navButtons) {
            btn.setAccent(primary = (k == key))
        }
    }

    private fun applyResponsiveLayout() {
        if (width <= 0) return
        val wantNarrow = width < NARROW_BREAKPOINT
        if (wantNarrow == isNarrowLayout) return
        isNarrowLayout = wantNarrow

        rebuildNavLayout(wantNarrow)

        val cols = if (wantNarrow) 1 else 2
        val vGap = if (wantNarrow) 8 else 12
        for (grid in formGrids) {
            grid.layout = GridLayout(0, cols, 16, vGap)
            grid.revalidate()
        }

        if (::networkTopPanel.isInitialized) {
            networkTopPanel.removeAll()
            networkTopPanel.add(networkLeftForm, BorderLayout.CENTER)
            if (wantNarrow) {
                networkRightQr.preferredSize = Dimension(260, 260)
                networkTopPanel.add(networkRightQr, BorderLayout.SOUTH)
            } else {
                networkRightQr.preferredSize = Dimension(250, 300)
                networkTopPanel.add(networkRightQr, BorderLayout.EAST)
            }
            networkTopPanel.revalidate()
        }

        revalidate()
        repaint()
    }

    private fun rebuildNavLayout(narrow: Boolean) {
        contentPane.remove(navHost)
        navHost.removeAll()
        if (narrow) {
            val row = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
                isOpaque = false
                for (btn in navButtons.values) {
                    btn.horizontalAlignment = SwingConstants.CENTER
                    add(btn)
                }
            }
            navHost.preferredSize = null
            navHost.add(row, BorderLayout.CENTER)
            contentPane.add(navHost, BorderLayout.NORTH)
        } else {
            val sidebar = KtvRoundedPanel(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, 14).apply {
                layout = BorderLayout()
                border = EmptyBorder(12, 10, 12, 10)
                val stack = JPanel(GridLayout(0, 1, 0, 10)).apply {
                    isOpaque = false
                    for (btn in navButtons.values) {
                        btn.horizontalAlignment = SwingConstants.LEFT
                        add(btn)
                    }
                }
                add(stack, BorderLayout.NORTH)
            }
            navHost.preferredSize = Dimension(210, 0)
            navHost.add(sidebar, BorderLayout.CENTER)
            contentPane.add(navHost, BorderLayout.WEST)
        }
    }

    private fun buildPlaybackTab(): JPanel {
        val root = createSectionStack()
        root.add(sectionTitle("播放與顯示（常用設定）"))
        root.add(Box.createVerticalStrut(8))

        val formGrid = createFormGrid().apply {
            add(formLabel("預設播放模式"))
            add(playbackModeCombo)
            add(formLabel("閒置自動進入全螢幕（單螢幕）"))
            add(idleFullscreenCombo)
            add(formLabel("雙螢幕延伸舞台目標螢幕"))
            add(monitorCombo)
        }
        val mainCard = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(formGrid)
            add(Box.createVerticalStrut(12))
            add(dualScreenCheck)
            add(Box.createVerticalStrut(8))
            add(showOsdCheck)
        }
        root.add(mainCard)
        root.add(Box.createVerticalStrut(14))

        val advContent = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            val advGrid = createFormGrid().apply {
                add(formLabel("YouTube 最高解析度上限"))
                add(ytQualityCombo)
                add(formLabel("閒置輪播歌單來源"))
                add(publicSourceCombo)
                add(formLabel("閒置輪播預設人聲"))
                add(publicVocalCombo)
            }
            add(publicPlayCheck)
            add(Box.createVerticalStrut(10))
            add(advGrid)
        }
        root.add(createCollapsibleSection("進階播放設定（YouTube 畫質與閒置輪播）", advContent))
        return wrapScrollable(root)
    }

    private fun buildAudioTab(): JPanel {
        val root = createSectionStack()
        root.add(sectionTitle("聲音與伴唱（常用設定）"))
        root.add(Box.createVerticalStrut(8))

        val formGrid = createFormGrid().apply {
            add(formLabel("Windows 音訊輸出裝置 (libmpv)"))
            add(audioDeviceCombo)
            add(formLabel("啟動預設人聲模式"))
            add(defaultVocalCombo)
            add(formLabel("未標記歌曲預設聲道對應"))
            add(defaultChannelCombo)
        }
        val mainCard = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(formGrid)
            add(Box.createVerticalStrut(12))
            add(resetKeyCheck)
            add(Box.createVerticalStrut(8))
            add(resetVocalCheck)
        }
        root.add(mainCard)
        root.add(Box.createVerticalStrut(14))

        val advContent = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            val advGrid = createFormGrid().apply {
                add(formLabel("啟動音量策略"))
                add(volumeStrategyCombo)
                add(formLabel("App 內部音量安全上限"))
                add(JPanel(BorderLayout(10, 0)).apply {
                    isOpaque = false
                    maxVolSlider.addChangeListener { maxVolLabel.text = "${maxVolSlider.value}%" }
                    add(maxVolSlider, BorderLayout.CENTER)
                    add(maxVolLabel, BorderLayout.EAST)
                })
            }
            add(advGrid)
            add(Box.createVerticalStrut(12))
            add(autoDetectChannelCheck)
        }
        root.add(createCollapsibleSection("進階音訊設定（啟動音量與自動聲道判定）", advContent))
        return wrapScrollable(root)
    }

    private fun buildRemoteTab(): JPanel {
        val root = createSectionStack()
        root.add(sectionTitle("手機掃碼點歌"))
        root.add(Box.createVerticalStrut(8))

        networkLeftForm = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)

            add(formLabel("區網手機點歌 Port（預設 8765）", bold = true))
            add(Box.createVerticalStrut(6))
            val portRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(portField)
                for (p in listOf(8765, 8888, 9000)) {
                    add(KtvButton("$p", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                        addActionListener { portField.text = p.toString() }
                    })
                }
            }
            add(portRow)
            add(Box.createVerticalStrut(14))

            add(formLabel("4 位數 PIN 保護（留空代表免密碼直接點歌）", bold = true))
            add(Box.createVerticalStrut(6))
            pinField.maximumSize = Dimension(280, KtvTheme.MIN_BUTTON_HEIGHT)
            pinField.alignmentX = LEFT_ALIGNMENT
            add(pinField)
            add(Box.createVerticalStrut(14))

            add(formLabel("目前區網服務網址：", bold = true))
            add(Box.createVerticalStrut(4))
            urlLabel.alignmentX = LEFT_ALIGNMENT
            add(urlLabel)
            add(Box.createVerticalStrut(8))
            add(KtvButton("複製點歌網址", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                alignmentX = LEFT_ALIGNMENT
                addActionListener {
                    copyToClipboard(controller.serverUrl())
                    onToast("已複製網址：${controller.serverUrl()}")
                }
            })
        }

        networkRightQr = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
            layout = BorderLayout(8, 8)
            border = EmptyBorder(14, 14, 14, 14)
            preferredSize = Dimension(250, 300)
            add(KtvTheme.label("手機掃碼點歌 QR Code", KtvTheme.FONT_ACTION, KtvTheme.C_TEXT, true).apply {
                horizontalAlignment = JLabel.CENTER
            }, BorderLayout.NORTH)
            qrLabel.horizontalAlignment = JLabel.CENTER
            add(qrLabel, BorderLayout.CENTER)
        }

        networkTopPanel = JPanel(BorderLayout(12, 12)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            add(networkLeftForm, BorderLayout.CENTER)
            add(networkRightQr, BorderLayout.EAST)
        }
        root.add(networkTopPanel)
        return wrapScrollable(root)
    }

    private fun buildSystemTab(): JPanel {
        val root = createSectionStack()
        root.add(sectionTitle("系統設定與版本資訊"))
        root.add(Box.createVerticalStrut(8))

        // 卡片 1：系統資訊與版本
        val infoCard = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(formLabel("系統資訊與版本", bold = true))
            add(Box.createVerticalStrut(8))
            add(KtvTheme.label("軟體版本：走唱 zouchang-ktv ${AppInfo.displayVersion}", KtvTheme.FONT_ACTION, KtvTheme.C_GOLD, true).apply {
                alignmentX = LEFT_ALIGNMENT
            })
            add(Box.createVerticalStrut(4))
            add(KtvTheme.label("Java 環境：Java ${System.getProperty("java.version") ?: "unknown"}", KtvTheme.FONT_SECONDARY, KtvTheme.C_MUTED).apply {
                alignmentX = LEFT_ALIGNMENT
            })
            add(Box.createVerticalStrut(4))
            val libStatus = if (LibMpv.isAvailable()) {
                "libmpv 引擎：已載入 (${LibMpv.loadedDllPath})"
            } else {
                "libmpv 引擎：未載入 (${LibMpv.loadError ?: "請檢查 native/win64/libmpv-2.dll"})"
            }
            add(KtvTheme.label(libStatus, KtvTheme.FONT_SECONDARY, KtvTheme.C_MUTED).apply { alignmentX = LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(4))
            add(KtvTheme.label("資料儲存目錄：${AppPaths.dataDir().absolutePath}", KtvTheme.FONT_SECONDARY, KtvTheme.C_MUTED).apply {
                alignmentX = LEFT_ALIGNMENT
            })
            add(Box.createVerticalStrut(4))
            add(KtvTheme.label("曲庫加歌、歌曲／歌手編輯與資料庫維護，請執行同目錄下的 SongMgr.exe", KtvTheme.FONT_SECONDARY, KtvTheme.C_CYAN).apply {
                alignmentX = LEFT_ALIGNMENT
            })
        }
        root.add(infoCard)
        root.add(Box.createVerticalStrut(12))

        // 卡片 2：應急 USB 隨身碟臨時點歌
        val usbCard = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)

            add(formLabel("應急 USB 隨身碟臨時點歌", bold = true))
            add(Box.createVerticalStrut(6))
            val usbFolderField = KtvTheme.textField("留空則掃描全部已插上的 USB 隨身碟", KtvTheme.FONT_BODY).apply {
                preferredSize = Dimension(320, KtvTheme.MIN_BUTTON_HEIGHT)
                minimumSize = Dimension(180, KtvTheme.MIN_BUTTON_HEIGHT)
            }
            lateinit var scanAllUsbBtn: KtvButton
            lateinit var scanFolderUsbBtn: KtvButton

            fun runUsbScan(targetDir: java.io.File?) {
                dialogScope.launch {
                    scanAllUsbBtn.isEnabled = false
                    scanFolderUsbBtn.isEnabled = false
                    usbScanStatusLabel.foreground = KtvTheme.C_WARN
                    usbScanStatusLabel.text = if (targetDir != null) {
                        "正在掃描指定資料夾：${targetDir.absolutePath}…"
                    } else {
                        "正在掃描全部 USB 隨身碟曲目…"
                    }
                    try {
                        val sum = withContext(uiScope.coroutineContext) {
                            controller.scanRemovableAsync(targetDirectory = targetDir)
                        }
                        if (!isDisplayable) return@launch
                        val msg = "USB 掃描完成：掃描 ${sum.scannedFiles} 首，新增/更新 ${sum.changedFiles} 首（略過重複 ${sum.skippedDuplicateFiles} 首）"
                        usbScanStatusLabel.foreground = KtvTheme.C_SUCCESS
                        usbScanStatusLabel.text = msg
                        onToast(msg)
                    } catch (e: Exception) {
                        if (isDisplayable) {
                            usbScanStatusLabel.foreground = KtvTheme.C_DANGER
                            usbScanStatusLabel.text = "USB 掃描失敗：${e.message}"
                        }
                    } finally {
                        if (isDisplayable) {
                            scanAllUsbBtn.isEnabled = true
                            scanFolderUsbBtn.isEnabled = true
                        }
                    }
                }
            }

            val usbDirRow = JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(KtvTheme.label("指定資料夾：", KtvTheme.FONT_SECONDARY, KtvTheme.C_MUTED), BorderLayout.WEST)
                add(usbFolderField, BorderLayout.CENTER)
                val browseBtn = KtvButton("選擇資料夾…", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener {
                        val initialDir = usbFolderField.text.trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let { java.io.File(it) }
                            ?.takeIf { it.isDirectory }
                            ?: controller.volumeProvider.mountedRoots().firstOrNull { it.removable }?.root
                        val chooser = JFileChooser(initialDir).apply {
                            dialogTitle = "選擇要臨時掃描的 USB / 外接資料夾"
                            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                            isAcceptAllFileFilterUsed = false
                        }
                        if (chooser.showOpenDialog(this@SettingsDialog) == JFileChooser.APPROVE_OPTION) {
                            usbFolderField.text = chooser.selectedFile.absolutePath
                        }
                    }
                }
                add(browseBtn, BorderLayout.EAST)
            }
            add(usbDirRow)
            add(Box.createVerticalStrut(8))

            val usbRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                scanFolderUsbBtn = KtvButton("掃描指定資料夾", primary = true, fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener {
                        val raw = usbFolderField.text.trim()
                        if (raw.isEmpty()) {
                            val firstRemovable = controller.volumeProvider.mountedRoots().firstOrNull { it.removable }?.root
                            val chooser = JFileChooser(firstRemovable).apply {
                                dialogTitle = "選擇要臨時掃描的 USB / 外接資料夾"
                                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                                isAcceptAllFileFilterUsed = false
                            }
                            if (chooser.showOpenDialog(this@SettingsDialog) != JFileChooser.APPROVE_OPTION) return@addActionListener
                            usbFolderField.text = chooser.selectedFile.absolutePath
                        }
                        val dir = java.io.File(usbFolderField.text.trim())
                        if (!dir.isDirectory) {
                            usbScanStatusLabel.foreground = KtvTheme.C_DANGER
                            usbScanStatusLabel.text = "找不到資料夾：${dir.absolutePath}"
                            return@addActionListener
                        }
                        runUsbScan(dir)
                    }
                }
                scanAllUsbBtn = KtvButton("掃描全部 USB 隨身碟", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener { runUsbScan(null) }
                }
                add(scanFolderUsbBtn)
                add(scanAllUsbBtn)
            }
            add(usbRow)
            add(Box.createVerticalStrut(6))
            usbScanStatusLabel.alignmentX = LEFT_ALIGNMENT
            add(usbScanStatusLabel)
            add(Box.createVerticalStrut(8))
            add(removeUnmountedCheck)
        }
        root.add(usbCard)
        root.add(Box.createVerticalStrut(12))

        // 卡片 3：網路與個人紀錄工具
        val toolsCard = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(formLabel("網路與個人紀錄工具", bold = true))
            add(Box.createVerticalStrut(6))
            val toolsRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(KtvButton("複製 Windows 防火牆放行指令", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener {
                        val p = portField.text.trim().toIntOrNull() ?: 8765
                        val cmd = "netsh advfirewall firewall add rule name=\"zouchang-ktv LAN $p\" dir=in action=allow protocol=TCP localport=$p profile=private"
                        copyToClipboard(cmd)
                        onToast("已複製防火牆命令（僅限私人網路，請以系統管理員權限於 PowerShell 執行）")
                    }
                })
                add(KtvButton("清除已唱紀錄", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener { runCleanup(CleanupScope.HISTORY_ONLY) }
                })
                add(KtvButton("清空我的最愛", danger = true, fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                    addActionListener { runCleanup(CleanupScope.FAVORITES_ONLY) }
                })
            }
            add(toolsRow)
        }
        root.add(toolsCard)
        return wrapScrollable(root)
    }

    private fun createSectionStack(): JPanel = ScrollableStackPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = EmptyBorder(14, 16, 14, 16)
    }

    private fun wrapScrollable(content: JPanel): JPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        val sp = KtvTheme.styleScrollPane(JScrollPane(content)).apply {
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        }
        add(sp, BorderLayout.CENTER)
    }

    private fun sectionTitle(text: String): JLabel =
        KtvTheme.label(text, KtvTheme.FONT_SONG_TITLE, KtvTheme.C_TEXT, true).apply {
            alignmentX = LEFT_ALIGNMENT
        }

    private fun formLabel(text: String, bold: Boolean = false): JLabel =
        KtvTheme.label(text, KtvTheme.FONT_ACTION, KtvTheme.C_TEXT, bold).apply {
            alignmentX = LEFT_ALIGNMENT
        }

    private fun createCardPanel(): KtvRoundedPanel =
        KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
            border = EmptyBorder(14, 16, 14, 16)
            alignmentX = LEFT_ALIGNMENT
        }

    private fun createFormGrid(): JPanel = JPanel(GridLayout(0, 2, 16, 12)).apply {
        isOpaque = false
        alignmentX = LEFT_ALIGNMENT
        formGrids.add(this)
    }

    private fun createCollapsibleSection(title: String, content: JPanel): JPanel {
        val wrapper = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = LEFT_ALIGNMENT
        }
        content.isVisible = false
        val toggleBtn = KtvButton("› $title（展開）", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
            horizontalAlignment = SwingConstants.LEFT
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, KtvTheme.MIN_BUTTON_HEIGHT)
            addActionListener {
                val expand = !content.isVisible
                content.isVisible = expand
                text = if (expand) "▼ $title（收合）" else "› $title（展開）"
                wrapper.revalidate()
                wrapper.repaint()
            }
        }
        wrapper.add(toggleBtn)
        wrapper.add(Box.createVerticalStrut(8))
        wrapper.add(content)
        return wrapper
    }

    private fun loadInitialState() {
        playbackModeCombo.selectedIndex = if (draft.playbackMode == PlaybackMode.LOOP_SINGLE) 1 else 0
        idleFullscreenCombo.selectedIndex = when (draft.idleFullscreenSeconds) {
            15 -> 1
            30 -> 2
            60 -> 3
            else -> 0
        }
        ytQualityCombo.selectedIndex = if (draft.youtubeMaxHeight <= 720) 1 else 0
        publicSourceCombo.selectedIndex = when (draft.publicPlaybackSource) {
            PublicPlaybackSource.POPULAR -> 0
            PublicPlaybackSource.FAVORITES -> 1
            PublicPlaybackSource.ALL_SONGS -> 2
        }
        publicVocalCombo.selectedIndex = if (draft.publicPlaybackVocalMode == VocalMode.ORIGINAL) 0 else 1

        // 載入螢幕列表
        monitorCombo.removeAllItems()
        val monitors = displayManager.listMonitors()
        monitorCombo.addItem(MonitorChoice("", "自動選擇副螢幕（共偵測 ${monitors.size} 台顯示器）"))
        for (m in monitors) {
            monitorCombo.addItem(MonitorChoice(m.id, m.label))
        }
        if (draft.stageMonitorId.isNotBlank() && monitors.none { it.id == draft.stageMonitorId }) {
            monitorCombo.addItem(MonitorChoice(draft.stageMonitorId, "原設定螢幕（目前未連接）"))
        }
        val selectedMonIdx = (0 until monitorCombo.itemCount).firstOrNull {
            monitorCombo.getItemAt(it).id == draft.stageMonitorId
        } ?: 0
        monitorCombo.selectedIndex = selectedMonIdx

        // 載入音訊裝置、區網網址與 QR Code（背景執行避免阻塞 EDT）
        audioDeviceCombo.removeAllItems()
        audioDeviceCombo.addItem(AudioDeviceChoice(AudioDeviceOption(draft.audioDevice, "載入音效裝置中…")))
        dialogScope.launch {
            val (devices, url, qrImg) = withContext(Dispatchers.IO) {
                val devs = controller.player.listAudioDevices()
                val srvUrl = controller.serverStatus.value.urlOrNull() ?: controller.serverUrl()
                val img = runCatching { KtvTheme.generateQrCode(srvUrl, 210) }.getOrNull()
                Triple(devs, srvUrl, img)
            }
            if (!isDisplayable) return@launch
            audioDeviceCombo.removeAllItems()
            for (d in devices) {
                audioDeviceCombo.addItem(AudioDeviceChoice(d))
            }
            if (draft.audioDevice.isNotBlank() && draft.audioDevice != "auto" &&
                devices.none { it.name == draft.audioDevice }
            ) {
                audioDeviceCombo.addItem(
                    AudioDeviceChoice(AudioDeviceOption(draft.audioDevice, "${draft.audioDevice}（目前未連接）"))
                )
            }
            val selectedDevIdx = (0 until audioDeviceCombo.itemCount).firstOrNull {
                audioDeviceCombo.getItemAt(it).option.name == draft.audioDevice
            } ?: 0
            if (audioDeviceCombo.itemCount > 0) {
                audioDeviceCombo.selectedIndex = selectedDevIdx
            }
            urlLabel.text = url
            qrImg?.let { qrLabel.icon = ImageIcon(it) }
        }

        defaultVocalCombo.selectedIndex = if (draft.defaultVocalMode == VocalMode.ORIGINAL) 1 else 0
        defaultChannelCombo.selectedIndex = when (draft.defaultChannelMap) {
            ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL -> 1
            ChannelMap.STEREO_VOCAL_CANCEL -> 2
            else -> 0
        }
        volumeStrategyCombo.selectedIndex = if (draft.volumeStartupStrategy == VolumeStartupStrategy.SAFE_DEFAULT_80) 1 else 0
    }

    private fun runCleanup(scope: CleanupScope) {
        val label = when (scope) {
            CleanupScope.HISTORY_ONLY -> "清除全部已唱紀錄"
            CleanupScope.FAVORITES_ONLY -> "清空全部我的最愛清單"
            else -> "執行清理"
        }
        val confirm = JOptionPane.showConfirmDialog(
            this,
            "確定要$label 嗎？此操作無法復原。",
            label,
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (confirm != JOptionPane.YES_OPTION) return

        val coordinator = CleanupCoordinator { controller.libraryManager.cleanup(it) }
        dialogScope.launch {
            val result = coordinator.requestCleanup(scope) { false }
            if (result != null) {
                onToast(result)
            }
        }
    }

    private fun saveAndApply() {
        val port = portField.text.trim().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            JOptionPane.showMessageDialog(this, "HTTP Port 必須為 1024 ～ 65535 的整數", "設定錯誤", JOptionPane.WARNING_MESSAGE)
            return
        }
        val pin = pinField.text.trim()
        if (pin.isNotEmpty() && !pin.matches(Regex("^[0-9]{4}$"))) {
            JOptionPane.showMessageDialog(this, "PIN 碼必須為 4 位數字，或留空關閉保護", "設定錯誤", JOptionPane.WARNING_MESSAGE)
            return
        }

        val updated = draft.copy(
            removeUnmountedFromQueue = removeUnmountedCheck.isSelected,
            playbackMode = if (playbackModeCombo.selectedIndex == 1) PlaybackMode.LOOP_SINGLE else PlaybackMode.SEQUENCE,
            idleFullscreenSeconds = when (idleFullscreenCombo.selectedIndex) {
                1 -> 15; 2 -> 30; 3 -> 60; else -> 0
            },
            showSongInfoOnOsd = showOsdCheck.isSelected,
            publicPlaybackEnabled = publicPlayCheck.isSelected,
            publicPlaybackSource = when (publicSourceCombo.selectedIndex) {
                1 -> PublicPlaybackSource.FAVORITES
                2 -> PublicPlaybackSource.ALL_SONGS
                else -> PublicPlaybackSource.POPULAR
            },
            publicPlaybackVocalMode = if (publicVocalCombo.selectedIndex == 1) VocalMode.ACCOMPANIMENT else VocalMode.ORIGINAL,
            dualScreenEnabled = dualScreenCheck.isSelected,
            stageMonitorId = (monitorCombo.selectedItem as? MonitorChoice)?.id.orEmpty(),
            youtubeMaxHeight = if (ytQualityCombo.selectedIndex == 1) 720 else 1080,
            audioDevice = (audioDeviceCombo.selectedItem as? AudioDeviceChoice)?.option?.name ?: "auto",
            defaultVocalMode = if (defaultVocalCombo.selectedIndex == 1) VocalMode.ORIGINAL else VocalMode.ACCOMPANIMENT,
            defaultChannelMap = parseDefaultChannelMap(),
            autoDetectChannelMap = autoDetectChannelCheck.isSelected,
            resetKeyOnTrackChange = resetKeyCheck.isSelected,
            resetVocalOnTrackChange = resetVocalCheck.isSelected,
            volumeStartupStrategy = if (volumeStrategyCombo.selectedIndex == 1) VolumeStartupStrategy.SAFE_DEFAULT_80 else VolumeStartupStrategy.REMEMBER_LAST,
            maxAppVolume = maxVolSlider.value,
            serverPort = port,
            lanPin = pin
        ).normalized()

        if (isSaving) return
        isSaving = true
        saveBtn.isEnabled = false
        dialogScope.launch {
            try {
                val res = controller.applySettingsAsync(original, updated)
                if (!isDisplayable) return@launch
                if (res.isFailure) {
                    JOptionPane.showMessageDialog(
                        this@SettingsDialog,
                        res.exceptionOrNull()?.message ?: "套用設定失敗",
                        "套用失敗",
                        JOptionPane.ERROR_MESSAGE
                    )
                    return@launch
                }
                onSettingsApplied(updated)
                onToast("設定已儲存並套用")
                dispose()
            } finally {
                isSaving = false
                if (isDisplayable) {
                    saveBtn.isEnabled = true
                }
            }
        }
    }

    private fun parseDefaultChannelMap(): ChannelMap = when (defaultChannelCombo.selectedIndex) {
        1 -> ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL
        2 -> ChannelMap.STEREO_VOCAL_CANCEL
        else -> ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
    }

    private fun <T> styleCombo(combo: JComboBox<T>): JComboBox<T> = combo.apply {
        isOpaque = true
        font = KtvTheme.font(KtvTheme.FONT_ACTION)
        background = KtvTheme.C_SURFACE
        foreground = KtvTheme.C_TEXT
        border = BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1)
        preferredSize = Dimension(240, KtvTheme.MIN_BUTTON_HEIGHT)
        minimumSize = Dimension(180, KtvTheme.MIN_BUTTON_HEIGHT)
        setUI(DarkComboBoxUI())
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                lbl.isOpaque = true
                lbl.font = KtvTheme.font(KtvTheme.FONT_ACTION)
                lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                lbl.border = EmptyBorder(6, 10, 6, 10)
                return lbl
            }
        }
    }

    private class DarkComboBoxUI : BasicComboBoxUI() {
        override fun createArrowButton(): JButton = object : JButton() {
            init {
                isBorderPainted = false
                isContentAreaFilled = false
                isFocusPainted = false
                isOpaque = false
                preferredSize = Dimension(32, 32)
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
                val xs = intArrayOf(cx - 5, cx + 5, cx)
                val ys = intArrayOf(cy - 2, cy - 2, cy + 4)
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
    }

    private fun styleCheck(cb: JCheckBox): JCheckBox = cb.apply {
        isOpaque = false
        foreground = KtvTheme.C_TEXT
        font = KtvTheme.font(KtvTheme.FONT_ACTION)
        alignmentX = LEFT_ALIGNMENT
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }

    private class ScrollableStackPanel : JPanel(), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle?, orientation: Int, direction: Int): Int = 24
        override fun getScrollableBlockIncrement(visibleRect: Rectangle?, orientation: Int, direction: Int): Int = 96
        override fun getScrollableTracksViewportWidth(): Boolean = true
        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    private data class MonitorChoice(val id: String, val label: String) {
        override fun toString(): String = label
    }

    private data class AudioDeviceChoice(val option: AudioDeviceOption) {
        override fun toString(): String = "${option.description} (${option.name})"
    }

    companion object {
        private const val NARROW_BREAKPOINT = 780
    }
}
