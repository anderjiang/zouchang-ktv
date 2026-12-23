package com.winktv.ui.songmgr

import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.ParsingProfile
import com.winktv.domain.songmgr.parser.ParsingRule
import com.winktv.domain.songmgr.parser.PresetPack
import com.winktv.domain.songmgr.parser.PresetParsingRules
import com.winktv.domain.songmgr.parser.RuleKind
import com.winktv.domain.songmgr.parser.RuleTarget
import com.winktv.domain.songmgr.parser.RuleValidator
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.domain.songmgr.parser.SongFileNameEngine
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
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/**
 * Phase 2 — 設定與命名規則頁籤：
 * 管理歌庫根目錄、加歌模式、5/6 碼編號位數、支援副檔名白名單、OpenCC 簡繁開關，
 * 並提供命名解析規則管理、即時驗證與試解析測試工具。
 */
class SongMgrSettingsPanel(
    private val settingsRepo: SongMgrSettingsRepository,
    private val uiScope: CoroutineScope,
    private val onSettingsSaved: () -> Unit,
    private val onToast: (String) -> Unit
) : JPanel(BorderLayout(10, 10)) {

    private var loadedSettings: SongMgrSettings = SongMgrSettings()

    // 基本設定欄位
    private val libraryRootField = KtvTheme.textField("請選擇或輸入歌庫根目錄路徑", 13)
    private val watchFolderField = KtvTheme.textField("請選擇監控資料夾路徑（選填）", 13)
    private val addModeCombo = SongMgrUiTheme.styleComboBox(JComboBox(AddSongMode.entries.toTypedArray())).apply {
        renderer = enumDisplayRenderer { (it as? AddSongMode)?.displayLabel ?: it?.toString().orEmpty() }
    }
    private val digitsCombo = SongMgrUiTheme.styleComboBox(JComboBox(arrayOf("5 碼（10000 - 99999）", "6 碼（100000 - 999999）")))
    private val extensionsField = KtvTheme.textField("例如：mp4, mkv, mpg, avi, dat, vob, ts, wmv", 13)
    private val folderTemplateField = KtvTheme.textField("{language}/{singer}", 13)
    private val fileTemplateField = KtvTheme.textField("{code}_{language}_{singer}_{title}", 13)
    private val openCcCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("啟用 OpenCC 簡體轉繁體（僅轉換資料庫欄位，不改動原檔名）", true))
    private val scriptModeCombo = SongMgrUiTheme.styleComboBox(JComboBox(ScriptConversionMode.entries.toTypedArray())).apply {
        renderer = enumDisplayRenderer { (it as? ScriptConversionMode)?.displayLabel ?: it?.toString().orEmpty() }
    }
    private val defaultVocalCombo = SongMgrUiTheme.styleComboBox(JComboBox(VocalTrackSetting.entries.toTypedArray())).apply {
        renderer = enumDisplayRenderer { (it as? VocalTrackSetting)?.displayLabel ?: it?.toString().orEmpty() }
    }
    private val enrichFolderCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("檔名缺少語系或類別時自動從上層資料夾名稱補齊", true))

    // 規則管理與試解析
    private val presetPackCombo = SongMgrUiTheme.styleComboBox(JComboBox(PresetPack.entries.toTypedArray())).apply {
        renderer = enumDisplayRenderer { (it as? PresetPack)?.displayLabel ?: it?.toString().orEmpty() }
    }
    private val rulesModel = DefaultListModel<ParsingRule>()
    private val rulesList = JList(rulesModel).apply {
        background = KtvTheme.C_SURFACE
        foreground = KtvTheme.C_TEXT
        selectionBackground = KtvTheme.C_PURPLE_FILL
        selectionForeground = Color.WHITE
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        font = KtvTheme.font(13)
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                val r = value as? ParsingRule
                if (r != null) {
                    val state = if (r.enabled) "啟用" else "停用"
                    val target = if (r.target == RuleTarget.RELATIVE_PATH) "路徑" else "檔名"
                    lbl.text = "[$state] (優先:${r.priority}) [$target] ${r.name}  —  ${r.pattern}"
                    if (!isSelected) {
                        lbl.foreground = if (r.enabled) KtvTheme.C_TEXT else KtvTheme.C_MUTED
                    }
                }
                lbl.border = EmptyBorder(4, 8, 4, 8)
                return lbl
            }
        }
    }

    private val sampleInputField = KtvTheme.textField().apply {
        text = "20480_华语_男_张学友_吻别(演唱会).mpg"
    }
    private val sampleResultArea = JTextArea(5, 40).apply {
        isEditable = false
        font = KtvTheme.font(12)
        background = KtvTheme.C_SURFACE
        foreground = KtvTheme.C_CYAN
        border = EmptyBorder(8, 10, 8, 10)
    }

    init {
        isOpaque = false
        border = EmptyBorder(10, 12, 10, 12)

        val content = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(buildCoreSettingsCard())
            add(Box.createVerticalStrut(10))
            add(buildRulesAndTesterCard())
        }

        add(KtvTheme.styleScrollPane(JScrollPane(content)), BorderLayout.CENTER)
        add(buildFooterBar(), BorderLayout.SOUTH)

        loadSettingsToUi()
    }

    fun loadSettingsToUi() {
        uiScope.launch {
            val s = withContext(Dispatchers.IO) { settingsRepo.load() }
            loadedSettings = s
            applySettingsToControls(s)
        }
    }

    private fun applySettingsToControls(s: SongMgrSettings) {
        libraryRootField.text = s.libraryRootPath
        watchFolderField.text = s.watchFolderPath
        addModeCombo.selectedItem = s.addSongMode
        digitsCombo.selectedIndex = if (s.songCodeDigits == 6) 1 else 0
        extensionsField.text = s.allowedExtensions.sorted().joinToString(", ")
        folderTemplateField.text = s.targetFolderTemplate
        fileTemplateField.text = s.targetFileNameTemplate
        openCcCheck.isSelected = s.openCcEnabled
        scriptModeCombo.selectedItem = s.scriptConversionMode
        defaultVocalCombo.selectedItem = s.defaultVocalTrack
        enrichFolderCheck.isSelected = s.enrichFromParentFolders

        rulesModel.clear()
        s.parsingRules.sortedBy { it.priority }.forEach { rulesModel.addElement(it) }
        runSampleParse()
    }

    private fun buildCoreSettingsCard(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = GridBagLayout()
        border = EmptyBorder(14, 16, 14, 16)
        val gbc = GridBagConstraints().apply {
            insets = Insets(5, 6, 5, 6)
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.WEST
        }

        fun addLabeledRow(row: Int, label: String, comp: Component, extraBtn: Component? = null) {
            gbc.gridx = 0; gbc.gridy = row; gbc.weightx = 0.0; gbc.gridwidth = 1
            add(KtvTheme.label(label, 13, KtvTheme.C_MUTED), gbc)
            gbc.gridx = 1; gbc.weightx = 1.0
            gbc.gridwidth = if (extraBtn == null) 2 else 1
            add(comp, gbc)
            if (extraBtn != null) {
                gbc.gridx = 2; gbc.weightx = 0.0; gbc.gridwidth = 1
                add(extraBtn, gbc)
            }
        }

        addLabeledRow(
            0,
            "歌庫根目錄路徑：",
            libraryRootField,
            KtvButton("瀏覽…", fontSize = 12).apply {
                addActionListener { browseDir("選擇歌庫根目錄", libraryRootField) }
            }
        )
        addLabeledRow(
            1,
            "監控資料夾路徑：",
            watchFolderField,
            KtvButton("瀏覽…", fontSize = 12).apply {
                addActionListener { browseDir("選擇監控資料夾", watchFolderField) }
            }
        )
        addLabeledRow(2, "預設加歌模式：", addModeCombo)
        addLabeledRow(3, "歌曲編號位數：", digitsCombo)
        addLabeledRow(4, "支援副檔名白名單：", extensionsField)
        addLabeledRow(5, "目標資料夾樣板：", folderTemplateField)
        addLabeledRow(6, "目標檔名樣板：", fileTemplateField)
        addLabeledRow(7, "簡繁轉換模式：", scriptModeCombo)
        addLabeledRow(8, "預設伴唱聲道：", defaultVocalCombo)

        gbc.gridx = 0; gbc.gridy = 9; gbc.gridwidth = 3; gbc.weightx = 1.0
        add(openCcCheck, gbc)
        gbc.gridy = 10
        add(enrichFolderCheck, gbc)
    }

    private fun buildRulesAndTesterCard(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = BorderLayout(10, 10)
        border = EmptyBorder(14, 16, 14, 16)

        val controls = SongMgrUiTheme.wrapPanel(FlowLayout.LEFT, 6, 4).apply {
            add(presetPackCombo)
            add(KtvButton("套用預設規則集", fontSize = 12).apply { addActionListener { applyPresetPack() } })
            add(KtvButton("新增自訂規則…", primary = true, fontSize = 12).apply { addActionListener { openAddRuleDialog() } })
            add(KtvButton("切換啟用/停用", fontSize = 12).apply { addActionListener { toggleSelectedRule() } })
            add(KtvButton("刪除規則", danger = true, fontSize = 12).apply { addActionListener { deleteSelectedRule() } })
        }
        val topBar = JPanel(BorderLayout(0, 4)).apply {
            isOpaque = false
            add(KtvTheme.label("彈性檔名解析規則與即時試解析測試", 14, KtvTheme.C_CYAN, true), BorderLayout.NORTH)
            add(controls, BorderLayout.CENTER)
        }

        val ruleScroll = SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(rulesList)).apply {
            preferredSize = Dimension(800, 180)
        }

        val testerPanel = JPanel(BorderLayout(8, 6)).apply {
            isOpaque = false
            val testInputRow = JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                add(KtvTheme.label("試解析檔名/路徑：", 12, KtvTheme.C_MUTED), BorderLayout.WEST)
                add(sampleInputField, BorderLayout.CENTER)
                add(KtvButton("立即試解析", primary = true, fontSize = 12).apply { addActionListener { runSampleParse() } }, BorderLayout.EAST)
            }
            add(testInputRow, BorderLayout.NORTH)
            add(SongMgrUiTheme.styleScrollPaneWithBorder(JScrollPane(sampleResultArea)), BorderLayout.CENTER)
        }

        add(topBar, BorderLayout.NORTH)
        add(ruleScroll, BorderLayout.CENTER)
        add(testerPanel, BorderLayout.SOUTH)
    }

    private fun buildFooterBar(): JPanel = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 12).apply {
        layout = FlowLayout(FlowLayout.RIGHT, 10, 8)
        add(KtvButton("恢復預設值", danger = true, fontSize = 12).apply {
            addActionListener {
                val confirm = JOptionPane.showConfirmDialog(
                    this@SongMgrSettingsPanel,
                    "確定要將歌庫管理設定與命名規則恢復為系統預設值嗎？",
                    "確認重設",
                    JOptionPane.YES_NO_OPTION
                )
                if (confirm != JOptionPane.YES_OPTION) return@addActionListener
                uiScope.launch {
                    val reset = withContext(Dispatchers.IO) { settingsRepo.resetToDefaults() }
                    loadedSettings = reset
                    applySettingsToControls(reset)
                    onSettingsSaved()
                    onToast("已恢復預設設定")
                }
            }
        })
        add(KtvButton("儲存全部設定", primary = true, fontSize = 13).apply {
            addActionListener { saveSettingsFromUi() }
        })
    }

    private fun collectDraftSettings(): SongMgrSettings {
        val digits = if (digitsCombo.selectedIndex == 1) 6 else 5
        val exts = extensionsField.text.split(',', '，', ';', ' ')
            .map { it.trim().trimStart('.').lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        val rules = (0 until rulesModel.size()).map { rulesModel.getElementAt(it) }
        val ranges = if (digits != loadedSettings.songCodeDigits) {
            SongMgrSettings.defaultCodeRanges(digits)
        } else {
            loadedSettings.languageCodeRanges
        }
        return loadedSettings.copy(
            libraryRootPath = libraryRootField.text.trim(),
            watchFolderPath = watchFolderField.text.trim(),
            addSongMode = (addModeCombo.selectedItem as? AddSongMode) ?: AddSongMode.IN_PLACE,
            songCodeDigits = digits,
            allowedExtensions = exts.ifEmpty { SongMgrSettings.DEFAULT_ALLOWED_EXTENSIONS },
            targetFolderTemplate = folderTemplateField.text.trim(),
            targetFileNameTemplate = fileTemplateField.text.trim(),
            openCcEnabled = openCcCheck.isSelected,
            scriptConversionMode = (scriptModeCombo.selectedItem as? ScriptConversionMode)
                ?: ScriptConversionMode.TO_TRADITIONAL,
            defaultVocalTrack = (defaultVocalCombo.selectedItem as? VocalTrackSetting)
                ?: VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL,
            enrichFromParentFolders = enrichFolderCheck.isSelected,
            languageCodeRanges = ranges,
            parsingRules = rules
        ).normalized()
    }

    private fun saveSettingsFromUi() {
        val draft = collectDraftSettings()
        uiScope.launch {
            val saved = withContext(Dispatchers.IO) { settingsRepo.save(draft) }
            loadedSettings = saved
            onSettingsSaved()
            onToast("已儲存歌庫管理設定（${saved.songCodeDigits} 碼、模式：${saved.addSongMode.displayLabel}）")
        }
    }

    private fun applyPresetPack() {
        val pack = (presetPackCombo.selectedItem as? PresetPack) ?: return
        val profile = PresetParsingRules.profileFor(pack)
        rulesModel.clear()
        profile.rules.sortedBy { it.priority }.forEach { rulesModel.addElement(it) }
        runSampleParse()
        onToast("已套用「${pack.displayLabel}」規則（記得點擊「儲存全部設定」生效）")
    }

    private fun toggleSelectedRule() {
        val idx = rulesList.selectedIndex
        if (idx < 0) return
        val rule = rulesModel.getElementAt(idx)
        rulesModel.setElementAt(rule.copy(enabled = !rule.enabled), idx)
        runSampleParse()
    }

    private fun deleteSelectedRule() {
        val idx = rulesList.selectedIndex
        if (idx < 0) return
        rulesModel.remove(idx)
        runSampleParse()
    }

    private fun openAddRuleDialog() {
        val owner: Window? = SwingUtilities.getWindowAncestor(this)
        val dialog = JDialog(owner, "新增自訂命名解析規則", Dialog.ModalityType.APPLICATION_MODAL)

        val nameField = KtvTheme.textField("例如：管線分隔格式", 13)
        val kindCombo = SongMgrUiTheme.styleComboBox(JComboBox(RuleKind.entries.toTypedArray()))
        val targetCombo = SongMgrUiTheme.styleComboBox(JComboBox(RuleTarget.entries.toTypedArray()))
        val patternField = KtvTheme.textField("例如：{code} | {singer} | {title}", 13)
        val prioritySpinner = JSpinner(SpinnerNumberModel(15, 1, 999, 1))
        val stripBracketsCheck = SongMgrUiTheme.styleCheckBox(JCheckBox("比對前先萃取並移除中繼標籤括號（若規則內含 [ ] 請取消勾選）", true))

        val form = JPanel(GridBagLayout()).apply {
            isOpaque = false
            border = EmptyBorder(14, 16, 10, 16)
            val gbc = GridBagConstraints().apply {
                insets = Insets(5, 6, 5, 6)
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.WEST
            }
            fun row(r: Int, label: String, comp: Component) {
                gbc.gridx = 0; gbc.gridy = r; gbc.weightx = 0.0
                add(KtvTheme.label(label, 13, KtvTheme.C_MUTED), gbc)
                gbc.gridx = 1; gbc.weightx = 1.0
                add(comp, gbc)
            }
            row(0, "規則名稱：", nameField)
            row(1, "規則類型：", kindCombo)
            row(2, "比對目標：", targetCombo)
            row(3, "樣式 (Pattern)：", patternField)
            row(4, "優先順序（越小越先）：", prioritySpinner)
            gbc.gridx = 0; gbc.gridy = 5; gbc.gridwidth = 2
            add(stripBracketsCheck, gbc)
            gbc.gridy = 6
            add(
                KtvTheme.label(
                    "可用佔位符：{code} {language} {singer_type} {singer} {title} {version} {word_count} {vocal} {ignore}",
                    11,
                    KtvTheme.C_CYAN
                ),
                gbc
            )
        }

        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = false
            add(KtvButton("取消", fontSize = 12).apply { addActionListener { dialog.dispose() } })
            add(KtvButton("驗證並加入", primary = true, fontSize = 12).apply {
                addActionListener {
                    val rule = ParsingRule(
                        id = "custom_${System.currentTimeMillis()}",
                        name = nameField.text.trim(),
                        kind = (kindCombo.selectedItem as? RuleKind) ?: RuleKind.TEMPLATE,
                        target = (targetCombo.selectedItem as? RuleTarget) ?: RuleTarget.FILENAME,
                        pattern = patternField.text.trim(),
                        priority = (prioritySpinner.value as? Int) ?: 15,
                        stripBracketsBeforeMatch = stripBracketsCheck.isSelected
                    )
                    val validation = RuleValidator.validate(rule)
                    if (!validation.valid) {
                        JOptionPane.showMessageDialog(
                            dialog,
                            validation.errors.joinToString("\n"),
                            "規則驗證失敗",
                            JOptionPane.ERROR_MESSAGE
                        )
                        return@addActionListener
                    }
                    if (validation.warnings.isNotEmpty()) {
                        JOptionPane.showMessageDialog(
                            dialog,
                            validation.warnings.joinToString("\n"),
                            "提醒",
                            JOptionPane.WARNING_MESSAGE
                        )
                    }
                    val all = ((0 until rulesModel.size()).map { rulesModel.getElementAt(it) } + rule)
                        .sortedBy { it.priority }
                    rulesModel.clear()
                    all.forEach { rulesModel.addElement(it) }
                    runSampleParse()
                    dialog.dispose()
                }
            })
        }

        dialog.contentPane = KtvGradientPanel().apply {
            layout = BorderLayout()
            add(form, BorderLayout.CENTER)
            add(btnRow, BorderLayout.SOUTH)
        }
        dialog.minimumSize = Dimension(620, 320)
        dialog.pack()
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }

    private fun runSampleParse() {
        val sample = sampleInputField.text.trim()
        if (sample.isEmpty()) {
            sampleResultArea.text = ""
            return
        }
        val draftProfile: ParsingProfile = collectDraftSettings().toParsingProfile()
        val engine = SongFileNameEngine(draftProfile, TinyPinyinInitials())
        val res = engine.parse(sample)
        sampleResultArea.text = buildString {
            appendLine("命中規則：${res.matchedRuleName ?: "無（Fallback 推測）"}   |   信心度：${res.confidence.displayLabel}")
            appendLine("編號：${res.songCode ?: "（無）"}   |   歌名：${res.title}   |   歌手：${res.singerDisplay}")
            appendLine("語系：${res.language ?: "（缺）"}   |   類別：${res.singerType ?: "（無）"}   |   版本：${res.category ?: "（無）"}   |   聲道：${res.vocalTrack.displayLabel}")
            if (res.missingFields.isNotEmpty()) {
                appendLine("缺少欄位提醒：${res.missingFields.joinToString("、") { it.displayLabel }}")
            }
            if (res.warnings.isNotEmpty()) {
                appendLine("警告：${res.warnings.joinToString("；")}")
            }
        }
    }

    private fun browseDir(title: String, targetField: javax.swing.JTextField) {
        val chooser = JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            targetField.text = chooser.selectedFile.absolutePath
        }
    }

    private fun enumDisplayRenderer(labelProvider: (Any?) -> String): DefaultListCellRenderer =
        object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                lbl.text = labelProvider(value)
                lbl.background = if (isSelected) KtvTheme.C_PURPLE_FILL else KtvTheme.C_SURFACE
                lbl.foreground = if (isSelected) Color.WHITE else KtvTheme.C_TEXT
                lbl.border = EmptyBorder(4, 8, 4, 8)
                return lbl
            }
        }
}
