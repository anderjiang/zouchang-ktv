package com.winktv.ui

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.winktv.data.settings.KtvSettingsSnapshot
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.ChannelOutputMode
import com.winktv.domain.player.KtvPlayerState
import com.winktv.domain.player.PlaybackMode
import com.winktv.domain.player.VocalMode
import com.winktv.domain.scan.LyricLine
import com.winktv.domain.scan.LyricsParser
import com.winktv.server.KtvController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.awt.AWTEvent
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Frame
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.GridLayout
import java.awt.Insets
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.Window
import java.awt.font.FontRenderContext
import java.awt.datatransfer.StringSelection
import java.awt.event.AWTEventListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JWindow
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.EmptyBorder
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener
import javax.swing.text.JTextComponent
import kotlin.math.abs

/**
 * winKTV 固定 1024×768 無邊框點歌主視窗（依設計稿改版）：
 * - 頂部列（可拖曳移動視窗）：winKTV、首頁、搜尋、已點、歷史、本機、YouTube、雙螢幕、設定、最小化、關閉
 * - 首頁雙欄：左側 2×4 點歌卡片；右側上 16:9 MV 預覽／雙螢幕歌詞看板 ＋ 下 已點待播清單與手機 QR 按鈕
 * - 底部全寬進度條 ＋ 單排大型播控列（含一致風格的調性／音量／聲道氣泡彈出面板）
 */
class MainFrame(private val controller: KtvController) : JFrame("走唱 zouchang-ktv — Windows 家庭 KTV 點歌系統") {
    private enum class ScreenMode { HOME, BROWSE, FULLSCREEN }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private var currentSettings: KtvSettingsSnapshot = controller.settingsStore.load()
    private var currentMode: ScreenMode = ScreenMode.HOME
    private var modeBeforeFullscreen: ScreenMode = ScreenMode.HOME

    private val rootPanel = KtvGradientPanel().apply { layout = BorderLayout() }
    private val cardLayout = CardLayout()
    private val centerCardHost = JPanel(cardLayout).apply { isOpaque = false }

    private val videoCanvas = VideoStageCanvas(
        onHwndReady = { hwnd -> controller.player.attachVideoWindow(hwnd) },
        onSingleClick = { onVideoStageSingleClick() },
        onDoubleClick = { onVideoStageDoubleClick() },
        onMouseActivity = { recordActivity() },
        onBeforeDestroyHwnd = { controller.player.detachVideoWindow() }
    )
    private val displayManager = StageDisplayManager(
        canvas = videoCanvas,
        onBeforeDetach = { controller.player.detachVideoWindow() }
    ) {
        uiScope.launch {
            val updated = currentSettings.copy(dualScreenEnabled = false)
            controller.applySettingsAsync(currentSettings, updated)
            currentSettings = updated
            applyDisplayMode()
        }
    }

    // Slots that host videoCanvas in single-screen mode (never reparented during single-screen fullscreen)
    private val previewVideoSlot = JPanel(BorderLayout()).apply {
        background = Color.BLACK
    }
    private val homePanel: JPanel
    private lateinit var homeLeftTiles: JPanel
    private lateinit var homeRightCol: JPanel
    private lateinit var stageCard: KtvRoundedPanel
    private lateinit var stageHintLabel: JLabel
    private lateinit var queueCard: KtvRoundedPanel

