package com.winktv.ui.songmgr

import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.player.KtvPlaybackState
import com.winktv.domain.player.KtvPlayerState
import com.winktv.domain.player.KtvTrack
import com.winktv.domain.player.VocalMode
import com.winktv.domain.songmgr.model.BatchSongPatch
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.PatchValue
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.playback.mpv.MpvKtvPlayer
import com.winktv.ui.KtvButton
import com.winktv.ui.KtvRoundedPanel
import com.winktv.ui.KtvTheme
import com.winktv.ui.VideoStageCanvas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.border.EmptyBorder

/**
 * Phase 3 — 歌庫管理內建播放器預覽面板：
 * 點選歌曲後可於右側視窗試播 MV，快速切換左聲道／右聲道／音軌 1／音軌 2／消人聲，
 * 並一鍵將確認後的伴唱聲道設定存回 SQLite 資料庫。
 */
class SongPreviewPlayerPanel(
    private val songRepo: SongMgrSongRepository,
    private val uiScope: CoroutineScope,
    private val onSongVocalSaved: (ManagedSong) -> Unit,
    private val onToast: (String) -> Unit
) : KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12) {

    private var player: MpvKtvPlayer? = null
    private var stateCollectJob: Job? = null
    private var currentHwnd: Long = 0L
    private var selectedSong: ManagedSong? = null
    private var selectGeneration: Long = 0L
    private var pendingAudioTrackSelect: Pair<String, Int>? = null
    private var isDraggingSeek = false

    private val videoCanvas = VideoStageCanvas(
        onHwndReady = { hwnd ->
            currentHwnd = hwnd
            player?.attachVideoWindow(hwnd)
        },
        onCanvasClick = { togglePlayOrLoadSelected() },
        onBeforeDestroyHwnd = { player?.detachVideoWindow() }
    )

    private val titleLabel = KtvTheme.label("尚未選取歌曲", 15, KtvTheme.C_TEXT, true)
    private val detailLabel = KtvTheme.label("請於左側點選任一首歌曲", 12, KtvTheme.C_MUTED)
    private val trackStatusLabel = KtvTheme.label("播放器待命中", 12, KtvTheme.C_CYAN)
    private val timeLabel = KtvTheme.label("00:00 / 00:00", 12, KtvTheme.C_MUTED)

    private val autoPlayCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("點選歌曲自動試播", false))
    private val seekSlider = JSlider(0, 1000, 0).apply {
        isOpaque = false
        isEnabled = false
    }
    private val volumeSlider = JSlider(0, 100, 80).apply {
        isOpaque = false
        preferredSize = Dimension(110, 24)
    }

    private val playPauseBtn = KtvButton("播放預覽", primary = true, fontSize = 12)
    private val stopBtn = KtvButton("停止", fontSize = 12)
    private val toggleVocalBtn = KtvButton("原唱 / 伴唱", fontSize = 12)
    private val saveVocalBtn = KtvButton("一鍵存回資料庫", primary = true, fontSize = 12).apply {
        isEnabled = false
    }

    private val vocalSaveCombo = SongMgrUiTheme.styleComboBox(
        JComboBox(
            arrayOf(
                VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL,
                VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL,
                VocalTrackSetting.TRACK_1_VOCAL,
                VocalTrackSetting.TRACK_2_VOCAL,
                VocalTrackSetting.STEREO_VOCAL_CANCEL
            )
        )
    ).apply {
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

    init {
        layout = BorderLayout(8, 8)
        border = EmptyBorder(12, 12, 12, 12)
        preferredSize = Dimension(320, 480)
        minimumSize = Dimension(280, 340)

        add(buildHeaderAndStage(), BorderLayout.NORTH)
        add(buildControlsSection(), BorderLayout.CENTER)

        installControlListeners()
    }

    fun selectSong(song: ManagedSong?) {
        selectedSong = song
        val gen = ++selectGeneration
        pendingAudioTrackSelect = null
        if (song == null) {
            player?.pause()
            titleLabel.text = "尚未選取歌曲"
            detailLabel.text = "請於左側點選任一首歌曲"
            saveVocalBtn.isEnabled = false
            return
        }

        val currentLoadedId = player?.state?.value?.currentTrack?.id
        if (!autoPlayCheck.isSelected && currentLoadedId != null && currentLoadedId != song.id) {
            player?.pause()
            trackStatusLabel.text = "已選取新曲（按「播放預覽」載入試聽）"
            trackStatusLabel.foreground = KtvTheme.C_MUTED
        }

        titleLabel.text = "${song.songCode ?: "無編號"} · ${song.title}"
        detailLabel.text = buildString {
            append("${song.singerDisplay} | ${song.language ?: "未設語系"}")
            if (song.volumeOffset != 0) {
                val sign = if (song.volumeOffset > 0) "+" else ""
                append(" | 音量補償 ${sign}${song.volumeOffset} dB")
            }
        }
        detailLabel.foreground = KtvTheme.C_MUTED

        if (song.vocalTrack != VocalTrackSetting.UNSPECIFIED) {
            vocalSaveCombo.selectedItem = song.vocalTrack
        } else {
            vocalSaveCombo.selectedItem = VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL
        }
        saveVocalBtn.isEnabled = true

        uiScope.launch {
            val exists = withContext(Dispatchers.IO) { File(song.filePath).isFile }
            if (gen != selectGeneration || selectedSong?.id != song.id) return@launch
            if (!exists) {
                detailLabel.text = "${detailLabel.text}（實體檔案遺失）"
                detailLabel.foreground = KtvTheme.C_DANGER
            } else if (autoPlayCheck.isSelected) {
                loadAndPlaySong(song)
            }
        }
    }

    fun dispose() {
        selectGeneration++
        pendingAudioTrackSelect = null
        stateCollectJob?.cancel()
        stateCollectJob = null
        val releasedPlayer = player
        player = null
        if (releasedPlayer != null) {
            runCatching { releasedPlayer.detachVideoWindow() }
            Thread({ runCatching { releasedPlayer.release() } }, "songmgr-preview-dispose")
                .apply { isDaemon = true }
                .start()
        }
    }

    private fun buildHeaderAndStage(): JPanel = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)

        val topBar = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(KtvTheme.label("內建試播預覽與聲道校正", 14, KtvTheme.C_CYAN, true), BorderLayout.WEST)
            add(autoPlayCheck, BorderLayout.EAST)
        }

        val stageHolder = JPanel(BorderLayout()).apply {
            background = Color.BLACK
            preferredSize = Dimension(320, 180)
            maximumSize = Dimension(Int.MAX_VALUE, 200)
            add(videoCanvas, BorderLayout.CENTER)
        }

        val infoBox = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(8, 0, 2, 0)
            titleLabel.alignmentX = LEFT_ALIGNMENT
            detailLabel.alignmentX = LEFT_ALIGNMENT
            trackStatusLabel.alignmentX = LEFT_ALIGNMENT
            add(titleLabel)
            add(Box.createVerticalStrut(3))
            add(detailLabel)
            add(Box.createVerticalStrut(3))
            add(trackStatusLabel)
        }

        add(topBar)
        add(Box.createVerticalStrut(6))
        add(stageHolder)
        add(infoBox)
    }

    private fun buildControlsSection(): JPanel = JPanel().apply {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)

        val seekRow = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(seekSlider, BorderLayout.CENTER)
            add(timeLabel, BorderLayout.EAST)
        }

        val transportRow = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 6, 4).apply {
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
        }

        val volRow = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 6, 2).apply {
            add(KtvTheme.label("試聽音量：", 12, KtvTheme.C_MUTED))
            add(volumeSlider)
            add(toggleVocalBtn)
        }

        val quickChannelTitle = KtvTheme.label("快捷測試伴唱位置（點擊立即切換並預選存檔值）：", 12, KtvTheme.C_CYAN, true).apply {
            border = EmptyBorder(6, 0, 4, 0)
            alignmentX = LEFT_ALIGNMENT
        }

        val quickGrid = JPanel(GridLayout(3, 2, 6, 6)).apply {
            isOpaque = false
            maximumSize = Dimension(Int.MAX_VALUE, 108)
            add(KtvButton("左聲道伴唱 (左伴右原)", fontSize = 11).apply {
                addActionListener { applyQuickChannelTest(VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL) }
            })
            add(KtvButton("右聲道伴唱 (左原右伴)", fontSize = 11).apply {
                addActionListener { applyQuickChannelTest(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL) }
            })
            add(KtvButton("音軌 1 試聽", fontSize = 11).apply {
                addActionListener { applyQuickTrackTest(1, VocalTrackSetting.TRACK_1_VOCAL) }
            })
            add(KtvButton("音軌 2 試聽", fontSize = 11).apply {
                addActionListener { applyQuickTrackTest(2, VocalTrackSetting.TRACK_2_VOCAL) }
            })
            add(KtvButton("立體聲消人聲", fontSize = 11).apply {
                addActionListener { applyQuickChannelTest(VocalTrackSetting.STEREO_VOCAL_CANCEL) }
            })
            add(KtvButton("重新載入目前歌", fontSize = 11).apply {
                addActionListener { selectedSong?.let { loadAndPlaySong(it) } }
            })
        }

        val savePanel = JPanel(BorderLayout(6, 6)).apply {
            isOpaque = false
            border = EmptyBorder(8, 0, 0, 0)
            add(vocalSaveCombo, BorderLayout.CENTER)
            add(saveVocalBtn, BorderLayout.SOUTH)
        }

        add(seekRow)
        add(transportRow)
        add(volRow)
        add(quickChannelTitle)
        add(quickGrid)
        add(savePanel)
    }

    private fun installControlListeners() {
        playPauseBtn.addActionListener { togglePlayOrLoadSelected() }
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
        saveVocalBtn.addActionListener { saveVocalSettingToDb() }
    }

    private fun togglePlayOrLoadSelected() {
        val song = selectedSong ?: return
        val p = ensurePlayer()
        if (!p.state.value.nativeAvailable) {
            onToast(p.state.value.errorMessage ?: "libmpv 原生引擎無法使用")
            return
        }
        if (p.state.value.currentTrack?.id == song.id) {
            p.togglePlayPause()
        } else {
            loadAndPlaySong(song)
        }
    }

    private fun loadAndPlaySong(song: ManagedSong, overrideVocalTrack: VocalTrackSetting? = null) {
        val gen = selectGeneration
        uiScope.launch {
            val file = File(song.filePath)
            val exists = withContext(Dispatchers.IO) { file.isFile }
            if (gen != selectGeneration || selectedSong?.id != song.id) return@launch
            if (!exists) {
                onToast("找不到實體檔案：${song.filePath}")
                return@launch
            }
            val p = ensurePlayer()
            if (!p.state.value.nativeAvailable) {
                onToast(p.state.value.errorMessage ?: "libmpv 尚未就緒")
                return@launch
            }
            val effectiveVocal = overrideVocalTrack ?: song.vocalTrack
            val track = KtvTrack(
                id = song.id,
                sourceUri = file.absolutePath,
                title = song.title,
                channelMap = effectiveVocal.toChannelMap(ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL),
                accompanimentPath = song.accompanimentPath,
                lyricsPath = song.lyricsPath,
                artists = song.singers,
                language = song.language,
                category = song.versionCategory,
                wordCount = song.wordCount,
                vocalTrack = effectiveVocal,
                volumeOffsetDb = song.volumeOffset
            )
            p.setAppVolume(volumeSlider.value)
            p.setVocalMode(VocalMode.ACCOMPANIMENT)
            p.setPlaylist(listOf(track), startIndex = 0, playWhenReady = true)
        }
    }

    private fun applyQuickChannelTest(setting: VocalTrackSetting) {
        vocalSaveCombo.selectedItem = setting
        val song = selectedSong ?: return
        pendingAudioTrackSelect = null
        val p = ensurePlayer()
        if (p.state.value.currentTrack?.id != song.id) {
            loadAndPlaySong(song, overrideVocalTrack = setting)
        } else {
            p.setCurrentTrackChannelMap(setting.toChannelMap())
            p.setVocalMode(VocalMode.ACCOMPANIMENT)
        }
        onToast("已切換試聽：${setting.displayLabel}")
    }

    private fun applyQuickTrackTest(trackIndex1Based: Int, setting: VocalTrackSetting) {
        vocalSaveCombo.selectedItem = setting
        val song = selectedSong ?: return
        val p = ensurePlayer()
        if (p.state.value.currentTrack?.id != song.id) {
            pendingAudioTrackSelect = song.id to trackIndex1Based
            loadAndPlaySong(song, overrideVocalTrack = setting)
        } else {
            pendingAudioTrackSelect = null
            p.selectAudioTrack(trackIndex1Based)
        }
        onToast("已切換至第 $trackIndex1Based 音軌試聽")
    }

    private fun saveVocalSettingToDb() {
        val song = selectedSong ?: return
        val chosen = (vocalSaveCombo.selectedItem as? VocalTrackSetting) ?: return
        saveVocalBtn.isEnabled = false
        uiScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    songRepo.batchUpdate(
                        songIds = listOf(song.id),
                        patch = BatchSongPatch(vocalTrack = PatchValue.Set(chosen))
                    )
                }
                val updated = song.copy(vocalTrack = chosen, channelMapSource = ChannelMapSource.MANUAL)
                selectedSong = updated
                onSongVocalSaved(updated)
                onToast("已將「${song.title}」的聲道存回資料庫：${chosen.displayLabel}")
            } finally {
                saveVocalBtn.isEnabled = true
            }
        }
    }

    private fun ensurePlayer(): MpvKtvPlayer {
        player?.let { return it }
        val created = MpvKtvPlayer()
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
            trackStatusLabel.text = st.errorMessage ?: "libmpv 未載入"
            trackStatusLabel.foreground = KtvTheme.C_DANGER
            return
        }
        val pendingTrack = pendingAudioTrackSelect
        if (pendingTrack != null &&
            st.currentTrack?.id == pendingTrack.first &&
            st.playbackState == KtvPlaybackState.READY &&
            st.audioTrackCount > 0
        ) {
            pendingAudioTrackSelect = null
            player?.selectAudioTrack(pendingTrack.second)
        }
        playPauseBtn.text = if (st.isPlaying) "暫停" else "播放預覽"
        val vocalText = if (st.vocalMode == VocalMode.ORIGINAL) "原唱" else "伴唱"
        trackStatusLabel.text = "狀態：${st.playbackState.name} | 音軌數：${st.audioTrackCount} | 模式：$vocalText"
        trackStatusLabel.foreground = if (st.errorMessage != null) KtvTheme.C_DANGER else KtvTheme.C_CYAN

        val dur = st.durationMs.coerceAtLeast(0L)
        val pos = st.positionMs.coerceAtLeast(0L)
        timeLabel.text = "${KtvTheme.formatDuration(pos)} / ${KtvTheme.formatDuration(dur)}"
        seekSlider.isEnabled = dur > 0L
        if (!isDraggingSeek && dur > 0L) {
            seekSlider.value = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
        }
    }
}
