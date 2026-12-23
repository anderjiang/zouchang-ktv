package com.winktv.ui.songmgr

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.KtvPlayerState
import com.winktv.domain.player.KtvTrack
import com.winktv.domain.player.VocalMode
import com.winktv.domain.songmgr.files.DryRunImportItem
import com.winktv.domain.songmgr.files.DuplicateMatchInfo
import com.winktv.domain.songmgr.files.ReplacedFileAction
import com.winktv.domain.songmgr.model.SongDuplicateMatcher
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.playback.mpv.MpvKtvPlayer
import com.winktv.ui.KtvButton
import com.winktv.ui.KtvGradientPanel
import com.winktv.ui.KtvRoundedPanel
import com.winktv.ui.KtvTheme
import com.winktv.ui.VideoStageCanvas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GraphicsEnvironment
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.DefaultListCellRenderer
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JSlider
import javax.swing.border.EmptyBorder

/** 重複歌曲比對與試播視窗的使用者決定。 */
sealed interface DuplicateCompareDecision {
    data class SkipNew(val removeFromList: Boolean) : DuplicateCompareDecision
    data class ReplaceExisting(val oldFileAction: ReplacedFileAction) : DuplicateCompareDecision
    data class KeepBoth(val newVersionCategory: String?) : DuplicateCompareDecision
}

/**
 * 獨立的「重複歌曲比對與試播視窗」：
 * - 左右並排比較「既有歌曲（歌庫舊檔／同批另一檔）」與「本次待入庫新檔」
 * - 內建共用 libmpv 試播器，可一鍵切換試播舊檔與新檔，亦提供系統播放與開啟資料夾
 * - 明確選擇處置方式；取代舊檔時，「保留／移至資源回收筒／直接刪除」僅作為可選選項（預設安全保留）
 */