    private val dualScreenInfoPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 14).apply {
        layout = BorderLayout(8, 8)
        border = EmptyBorder(14, 16, 14, 16)
    }

    // Header widgets (frameless draggable bar, no persistent LAN IP badge)
    private val headerPanel = JPanel(BorderLayout(8, 0)).apply {
        background = KtvTheme.C_BG
        isOpaque = true
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, KtvTheme.C_BORDER),
            EmptyBorder(0, 16, 0, 12)
        )
        preferredSize = Dimension(WINDOW_WIDTH, HEADER_HEIGHT)
    }
    private val headerHomeBtn = headerBtn("首頁", gold = true)
    private val headerSearchBtn = headerBtn("搜尋")
    private val headerQueueBtn = headerBtn("已點 (0)")
    private val headerHistoryBtn = headerBtn("歷史")
    private val headerLocalBtn = headerBtn("本機")
    private val headerYtBtn = headerBtn("YouTube")
    private val dualScreenToggleBtn = headerBtn("雙螢幕")
    private val headerSettingsBtn = headerBtn("設定")

    // Window drag tracking
    private var dragOriginScreen: Point? = null
    private var dragOriginWindow: Point? = null
    private var dragMoved = false

    // Right panel dual-screen lyrics & home queue
    private val dualSongTitleLabel = KtvTheme.label("尚未播放歌曲", 20, KtvTheme.C_TEXT, true)
    private val dualSongArtistLabel = KtvTheme.label("請點歌或開啟閒置輪播", 13, KtvTheme.C_MUTED)
    private val dualLyricLabel = KtvTheme.label("", 18, KtvTheme.C_GOLD, true).apply {
        horizontalAlignment = JLabel.CENTER
    }
    private val leftVideoContainer = JPanel(CardLayout()).apply { isOpaque = false }

    private val homeQueueTitleLabel = KtvTheme.label("已點 0 首", 17, KtvTheme.C_TEXT, true)
    private val homeQueueListPanel = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
    }
    private val homeQueueEmptyLabel = KtvTheme.label("尚未點歌，請從左側分類或手機掃碼點歌", 13, KtvTheme.C_MUTED).apply {
        horizontalAlignment = JLabel.CENTER
        border = EmptyBorder(24, 12, 24, 12)
    }
    private val qrMiniBtn = KtvButton("手機掃碼點歌（顯示 QR Code）", light = true, fontSize = 14, minHeight = 44)

    // Bottom full-width golden progress bar + single-row control bar
    private val bottomWrapper = JPanel(BorderLayout()).apply { isOpaque = false }
    private val seekBar = KtvSeekBar(
        onSeekPreviewChanged = { seeking ->
            isUserSeeking = seeking
            if (seeking) recordActivity()
        },
        onSeekCommitted = { ratio ->
            val dur = controller.player.state.value.durationMs
            if (dur > 0) {
                val targetMs = (dur * ratio).toLong()
                controller.runPlayerCommandAsync { it.seekTo(targetMs) }
            }
        }
    )
    private val bottomBar = JPanel(BorderLayout(10, 0)).apply {
        background = KtvTheme.C_SURFACE
        isOpaque = true
        border = EmptyBorder(10, 14, 10, 14)
        preferredSize = Dimension(WINDOW_WIDTH, BOTTOM_BAR_HEIGHT)
    }
    private val nowTitleLabel = KtvTheme.label("待機中", 17, KtvTheme.C_TEXT, true)
    private val nowSubLabel = KtvTheme.label("請點歌開唱", 13, KtvTheme.C_MUTED)
    private val timeLabel = KtvTheme.label("00:00 / 00:00", 13, KtvTheme.C_MUTED)
    private var isUserSeeking = false

    private val playPauseBtn = footerBtn("播放", w = 64)
    private val nextBtn = footerBtn("切歌", w = 76, gold = true)
    private val replayBtn = footerBtn("重唱", w = 64)
    private val vocalBtn = footerBtn("伴唱", w = 68)
    private val loopBtn = footerBtn("順序", w = 64)
    private val keyPopupBtn = footerBtn("調性 0", w = 86)
    private val volumePopupBtn = footerBtn("音量 100", w = 90)
    private val channelBtn = footerBtn("聲道", w = 92)
    private val fullBtn = footerBtn("全螢幕", w = 76)

    private var lastNonZeroVolume = 80
    private val appVolSlider = JSlider(0, 100, 100).apply {
        isOpaque = false
        preferredSize = Dimension(220, 26)
        toolTipText = "KTV 控制音量"
    }
    private val appVolValueLabel = KtvTheme.label("100%", 13, KtvTheme.C_GOLD, true)
    private var suppressVolumeEvents = false

    // Fullscreen floating translucent OSD & Win32 borderless fullscreen state
    private var savedWinStyle: Int? = null
    private var savedWinRect: WinDef.RECT? = null
    private var savedSwingBounds: Rectangle? = null
    private var savedExtendedState: Int = Frame.NORMAL
    private lateinit var osdWindow: JWindow
    private lateinit var osdPanel: KtvRoundedPanel
    private val osdTitleLabel = KtvTheme.label("待機中", 16, KtvTheme.C_TEXT, true)
    private val osdArtistLabel = KtvTheme.label("請點歌開唱", 12, KtvTheme.C_MUTED)
    private val osdTimeLabel = KtvTheme.label("00:00 / 00:00", 12, KtvTheme.C_MUTED)
    private val osdSeekBar = KtvSeekBar(
        onSeekPreviewChanged = { seeking ->
            isUserSeeking = seeking
            if (seeking) stopOsdFadeAndRestore() else restartOsdHideTimer()
        },
        onSeekCommitted = { ratio ->
            val dur = controller.player.state.value.durationMs
            if (dur > 0) {
                val targetMs = (dur * ratio).toLong()
                controller.runPlayerCommandAsync { it.seekTo(targetMs) }
            }
            restartOsdHideTimer()
        }
    )
    private val osdHomeBtn = osdBtn("首頁", w = 56)
    private val osdPlayPauseBtn = osdBtn("播放", w = 58)
    private val osdNextBtn = osdBtn("切歌", w = 68, gold = true)
    private val osdReplayBtn = osdBtn("重唱", w = 56)
    private val osdVocalBtn = osdBtn("伴唱", w = 62)
    private val osdLoopBtn = osdBtn("順序", w = 56)
    private val osdKeyPopupBtn = osdBtn("調性 0", w = 80)
    private val osdVolumePopupBtn = osdBtn("音量 100", w = 84)
    private val osdChannelBtn = osdBtn("聲道", w = 88)
    private val osdExitBtn = osdBtn("退出", w = 56)
    private var isOsdHovered = false
    private var isOsdMoreMenuOpen = false
    private var isChannelConfirmOpen = false
    private var osdOpacity = OSD_TARGET_OPACITY
    private var supportsUniformTranslucency = false
    private var supportsShapeTranslucency = false

    // Temporary Toast overlay in header center (no persistent status)
    private val toastLabel = KtvTheme.badge("", KtvTheme.C_GOLD_TEXT, KtvTheme.C_GOLD, KtvTheme.C_GOLD).apply {
        horizontalAlignment = JLabel.CENTER
        isVisible = false
    }
    private val toastTimer = Timer(3200) {
        toastLabel.isVisible = false
    }.apply { isRepeats = false }

    // Idle fullscreen & OSD auto-hide / fade timers
    private var lastActivityMs = System.currentTimeMillis()
    private val osdFadeTimer = Timer(25) {
        if (currentMode != ScreenMode.FULLSCREEN || isUserSeeking || isOsdHovered || isOsdMoreMenuOpen) {
            stopOsdFadeAndRestore()
            return@Timer
        }
        osdOpacity = (osdOpacity - 0.10f).coerceAtLeast(0f)
        if (osdOpacity <= 0.02f) {
            hideFullscreenOsdNow()
        } else if (supportsUniformTranslucency) {
            runCatching { osdWindow.opacity = osdOpacity }
        }
    }
    private val osdHideTimer = Timer(2000) {
        if (currentMode == ScreenMode.FULLSCREEN && !displayManager.isDualScreenActive) {
            if (isUserSeeking || isOsdHovered || isOsdMoreMenuOpen || isChannelConfirmOpen) {
                restartOsdHideTimer()
            } else if (supportsUniformTranslucency) {
                osdOpacity = OSD_TARGET_OPACITY
                osdFadeTimer.start()
            } else {
                hideFullscreenOsdNow()
            }
        }
    }.apply { isRepeats = false }

    private val idleFullscreenTimer = Timer(1000) {
        val sec = currentSettings.idleFullscreenSeconds
        if (sec > 0 &&
            currentMode == ScreenMode.HOME &&
            !displayManager.isDualScreenActive &&
            controller.player.state.value.isPlaying &&
            System.currentTimeMillis() - lastActivityMs >= sec * 1000L
        ) {
            enterFullscreen()
        }
    }

    private var loadedLyricsTrackId: String? = null
    private var loadedLyrics: List<LyricLine> = emptyList()
    private var lyricsLoadJob: Job? = null
    private var keyDispatcher: KeyEventDispatcher? = null
    private var activityAwtListener: AWTEventListener? = null

    private val browsePanel: BrowsePanel

    init {
        isUndecorated = true
        isResizable = false
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        val fixedSize = Dimension(WINDOW_WIDTH, WINDOW_HEIGHT)
        size = fixedSize
        minimumSize = fixedSize
        maximumSize = fixedSize
        preferredSize = fixedSize
        setLocationRelativeTo(null)

        rootPanel.border = BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1)
        contentPane = rootPanel

        browsePanel = BrowsePanel(
            controller = controller,
            uiScope = uiScope,
            onToast = ::showToast,
            onBackHome = { showHome() }
        )

        buildHeader()
        buildDualScreenInfoPanel()
        homePanel = buildHomePanel()
        buildBottomBar()
        buildFullscreenOsdWindow()

        centerCardHost.add(homePanel, ScreenMode.HOME.name)
        centerCardHost.add(browsePanel, ScreenMode.BROWSE.name)

        rootPanel.add(headerPanel, BorderLayout.NORTH)
        rootPanel.add(centerCardHost, BorderLayout.CENTER)
        rootPanel.add(bottomWrapper, BorderLayout.SOUTH)

        installListeners()
        observeController()
        applyDisplayMode()
        idleFullscreenTimer.start()
    }

    private fun headerBtn(
        text: String,
        gold: Boolean = false,
        flatTransparent: Boolean = false
    ): KtvButton = KtvButton(
        text = text,
        fontSize = 14,
        minHeight = 40,
        gold = gold,
        flatTransparent = flatTransparent
    ).apply {
        margin = Insets(4, 9, 4, 9)
    }

    private fun footerBtn(
        text: String,
        w: Int,
        gold: Boolean = false,
        fontSize: Int = 18
    ): KtvButton = KtvButton(
        text = text,
        fontSize = fontSize,
        minHeight = 64,
        gold = gold
    ).apply {
        margin = Insets(2, 2, 2, 2)
        preferredSize = Dimension(w, 64)
        minimumSize = Dimension(w, 64)
    }

    private fun osdBtn(
        text: String,
        w: Int,
        gold: Boolean = false,
        fontSize: Int = 17
    ): KtvButton = KtvButton(
        text = text,
        fontSize = fontSize,
        minHeight = 56,
        gold = gold
    ).apply {
        margin = Insets(2, 2, 2, 2)
        preferredSize = Dimension(w, 56)
        minimumSize = Dimension(w, 56)
    }

    private fun installWindowDrag(comp: Component, onClickWithoutDrag: (() -> Unit)? = null) {
        comp.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (currentMode == ScreenMode.FULLSCREEN || !SwingUtilities.isLeftMouseButton(e)) return
                dragOriginScreen = e.locationOnScreen
                dragOriginWindow = location
                dragMoved = false
            }

            override fun mouseReleased(e: MouseEvent) {
                val moved = dragMoved
                dragOriginScreen = null
                dragOriginWindow = null
                dragMoved = false
                if (!moved && onClickWithoutDrag != null && SwingUtilities.isLeftMouseButton(e)) {
                    onClickWithoutDrag()
                }
            }
        })
        comp.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                if (currentMode == ScreenMode.FULLSCREEN) return
                val startScreen = dragOriginScreen ?: return
                val startWin = dragOriginWindow ?: return
                val dx = e.xOnScreen - startScreen.x
                val dy = e.yOnScreen - startScreen.y
                if (abs(dx) >= 3 || abs(dy) >= 3) {
                    dragMoved = true
                }
                if (dragMoved) {
                    setLocation(startWin.x + dx, startWin.y + dy)
                }
            }
        })
    }

    private fun buildHeader() {
        val brandLogo = BrandLogoComponent()
        val left = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(brandLogo, BorderLayout.CENTER)
        }

        val toastWrap = JPanel(FlowLayout(FlowLayout.CENTER, 0, 16)).apply {
            isOpaque = false
            add(toastLabel)
        }

        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 11)).apply {
            isOpaque = false
            headerHomeBtn.addActionListener { showHome() }
            headerSearchBtn.addActionListener { openBrowse(BrowserTab.SEARCH) }
            headerQueueBtn.addActionListener { openBrowse(BrowserTab.QUEUE) }
            headerHistoryBtn.addActionListener { openBrowse(BrowserTab.HISTORY) }
            headerLocalBtn.addActionListener { openBrowse(BrowserTab.LOCAL_FILES) }
            headerYtBtn.addActionListener { openBrowse(BrowserTab.YOUTUBE) }
            dualScreenToggleBtn.addActionListener { toggleDualScreenQuick() }
            headerSettingsBtn.addActionListener { openSettingsDialog() }

            val minBtn = headerBtn("—", flatTransparent = true).apply {
                margin = Insets(0, 0, 0, 0)
                preferredSize = Dimension(44, 40)
                minimumSize = Dimension(44, 40)
                font = KtvTheme.font(18, true)
                toolTipText = "最小化"
                addActionListener { extendedState = Frame.ICONIFIED }
            }
            val closeBtn = headerBtn("×", flatTransparent = true).apply {
                margin = Insets(0, 0, 0, 0)
                preferredSize = Dimension(44, 40)
                minimumSize = Dimension(44, 40)
                font = KtvTheme.font(22, true)
                toolTipText = "關閉 zouchang-ktv"
                addActionListener { confirmAndExit() }
            }

            add(headerHomeBtn)
            add(headerSearchBtn)
            add(headerQueueBtn)
            add(headerHistoryBtn)
            add(headerLocalBtn)
            add(headerYtBtn)
            add(dualScreenToggleBtn)
            add(headerSettingsBtn)
            add(Box.createHorizontalStrut(2))
            add(minBtn)
            add(closeBtn)
        }

        headerPanel.add(left, BorderLayout.WEST)
        headerPanel.add(toastWrap, BorderLayout.CENTER)
        headerPanel.add(right, BorderLayout.EAST)

        installWindowDrag(headerPanel)
        installWindowDrag(left)
        installWindowDrag(brandLogo) { showHome() }
        installWindowDrag(toastWrap)
        installWindowDrag(toastLabel)
        updateHeaderHighlights(null)
    }

    private fun updateHeaderHighlights(activeBrowseTab: BrowserTab?) {
        val onHome = currentMode == ScreenMode.HOME
        headerHomeBtn.setAccent(gold = onHome)
        headerSearchBtn.setAccent(primary = !onHome && activeBrowseTab == BrowserTab.SEARCH)
        headerQueueBtn.setAccent(primary = !onHome && activeBrowseTab == BrowserTab.QUEUE)
        headerHistoryBtn.setAccent(primary = !onHome && activeBrowseTab == BrowserTab.HISTORY)
        headerLocalBtn.setAccent(primary = !onHome && activeBrowseTab == BrowserTab.LOCAL_FILES)
        headerYtBtn.setAccent(primary = !onHome && activeBrowseTab == BrowserTab.YOUTUBE)
    }

    private fun buildDualScreenInfoPanel() {
        val top = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(KtvTheme.badge("雙螢幕延伸舞台播放中", KtvTheme.C_SUCCESS, KtvTheme.C_SUCCESS_FILL, KtvTheme.C_SUCCESS))
            add(Box.createVerticalStrut(10))
            add(dualSongTitleLabel)
            add(Box.createVerticalStrut(4))
            add(dualSongArtistLabel)
        }
        val mid = KtvRoundedPanel(KtvTheme.C_BG, KtvTheme.C_BORDER, 10).apply {
            layout = BorderLayout()
            border = EmptyBorder(14, 14, 14, 14)
            add(dualLyricLabel, BorderLayout.CENTER)
        }
        dualScreenInfoPanel.add(top, BorderLayout.NORTH)
        dualScreenInfoPanel.add(mid, BorderLayout.CENTER)
    }

    private fun buildHomePanel(): JPanel {
        val home = JPanel(BorderLayout(16, 0)).apply {
            isOpaque = false
            border = EmptyBorder(12, 16, 12, 16)
        }

        // ===== 左側：2×4 點歌卡片（對應 Main.dc.html 順序與圖文格式） =====
        homeLeftTiles = JPanel(GridLayout(4, 2, 12, 12)).apply {
            isOpaque = false
            preferredSize = Dimension(496, 566)
            add(KtvMenuCard("編號點歌", "輸入曲號直接點", "#", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.CODE) })
            add(KtvMenuCard("歌手點歌", "依歌手分類", "星", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.ARTISTS) })
            add(KtvMenuCard("語系點歌", "國、台、粵、日、英", "語", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.LANGUAGES) })
            add(KtvMenuCard("字數點歌", "依歌名字數", "字", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.WORDS) })
            add(KtvMenuCard("排行金曲", "最常點播", "熱", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.POPULAR) })
            add(KtvMenuCard("新進歌曲", "最近加入", "新", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.RECENT) })
            add(KtvMenuCard("對唱歌曲", "男女對唱", "對", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.DUET) })
            add(KtvMenuCard("我的收藏", "個人歌單", "藏", KtvTheme.C_TILE_ICON) { openBrowse(BrowserTab.FAVORITES) })
        }

        // ===== 右側：上 16:9 MV 預覽（CENTER，全螢幕自動撐滿，不 reparent videoCanvas）＋ 下 已點待播清單 =====
        homeRightCol = JPanel(BorderLayout(0, 12)).apply {
            isOpaque = false
        }

        stageHintLabel = KtvTheme.label("MV 預覽（點兩下全螢幕）", 12, KtvTheme.C_MUTED).apply {
            horizontalAlignment = JLabel.CENTER
            border = EmptyBorder(2, 0, 2, 0)
        }
        stageCard = KtvRoundedPanel(Color.BLACK, KtvTheme.C_BORDER, 14, strokeWidth = 0f).apply {
            layout = BorderLayout(0, 0)
            border = EmptyBorder(0, 0, 0, 0)
            leftVideoContainer.add(previewVideoSlot, "SINGLE")
            leftVideoContainer.add(dualScreenInfoPanel, "DUAL")
            add(leftVideoContainer, BorderLayout.CENTER)
            add(stageHintLabel, BorderLayout.SOUTH)
        }

        queueCard = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 14, strokeWidth = 0f).apply {
            layout = BorderLayout(0, 0)
            preferredSize = Dimension(480, 286)

            val qHeader = JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                border = EmptyBorder(10, 14, 8, 10)
                add(homeQueueTitleLabel, BorderLayout.WEST)
                add(KtvButton("待播清單", fontSize = 14, minHeight = 38).apply {
                    addActionListener { openBrowse(BrowserTab.QUEUE) }
                }, BorderLayout.EAST)
            }

            val qListWrap = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(homeQueueEmptyLabel, BorderLayout.NORTH)
                add(KtvTheme.styleScrollPane(JScrollPane(homeQueueListPanel)), BorderLayout.CENTER)
            }

            val qFooter = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = EmptyBorder(8, 10, 10, 10)
                qrMiniBtn.addActionListener { openQrDialog() }
                add(qrMiniBtn, BorderLayout.CENTER)
            }

            add(qHeader, BorderLayout.NORTH)
            add(qListWrap, BorderLayout.CENTER)
            add(qFooter, BorderLayout.SOUTH)
        }

        homeRightCol.add(stageCard, BorderLayout.CENTER)
        homeRightCol.add(queueCard, BorderLayout.SOUTH)

        home.add(homeLeftTiles, BorderLayout.WEST)
        home.add(homeRightCol, BorderLayout.CENTER)
        return home
    }

    private fun buildBottomBar() {
        val songBox = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            preferredSize = Dimension(190, 76)
            add(Box.createVerticalGlue())
            add(nowTitleLabel)
            add(Box.createVerticalStrut(2))
            add(nowSubLabel)
            add(Box.createVerticalStrut(2))
            add(timeLabel)
            add(Box.createVerticalGlue())
        }

        playPauseBtn.addActionListener { recordActivity(); controller.togglePlayOrStartIdle() }
        nextBtn.addActionListener { recordActivity(); controller.playNextFromQueue() }
        replayBtn.addActionListener { recordActivity(); controller.runPlayerCommandAsync { it.replay() } }
        vocalBtn.addActionListener { recordActivity(); toggleVocalMode() }
        loopBtn.addActionListener { recordActivity(); toggleLoopMode() }
        keyPopupBtn.addActionListener { recordActivity(); showKeyBubblePopup(keyPopupBtn) }
        volumePopupBtn.addActionListener { recordActivity(); showVolumeBubblePopup(volumePopupBtn) }
        channelBtn.addActionListener { recordActivity(); showChannelBubblePopup(channelBtn) }
        fullBtn.addActionListener {
            recordActivity()
            if (currentMode == ScreenMode.FULLSCREEN) exitFullscreen() else enterFullscreen()
        }

        val controlsRow = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 7)).apply {
            isOpaque = false
            add(playPauseBtn)
            add(nextBtn)
            add(replayBtn)
            add(vocalBtn)
            add(loopBtn)
            add(keyPopupBtn)
            add(volumePopupBtn)
            add(channelBtn)
            add(fullBtn)
        }

        bottomBar.add(songBox, BorderLayout.WEST)
        bottomBar.add(controlsRow, BorderLayout.CENTER)

        bottomWrapper.add(seekBar, BorderLayout.NORTH)
        bottomWrapper.add(bottomBar, BorderLayout.CENTER)
    }

    /**
     * 建立與 List.dc.html 一致的深藍浮動彈出面板（#26355F 底 / #4A5C94 框）
     */
    private fun createBubblePopup(content: JComponent, trackOsdPopup: Boolean = false): JPopupMenu =
        KtvTheme.darkPopup(content, padV = 10, padH = 12).apply {
            if (trackOsdPopup) {
                addPopupMenuListener(object : PopupMenuListener {
                    override fun popupMenuWillBecomeVisible(e: PopupMenuEvent?) {
                        isOsdMoreMenuOpen = true
                        stopOsdFadeAndRestore()
                    }
                    override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent?) {
                        isOsdMoreMenuOpen = false
                        restartOsdHideTimer()
                    }
                    override fun popupMenuCanceled(e: PopupMenuEvent?) {
                        isOsdMoreMenuOpen = false
                        restartOsdHideTimer()
                    }
                })
            }
        }

    private fun showPopupAbove(popup: JPopupMenu, anchor: Component) {
        val ps = popup.preferredSize
        val rootWin = SwingUtilities.getWindowAncestor(anchor)
        val anchorInWin = if (rootWin != null) SwingUtilities.convertPoint(anchor, 0, 0, rootWin) else Point(0, 0)
        val winW = rootWin?.width ?: WINDOW_WIDTH
        val minXOff = 10 - anchorInWin.x
        val maxXOff = (winW - 10 - ps.width) - anchorInWin.x
        val centered = (anchor.width - ps.width) / 2
        val xOff = if (minXOff <= maxXOff) centered.coerceIn(minXOff, maxXOff) else minXOff
        popup.show(anchor, xOff, -ps.height - 6)
    }

    private fun showKeyBubblePopup(anchor: KtvButton, trackOsdPopup: Boolean = false) {
        val state = controller.player.state.value
        val track = state.currentTrack
        val canRemember = track != null && !track.isPublicPlayback
        KeyBubblePopup.show(
            anchor = anchor,
            title = "升降調設定",
            initialKey = state.keySemitones,
            songId = if (canRemember) track?.id else null,
            songTitle = if (canRemember) track?.title else null,
            rememberedKey = if (canRemember) track?.preferredKeySemitones else null,
            onKeyChange = { next ->
                controller.runPlayerCommandAsync { it.setKeySemitones(next) }
            },
            onSaveRememberedKey = if (canRemember && track != null) { k ->
                uiScope.launch {
                    controller.setSongPreferredKeyAsync(track.id, k)
                        .onSuccess {
                            showToast("已記住《${track.title}》調性：${KeyBubblePopup.formatKeyValueText(k)}")
                        }
                        .onFailure {
                            showToast("記憶調性失敗：${it.message}")
                        }
                }
            } else null,
            onClearRememberedKey = if (canRemember && track != null) {
                {
                    uiScope.launch {
                        controller.setSongPreferredKeyAsync(track.id, null)
                            .onSuccess {
                                showToast("已清除《${track.title}》的記憶調性")
                            }
                            .onFailure {
                                showToast("清除記憶失敗：${it.message}")
                            }
                    }
                }
            } else null,
            preferAbove = true,
            onPopupVisibilityChanged = if (trackOsdPopup) { visible ->
                isOsdMoreMenuOpen = visible
                if (visible) stopOsdFadeAndRestore() else restartOsdHideTimer()
            } else null
        )
    }

    private fun showVolumeBubblePopup(anchor: KtvButton, trackOsdPopup: Boolean = false) {
        val muteBtn = KtvButton("靜音", fontSize = 14, minHeight = 44).apply {
            margin = Insets(0, 8, 0, 8)
        }

        fun refreshMuteLabel(v: Int) {
            if (v <= 0) {
                muteBtn.text = "恢復 ($lastNonZeroVolume%)"
                muteBtn.setAccent(danger = true)
            } else {
                muteBtn.text = "靜音"
                muteBtn.setAccent(danger = false)
            }
        }

        val quickRow = JPanel(GridLayout(1, 3, 8, 0)).apply {
            isOpaque = false
            val minusBtn = KtvButton("音量 -", fontSize = 14, minHeight = 44).apply {
                margin = Insets(0, 8, 0, 8)
                addActionListener {
                    val cur = controller.player.state.value.appVolume
                    val next = (cur - 5).coerceAtLeast(0)
                    if (next > 0) lastNonZeroVolume = next
                    appVolSlider.value = next
                    refreshMuteLabel(next)
                }
            }
            muteBtn.addActionListener {
                val cur = controller.player.state.value.appVolume
                val next = if (cur > 0) {
                    lastNonZeroVolume = cur
                    0
                } else {
                    lastNonZeroVolume.coerceIn(10, appVolSlider.maximum)
                }
                appVolSlider.value = next
                refreshMuteLabel(next)
            }
            val plusBtn = KtvButton("音量 +", fontSize = 14, minHeight = 44).apply {
                margin = Insets(0, 8, 0, 8)
                addActionListener {
                    val cur = controller.player.state.value.appVolume
                    val next = (cur + 5).coerceAtMost(appVolSlider.maximum)
                    if (next > 0) lastNonZeroVolume = next
                    appVolSlider.value = next
                    refreshMuteLabel(next)
                }
            }
            add(minusBtn)
            add(muteBtn)
            add(plusBtn)
        }

        val slidersPanel = JPanel().apply {
            isOpaque = false
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, KtvTheme.C_POPUP_BORDER),
                EmptyBorder(10, 2, 0, 2)
            )
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            val appHeader = JPanel(BorderLayout(12, 0)).apply {
                isOpaque = false
                add(KtvTheme.label("KTV 控制音量", 13, KtvTheme.C_TEXT, true), BorderLayout.WEST)
                add(appVolValueLabel, BorderLayout.EAST)
            }
            add(appHeader)
            add(Box.createVerticalStrut(4))
            add(appVolSlider)
        }

        val container = JPanel(BorderLayout(0, 10)).apply {
            isOpaque = false
            add(quickRow, BorderLayout.NORTH)
            add(slidersPanel, BorderLayout.CENTER)
        }

        refreshMuteLabel(controller.player.state.value.appVolume)
        val popup = createBubblePopup(container, trackOsdPopup)
        showPopupAbove(popup, anchor)
    }

    private fun showChannelBubblePopup(anchor: KtvButton, trackOsdPopup: Boolean = false) {
        val st = controller.player.state.value
        val track = st.currentTrack
        if (track == null) {
            showToast("目前尚未播放歌曲")
            return
        }

        lateinit var popup: JPopupMenu
        val listPanel = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(KtvTheme.label("這首歌的聲道", 13, KtvTheme.C_POPUP_SUB, true).apply {
                alignmentX = LEFT_ALIGNMENT
                border = EmptyBorder(2, 10, 8, 10)
            })
        }

        when {
            st.audioTrackCount >= 2 || st.hasSidecarAudio -> {
                listPanel.add(KtvTheme.label("此歌曲為雙音軌／外掛伴唱，請直接用「伴唱／原唱」切換", 13, KtvTheme.C_POPUP_SUB).apply {
                    border = EmptyBorder(4, 10, 4, 10)
                })
                if (st.channelMode != ChannelOutputMode.NORMAL) {
                    listPanel.add(Box.createVerticalStrut(6))
                    listPanel.add(KtvButton("恢復正常雙音軌輸出", light = true, fontSize = 15, minHeight = 44).apply {
                        horizontalAlignment = SwingConstants.LEFT
                        margin = Insets(0, 12, 0, 12)
                        maximumSize = Dimension(Int.MAX_VALUE, 44)
                        alignmentX = LEFT_ALIGNMENT
                        addActionListener {
                            popup.isVisible = false
                            controller.runPlayerCommandAsync { it.setChannelMode(ChannelOutputMode.NORMAL) }
                        }
                    })
                }
            }
            !st.vocalSwitchSupported -> {
                listPanel.add(KtvTheme.label("此歌曲為單聲道且無伴唱音軌", 13, KtvTheme.C_POPUP_SUB).apply {
                    border = EmptyBorder(4, 10, 4, 10)
                })
            }
            else -> {
                val effectiveMap = if (track.channelMap == ChannelMap.DEFAULT) {
                    ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
                } else {
                    track.channelMap
                }
                val options = listOf(
                    ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
                    ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL,
                    ChannelMap.STEREO_VOCAL_CANCEL
                )
                options.forEachIndexed { idx, targetMap ->
                    val active = (effectiveMap == targetMap && st.channelMode == ChannelOutputMode.NORMAL)
                    if (idx > 0) listPanel.add(Box.createVerticalStrut(4))
                    val label = if (active) "• ${targetMap.displayLabel()}" else targetMap.displayLabel()
                    listPanel.add(
                        KtvButton(
                            label,
                            light = active,
                            fontSize = 15,
                            minHeight = 44,
                            flatTransparent = !active
                        ).apply {
                            horizontalAlignment = SwingConstants.LEFT
                            margin = Insets(0, 12, 0, 12)
                            preferredSize = Dimension(250, 44)
                            maximumSize = Dimension(Int.MAX_VALUE, 44)
                            alignmentX = LEFT_ALIGNMENT
                            addActionListener {
                                popup.isVisible = false
                                switchAndConfirmTrackChannelMap(targetMap)
                            }
                        }
                    )
                }
            }
        }

        popup = createBubblePopup(listPanel, trackOsdPopup)
        showPopupAbove(popup, anchor)
    }

    private fun buildFullscreenOsdWindow() {
        val gd = graphicsConfiguration?.device ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        supportsUniformTranslucency = gd.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.TRANSLUCENT)
        supportsShapeTranslucency = gd.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT)

        osdPanel = KtvRoundedPanel(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, 16, 1.5f).apply {
            layout = BorderLayout(0, 0)
            border = EmptyBorder(2, 2, 2, 2)
        }

        val osdSongBox = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            preferredSize = Dimension(180, 68)
            add(Box.createVerticalGlue())
            add(osdTitleLabel)
            add(Box.createVerticalStrut(2))
            add(osdArtistLabel)
            add(Box.createVerticalStrut(2))
            add(osdTimeLabel)
            add(Box.createVerticalGlue())
        }

        osdHomeBtn.addActionListener { recordActivity(); exitFullscreenAndShowHome() }
        osdPlayPauseBtn.addActionListener { recordActivity(); controller.togglePlayOrStartIdle() }
        osdNextBtn.addActionListener { recordActivity(); controller.playNextFromQueue() }
        osdReplayBtn.addActionListener { recordActivity(); controller.runPlayerCommandAsync { it.replay() } }
        osdVocalBtn.addActionListener { recordActivity(); toggleVocalMode() }
        osdLoopBtn.addActionListener { recordActivity(); toggleLoopMode() }
        osdKeyPopupBtn.addActionListener { recordActivity(); showKeyBubblePopup(osdKeyPopupBtn, trackOsdPopup = true) }
        osdVolumePopupBtn.addActionListener { recordActivity(); showVolumeBubblePopup(osdVolumePopupBtn, trackOsdPopup = true) }
        osdChannelBtn.addActionListener { recordActivity(); showChannelBubblePopup(osdChannelBtn, trackOsdPopup = true) }
        osdExitBtn.addActionListener { recordActivity(); exitFullscreen() }

        val controlsRow = JPanel(FlowLayout(FlowLayout.RIGHT, 5, 6)).apply {
            isOpaque = false
            add(osdHomeBtn)
            add(osdPlayPauseBtn)
            add(osdNextBtn)
            add(osdReplayBtn)
            add(osdVocalBtn)
            add(osdLoopBtn)
            add(osdKeyPopupBtn)
            add(osdVolumePopupBtn)
            add(osdChannelBtn)
            add(osdExitBtn)
        }

        val osdBarBody = JPanel(BorderLayout(10, 0)).apply {
            isOpaque = false
            border = EmptyBorder(8, 14, 8, 14)
            add(osdSongBox, BorderLayout.WEST)
            add(controlsRow, BorderLayout.CENTER)
        }

        osdPanel.add(osdSeekBar, BorderLayout.NORTH)
        osdPanel.add(osdBarBody, BorderLayout.CENTER)
        attachOsdWindowTo(this)

        val hoverTracker = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent?) {
                isOsdHovered = true
                stopOsdFadeAndRestore()
            }

            override fun mouseExited(e: MouseEvent?) {
                val p = MouseInfoPointOrNull()
                if (p != null && osdWindow.bounds.contains(p)) return
                isOsdHovered = false
                restartOsdHideTimer()
            }
        }
        val motionTracker = object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent?) {
                isOsdHovered = true
                stopOsdFadeAndRestore()
            }
        }
        installOsdMouseRecursive(osdPanel, hoverTracker, motionTracker)
    }

    private fun MouseInfoPointOrNull(): Point? =
        runCatching { java.awt.MouseInfo.getPointerInfo()?.location }.getOrNull()

    private fun installOsdMouseRecursive(comp: Component, adapter: MouseAdapter, motion: MouseMotionAdapter) {
        comp.addMouseListener(adapter)
        comp.addMouseMotionListener(motion)
        if (comp is java.awt.Container) {
            for (child in comp.components) {
                installOsdMouseRecursive(child, adapter, motion)
            }
        }
    }

    private fun formatKeyText(k: Int): String = if (k > 0) "+$k" else "$k"

    private fun attachOsdWindowTo(owner: Window) {
        if (::osdWindow.isInitialized) {
            runCatching {
                osdWindow.isVisible = false
                osdWindow.contentPane = JPanel()
                osdWindow.dispose()
            }
        }
        val gd = owner.graphicsConfiguration?.device
            ?: graphicsConfiguration?.device
            ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        supportsUniformTranslucency = gd.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.TRANSLUCENT)
        supportsShapeTranslucency = gd.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSPARENT)

        osdWindow = JWindow(owner).apply {
            focusableWindowState = false
            isVisible = false
            background = KtvTheme.C_SURFACE
            contentPane = osdPanel
        }
    }

    private fun activeHostWindow(): Window = this

    private fun positionOsdWindow() {
        if (!::osdWindow.isInitialized) return
        val w = (width - 24).coerceIn(900, 1024).coerceAtMost((width - 16).coerceAtLeast(320))
        val h = osdWindow.preferredSize.height.coerceAtLeast(100)
        val x = this.x + (width - w) / 2
        val y = this.y + height - h - 16
        osdWindow.setBounds(x, y, w, h)
        if (supportsShapeTranslucency) {
            runCatching {
                osdWindow.shape = RoundRectangle2D.Float(0f, 0f, w.toFloat(), h.toFloat(), 16f, 16f)
            }
        }
    }

    private fun showFullscreenOsd() {
        if (currentMode != ScreenMode.FULLSCREEN || displayManager.isDualScreenActive) return
        osdFadeTimer.stop()
        osdOpacity = OSD_TARGET_OPACITY
        positionOsdWindow()
        if (supportsUniformTranslucency) {
            runCatching { osdWindow.opacity = osdOpacity }
        }
        if (!osdWindow.isVisible) {
            osdWindow.isVisible = true
        }
        restartOsdHideTimer()
    }

    private fun stopOsdFadeAndRestore() {
        osdFadeTimer.stop()
        osdHideTimer.stop()
        if (currentMode == ScreenMode.FULLSCREEN && osdWindow.isVisible) {
            osdOpacity = OSD_TARGET_OPACITY
            if (supportsUniformTranslucency) {
                runCatching { osdWindow.opacity = osdOpacity }
            }
        }
    }

    private fun restartOsdHideTimer() {
        if (currentMode == ScreenMode.FULLSCREEN && !displayManager.isDualScreenActive && !isUserSeeking && !isOsdHovered && !isOsdMoreMenuOpen && !isChannelConfirmOpen) {
            osdHideTimer.restart()
        }
    }

    private fun switchAndConfirmTrackChannelMap(targetMap: ChannelMap) {
        val st = controller.player.state.value
        val track = st.currentTrack ?: return
        val originalMap = if (track.channelMap == ChannelMap.DEFAULT) {
            ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
        } else {
            track.channelMap
        }
        val originalChannelMode = st.channelMode

        if (targetMap == originalMap) {
            if (originalChannelMode != ChannelOutputMode.NORMAL) {
                controller.runPlayerCommandAsync { it.setChannelMode(ChannelOutputMode.NORMAL) }
            }
            showToast("目前聲道已為：${targetMap.displayLabel()}")
            return
        }

        controller.runPlayerCommandAsync { p ->
            if (originalChannelMode != ChannelOutputMode.NORMAL) {
                p.setChannelMode(ChannelOutputMode.NORMAL)
            }
            p.setCurrentTrackChannelMap(targetMap)
        }

        isChannelConfirmOpen = true
        stopOsdFadeAndRestore()
        try {
            val buttons = arrayOf("永久記住", "取消")
            val choice = JOptionPane.showOptionDialog(
                activeHostWindow(),
                "已即時切換試聽為「${targetMap.displayLabel()}」，\n要永久記住《${track.title}》的聲道設定嗎？",
                "確認聲道設定",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.QUESTION_MESSAGE,
                null,
                buttons,
                buttons[0]
            )
            if (choice == 0) {
                uiScope.launch {
                    val saved = controller.setSongChannelMapAsync(track.id, targetMap)
                    if (saved != null) {
                        showToast("已永久記住聲道：${targetMap.displayLabel()}")
                    } else {
                        showToast("已切換聲道：${targetMap.displayLabel()}")
                    }
                }
            } else {
                if (controller.player.state.value.currentTrack?.id == track.id) {
                    controller.runPlayerCommandAsync { p ->
                        p.setCurrentTrackChannelMap(originalMap)
                        if (originalChannelMode != ChannelOutputMode.NORMAL) {
                            p.setChannelMode(originalChannelMode)
                        }
                    }
                }
                showToast("已取消並恢復：${originalMap.displayLabel()}")
            }
        } finally {
            isChannelConfirmOpen = false
            restartOsdHideTimer()
        }
    }

    private fun hideFullscreenOsdNow() {
        osdFadeTimer.stop()
        osdHideTimer.stop()
        isOsdHovered = false
        if (::osdWindow.isInitialized && osdWindow.isVisible) {
            osdWindow.isVisible = false
        }
    }

    private fun installListeners() {
        appVolSlider.addChangeListener {
            if (suppressVolumeEvents) return@addChangeListener
            val v = appVolSlider.value
            if (v > 0) lastNonZeroVolume = v
            appVolValueLabel.text = "$v%"
            volumePopupBtn.text = "音量 $v"
            osdVolumePopupBtn.text = "音量 $v"
            controller.runPlayerCommandAsync { it.setAppVolume(v) }
            if (!appVolSlider.valueIsAdjusting) {
                controller.saveAppVolumePreferenceAsync(v)
            }
        }

        val wakeMotion = object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent?) = recordActivity()
        }
        rootPane.addMouseMotionListener(wakeMotion)

        addComponentListener(object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent?) {
                if (currentMode == ScreenMode.FULLSCREEN && ::osdWindow.isInitialized && osdWindow.isVisible) {
                    positionOsdWindow()
                }
            }

            override fun componentResized(e: ComponentEvent?) {
                if (currentMode == ScreenMode.FULLSCREEN && ::osdWindow.isInitialized && osdWindow.isVisible) {
                    positionOsdWindow()
                }
            }
        })

        keyDispatcher = KeyEventDispatcher { e ->
            if (e.id != KeyEvent.KEY_PRESSED) return@KeyEventDispatcher false
            val activeWin = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            val isOurWindow = activeWin === this@MainFrame ||
                (::osdWindow.isInitialized && activeWin === osdWindow)
            if (!isOurWindow) {
                return@KeyEventDispatcher false
            }
            recordActivity()

            if (e.keyCode == KeyEvent.VK_ESCAPE &&
                javax.swing.MenuSelectionManager.defaultManager().selectedPath.isNotEmpty()
            ) {
                return@KeyEventDispatcher false
            }

            if (currentMode == ScreenMode.BROWSE) {
                if (browsePanel.handleBrowseKeyEvent(e)) {
                    return@KeyEventDispatcher true
                }
            }

            val focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            if (focusOwner is JTextComponent && e.keyCode != KeyEvent.VK_ESCAPE) {
                return@KeyEventDispatcher false
            }
            val hasModifier = e.isControlDown || e.isAltDown || e.isMetaDown
            if (hasModifier && e.keyCode != KeyEvent.VK_ESCAPE) {
                return@KeyEventDispatcher false
            }
            when (e.keyCode) {
                KeyEvent.VK_SPACE -> { controller.togglePlayOrStartIdle(); true }
                KeyEvent.VK_1, KeyEvent.VK_V -> { toggleVocalMode(); true }
                KeyEvent.VK_2, KeyEvent.VK_N -> { controller.playNextFromQueue(); true }
                KeyEvent.VK_0, KeyEvent.VK_R -> { controller.runPlayerCommandAsync { it.replay() }; true }
                KeyEvent.VK_LEFT -> { seekRelative(-15_000L); true }
                KeyEvent.VK_RIGHT -> { seekRelative(15_000L); true }
                KeyEvent.VK_UP -> {
                    val v = (controller.player.state.value.appVolume + 5).coerceAtMost(100)
                    controller.runPlayerCommandAsync { it.setAppVolume(v) }
                    controller.saveAppVolumePreferenceAsync(v)
                    true
                }
                KeyEvent.VK_DOWN -> {
                    val v = (controller.player.state.value.appVolume - 5).coerceAtLeast(0)
                    controller.runPlayerCommandAsync { it.setAppVolume(v) }
                    controller.saveAppVolumePreferenceAsync(v)
                    true
                }
                KeyEvent.VK_OPEN_BRACKET -> {
                    val k = (controller.player.state.value.keySemitones - 1).coerceAtLeast(-6)
                    controller.runPlayerCommandAsync { it.setKeySemitones(k) }
                    true
                }
                KeyEvent.VK_CLOSE_BRACKET -> {
                    val k = (controller.player.state.value.keySemitones + 1).coerceAtMost(6)
                    controller.runPlayerCommandAsync { it.setKeySemitones(k) }
                    true
                }
                KeyEvent.VK_F, KeyEvent.VK_F11 -> {
                    if (currentMode == ScreenMode.FULLSCREEN) exitFullscreen() else enterFullscreen()
                    true
                }
                KeyEvent.VK_ESCAPE -> {
                    when {
                        currentMode == ScreenMode.FULLSCREEN -> exitFullscreen()
                        currentMode == ScreenMode.BROWSE -> browsePanel.popSnapshotOrHome()
                        else -> Unit
                    }
                    true
                }
                else -> false
            }
        }
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(keyDispatcher)

        activityAwtListener = AWTEventListener { ev ->
            val src = ev.source as? Component ?: return@AWTEventListener
            val rootWin = SwingUtilities.getWindowAncestor(src) ?: (src as? Window)
            if (rootWin === this@MainFrame || (::osdWindow.isInitialized && rootWin === osdWindow)) {
                recordActivity()
            }
        }.also { listener ->
            Toolkit.getDefaultToolkit().addAWTEventListener(
                listener,
                AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.KEY_EVENT_MASK
            )
        }

        addWindowListener(object : WindowAdapter() {
            override fun windowActivated(e: WindowEvent?) {
                controller.checkExternalDatabaseChangesAsync()
            }

            override fun windowIconified(e: WindowEvent?) {
                hideFullscreenOsdNow()
            }

            override fun windowDeactivated(e: WindowEvent?) {
                if (!isOsdMoreMenuOpen && !isChannelConfirmOpen) {
                    hideFullscreenOsdNow()
                }
            }

            override fun windowClosing(e: WindowEvent?) {
                confirmAndExit()
            }
        })
    }

    private fun confirmAndExit() {
        val ans = JOptionPane.showConfirmDialog(
            this@MainFrame,
            "確定要結束 走唱 zouchang-ktv 並停止手機點歌服務嗎？",
            "結束 zouchang-ktv",
            JOptionPane.YES_NO_OPTION
        )
        if (ans == JOptionPane.YES_OPTION) {
            shutdownAndExit()
        }
    }

    private fun observeController() {
        uiScope.launch {
            controller.player.state.collectLatest { st ->
                renderPlayerState(st)
            }
        }
        uiScope.launch {
            controller.database.queueDao().observeQueue().collectLatest { entries ->
                headerQueueBtn.text = "已點 (${entries.size})"
                homeQueueTitleLabel.text = "已點 ${entries.size} 首"
                renderHomeQueue()
                browsePanel.refreshIfVisibleTab(BrowserTab.QUEUE)
            }
        }
        uiScope.launch {
            controller.database.sungHistoryDao().observeCount().collectLatest {
                browsePanel.refreshIfVisibleTab(BrowserTab.HISTORY)
            }
        }
        uiScope.launch {
            controller.database.observeSongsChanges().drop(1).collectLatest {
                renderHomeQueue()
                if (currentMode == ScreenMode.BROWSE) {
                    browsePanel.reload()
                }
            }
        }
        uiScope.launch {
            controller.playbackNotices.collectLatest { msg ->
                showToast(msg)
            }
        }
        uiScope.launch {
            controller.remoteDpadEvents.collectLatest { key ->
                when (key) {
                    "ok" -> controller.togglePlayOrStartIdle()
                    "back" -> if (currentMode == ScreenMode.FULLSCREEN) exitFullscreen() else showHome()
                    "home" -> if (currentMode == ScreenMode.FULLSCREEN) exitFullscreenAndShowHome() else showHome()
                    "left" -> seekRelative(-15_000L)
                    "right" -> seekRelative(15_000L)
                    "up" -> {
                        val v = (controller.player.state.value.appVolume + 5).coerceAtMost(100)
                        controller.runPlayerCommandAsync { it.setAppVolume(v) }
                        controller.saveAppVolumePreferenceAsync(v)
                    }
                    "down" -> {
                        val v = (controller.player.state.value.appVolume - 5).coerceAtLeast(0)
                        controller.runPlayerCommandAsync { it.setAppVolume(v) }
                        controller.saveAppVolumePreferenceAsync(v)
                    }
                }
            }
        }
    }

    private fun renderPlayerState(st: KtvPlayerState) {
        val track = st.currentTrack
        if (track == null) {
            nowTitleLabel.text = if (st.nativeAvailable) "待機中" else "找不到 libmpv-2.dll"
            nowSubLabel.text = st.errorMessage ?: "請點歌開唱"
            osdTitleLabel.text = nowTitleLabel.text
            osdArtistLabel.text = nowSubLabel.text
            dualSongTitleLabel.text = "尚未播放歌曲"
            dualSongArtistLabel.text = "請點歌或於設定開啟閒置輪播"
            dualLyricLabel.text = ""
            timeLabel.text = "00:00 / 00:00"
            osdTimeLabel.text = "00:00 / 00:00"
            if (!isUserSeeking) {
                seekBar.progress = 0.0
                osdSeekBar.progress = 0.0
            }
        } else {
            val artists = track.artists.joinToString(" / ").ifBlank { "未知歌手" }
            val pubTag = if (track.isPublicPlayback) " [公播]" else ""
            nowTitleLabel.text = "${track.title}$pubTag"
            nowSubLabel.text = artists
            osdTitleLabel.text = "${track.title}$pubTag"
            osdArtistLabel.text = artists
            dualSongTitleLabel.text = "${track.title}$pubTag"
            dualSongArtistLabel.text = "$artists  ·  ${track.channelMap.displayLabel()}"

            val pos = KtvTheme.formatDuration(st.positionMs)
            val dur = KtvTheme.formatDuration(st.durationMs)
            val timeStr = "$pos / $dur"
            timeLabel.text = timeStr
            osdTimeLabel.text = timeStr
            if (!isUserSeeking && st.durationMs > 0) {
                val ratio = (st.positionMs.toDouble() / st.durationMs.toDouble()).coerceIn(0.0, 1.0)
                seekBar.progress = ratio
                osdSeekBar.progress = ratio
            }
            updateDualScreenLyrics(track.id, track.lyricsPath, st.positionMs)
        }

        val playPauseText = if (st.isPlaying) "暫停" else "播放"
        playPauseBtn.text = playPauseText
        osdPlayPauseBtn.text = playPauseText

        vocalBtn.isEnabled = st.vocalSwitchSupported
        osdVocalBtn.isEnabled = st.vocalSwitchSupported
        if (!st.vocalSwitchSupported) {
            vocalBtn.text = "單聲道"
            vocalBtn.setStyleColors(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, KtvTheme.C_MUTED)
            osdVocalBtn.text = "單聲道"
            osdVocalBtn.setStyleColors(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, KtvTheme.C_MUTED)
        } else if (st.vocalMode == VocalMode.ORIGINAL) {
            vocalBtn.text = "原唱"
            vocalBtn.setStyleColors(KtvTheme.C_GOLD, KtvTheme.C_GOLD, KtvTheme.C_GOLD_TEXT)
            osdVocalBtn.text = "原唱"
            osdVocalBtn.setStyleColors(KtvTheme.C_GOLD, KtvTheme.C_GOLD, KtvTheme.C_GOLD_TEXT)
        } else {
            vocalBtn.text = "伴唱"
            vocalBtn.setStyleColors(KtvTheme.C_LIGHT_BTN, KtvTheme.C_LIGHT_BTN, KtvTheme.C_LIGHT_TEXT)
            osdVocalBtn.text = "伴唱"
            osdVocalBtn.setStyleColors(KtvTheme.C_LIGHT_BTN, KtvTheme.C_LIGHT_BTN, KtvTheme.C_LIGHT_TEXT)
        }

        val loopText = if (st.playbackMode == PlaybackMode.LOOP_SINGLE) "循環" else "順序"
        loopBtn.text = loopText
        osdLoopBtn.text = loopText
        val keyText = "調性 ${formatKeyText(st.keySemitones)}"
        keyPopupBtn.text = keyText
        osdKeyPopupBtn.text = keyText

        channelBtn.isEnabled = true
        osdChannelBtn.isEnabled = true
        val channelText = when {
            track == null -> "聲道"
            st.audioTrackCount >= 2 || st.hasSidecarAudio -> "雙音軌"
            !st.vocalSwitchSupported -> "單聲道"
            else -> {
                val baseLabel = track.channelMap.shortLabel()
                when (st.channelMode) {
                    ChannelOutputMode.NORMAL -> baseLabel
                    ChannelOutputMode.FLIPPED -> "聲道反轉"
                    ChannelOutputMode.STEREO -> "立體聲"
                    ChannelOutputMode.VOCAL_CANCEL -> "消人聲"
                }
            }
        }
        channelBtn.text = channelText
        osdChannelBtn.text = channelText

        suppressVolumeEvents = true
        try {
            val safeAppVol = st.appVolume.coerceIn(0, st.maxAppVolume)
            if (safeAppVol > 0) lastNonZeroVolume = safeAppVol
            if (!appVolSlider.valueIsAdjusting) {
                appVolSlider.maximum = st.maxAppVolume
                appVolSlider.value = safeAppVol
            }
            appVolValueLabel.text = "$safeAppVol%"
            volumePopupBtn.text = "音量 $safeAppVol"
            osdVolumePopupBtn.text = "音量 $safeAppVol"
        } finally {
            suppressVolumeEvents = false
        }
    }

    private fun updateDualScreenLyrics(trackId: String, lyricsPath: String?, positionMs: Long) {
        if (loadedLyricsTrackId != trackId) {
            loadedLyricsTrackId = trackId
            loadedLyrics = emptyList()
            lyricsLoadJob?.cancel()
            if (!lyricsPath.isNullOrBlank()) {
                lyricsLoadJob = uiScope.launch {
                    val parsed = withContext(Dispatchers.IO) { LyricsParser.parseFile(lyricsPath) }
                    if (loadedLyricsTrackId == trackId) {
                        loadedLyrics = parsed
                        val st = controller.player.state.value
                        if (st.currentTrack?.id == trackId) {
                            dualLyricLabel.text = if (parsed.isEmpty()) {
                                "（副螢幕正顯示外掛字幕）"
                            } else {
                                LyricsParser.findLineAt(parsed, st.positionMs)?.text.orEmpty()
                            }
                        }
                    }
                }
            }
        }
        if (loadedLyrics.isEmpty()) {
            dualLyricLabel.text = if (lyricsPath != null) "（副螢幕正顯示外掛字幕）" else ""
            return
        }
        val current = LyricsParser.findLineAt(loadedLyrics, positionMs)?.text.orEmpty()
        dualLyricLabel.text = current
    }

    private suspend fun renderHomeQueue() {
        val items = withContext(Dispatchers.IO) {
            val db = controller.database
            val entries = db.queueDao().all()
            if (entries.isEmpty()) return@withContext emptyList()
            val songIds = entries.map { it.songId }.distinct()
            val songsById = db.songDao().findByIds(songIds)
            val artistsBySong = db.artistDao().namesForSongs(songIds)
            entries.mapNotNull { entry ->
                val song = songsById[entry.songId] ?: return@mapNotNull null
                Triple(entry, song, artistsBySong[song.id].orEmpty())
            }
        }
        homeQueueListPanel.removeAll()
        homeQueueEmptyLabel.isVisible = items.isEmpty()
        items.forEachIndexed { idx, (entry, song, artists) ->
            val row = JPanel(BorderLayout(10, 0)).apply {
                isOpaque = false
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, KtvTheme.C_BORDER),
                    EmptyBorder(6, 12, 6, 8)
                )
                minimumSize = Dimension(240, 56)
                preferredSize = Dimension(450, 56)
                maximumSize = Dimension(Int.MAX_VALUE, 56)
            }
            val artistStr = artists.joinToString(" / ").ifBlank {
                if (song.volumeId == "youtube") song.fileName else "未知歌手"
            }
            val subText = if (idx == 0) "下一首，$artistStr" else artistStr
            val info = JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(Box.createVerticalGlue())
                add(KtvTheme.label(song.title, 15, KtvTheme.C_TEXT, true))
                add(KtvTheme.label(subText, 12, if (idx == 0) KtvTheme.C_GOLD else KtvTheme.C_MUTED))
                add(Box.createVerticalGlue())
            }
            val btns = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply {
                isOpaque = false
                val hasPreset = entry.keySemitones != null && entry.keySemitones != 0
                add(KtvButton(
                    text = KeyBubblePopup.formatQueueKeyButtonText(entry.keySemitones),
                    gold = hasPreset,
                    fontSize = 13,
                    minHeight = 36
                ).apply {
                    margin = Insets(0, 6, 0, 6)
                    preferredSize = Dimension(56, 36)
                    toolTipText = "預先設定這首歌的升降調"
                    addActionListener {
                        KeyBubblePopup.show(
                            anchor = this,
                            title = "待播升降調",
                            initialKey = entry.keySemitones ?: 0,
                            songId = song.id,
                            songTitle = song.title,
                            rememberedKey = song.preferredKeySemitones,
                            onKeyChange = { next ->
                                controller.setQueueEntryKey(entry.id, next)
                            },
                            onSaveRememberedKey = { k ->
                                uiScope.launch {
                                    controller.setSongPreferredKeyAsync(song.id, k)
                                        .onSuccess {
                                            showToast("已記住《${song.title}》調性：${KeyBubblePopup.formatKeyValueText(k)}")
                                            renderHomeQueue()
                                        }
                                        .onFailure {
                                            showToast("記憶調性失敗：${it.message}")
                                        }
                                }
                            },
                            onClearRememberedKey = {
                                uiScope.launch {
                                    controller.setSongPreferredKeyAsync(song.id, null)
                                        .onSuccess {
                                            showToast("已清除《${song.title}》的記憶調性")
                                            renderHomeQueue()
                                        }
                                        .onFailure {
                                            showToast("清除記憶失敗：${it.message}")
                                        }
                                }
                            },
                            preferAbove = false
                        )
                    }
                })
                if (idx > 0) {
                    add(KtvButton("插播", fontSize = 13, minHeight = 36).apply {
                        addActionListener { controller.moveQueueEntry(entry.id, 0) }
                    })
                }
                add(KtvButton("刪除", fontSize = 13, minHeight = 36).apply {
                    addActionListener { controller.removeQueueEntry(entry.id) }
                })
            }
            row.add(info, BorderLayout.CENTER)
            row.add(btns, BorderLayout.EAST)
            homeQueueListPanel.add(row)
        }
        homeQueueListPanel.revalidate()
        homeQueueListPanel.repaint()
    }

    private fun openBrowse(tab: BrowserTab) {
        if (currentMode == ScreenMode.FULLSCREEN) exitFullscreen()
        currentMode = ScreenMode.BROWSE
        headerPanel.isVisible = true
        bottomWrapper.isVisible = true
        updateHeaderHighlights(tab)
        cardLayout.show(centerCardHost, ScreenMode.BROWSE.name)
        browsePanel.openTab(tab, resetFilters = true, pushCurrent = false)
    }

    private fun showHome() {
        if (currentMode == ScreenMode.FULLSCREEN) {
            exitFullscreen()
            return
        }
        currentMode = ScreenMode.HOME
        headerPanel.isVisible = true
        bottomWrapper.isVisible = true
        updateHeaderHighlights(null)
        cardLayout.show(centerCardHost, ScreenMode.HOME.name)
        applyDisplayMode()
    }

    private fun exitFullscreenAndShowHome() {
        modeBeforeFullscreen = ScreenMode.HOME
        exitFullscreen()
        showHome()
    }

    private fun enterWin32BorderlessFullscreen() {
        savedExtendedState = extendedState
        savedSwingBounds = bounds
        val ptr = runCatching { Native.getComponentPointer(this) }.getOrNull()
        val user32 = runCatching { User32.INSTANCE }.getOrNull()
        if ((savedExtendedState and Frame.MAXIMIZED_BOTH) != 0) {
            if (ptr != null && user32 != null) {
                user32.ShowWindow(WinDef.HWND(ptr), WinUser.SW_RESTORE)
            } else {
                extendedState = Frame.NORMAL
            }
        }
        if (ptr != null && user32 != null) {
            val hwnd = WinDef.HWND(ptr)
            val style = user32.GetWindowLong(hwnd, WinUser.GWL_STYLE)
            val rect = WinDef.RECT()
            if (style != 0 && user32.GetWindowRect(hwnd, rect)) {
                savedWinStyle = style
                savedWinRect = rect
                val monitor = user32.MonitorFromWindow(hwnd, WinUser.MONITOR_DEFAULTTONEAREST)
                val mi = WinUser.MONITORINFO()
                if (monitor != null && user32.GetMonitorInfo(monitor, mi).booleanValue()) {
                    val borderMask = WinUser.WS_CAPTION or WinUser.WS_THICKFRAME or
                        WinUser.WS_MINIMIZEBOX or WinUser.WS_MAXIMIZEBOX or WinUser.WS_SYSMENU or
                        WinUser.WS_MAXIMIZE
                    user32.SetWindowLong(hwnd, WinUser.GWL_STYLE, style and borderMask.inv())
                    val rc = mi.rcMonitor
                    val hwndTop = WinDef.HWND(Pointer.createConstant(0))
                    user32.SetWindowPos(
                        hwnd,
                        hwndTop,
                        rc.left,
                        rc.top,
                        rc.right - rc.left,
                        rc.bottom - rc.top,
                        WinUser.SWP_FRAMECHANGED or WinUser.SWP_NOOWNERZORDER or WinUser.SWP_SHOWWINDOW
                    )
                    return
                }
            }
        }
        val gc = graphicsConfiguration
            ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
        maximumSize = null
        bounds = gc.bounds
    }

    private fun exitWin32BorderlessFullscreen() {
        val ptr = runCatching { Native.getComponentPointer(this) }.getOrNull()
        val user32 = runCatching { User32.INSTANCE }.getOrNull()
        val style = savedWinStyle
        val rect = savedWinRect
        savedWinStyle = null
        savedWinRect = null
        val fixedSize = Dimension(WINDOW_WIDTH, WINDOW_HEIGHT)
        if (ptr != null && user32 != null && style != null && rect != null) {
            val hwnd = WinDef.HWND(ptr)
            user32.SetWindowLong(hwnd, WinUser.GWL_STYLE, style)
            user32.SetWindowPos(
                hwnd,
                null,
                rect.left,
                rect.top,
                rect.right - rect.left,
                rect.bottom - rect.top,
                WinUser.SWP_FRAMECHANGED or WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE
            )
        } else {
            val restoreBounds = savedSwingBounds
            if (restoreBounds != null) {
                bounds = Rectangle(restoreBounds.x, restoreBounds.y, WINDOW_WIDTH, WINDOW_HEIGHT)
            } else {
                size = fixedSize
            }
        }
        maximumSize = fixedSize
        minimumSize = fixedSize
        savedSwingBounds = null
        if ((savedExtendedState and Frame.MAXIMIZED_BOTH) != 0) {
            extendedState = savedExtendedState
        }
        savedExtendedState = Frame.NORMAL
    }

    private fun enterFullscreen() {
        if (displayManager.isDualScreenActive) return
        if (currentMode == ScreenMode.FULLSCREEN) return
        modeBeforeFullscreen = currentMode
        currentMode = ScreenMode.FULLSCREEN

        // 保持 homeRightCol / stageCard / previewVideoSlot / videoCanvas 留在原父容器內，避免 libmpv 黑屏與斷播
        maximumSize = null
        minimumSize = Dimension(320, 240)
        enterWin32BorderlessFullscreen()
        cardLayout.show(centerCardHost, ScreenMode.HOME.name)
        rootPanel.border = null
        headerPanel.isVisible = false
        homeLeftTiles.isVisible = false
        queueCard.isVisible = false
        stageHintLabel.isVisible = false
        bottomWrapper.isVisible = false
        homePanel.border = EmptyBorder(0, 0, 0, 0)
        homePanel.revalidate()
        homePanel.repaint()
        hideFullscreenOsdNow()
    }

    private fun exitFullscreen() {
        if (currentMode != ScreenMode.FULLSCREEN) return
        hideFullscreenOsdNow()
        val restore = if (modeBeforeFullscreen == ScreenMode.FULLSCREEN) ScreenMode.HOME else modeBeforeFullscreen
        currentMode = restore

        exitWin32BorderlessFullscreen()
        rootPanel.border = BorderFactory.createLineBorder(KtvTheme.C_BORDER, 1)
        headerPanel.isVisible = true
        homeLeftTiles.isVisible = true
        queueCard.isVisible = true
        stageHintLabel.isVisible = true
        homePanel.border = EmptyBorder(12, 16, 12, 16)
        bottomWrapper.isVisible = true
        updateHeaderHighlights(if (restore == ScreenMode.BROWSE) browsePanel.currentBrowseTab() else null)

        cardLayout.show(centerCardHost, restore.name)
        homePanel.revalidate()
        homePanel.repaint()
        SwingUtilities.invokeLater {
            videoCanvas.notifyHwndIfReady()
        }
    }

    private fun onVideoStageSingleClick() {
        lastActivityMs = System.currentTimeMillis()
        if (displayManager.isDualScreenActive) return
        if (currentMode == ScreenMode.FULLSCREEN) {
            showFullscreenOsd()
        }
    }

    private fun onVideoStageDoubleClick() {
        lastActivityMs = System.currentTimeMillis()
        if (displayManager.isDualScreenActive) return
        if (currentMode == ScreenMode.FULLSCREEN) {
            exitFullscreen()
        } else {
            enterFullscreen()
        }
    }

    private fun toggleDualScreenQuick() {
        val wantDual = !currentSettings.dualScreenEnabled
        if (wantDual && displayManager.listMonitors().size < 2) {
            JOptionPane.showMessageDialog(
                this,
                "目前僅偵測到 1 台顯示器，請先接上第二螢幕或電視並設為「延伸顯示器 (Win+P)」後再開啟雙螢幕模式。",
                "雙螢幕模式",
                JOptionPane.INFORMATION_MESSAGE
            )
            return
        }
        uiScope.launch {
            val updated = currentSettings.copy(dualScreenEnabled = wantDual)
            controller.applySettingsAsync(currentSettings, updated)
            currentSettings = updated
            applyDisplayMode()
            showToast(if (wantDual) "已開啟雙螢幕延伸舞台" else "已切回單螢幕模式")
        }
    }

    private fun applyDisplayMode() {
        val leftCards = leftVideoContainer.layout as CardLayout
        if (currentSettings.dualScreenEnabled && displayManager.openDualScreen(currentSettings.stageMonitorId)) {
            if (currentMode == ScreenMode.FULLSCREEN) {
                exitFullscreen()
            }
            hideFullscreenOsdNow()
            leftCards.show(leftVideoContainer, "DUAL")
            dualScreenToggleBtn.text = "雙螢幕●"
            dualScreenToggleBtn.setStyleColors(KtvTheme.C_SUCCESS_FILL, KtvTheme.C_SUCCESS, KtvTheme.C_SUCCESS)
        } else {
            displayManager.attachToSlot(previewVideoSlot)
            leftCards.show(leftVideoContainer, "SINGLE")
            dualScreenToggleBtn.text = "雙螢幕"
            dualScreenToggleBtn.setStyleColors(null, null, null)
        }
    }

    private fun toggleVocalMode() {
        val st = controller.player.state.value
        if (!st.vocalSwitchSupported) {
            showToast("此歌曲為單聲道且無伴唱音軌，無法切換原唱／伴唱")
            return
        }
        val next = if (st.vocalMode == VocalMode.ORIGINAL) VocalMode.ACCOMPANIMENT else VocalMode.ORIGINAL
        controller.runPlayerCommandAsync { it.setVocalMode(next) }
    }

    private fun toggleLoopMode() {
        val next = if (controller.player.state.value.playbackMode == PlaybackMode.LOOP_SINGLE) {
            PlaybackMode.SEQUENCE
        } else {
            PlaybackMode.LOOP_SINGLE
        }
        controller.runPlayerCommandAsync { it.setPlaybackMode(next) }
    }

    private fun seekRelative(deltaMs: Long) {
        val st = controller.player.state.value
        if (st.currentTrack == null) return
        val target = (st.positionMs + deltaMs).coerceIn(0L, st.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        controller.runPlayerCommandAsync { it.seekTo(target) }
    }

    private fun openSettingsDialog() {
        val dlg = SettingsDialog(
            owner = this,
            controller = controller,
            displayManager = displayManager,
            uiScope = uiScope,
            onSettingsApplied = { updated ->
                currentSettings = updated
                applyDisplayMode()
            },
            onToast = ::showToast
        )
        dlg.isVisible = true
    }

    private fun openQrDialog() {
        val srv = controller.serverStatus.value
        val url = srv.urlOrNull()
        val dlg = JDialog(this, "手機掃碼點歌", true).apply {
            defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
            size = Dimension(420, 460)
            setLocationRelativeTo(this@MainFrame)
            contentPane = KtvGradientPanel().apply {
                layout = BorderLayout(10, 10)
                border = EmptyBorder(16, 16, 16, 16)
            }
        }
        val title = KtvTheme.label(
            if (url != null) "請確認手機與電腦連上同一個 Wi-Fi / 區網" else "區網點歌伺服器尚未就緒",
            14,
            if (url != null) KtvTheme.C_TEXT else KtvTheme.C_WARN,
            true
        ).apply {
            horizontalAlignment = JLabel.CENTER
        }
        val centerWidget = if (url != null) {
            JLabel(ImageIcon(KtvTheme.generateQrCode(url, 260))).apply {
                horizontalAlignment = JLabel.CENTER
            }
        } else {
            KtvTheme.label(
                "<html><div style='text-align:center;'>無法產生點歌 QR Code<br/>${srv.error ?: "請檢查連接埠與網路連線後重試"}</div></html>",
                13,
                KtvTheme.C_MUTED
            ).apply {
                horizontalAlignment = JLabel.CENTER
            }
        }
        val infoPanel = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(KtvTheme.label(url ?: "服務未啟動", 15, if (url != null) KtvTheme.C_GOLD else KtvTheme.C_DANGER, true).apply {
                alignmentX = CENTER_ALIGNMENT
            })
            add(Box.createVerticalStrut(4))
            val pinHint = if (controller.pinAuth.pinEnabled()) "PIN 保護：已啟用" else "PIN 保護：未設定（掃碼直連）"
            add(KtvTheme.label("$pinHint  ·  已連線手機：${controller.connectedClients()} 台", 12, KtvTheme.C_MUTED).apply {
                alignmentX = CENTER_ALIGNMENT
            })
            srv.error?.let { err ->
                add(Box.createVerticalStrut(4))
                add(KtvTheme.label(err, 11, KtvTheme.C_WARN).apply { alignmentX = CENTER_ALIGNMENT })
            }
            add(Box.createVerticalStrut(10))
            val btnRow = JPanel(FlowLayout(FlowLayout.CENTER, 8, 0)).apply {
                isOpaque = false
                if (url != null) {
                    add(KtvButton("複製點歌網址", gold = true, fontSize = 12).apply {
                        addActionListener {
                            runCatching {
                                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(url), null)
                            }
                            showToast("已複製：$url")
                        }
                    })
                }
                add(KtvButton("關閉", fontSize = 12).apply { addActionListener { dlg.dispose() } })
            }
            add(btnRow)
        }
        dlg.add(title, BorderLayout.NORTH)
        dlg.add(centerWidget, BorderLayout.CENTER)
        dlg.add(infoPanel, BorderLayout.SOUTH)
        dlg.isVisible = true
    }

    private fun showToast(message: String) {
        if (message.isBlank()) return
        toastLabel.text = message
        toastLabel.isVisible = true
        toastTimer.restart()
        if (currentMode == ScreenMode.FULLSCREEN) {
            runCatching { controller.player.updateSongBanner(message) }
        }
    }

    private fun recordActivity() {
        lastActivityMs = System.currentTimeMillis()
        if (currentMode == ScreenMode.FULLSCREEN && !displayManager.isDualScreenActive) {
            showFullscreenOsd()
        }
    }

    private fun shutdownAndExit() {
        idleFullscreenTimer.stop()
        osdHideTimer.stop()
        osdFadeTimer.stop()
        toastTimer.stop()
        if (::osdWindow.isInitialized) {
            runCatching { osdWindow.dispose() }
        }
        activityAwtListener?.let { runCatching { Toolkit.getDefaultToolkit().removeAWTEventListener(it) } }
        keyDispatcher?.let { KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(it) }
        displayManager.closeStageWindow()
        runCatching { controller.player.detachVideoWindow() }
        isVisible = false
        uiScope.cancel()
        Thread({
            runCatching { controller.close() }
            SwingUtilities.invokeLater {
                runCatching { dispose() }
                System.exit(0)
            }
        }, "winktv-shutdown").apply { isDaemon = false }.start()
    }

    private class BrandLogoComponent : JComponent() {
        private val line1Left = "走"
        private val line1Right = "唱"
        private val line2 = "走到哪，唱到哪"
        private val letterSpacingPx = 3f
        private val lineGapPx = 3f

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = "點擊回首頁；拖曳頂部列可移動視窗"
            val size = computePreferredSize()
            preferredSize = size
            minimumSize = size
        }

        private fun computePreferredSize(): Dimension {
            val frc = FontRenderContext(null, true, true)
            val fBlack = KtvTheme.blackFont(30)
            val fSub = KtvTheme.font(11, false)
            val b1 = fBlack.createGlyphVector(frc, line1Left).visualBounds
            val b2 = fBlack.createGlyphVector(frc, line1Right).visualBounds
            val bSub = fSub.createGlyphVector(frc, line2).visualBounds
            val line1W = b1.width + letterSpacingPx + b2.width
            val w = kotlin.math.ceil(maxOf(line1W, bSub.width)).toInt() + 14
            return Dimension(w, HEADER_HEIGHT - 1)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)

            val frc = g2.fontRenderContext
            val fBlack = KtvTheme.blackFont(30)
            val fSub = KtvTheme.font(11, false)

            val gv1 = fBlack.createGlyphVector(frc, line1Left)
            val gv2 = fBlack.createGlyphVector(frc, line1Right)
            val gvSub = fSub.createGlyphVector(frc, line2)

            val vb1 = gv1.visualBounds
            val vb2 = gv2.visualBounds
            val vbSub = gvSub.visualBounds

            val line1W = vb1.width + letterSpacingPx + vb2.width
            val line1H = maxOf(vb1.height, vb2.height)
            val totalH = line1H + lineGapPx + vbSub.height

            val contentW = (width - 10).coerceAtLeast(1)
            val topY = (height - totalH) / 2.0

            val line1StartX = (contentW - line1W) / 2.0
            val line1TopOffset = minOf(vb1.y, vb2.y)
            val line1BaselineY = topY - line1TopOffset

            val x1 = line1StartX - vb1.x
            val x2 = line1StartX + vb1.width + letterSpacingPx - vb2.x

            g2.font = fBlack
            g2.color = KtvTheme.C_GOLD
            g2.drawGlyphVector(gv1, x1.toFloat(), line1BaselineY.toFloat())
            g2.color = KtvTheme.C_TEXT
            g2.drawGlyphVector(gv2, x2.toFloat(), line1BaselineY.toFloat())

            val line2TopY = topY + line1H + lineGapPx
            val line2BaselineY = line2TopY - vbSub.y
            val xSub = (contentW - vbSub.width) / 2.0 - vbSub.x

            g2.font = fSub
            g2.color = KtvTheme.C_MUTED
            g2.drawGlyphVector(gvSub, xSub.toFloat(), line2BaselineY.toFloat())
            g2.dispose()
        }
    }

    companion object {
        const val WINDOW_WIDTH = 1024
        const val WINDOW_HEIGHT = 768
        private const val HEADER_HEIGHT = 64
        private const val BOTTOM_BAR_HEIGHT = 98
        private const val OSD_TARGET_OPACITY = 0.94f
    }
}