class DuplicateCompareDialog(
    owner: Window?,
    private val item: DryRunImportItem,
    private val match: DuplicateMatchInfo,
    private val currentlySelected: Boolean,
    private val uiScope: CoroutineScope,
    private val onToast: (String) -> Unit
) : JDialog(owner, "重複歌曲比對與試播", ModalityType.APPLICATION_MODAL) {

    var decision: DuplicateCompareDecision? = null
        private set

    private var player: MpvKtvPlayer? = null
    private var stateCollectJob: Job? = null
    private var currentHwnd: Long = 0L
    private var isDraggingSeek = false
    private var activeSide: String? = null
    private var playerReleased = false

    private val videoCanvas = VideoStageCanvas(
        onHwndReady = { hwnd ->
            currentHwnd = hwnd
            player?.attachVideoWindow(hwnd)
        },
        onCanvasClick = { player?.togglePlayPause() },
        onBeforeDestroyHwnd = { player?.detachVideoWindow() }
    )

    private val previewHeaderLabel = KtvTheme.label(
        "試播待命中 — 請點選上方「試播舊檔」或「試播新檔」比較畫質與伴唱聲道",
        13,
        KtvTheme.C_CYAN,
        true
    )
    private val trackStatusLabel = KtvTheme.label("尚未載入影片", 12, KtvTheme.C_MUTED)
    private val timeLabel = KtvTheme.label("00:00 / 00:00", 12, KtvTheme.C_MUTED)
    private val seekSlider = JSlider(0, 1000, 0).apply {
        isOpaque = false
        isEnabled = false
    }
    private val volumeSlider = JSlider(0, 100, 80).apply {
        isOpaque = false
        preferredSize = Dimension(110, 24)
    }
    private val playPauseBtn = KtvButton("播放 / 暫停", primary = true, fontSize = 12)
    private val stopBtn = KtvButton("停止", fontSize = 12)
    private val toggleVocalBtn = KtvButton("原唱 / 伴唱", fontSize = 12)

    private val skipRadio = styleRadio("保留舊檔，略過此新檔")
    private val removeFromListCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("同時從待入庫清單移除", false))

    private val canReplaceDbSong = match.isFromDatabase && !match.existingSongId.isNullOrBlank()
    private val replaceLabelText = if (canReplaceDbSong) {
        val codeSuffix = match.songCode?.takeIf { it.isNotBlank() }?.let { "（沿用舊歌號 $it）" } ?: ""
        "以新檔取代舊檔$codeSuffix"
    } else {
        "以新檔取代舊檔（此重複項來自同批次清單，非歌庫既有紀錄，無法取代）"
    }
    private val replaceRadio = styleRadio(replaceLabelText).apply { isEnabled = canReplaceDbSong }

    private val oldFileActionCombo = SongMgrUiTheme.styleComboBox(
        JComboBox(ReplacedFileAction.entries.toTypedArray())
    ).apply {
        selectedItem = item.replacedFileAction
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                lbl.text = (value as? ReplacedFileAction)?.displayLabel ?: value?.toString().orEmpty()
                lbl.isOpaque = true
                lbl.font = KtvTheme.font(12)
                lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                lbl.border = EmptyBorder(4, 8, 4, 8)
                return lbl
            }
        }
    }
    private val oldFileActionHint = KtvTheme.label("", 12, KtvTheme.C_MUTED)

    private val keepBothRadio = styleRadio("兩首並存（各自入庫）")
    private val versionCategoryField = KtvTheme.textField(item.versionCategory.orEmpty(), 12).apply {
        preferredSize = Dimension(200, 28)
        toolTipText = "例如：Live、演唱會版、重製版、合唱版，方便點歌時區分"
    }

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        minimumSize = Dimension(840, 620)
        val maxBounds = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        val w = 980.coerceAtMost((maxBounds.width - 24).coerceAtLeast(840))
        val h = 740.coerceAtMost((maxBounds.height - 24).coerceAtLeast(620))
        size = Dimension(w, h)
        setLocationRelativeTo(owner)

        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                releasePlayerSafely()
            }
        })

        val root = KtvGradientPanel().apply {
            layout = BorderLayout(10, 10)
            border = EmptyBorder(12, 14, 12, 14)
        }
        contentPane = root

        root.add(buildCompareSection(), BorderLayout.NORTH)
        root.add(buildPreviewSection(), BorderLayout.CENTER)
        root.add(buildDecisionAndFooter(), BorderLayout.SOUTH)

        initDecisionDefaults()
        installListeners()
    }

    override fun dispose() {
        releasePlayerSafely()
        super.dispose()
    }

    private fun buildCompareSection(): JPanel {
        val oldSize = match.sizeBytes
        val newSize = item.sourceFile.length()
        val oldBadge = sizeCompareBadge(oldSize, newSize)
        val newBadge = sizeCompareBadge(newSize, oldSize)

        val oldTitle = if (match.isFromDatabase) "既有歌曲（歌庫舊檔）" else "同批次另一待入庫檔"
        val oldFile = File(match.filePath)
        val oldExt = TagNormalizer.splitFileExtension(oldFile.name).second.uppercase().ifBlank { "未知" }
        val newExt = TagNormalizer.splitFileExtension(item.sourceFile.name).second.uppercase().ifBlank { "未知" }

        val oldCard = buildSongCard(
            heading = oldTitle,
            headingColor = KtvTheme.C_WARN,
            rows = listOf(
                "歌號" to (match.songCode?.ifBlank { "—" } ?: "—"),
                "歌名" to match.title.ifBlank { "—" },
                "歌手" to match.singers.joinToString(" & ").ifBlank { "—" },
                "語系" to (match.language?.ifBlank { "—" } ?: "—"),
                "分類/版本" to (match.versionCategory?.ifBlank { "—" } ?: "—"),
                "伴唱聲道" to match.vocalTrack.displayLabel,
                "格式 / 大小" to "$oldExt  /  ${SongDuplicateMatcher.formatFileSize(oldSize)} $oldBadge",
                "實體路徑" to match.filePath
            ),
            filePath = match.filePath,
            playButtonText = "試播舊檔",
            isOldSide = true,
            vocalSetting = match.vocalTrack,
            titleForPlayer = match.title.ifBlank { oldFile.nameWithoutExtension },
            singersForPlayer = match.singers,
            exists = oldFile.isFile
        )

        val newCard = buildSongCard(
            heading = "本次待入庫新檔",
            headingColor = KtvTheme.C_CYAN,
            rows = listOf(
                "預計歌號" to (item.assignedSongCode?.ifBlank { "自動配號" } ?: "自動配號"),
                "歌名" to item.title.ifBlank { "—" },
                "歌手" to item.singers.joinToString(" & ").ifBlank { "—" },
                "語系" to (item.language?.ifBlank { "—" } ?: "—"),
                "分類/版本" to (item.versionCategory?.ifBlank { "—" } ?: "—"),
                "伴唱聲道" to item.vocalTrack.displayLabel,
                "格式 / 大小" to "$newExt  /  ${SongDuplicateMatcher.formatFileSize(newSize)} $newBadge",
                "來源路徑" to item.sourceFile.absolutePath
            ),
            filePath = item.sourceFile.absolutePath,
            playButtonText = "試播新檔",
            isOldSide = false,
            vocalSetting = item.vocalTrack,
            titleForPlayer = item.title.ifBlank { item.sourceFile.nameWithoutExtension },
            singersForPlayer = item.singers,
            exists = item.sourceFile.isFile
        )

        return JPanel(GridLayout(1, 2, 12, 0)).apply {
            isOpaque = false
            add(oldCard)
            add(newCard)
        }
    }

    private fun buildSongCard(
        heading: String,
        headingColor: Color,
        rows: List<Pair<String, String>>,
        filePath: String,
        playButtonText: String,
        isOldSide: Boolean,
        vocalSetting: VocalTrackSetting,
        titleForPlayer: String,
        singersForPlayer: List<String>,
        exists: Boolean
    ): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(6, 6)
        border = EmptyBorder(10, 12, 10, 12)

        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(KtvTheme.label(heading, 14, headingColor, true), BorderLayout.WEST)
            if (!exists) {
                add(KtvTheme.label("找不到實體檔", 11, KtvTheme.C_DANGER, true), BorderLayout.EAST)
            }
        }

        val infoGrid = JPanel(GridBagLayout()).apply {
            isOpaque = false
            rows.forEachIndexed { idx, (k, v) ->
                val kc = GridBagConstraints().apply {
                    gridx = 0
                    gridy = idx
                    anchor = GridBagConstraints.WEST
                    insets = Insets(2, 0, 2, 8)
                }
                val vc = GridBagConstraints().apply {
                    gridx = 1
                    gridy = idx
                    weightx = 1.0
                    fill = GridBagConstraints.HORIZONTAL
                    anchor = GridBagConstraints.WEST
                    insets = Insets(2, 0, 2, 0)
                }
                add(KtvTheme.label("$k：", 12, KtvTheme.C_MUTED), kc)
                val valLabel = KtvTheme.label(v, 12, if (k == "格式 / 大小") headingColor else KtvTheme.C_TEXT, k == "歌名" || k == "格式 / 大小").apply {
                    toolTipText = v
                    preferredSize = Dimension(260, 18)
                }
                add(valLabel, vc)
            }
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(KtvButton(playButtonText, primary = true, fontSize = 12).apply {
                isEnabled = exists
                addActionListener {
                    loadAndPlayFile(
                        sideLabel = if (isOldSide) "舊檔" else "新檔",
                        file = File(filePath),
                        title = titleForPlayer,
                        singers = singersForPlayer,
                        vocalSetting = vocalSetting
                    )
                }
            })
            add(KtvButton("開啟資料夾", fontSize = 12).apply {
                addActionListener {
                    DesktopFileActions.openInFileExplorer(filePath)
                        .onSuccess { onToast(it) }
                        .onFailure { onToast(it.message ?: "開啟資料夾失敗") }
                }
            })
            add(KtvButton("系統播放", fontSize = 12).apply {
                isEnabled = exists
                addActionListener {
                    DesktopFileActions.openWithSystemApp(filePath)
                        .onSuccess { onToast(it) }
                        .onFailure { onToast(it.message ?: "無法以系統程式播放") }
                }
            })
        }

        add(header, BorderLayout.NORTH)
        add(infoGrid, BorderLayout.CENTER)
        add(btnRow, BorderLayout.SOUTH)
    }

    private fun buildPreviewSection(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(8, 6)
        border = EmptyBorder(8, 12, 8, 12)

        val topBar = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            add(previewHeaderLabel, BorderLayout.WEST)
            add(trackStatusLabel, BorderLayout.EAST)
        }

        val stageHolder = JPanel(BorderLayout()).apply {
            background = Color.BLACK
            preferredSize = Dimension(420, 190)
            minimumSize = Dimension(320, 130)
            add(videoCanvas, BorderLayout.CENTER)
        }

        val controlsBar = JPanel(BorderLayout(8, 4)).apply {
            isOpaque = false
            val seekRow = JPanel(BorderLayout(6, 0)).apply {
                isOpaque = false
                add(seekSlider, BorderLayout.CENTER)
                add(timeLabel, BorderLayout.EAST)
            }
            val transportRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                isOpaque = false
                add(KtvButton("-15s", fontSize = 11).apply {
                    addActionListener {
                        val p = player ?: return@addActionListener
                        p.seekTo((p.state.value.positionMs - 15_000L).coerceAtLeast(0L))
                    }
                })
                add(playPauseBtn)
                add(stopBtn)
                add(KtvButton("+15s", fontSize = 11).apply {
                    addActionListener {
                        val p = player ?: return@addActionListener
                        val dur = p.state.value.durationMs
                        val target = p.state.value.positionMs + 15_000L
                        p.seekTo(if (dur > 0L) target.coerceAtMost(dur) else target)
                    }
                })
                add(Box.createHorizontalStrut(8))
                add(toggleVocalBtn)
                add(Box.createHorizontalStrut(8))
                add(KtvTheme.label("試聽音量：", 12, KtvTheme.C_MUTED))
                add(volumeSlider)
            }
            add(seekRow, BorderLayout.NORTH)
            add(transportRow, BorderLayout.CENTER)
        }

        add(topBar, BorderLayout.NORTH)
        add(stageHolder, BorderLayout.CENTER)
        add(controlsBar, BorderLayout.SOUTH)
    }

    private fun buildDecisionAndFooter(): JPanel {
        val wrapper = JPanel(BorderLayout(0, 8)).apply { isOpaque = false }

        val decisionCard = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(10, 14, 10, 14)

            val titleLbl = KtvTheme.label("請選擇此重複歌曲的處理方式：", 13, KtvTheme.C_CYAN, true).apply {
                alignmentX = LEFT_ALIGNMENT
            }
            add(titleLbl)
            add(Box.createVerticalStrut(6))

            val row1 = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(skipRadio)
                add(removeFromListCheck)
            }
            val row2 = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(replaceRadio)
                add(KtvTheme.label("舊檔處理選項：", 12, KtvTheme.C_MUTED))
                add(oldFileActionCombo)
            }
            val row2Hint = JPanel(FlowLayout(FlowLayout.LEFT, 28, 0)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(oldFileActionHint)
            }
            val row3 = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(keepBothRadio)
                add(KtvTheme.label("新檔版本/分類標籤：", 12, KtvTheme.C_MUTED))
                add(versionCategoryField)
                add(KtvTheme.label("（選填，例如 Live / 演唱會版 / 重製版）", 11, KtvTheme.C_MUTED))
            }

            ButtonGroup().apply {
                add(skipRadio)
                add(replaceRadio)
                add(keepBothRadio)
            }

            add(row1)
            add(row2)
            add(row2Hint)
            add(row3)
        }

        val footer = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            add(KtvButton("取消", fontSize = 13).apply {
                addActionListener {
                    decision = null
                    dispose()
                }
            })
            add(KtvButton("套用決定", primary = true, fontSize = 13).apply {
                addActionListener { applyAndClose() }
            })
        }

        wrapper.add(decisionCard, BorderLayout.CENTER)
        wrapper.add(footer, BorderLayout.SOUTH)
        return wrapper
    }

    private fun initDecisionDefaults() {
        when {
            canReplaceDbSong && item.replaceExistingSongId != null -> replaceRadio.isSelected = true
            !currentlySelected || !item.status.canExecute -> skipRadio.isSelected = true
            else -> skipRadio.isSelected = true
        }
        syncDecisionControlStates()
    }

    private fun installListeners() {
        val syncListener = { _: Any? -> syncDecisionControlStates() }
        skipRadio.addActionListener { syncListener(it) }
        replaceRadio.addActionListener { syncListener(it) }
        keepBothRadio.addActionListener { syncListener(it) }
        oldFileActionCombo.addActionListener { syncListener(it) }

        playPauseBtn.addActionListener { player?.togglePlayPause() }
        stopBtn.addActionListener {
            player?.pause()
            player?.seekTo(0L)
        }
        toggleVocalBtn.addActionListener {
            val p = player ?: return@addActionListener
            val next = if (p.state.value.vocalMode == VocalMode.ACCOMPANIMENT) {
                VocalMode.ORIGINAL
            } else {
                VocalMode.ACCOMPANIMENT
            }
            p.setVocalMode(next)
        }
        volumeSlider.addChangeListener {
            player?.setAppVolume(volumeSlider.value)
        }
        seekSlider.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent?) {
                isDraggingSeek = true
            }

            override fun mouseReleased(e: MouseEvent?) {
                isDraggingSeek = false
                val p = player ?: return
                val dur = p.state.value.durationMs
                if (dur > 0L) {
                    p.seekTo((dur * seekSlider.value) / 1000L)
                }
            }
        })
    }

    private fun syncDecisionControlStates() {
        removeFromListCheck.isEnabled = skipRadio.isSelected
        val replaceSelected = replaceRadio.isSelected && canReplaceDbSong
        oldFileActionCombo.isEnabled = replaceSelected
        versionCategoryField.isEnabled = keepBothRadio.isSelected

        if (!replaceSelected) {
            oldFileActionHint.text = if (canReplaceDbSong) {
                "提示：舊檔處理選項只會在您確認「以新檔取代舊檔」並按下「確認入庫」後才會執行。"
            } else {
                "提示：同批次重複檔案不會刪除既有歌庫檔案，請選擇略過或兩首並存。"
            }
            oldFileActionHint.foreground = KtvTheme.C_MUTED
            return
        }

        val action = (oldFileActionCombo.selectedItem as? ReplacedFileAction) ?: ReplacedFileAction.KEEP
        when (action) {
            ReplacedFileAction.KEEP -> {
                oldFileActionHint.text = "安全預設：將於按下「確認入庫」後更新資料庫，舊實體檔保留於原處。"
                oldFileActionHint.foreground = KtvTheme.C_SUCCESS
            }
            ReplacedFileAction.MOVE_TO_TRASH -> {
                oldFileActionHint.text = "將於按下「確認入庫」後，把舊檔移至資源回收筒（可於資源回收筒還原）。"
                oldFileActionHint.foreground = KtvTheme.C_WARN
            }
            ReplacedFileAction.DELETE_PERMANENTLY -> {
                oldFileActionHint.text = "注意：將於按下「確認入庫」時永久刪除舊檔，無法復原！"
                oldFileActionHint.foreground = KtvTheme.C_DANGER
            }
        }
    }

    private fun applyAndClose() {
        decision = when {
            replaceRadio.isSelected && canReplaceDbSong -> {
                val chosen = (oldFileActionCombo.selectedItem as? ReplacedFileAction) ?: ReplacedFileAction.KEEP
                DuplicateCompareDecision.ReplaceExisting(chosen)
            }
            keepBothRadio.isSelected -> {
                val version = versionCategoryField.text.trim().ifEmpty { null }
                DuplicateCompareDecision.KeepBoth(version)
            }
            else -> DuplicateCompareDecision.SkipNew(removeFromListCheck.isSelected)
        }
        dispose()
    }

    private fun loadAndPlayFile(
        sideLabel: String,
        file: File,
        title: String,
        singers: List<String>,
        vocalSetting: VocalTrackSetting
    ) {
        if (!file.isFile) {
            onToast("找不到實體檔案：${file.absolutePath}")
            return
        }
        val p = ensurePlayer()
        if (!p.state.value.nativeAvailable) {
            trackStatusLabel.text = "libmpv 無法使用，請改用「系統播放」"
            trackStatusLabel.foreground = KtvTheme.C_DANGER
            onToast(p.state.value.errorMessage ?: "libmpv 原生引擎無法使用，請點選「系統播放」")
            return
        }
        activeSide = sideLabel
        previewHeaderLabel.text = "正在試播：$sideLabel — ${file.name}"
        previewHeaderLabel.foreground = if (sideLabel == "舊檔") KtvTheme.C_WARN else KtvTheme.C_CYAN

        val track = KtvTrack(
            id = "dup-preview-$sideLabel-${file.absolutePath}",
            sourceUri = file.absolutePath,
            title = title,
            channelMap = vocalSetting.toChannelMap(ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL),
            artists = singers,
            vocalTrack = vocalSetting
        )
        p.setAppVolume(volumeSlider.value)
        p.setVocalMode(VocalMode.ACCOMPANIMENT)
        p.setPlaylist(listOf(track), startIndex = 0, playWhenReady = true)
    }

    private fun ensurePlayer(): MpvKtvPlayer {
        player?.let { return it }
        val created = MpvKtvPlayer()
        playerReleased = false
        if (currentHwnd != 0L) {
            created.attachVideoWindow(currentHwnd)
        }
        player = created
        stateCollectJob?.cancel()
        stateCollectJob = uiScope.launch {
            created.state.collectLatest { st -> renderPlayerState(st) }
        }
        return created
    }

    private fun renderPlayerState(st: KtvPlayerState) {
        if (!st.nativeAvailable) {
            trackStatusLabel.text = "libmpv 未載入 — 請使用「系統播放」"
            trackStatusLabel.foreground = KtvTheme.C_DANGER
            return
        }
        playPauseBtn.text = if (st.isPlaying) "暫停" else "播放 / 暫停"
        val vocalText = if (st.vocalMode == VocalMode.ORIGINAL) "原唱" else "伴唱"
        val sideText = activeSide?.let { "$it | " }.orEmpty()
        trackStatusLabel.text = "${sideText}狀態：${st.playbackState.name} | 音軌：${st.audioTrackCount} | $vocalText"
        trackStatusLabel.foreground = if (st.errorMessage != null) KtvTheme.C_DANGER else KtvTheme.C_CYAN

        val dur = st.durationMs.coerceAtLeast(0L)
        val pos = st.positionMs.coerceAtLeast(0L)
        timeLabel.text = "${KtvTheme.formatDuration(pos)} / ${KtvTheme.formatDuration(dur)}"
        seekSlider.isEnabled = dur > 0L
        if (!isDraggingSeek && dur > 0L) {
            seekSlider.value = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
        }
    }

    private fun releasePlayerSafely() {
        if (playerReleased) return
        playerReleased = true
        stateCollectJob?.cancel()
        stateCollectJob = null
        val p = player
        player = null
        if (p != null) {
            runCatching { p.pause() }
            runCatching { p.detachVideoWindow() }
            runCatching { p.release() }
        }
    }

    private fun sizeCompareBadge(thisSize: Long, otherSize: Long): String = when {
        thisSize > otherSize -> "（較大）"
        thisSize < otherSize -> "（較小）"
        else -> "（容量相同）"
    }

    private fun styleRadio(text: String): JRadioButton = JRadioButton(text).apply {
        isOpaque = false
        font = KtvTheme.font(13, bold = false)
        foreground = KtvTheme.C_TEXT
    }
}
