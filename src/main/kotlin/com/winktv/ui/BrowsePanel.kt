package com.winktv.ui

import com.winktv.data.db.ArtistDao
import com.winktv.data.db.FavoriteListEntity
import com.winktv.data.db.FavoriteListWithCount
import com.winktv.data.db.SongEntity
import com.winktv.data.db.SqlQueryEscaper
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.youtube.YouTubeSearchItem
import com.winktv.server.KtvController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

enum class BrowserTab(val label: String) {
    CODE("編號點歌"),
    SEARCH("搜尋點歌"),
    ARTISTS("歌手點歌"),
    LANGUAGES("語系點歌"),
    WORDS("字數點歌"),
    DUET("對唱歌曲"),
    RECENT("新進歌曲"),
    POPULAR("排行金曲"),
    FAVORITES("我的收藏"),
    QUEUE("待播清單"),
    HISTORY("已唱歷史"),
    LOCAL_FILES("本機檔案"),
    YOUTUBE("YouTube 點歌")
}

/**
 * 固定 1024×768 卡片式點歌瀏覽面板（內嵌於 MainFrame）：
 * - 編號點歌（CODE）：僅顯示左側純數字鍵盤，右側即時依 songCode 顯示歌曲卡片
 * - 搜尋點歌（SEARCH）：頂部搜尋框 ＋ 預設開啟注音 37 鍵（可切 ABC / 123 或收合）
 * - YouTube 點歌（YOUTUBE）：頂部搜尋框 ＋ 可選開關虛擬鍵盤
 * - 其他直接分類頁：不附虛擬鍵盤、不顯示搜尋框，完整空間呈現大卡片（歌手採 3 層卡片流）
 */
class BrowsePanel(
    private val controller: KtvController,
    private val uiScope: CoroutineScope,
    private val onToast: (String) -> Unit,
    private val onBackHome: () -> Unit
) : JPanel(BorderLayout(12, 8)) {

    private data class Snapshot(
        val tab: BrowserTab,
        val page: Int,
        val query: String,
        val codeQuery: String,
        val artist: String?,
        val artistCategoryChosen: Boolean,
        val artistCategory: String?,
        val language: String?,
        val wordCount: Int?,
        val wordCountAtLeast: Boolean,
        val favoriteListId: String?
    )

    private val returnStack = ArrayDeque<Snapshot>()
    private var currentTab = BrowserTab.SEARCH
    private var currentPage = 0
    private var totalPages = 1
    private var totalResultCount = 0
    private var searchQuery = ""
    private var codeQuery = ""
    private var selectedArtist: String? = null
    private var artistCategoryChosen = false
    private var selectedArtistCategory: String? = null
    private var selectedLanguage: String? = null
    private var selectedWordCount: Int? = null
    private var selectedWordCountAtLeast = false
    private var selectedFavoriteListId: String? = null
    private var keyboardMode = "hidden" // hidden | zhuyin | abc | 123
    private var suppressSearchEvent = false
    private var loadJob: Job? = null
    private var debounceJob: Job? = null
    private var youtubeNextToken: String? = null
    private val youtubePageTokens = mutableMapOf<Int, String?>()

    // ===== 頂部標題與搜尋列 =====
    private val breadcrumbLabel = KtvTheme.label("", KtvTheme.FONT_TITLE, KtvTheme.C_TEXT, true)
    private val filterActionSlot = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply { isOpaque = false }
    private val filterBar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2)).apply {
        isOpaque = false
        isVisible = false
    }

    private val searchField: JTextField = KtvTheme.textField("輸入歌名、歌手、注音/拼音首字母", 17).apply {
        preferredSize = Dimension(280, KtvTheme.MIN_BUTTON_HEIGHT)
        minimumSize = Dimension(160, KtvTheme.MIN_BUTTON_HEIGHT)
    }
    private val clearSearchBtn = KtvButton("清除", fontSize = KtvTheme.FONT_SECONDARY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
        addActionListener {
            searchField.text = ""
            searchQuery = ""
            currentPage = 0
            reload()
            focusSearchField()
        }
    }
    private val toggleKeyboardBtn = KtvButton("鍵盤", fontSize = KtvTheme.FONT_SECONDARY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
        addActionListener {
            keyboardMode = if (keyboardMode == "hidden") "zhuyin" else "hidden"
            rebuildKeyboard()
            if (currentTab == BrowserTab.SEARCH) reload()
        }
    }
    private val searchRow = JPanel(BorderLayout(8, 0)).apply {
        isOpaque = false
        val searchBtns = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            isOpaque = false
            add(KtvButton("搜尋", gold = true, fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                addActionListener {
                    debounceJob?.cancel()
                    searchQuery = searchField.text.trim()
                    currentPage = 0
                    reload()
                }
            })
            add(clearSearchBtn)
            add(toggleKeyboardBtn)
        }
        add(searchField, BorderLayout.CENTER)
        add(searchBtns, BorderLayout.EAST)
    }

    // ===== 左側抽屜宿主（CODE 純數字鍵盤 / SEARCH 注音鍵盤） =====
    private val leftDrawerHost = JPanel(BorderLayout()).apply {
        isOpaque = false
        isVisible = false
    }

    // 注音 / ABC / 123 虛擬鍵盤（僅 SEARCH / YOUTUBE）
    private val virtualKeyboardDrawer = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 14).apply {
        layout = BorderLayout(0, 8)
        border = EmptyBorder(10, 10, 10, 10)
        preferredSize = Dimension(326, 440)
    }
    private val keyboardGrid = JPanel().apply { isOpaque = false }

    // 純數字鍵盤（僅 CODE 編號點歌）
    private val codeDisplayLabel = JLabel("輸入曲號", SwingConstants.RIGHT).apply {
        font = KtvTheme.monoFont(30, true)
        foreground = KtvTheme.C_MUTED
        border = EmptyBorder(8, 14, 8, 14)
        preferredSize = Dimension(280, 60)
    }
    private val numericKeypadDrawer = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_TILE_ICON, 16, 1.5f).apply {
        layout = BorderLayout(0, 12)
        border = EmptyBorder(14, 14, 14, 14)
        preferredSize = Dimension(306, 440)
    }

    // ===== 中央卡片區 =====
    private val gridPanel = JPanel(GridLayout(0, 2, 12, 10)).apply { isOpaque = false }
    private val gridHost = JPanel(BorderLayout()).apply {
        isOpaque = false
        add(gridPanel, BorderLayout.NORTH)
    }
    private val centerScroll = KtvTheme.styleScrollPane(JScrollPane(gridHost))
    private val emptyLabel = KtvTheme.label("載入中…", KtvTheme.FONT_SONG_TITLE, KtvTheme.C_MUTED).apply {
        horizontalAlignment = JLabel.CENTER
        border = EmptyBorder(32, 12, 32, 12)
    }

    // ===== 底部統一翻頁列 =====
    private val pageLabel = KtvTheme.label("共 0 筆  ·  第 1 / 1 頁", KtvTheme.FONT_BODY, KtvTheme.C_MUTED, true)
    private val prevBtn = KtvButton("← 上一頁", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
        addActionListener {
            if (currentPage > 0) {
                currentPage--
                reload()
            }
        }
    }
    private val nextBtn = KtvButton("下一頁 →", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
        addActionListener {
            if (currentPage + 1 < totalPages) {
                currentPage++
                reload()
            }
        }
    }
    private val returnButton = KtvButton("← 首頁", gold = true, fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
        addActionListener { popSnapshotOrHome() }
    }

    // 鍵盤清單選取狀態
    private var selectedIndex = -1
    private val itemViews = mutableListOf<JComponent>()
    private val itemHighlighters = mutableListOf<(Boolean) -> Unit>()
    private val itemActions = mutableListOf<() -> Unit>()

    init {
        isOpaque = false
        border = EmptyBorder(10, 14, 8, 14)

        // ===== 頂部區域 =====
        val topArea = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
        }
        val headerCard = KtvRoundedPanel(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, 14).apply {
            layout = BorderLayout(10, 8)
            border = EmptyBorder(8, 14, 8, 14)

            val navRow = JPanel(BorderLayout(10, 0)).apply {
                isOpaque = false
                add(breadcrumbLabel, BorderLayout.WEST)
                add(filterActionSlot, BorderLayout.EAST)
            }
            add(navRow, BorderLayout.NORTH)
            add(searchRow, BorderLayout.CENTER)
        }
        topArea.add(headerCard)
        topArea.add(Box.createVerticalStrut(4))
        topArea.add(filterBar)
        add(topArea, BorderLayout.NORTH)

        // ===== 左側：注音/ABC 虛擬鍵盤抽屜 =====
        val kbHeader = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(KtvButton("注音 37", fontSize = 12, minHeight = 34).apply { addActionListener { keyboardMode = "zhuyin"; rebuildKeyboard() } })
            add(KtvButton("ABC", fontSize = 12, minHeight = 34).apply { addActionListener { keyboardMode = "abc"; rebuildKeyboard() } })
            add(KtvButton("123", fontSize = 12, minHeight = 34).apply { addActionListener { keyboardMode = "123"; rebuildKeyboard() } })
            add(KtvButton("退格", fontSize = 12, minHeight = 34).apply {
                addActionListener {
                    val t = searchField.text
                    if (t.isNotEmpty()) searchField.text = t.dropLast(1)
                }
            })
        }
        virtualKeyboardDrawer.add(kbHeader, BorderLayout.NORTH)
        virtualKeyboardDrawer.add(keyboardGrid, BorderLayout.CENTER)

        // ===== 左側：純數字鍵盤抽屜（編號點歌專用） =====
        buildNumericKeypad()
        add(leftDrawerHost, BorderLayout.WEST)

        // ===== 中央卡片區 =====
        val centerWrapper = JPanel(BorderLayout()).apply { isOpaque = false }
        centerWrapper.add(centerScroll, BorderLayout.CENTER)
        centerWrapper.add(emptyLabel, BorderLayout.NORTH)
        emptyLabel.isVisible = false
        add(centerWrapper, BorderLayout.CENTER)

        // ===== 底部翻頁列 =====
        val footer = KtvRoundedPanel(KtvTheme.C_SURFACE, KtvTheme.C_BORDER, 12).apply {
            layout = BorderLayout(12, 0)
            border = EmptyBorder(6, 14, 6, 10)
            val centerNav = JPanel(FlowLayout(FlowLayout.CENTER, 12, 0)).apply {
                isOpaque = false
                add(prevBtn)
                add(nextBtn)
            }
            add(pageLabel, BorderLayout.WEST)
            add(centerNav, BorderLayout.CENTER)
            add(returnButton, BorderLayout.EAST)
        }
        add(footer, BorderLayout.SOUTH)

        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = onSearchTextChanged()
            override fun removeUpdate(e: DocumentEvent?) = onSearchTextChanged()
            override fun changedUpdate(e: DocumentEvent?) = onSearchTextChanged()
        })
        searchField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && selectedIndex !in itemActions.indices) {
                    debounceJob?.cancel()
                    searchQuery = searchField.text.trim()
                    currentPage = 0
                    reload()
                }
            }
        })

        rebuildKeyboard()
    }

    private fun buildNumericKeypad() {
        val displayCard = KtvRoundedPanel(KtvTheme.C_BG, KtvTheme.C_GOLD, 12, 1.5f).apply {
            layout = BorderLayout(6, 0)
            border = EmptyBorder(2, 10, 2, 4)
            add(KtvTheme.label("#", 26, KtvTheme.C_GOLD, true), BorderLayout.WEST)
            add(codeDisplayLabel, BorderLayout.CENTER)
        }
        val numGrid = JPanel(GridLayout(4, 3, 10, 10)).apply { isOpaque = false }
        val keys = listOf(
            "7", "8", "9",
            "4", "5", "6",
            "1", "2", "3",
            "清除", "0", "退格"
        )
        for (k in keys) {
            val btn = KtvButton(
                text = k,
                danger = (k == "清除"),
                fontSize = if (k.length == 1) 24 else 16,
                minHeight = 62
            ).apply {
                if (k.length == 1) {
                    setStyleColors(KtvTheme.C_CARD_ALT, KtvTheme.C_BORDER, Color.WHITE)
                } else if (k == "退格") {
                    setStyleColors(KtvTheme.C_WARN_FILL, KtvTheme.C_GOLD, KtvTheme.C_GOLD)
                }
                addActionListener {
                    when (k) {
                        "清除" -> setCodeQuery("")
                        "退格" -> if (codeQuery.isNotEmpty()) setCodeQuery(codeQuery.dropLast(1))
                        else -> if (codeQuery.length < 12) setCodeQuery(codeQuery + k)
                    }
                }
            }
            numGrid.add(btn)
        }
        val hintLbl = KtvTheme.label("也可直接按鍵盤 0–9 輸入曲號", 12, KtvTheme.C_MUTED).apply {
            horizontalAlignment = JLabel.CENTER
        }
        numericKeypadDrawer.add(displayCard, BorderLayout.NORTH)
        numericKeypadDrawer.add(numGrid, BorderLayout.CENTER)
        numericKeypadDrawer.add(hintLbl, BorderLayout.SOUTH)
    }

    private fun setCodeQuery(value: String) {
        if (codeQuery == value) return
        codeQuery = value
        updateCodeDisplay()
        currentPage = 0
        debounceJob?.cancel()
        debounceJob = uiScope.launch {
            delay(120L)
            reload()
        }
    }

    private fun updateCodeDisplay() {
        if (codeQuery.isEmpty()) {
            codeDisplayLabel.text = "輸入曲號"
            codeDisplayLabel.foreground = KtvTheme.C_MUTED
        } else {
            codeDisplayLabel.text = codeQuery
            codeDisplayLabel.foreground = KtvTheme.C_GOLD
        }
    }

    fun currentBrowseTab(): BrowserTab = currentTab

    fun isSearchFocused(): Boolean = searchField.isFocusOwner

    fun focusSearchField(selectAll: Boolean = false) {
        if (!isSearchBoxTab(currentTab)) return
        SwingUtilities.invokeLater {
            if (isShowing && isSearchBoxTab(currentTab)) {
                searchField.requestFocusInWindow()
                if (selectAll && searchField.text.isNotEmpty()) {
                    searchField.selectAll()
                }
            }
        }
    }

    fun handleBrowseKeyEvent(e: KeyEvent): Boolean {
        if (currentTab == BrowserTab.CODE) {
            val digit: String? = when (e.keyCode) {
                in KeyEvent.VK_0..KeyEvent.VK_9 -> if (!e.isShiftDown) ('0' + (e.keyCode - KeyEvent.VK_0)).toString() else null
                in KeyEvent.VK_NUMPAD0..KeyEvent.VK_NUMPAD9 -> ('0' + (e.keyCode - KeyEvent.VK_NUMPAD0)).toString()
                else -> null
            }
            if (digit != null && !e.isControlDown && !e.isAltDown && !e.isMetaDown) {
                if (codeQuery.length < 12) setCodeQuery(codeQuery + digit)
                return true
            }
            if (e.keyCode == KeyEvent.VK_BACK_SPACE) {
                if (codeQuery.isNotEmpty()) setCodeQuery(codeQuery.dropLast(1))
                return true
            }
            if (e.keyCode == KeyEvent.VK_DELETE) {
                setCodeQuery("")
                return true
            }
        }

        if (isSearchBoxTab(currentTab) && e.isControlDown && e.keyCode == KeyEvent.VK_F) {
            focusSearchField(selectAll = true)
            return true
        }
        return when (e.keyCode) {
            KeyEvent.VK_DOWN -> {
                if (itemActions.isEmpty()) return false
                val nextIdx = if (selectedIndex < 0) 0 else (selectedIndex + 1).coerceAtMost(itemActions.lastIndex)
                setSelectedItemIndex(nextIdx)
                true
            }
            KeyEvent.VK_UP -> {
                if (itemActions.isEmpty()) return false
                if (selectedIndex > 0) {
                    setSelectedItemIndex(selectedIndex - 1)
                    true
                } else if (selectedIndex == 0) {
                    setSelectedItemIndex(-1)
                    focusSearchField()
                    true
                } else {
                    false
                }
            }
            KeyEvent.VK_ENTER -> {
                if (selectedIndex in itemActions.indices) {
                    itemActions[selectedIndex]()
                    true
                } else if (isSearchBoxTab(currentTab) && searchField.isFocusOwner) {
                    debounceJob?.cancel()
                    searchQuery = searchField.text.trim()
                    currentPage = 0
                    reload()
                    true
                } else {
                    false
                }
            }
            KeyEvent.VK_ESCAPE -> {
                popSnapshotOrHome()
                true
            }
            else -> false
        }
    }

    private fun setSelectedItemIndex(index: Int) {
        if (selectedIndex in itemHighlighters.indices) {
            itemHighlighters[selectedIndex](false)
        }
        selectedIndex = index
        if (selectedIndex in itemHighlighters.indices) {
            itemHighlighters[selectedIndex](true)
            val view = itemViews[selectedIndex]
            if (view.parent != null) {
                val rect = SwingUtilities.convertRectangle(view.parent, view.bounds, gridHost)
                gridHost.scrollRectToVisible(rect)
            }
        }
    }

    private fun clearSelectionModel() {
        selectedIndex = -1
        itemViews.clear()
        itemHighlighters.clear()
        itemActions.clear()
    }

    private fun currentSnapshot(): Snapshot = Snapshot(
        tab = currentTab,
        page = currentPage,
        query = searchQuery,
        codeQuery = codeQuery,
        artist = selectedArtist,
        artistCategoryChosen = artistCategoryChosen,
        artistCategory = selectedArtistCategory,
        language = selectedLanguage,
        wordCount = selectedWordCount,
        wordCountAtLeast = selectedWordCountAtLeast,
        favoriteListId = selectedFavoriteListId
    )

    fun openTab(tab: BrowserTab, resetFilters: Boolean = true, pushCurrent: Boolean = false) {
        if (pushCurrent) {
            returnStack.addLast(currentSnapshot())
        } else if (resetFilters) {
            returnStack.clear()
        }
        currentTab = tab
        currentPage = 0
        if (resetFilters) {
            searchQuery = ""
            codeQuery = ""
            selectedArtist = null
            artistCategoryChosen = false
            selectedArtistCategory = null
            selectedLanguage = null
            selectedWordCount = null
            selectedWordCountAtLeast = false
            selectedFavoriteListId = null
            youtubeNextToken = null
            youtubePageTokens.clear()
            setSearchFieldQuietly("")
            updateCodeDisplay()
        }

        // 鍵盤分流預設狀態
        keyboardMode = when (tab) {
            BrowserTab.SEARCH -> "zhuyin" // 搜尋頁預設開啟注音鍵盤
            else -> "hidden"              // 編號用專屬數字鍵盤、其他分類頁無鍵盤
        }
        syncChromeForCurrentTab()
        reload()
        if (isSearchBoxTab(tab)) {
            focusSearchField()
        }
    }

    fun refreshIfVisibleTab(vararg tabs: BrowserTab) {
        if (currentTab in tabs) {
            reload()
        }
    }

    fun popSnapshotOrHome(): Boolean {
        val prev = returnStack.removeLastOrNull()
        if (prev == null) {
            if (selectedArtist != null) {
                selectedArtist = null
                currentPage = 0
                reload()
                return true
            }
            if (currentTab == BrowserTab.ARTISTS && artistCategoryChosen) {
                artistCategoryChosen = false
                selectedArtistCategory = null
                currentPage = 0
                reload()
                return true
            }
            if (selectedLanguage != null || selectedWordCount != null) {
                selectedLanguage = null
                selectedWordCount = null
                selectedWordCountAtLeast = false
                currentPage = 0
                reload()
                return true
            }
            onBackHome()
            return false
        }
        currentTab = prev.tab
        currentPage = prev.page
        searchQuery = prev.query
        codeQuery = prev.codeQuery
        selectedArtist = prev.artist
        artistCategoryChosen = prev.artistCategoryChosen
        selectedArtistCategory = prev.artistCategory
        selectedLanguage = prev.language
        selectedWordCount = prev.wordCount
        selectedWordCountAtLeast = prev.wordCountAtLeast
        selectedFavoriteListId = prev.favoriteListId
        setSearchFieldQuietly(searchQuery)
        updateCodeDisplay()
        keyboardMode = if (currentTab == BrowserTab.SEARCH) "zhuyin" else "hidden"
        syncChromeForCurrentTab()
        reload()
        if (isSearchBoxTab(currentTab)) {
            focusSearchField()
        }
        return true
    }

    private fun isSearchBoxTab(tab: BrowserTab): Boolean =
        tab == BrowserTab.SEARCH || tab == BrowserTab.YOUTUBE

    private fun syncChromeForCurrentTab() {
        searchRow.isVisible = isSearchBoxTab(currentTab)
        searchField.toolTipText = if (currentTab == BrowserTab.YOUTUBE) {
            "輸入 YouTube 關鍵字或貼上影片網址"
        } else {
            "輸入歌名、歌手、注音/拼音首字母"
        }
        leftDrawerHost.removeAll()
        when (currentTab) {
            BrowserTab.CODE -> {
                leftDrawerHost.add(numericKeypadDrawer, BorderLayout.CENTER)
                leftDrawerHost.isVisible = true
            }
            BrowserTab.SEARCH, BrowserTab.YOUTUBE -> {
                rebuildKeyboard()
            }
            else -> {
                leftDrawerHost.isVisible = false
            }
        }
        revalidate()
        repaint()
    }

    private fun onSearchTextChanged() {
        clearSearchBtn.isEnabled = searchField.text.isNotEmpty()
        setSelectedItemIndex(-1)
        if (suppressSearchEvent) return
        if (currentTab == BrowserTab.YOUTUBE) return
        debounceJob?.cancel()
        debounceJob = uiScope.launch {
            delay(240L)
            searchQuery = searchField.text.trim()
            currentPage = 0
            reload()
        }
    }

    private fun setSearchFieldQuietly(value: String) {
        suppressSearchEvent = true
        try {
            searchField.text = value
            clearSearchBtn.isEnabled = value.isNotEmpty()
        } finally {
            suppressSearchEvent = false
        }
    }

    private fun rebuildKeyboard() {
        keyboardGrid.removeAll()
        val allowKb = isSearchBoxTab(currentTab)
        if (!allowKb || keyboardMode == "hidden") {
            if (allowKb) {
                leftDrawerHost.removeAll()
                leftDrawerHost.isVisible = false
            }
            toggleKeyboardBtn.text = "鍵盤"
        } else {
            leftDrawerHost.removeAll()
            leftDrawerHost.add(virtualKeyboardDrawer, BorderLayout.CENTER)
            leftDrawerHost.isVisible = true
            toggleKeyboardBtn.text = "隱藏鍵盤"
            val keys: List<String> = when (keyboardMode) {
                "abc" -> ('A'..'Z').map { it.toString() } + listOf("0", "1", "2", "3", "4", "5", "6", "7", "8", "9", " ", "-")
                "123" -> listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "-", "_")
                else -> listOf(
                    "ㄅ", "ㄆ", "ㄇ", "ㄈ", "ㄉ", "ㄊ", "ㄋ", "ㄌ",
                    "ㄍ", "ㄎ", "ㄏ", "ㄐ", "ㄑ", "ㄒ", "ㄓ", "ㄔ",
                    "ㄕ", "ㄖ", "ㄗ", "ㄘ", "ㄙ", "ㄧ", "ㄨ", "ㄩ",
                    "ㄚ", "ㄛ", "ㄜ", "ㄝ", "ㄞ", "ㄟ", "ㄠ", "ㄡ",
                    "ㄢ", "ㄣ", "ㄤ", "ㄥ", "ㄦ"
                )
            }
            val cols = when (keyboardMode) {
                "123" -> 4
                "abc" -> 7
                else -> 6
            }
            keyboardGrid.layout = GridLayout(0, cols, 4, 4)
            for (k in keys) {
                keyboardGrid.add(KtvButton(if (k == " ") "空白" else k, fontSize = 13).apply {
                    margin = Insets(4, 2, 4, 2)
                    addActionListener {
                        searchField.text += k
                        focusSearchField()
                    }
                })
            }
        }
        revalidate()
        repaint()
    }

    fun reload() {
        loadJob?.cancel()
        updateBreadcrumb()

        loadJob = uiScope.launch {
            when (currentTab) {
                BrowserTab.CODE -> loadCodeSearchPage()
                BrowserTab.SEARCH, BrowserTab.DUET, BrowserTab.RECENT, BrowserTab.POPULAR -> loadSongsPage()
                BrowserTab.ARTISTS -> when {
                    selectedArtist != null -> loadSongsPage()
                    !artistCategoryChosen -> loadArtistCategoriesIndex()
                    else -> loadArtistsGridPage()
                }
                BrowserTab.LANGUAGES -> if (selectedLanguage != null) loadSongsPage() else loadLanguagesIndex()
                BrowserTab.WORDS -> if (selectedWordCount != null) loadSongsPage() else loadWordsIndex()
                BrowserTab.FAVORITES -> loadFavoritesPage()
                BrowserTab.QUEUE -> loadQueuePage()
                BrowserTab.HISTORY -> loadHistoryPage()
                BrowserTab.LOCAL_FILES -> loadLocalFilesPage()
                BrowserTab.YOUTUBE -> loadYouTubePage()
            }
        }
    }

    private fun hasSubLevel(): Boolean =
        returnStack.isNotEmpty() ||
            selectedArtist != null ||
            (currentTab == BrowserTab.ARTISTS && artistCategoryChosen) ||
            selectedLanguage != null ||
            selectedWordCount != null

    private fun artistCategoryDisplayLabel(cat: String?): String = when (cat) {
        null -> "全部歌星"
        ArtistDao.UNCATEGORIZED_CATEGORY -> "其他"
        else -> cat
    }

    private fun updateBreadcrumb() {
        val parts = ArrayList<String>()
        parts.add(currentTab.label)
        if (currentTab == BrowserTab.ARTISTS && artistCategoryChosen) {
            parts.add(artistCategoryDisplayLabel(selectedArtistCategory))
        }
        selectedArtist?.let { parts.add(it) }
        selectedLanguage?.let { parts.add(it) }
        selectedWordCount?.let {
            parts.add(if (selectedWordCountAtLeast && it >= 10) "10字以上" else "${it}字")
        }
        if (currentTab == BrowserTab.CODE && codeQuery.isNotBlank()) {
            parts.add("#$codeQuery")
        } else if (isSearchBoxTab(currentTab) && searchQuery.isNotBlank()) {
            parts.add("「$searchQuery」")
        }
        breadcrumbLabel.text = parts.joinToString("  ›  ")
        returnButton.text = if (hasSubLevel()) "← 返回" else "← 首頁"
    }

    private fun hideInlineFilterBar() {
        filterBar.removeAll()
        filterBar.isVisible = false
        filterBar.revalidate()
        filterBar.repaint()
    }

    private fun currentSongColumnsAndPageSize(): Pair<Int, Int> = when {
        currentTab == BrowserTab.CODE -> 1 to CODE_PAGE_SIZE
        isSearchBoxTab(currentTab) && keyboardMode != "hidden" -> 1 to SEARCH_KB_PAGE_SIZE
        else -> 2 to SONG_PAGE_SIZE
    }

    private suspend fun loadCodeSearchPage() {
        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()
        val db = controller.database
        val pageSize = CODE_PAGE_SIZE
        val (songs, totalCount) = withContext(Dispatchers.IO) {
            val rows = db.songDao().searchBySongCode(codeQuery, pageSize, currentPage * pageSize)
            val total = db.songDao().countBySongCode(codeQuery)
            val songIds = rows.map { it.id }
            val artistMap = db.artistDao().namesForSongs(songIds)
            val favIds = db.favoriteDao().pairsForSongs(songIds).keys
            rows.map { SongRowView(it, artistMap[it.id].orEmpty(), it.id in favIds) } to total
        }
        totalResultCount = totalCount
        totalPages = ((totalCount + pageSize - 1) / pageSize).coerceAtLeast(1)
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)
        renderSongCards(
            rows = songs,
            cols = 1,
            allowDeleteFile = false,
            showProminentCodeBadge = true,
            emptyMessage = if (codeQuery.isBlank()) "尚無包含曲號的歌曲" else "找不到曲號包含「$codeQuery」的歌曲"
        )
    }

    private suspend fun loadSongsPage() {
        val db = controller.database
        val query = if (isSearchBoxTab(currentTab)) searchQuery else ""
        val like = SqlQueryEscaper.toLikePattern(query)
        val duetOnly = currentTab == BrowserTab.DUET
        val (cols, pageSize) = currentSongColumnsAndPageSize()

        val (songs, totalCount) = withContext(Dispatchers.IO) {
            if (currentTab == BrowserTab.POPULAR) {
                val top30 = db.songDao().popularSearch(like, selectedLanguage, selectedWordCount, POPULAR_MAX_ITEMS, 0, wordCountAtLeast = selectedWordCountAtLeast)
                val safePage = currentPage.coerceIn(0, ((top30.size + pageSize - 1) / pageSize - 1).coerceAtLeast(0))
                val pageRows = top30.drop(safePage * pageSize).take(pageSize)
                val songIds = pageRows.map { it.id }
                val artistMap = db.artistDao().namesForSongs(songIds)
                val favIds = db.favoriteDao().pairsForSongs(songIds).keys
                pageRows.map { SongRowView(it, artistMap[it.id].orEmpty(), it.id in favIds) } to top30.size
            } else {
                val rows = when (currentTab) {
                    BrowserTab.RECENT -> db.songDao().recentSearch(like, selectedLanguage, selectedWordCount, pageSize, currentPage * pageSize, wordCountAtLeast = selectedWordCountAtLeast)
                    else -> db.songDao().browseExtended(
                        query = like,
                        language = selectedLanguage,
                        artist = selectedArtist,
                        singerType = null,
                        wordCount = selectedWordCount,
                        duetOnly = duetOnly,
                        limit = pageSize,
                        offset = currentPage * pageSize,
                        wordCountAtLeast = selectedWordCountAtLeast
                    )
                }
                val total = when (currentTab) {
                    BrowserTab.RECENT -> db.songDao().countBrowseExtended(
                        query = like,
                        language = selectedLanguage,
                        artist = null,
                        singerType = null,
                        wordCount = selectedWordCount,
                        duetOnly = false,
                        wordCountAtLeast = selectedWordCountAtLeast
                    )
                    else -> db.songDao().countBrowseExtended(
                        query = like,
                        language = selectedLanguage,
                        artist = selectedArtist,
                        singerType = null,
                        wordCount = selectedWordCount,
                        duetOnly = duetOnly,
                        wordCountAtLeast = selectedWordCountAtLeast
                    )
                }
                val songIds = rows.map { it.id }
                val artistMap = db.artistDao().namesForSongs(songIds)
                val favIds = db.favoriteDao().pairsForSongs(songIds).keys
                rows.map { SongRowView(it, artistMap[it.id].orEmpty(), it.id in favIds) } to total
            }
        }

        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()

        totalResultCount = totalCount
        totalPages = ((totalCount + pageSize - 1) / pageSize).coerceAtLeast(1)
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)
        renderSongCards(songs, cols = cols, allowDeleteFile = false, showProminentCodeBadge = false)
    }

    /** 歌手第 1 層：分類大卡片（不附鍵盤） */
    private suspend fun loadArtistCategoriesIndex() {
        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()

        val uncategorizedCount = withContext(Dispatchers.IO) {
            controller.database.artistDao().countUncategorized()
        }
        val categories = buildList {
            add(Triple(null as String?, "全部歌星", KtvTheme.C_CYAN to "全"))
            add(Triple("男歌手", "男歌手", Color(0x38, 0x98, 0xF8) to "男"))
            add(Triple("女歌手", "女歌手", KtvTheme.C_PINK to "女"))
            add(Triple("團體", "團體", KtvTheme.C_PURPLE to "團"))
            add(Triple("合唱", "合唱", KtvTheme.C_WARN to "合"))
            if (uncategorizedCount > 0) {
                add(Triple(ArtistDao.UNCATEGORIZED_CATEGORY, "其他", KtvTheme.C_SUCCESS to "他"))
            }
        }

        gridPanel.removeAll()
        gridPanel.layout = GridLayout(0, 3, 14, 14)
        clearSelectionModel()
        totalResultCount = categories.size
        totalPages = 1
        updatePagingLabels()
        hideEmpty()

        for ((catValue, title, style) in categories) {
            val (accent, wm) = style
            val openAction = {
                returnStack.addLast(currentSnapshot())
                artistCategoryChosen = true
                selectedArtistCategory = catValue
                selectedArtist = null
                currentPage = 0
                reload()
            }
            val card = KtvMenuCard(
                titleText = title,
                subtitleText = if (catValue == ArtistDao.UNCATEGORIZED_CATEGORY) "$uncategorizedCount 位" else "點擊瀏覽",
                watermarkText = wm,
                accentColor = accent,
                titleFontSize = 24,
                watermarkFontSize = 44,
                onClick = openAction
            ).apply {
                preferredSize = Dimension(240, 170)
            }
            itemViews.add(card)
            itemHighlighters.add { selected -> card.setCardSelected(selected) }
            itemActions.add(openAction)
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    /** 歌手第 2 層：4×3 歌手卡片牆（每頁 12 張，不附鍵盤） */
    private suspend fun loadArtistsGridPage() {
        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()

        val db = controller.database
        val (artists, totalCount) = withContext(Dispatchers.IO) {
            val list = db.artistDao().searchByCategory("", selectedArtistCategory, ARTIST_PAGE_SIZE, currentPage * ARTIST_PAGE_SIZE)
            val total = db.artistDao().countByCategory("", selectedArtistCategory)
            list to total
        }

        gridPanel.removeAll()
        gridPanel.layout = GridLayout(0, 4, 12, 12)
        clearSelectionModel()
        totalResultCount = totalCount
        totalPages = ((totalCount + ARTIST_PAGE_SIZE - 1) / ARTIST_PAGE_SIZE).coerceAtLeast(1)
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)
        updatePagingLabels()

        if (artists.isEmpty()) {
            showEmpty("此分類目前沒有可點播的歌星")
            return
        }
        hideEmpty()
        for (artist in artists) {
            val wm = artist.name.firstOrNull()?.toString().orEmpty()
            val openAction = { openArtistSongs(artist.name) }
            val card = KtvMenuCard(
                titleText = artist.name,
                subtitleText = artist.category?.takeIf { it.isNotBlank() } ?: "歌星",
                watermarkText = wm,
                accentColor = KtvTheme.C_TILE_ICON,
                titleFontSize = 20,
                subtitleFontSize = 12,
                watermarkFontSize = 36,
                onClick = openAction
            ).apply {
                preferredSize = Dimension(200, 126)
            }
            itemViews.add(card)
            itemHighlighters.add { selected -> card.setCardSelected(selected) }
            itemActions.add(openAction)
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    /** 語系索引卡片牆（不附鍵盤） */
    private suspend fun loadLanguagesIndex() {
        val langs = withContext(Dispatchers.IO) { controller.database.songDao().availableLanguages() }
        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()

        val cols = if (langs.size > 8) 5 else 4
        gridPanel.removeAll()
        gridPanel.layout = GridLayout(0, cols, 12, 12)
        clearSelectionModel()
        totalResultCount = langs.size
        totalPages = 1
        updatePagingLabels()
        if (langs.isEmpty()) {
            showEmpty("尚無語系資料，請先掃描曲庫")
            return
        }
        hideEmpty()
        for (lang in langs) {
            val openAction = {
                returnStack.addLast(currentSnapshot())
                selectedLanguage = lang
                currentPage = 0
                reload()
            }
            val wm = lang.firstOrNull()?.toString().orEmpty()
            val card = KtvMenuCard(
                titleText = lang,
                subtitleText = "語系分類",
                watermarkText = wm,
                accentColor = KtvTheme.C_TILE_ICON,
                titleFontSize = 24,
                watermarkFontSize = 42,
                onClick = openAction
            ).apply {
                preferredSize = Dimension(180, 150)
            }
            itemViews.add(card)
            itemHighlighters.add { selected -> card.setCardSelected(selected) }
            itemActions.add(openAction)
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    /** 字數索引卡片牆（不附鍵盤） */
    private suspend fun loadWordsIndex() {
        val words = withContext(Dispatchers.IO) { controller.database.songDao().availableWordCounts() }
        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()

        gridPanel.removeAll()
        clearSelectionModel()
        if (words.isEmpty()) {
            totalResultCount = 0
            totalPages = 1
            updatePagingLabels()
            showEmpty("尚無字數資料，請先掃描曲庫")
            return
        }
        val buckets = words.filter { it in 1..9 }.distinct() + (if (words.any { it >= 10 }) listOf(10) else emptyList())
        val cols = if (buckets.size > 8) 5 else 4
        gridPanel.layout = GridLayout(0, cols, 12, 12)
        totalResultCount = buckets.size
        totalPages = 1
        updatePagingLabels()
        hideEmpty()
        for (wc in buckets) {
            val isTenPlus = wc >= 10
            val label = if (isTenPlus) "10 字以上" else "$wc 字歌"
            val wm = if (isTenPlus) "10+" else "$wc"
            val openAction = {
                returnStack.addLast(currentSnapshot())
                selectedWordCount = wc
                selectedWordCountAtLeast = isTenPlus
                currentPage = 0
                reload()
            }
            val card = KtvMenuCard(
                titleText = label,
                subtitleText = "依歌名字數",
                watermarkText = wm,
                accentColor = KtvTheme.C_TILE_ICON,
                titleFontSize = 23,
                watermarkFontSize = 40,
                onClick = openAction
            ).apply {
                preferredSize = Dimension(180, 150)
            }
            itemViews.add(card)
            itemHighlighters.add { selected -> card.setCardSelected(selected) }
            itemActions.add(openAction)
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    private suspend fun loadFavoritesPage() {
        val db = controller.database
        val (lists, songs, totalCount) = withContext(Dispatchers.IO) {
            db.favoriteDao().ensureDefaultList()
            val favLists = db.favoriteDao().allListsWithCount()
            val rows = db.favoriteDao().searchPageSongs(selectedFavoriteListId, "", selectedLanguage, selectedWordCount, SONG_PAGE_SIZE, currentPage * SONG_PAGE_SIZE, wordCountAtLeast = selectedWordCountAtLeast)
            val total = db.favoriteDao().countSearchSongs(selectedFavoriteListId, "", selectedLanguage, selectedWordCount, wordCountAtLeast = selectedWordCountAtLeast)
            val artistMap = db.artistDao().namesForSongs(rows.map { it.id })
            Triple(favLists, rows.map { SongRowView(it, artistMap[it.id].orEmpty(), true) }, total)
        }

        filterBar.removeAll()
        filterBar.isVisible = true
        filterActionSlot.removeAll()
        filterBar.add(KtvButton("全部收藏", gold = (selectedFavoriteListId == null), fontSize = KtvTheme.FONT_SECONDARY, minHeight = 34).apply {
            addActionListener { selectedFavoriteListId = null; currentPage = 0; reload() }
        })
        for (list in lists) {
            filterBar.add(KtvButton("${list.name} (${list.songCount})", gold = (selectedFavoriteListId == list.id), fontSize = KtvTheme.FONT_SECONDARY, minHeight = 34).apply {
                addActionListener { selectedFavoriteListId = list.id; currentPage = 0; reload() }
            })
        }
        filterActionSlot.add(KtvButton("+ 新增清單", primary = true, fontSize = KtvTheme.FONT_SECONDARY, minHeight = 36).apply {
            addActionListener { promptCreateFavoriteList() }
        })
        val selectedList = lists.firstOrNull { it.id == selectedFavoriteListId }
        if (selectedList != null && selectedList.id != FavoriteListEntity.DEFAULT_LIST_ID) {
            filterActionSlot.add(KtvButton("改名", fontSize = KtvTheme.FONT_SECONDARY, minHeight = 36).apply {
                addActionListener { promptRenameFavoriteList(selectedList) }
            })
            filterActionSlot.add(KtvButton("刪除清單", danger = true, fontSize = KtvTheme.FONT_SECONDARY, minHeight = 36).apply {
                addActionListener { promptDeleteFavoriteList(selectedList) }
            })
        }
        filterBar.revalidate(); filterBar.repaint()
        filterActionSlot.revalidate(); filterActionSlot.repaint()

        totalResultCount = totalCount
        totalPages = ((totalCount + SONG_PAGE_SIZE - 1) / SONG_PAGE_SIZE).coerceAtLeast(1)
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)
        renderSongCards(songs, cols = 2, allowDeleteFile = false, showProminentCodeBadge = false)
    }

    private suspend fun loadQueuePage() {
        hideInlineFilterBar()
        filterActionSlot.removeAll()
        filterActionSlot.add(KtvButton("清空待播清單", danger = true, fontSize = KtvTheme.FONT_SECONDARY, minHeight = 36).apply {
            addActionListener {
                val ans = JOptionPane.showConfirmDialog(this@BrowsePanel, "確定要清空所有待播歌曲嗎？", "清空待播", JOptionPane.YES_NO_OPTION)
                if (ans == JOptionPane.YES_OPTION) {
                    controller.clearQueue()
                }
            }
        })
        filterActionSlot.revalidate(); filterActionSlot.repaint()

        val allEntries = withContext(Dispatchers.IO) {
            val db = controller.database
            val queueRows = db.queueDao().all()
            if (queueRows.isEmpty()) return@withContext emptyList()
            val songIds = queueRows.map { it.songId }.distinct()
            val songsById = db.songDao().findByIds(songIds)
            val artistsBySong = db.artistDao().namesForSongs(songIds)
            queueRows.mapNotNull { entry ->
                val song = songsById[entry.songId] ?: return@mapNotNull null
                Triple(entry, song, artistsBySong[song.id].orEmpty())
            }
        }

        gridPanel.removeAll()
        gridPanel.layout = GridLayout(0, 1, 10, 8)
        clearSelectionModel()
        totalResultCount = allEntries.size
        totalPages = 1
        updatePagingLabels()
        if (allEntries.isEmpty()) {
            showEmpty("目前待播清單是空的，快去點歌吧！")
            return
        }
        hideEmpty()
        allEntries.forEachIndexed { realIdx, (entry, song, artists) ->
            val card = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 14).apply {
                layout = BorderLayout(12, 0)
                border = EmptyBorder(10, 14, 10, 12)
                preferredSize = Dimension(320, 68)
            }
            val indexBadge = KtvTheme.badge(
                "${realIdx + 1}",
                if (realIdx == 0) KtvTheme.C_GOLD_TEXT else KtvTheme.C_TILE_ICON,
                if (realIdx == 0) KtvTheme.C_GOLD else KtvTheme.C_CARD_ALT,
                if (realIdx == 0) KtvTheme.C_GOLD else KtvTheme.C_BORDER
            ).apply {
                font = KtvTheme.monoFont(16, true)
                horizontalAlignment = JLabel.CENTER
                preferredSize = Dimension(46, 36)
            }
            val artistStr = artists.joinToString(" / ").ifBlank { if (song.volumeId == "youtube") song.fileName else "未知歌手" }
            val by = entry.requestedBy?.takeIf { it.isNotBlank() }?.let { "  ·  點歌：$it" }.orEmpty()
            val info = JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(KtvTheme.label(song.title, KtvTheme.FONT_SONG_TITLE, KtvTheme.C_TEXT, true))
                add(Box.createVerticalStrut(2))
                add(KtvTheme.label("$artistStr$by", 13, KtvTheme.C_MUTED))
            }
            val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply {
                isOpaque = false
                val hasPreset = entry.keySemitones != null && entry.keySemitones != 0
                add(KtvButton(
                    text = KeyBubblePopup.formatQueueKeyButtonText(entry.keySemitones),
                    gold = hasPreset,
                    fontSize = 13,
                    minHeight = 38
                ).apply {
                    margin = Insets(0, 8, 0, 8)
                    preferredSize = Dimension(58, 38)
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
                                            onToast("已記住《${song.title}》調性：${KeyBubblePopup.formatKeyValueText(k)}")
                                            reload()
                                        }
                                        .onFailure {
                                            onToast("記憶調性失敗：${it.message}")
                                        }
                                }
                            },
                            onClearRememberedKey = {
                                uiScope.launch {
                                    controller.setSongPreferredKeyAsync(song.id, null)
                                        .onSuccess {
                                            onToast("已清除《${song.title}》的記憶調性")
                                            reload()
                                        }
                                        .onFailure {
                                            onToast("清除記憶失敗：${it.message}")
                                        }
                                }
                            },
                            preferAbove = false
                        )
                    }
                })
                if (realIdx > 0) {
                    add(KtvButton("頂", fontSize = 13, minHeight = 38).apply { addActionListener { controller.moveQueueEntry(entry.id, 0) } })
                    add(KtvButton("↑", fontSize = 13, minHeight = 38).apply { addActionListener { controller.moveQueueEntry(entry.id, realIdx - 1) } })
                }
                if (realIdx + 1 < allEntries.size) {
                    add(KtvButton("↓", fontSize = 13, minHeight = 38).apply { addActionListener { controller.moveQueueEntry(entry.id, realIdx + 1) } })
                }
                add(KtvButton("移除", danger = true, fontSize = 13, minHeight = 38).apply {
                    addActionListener { controller.removeQueueEntry(entry.id) }
                })
            }
            val leftWrap = JPanel(BorderLayout(12, 0)).apply {
                isOpaque = false
                add(indexBadge, BorderLayout.WEST)
                add(info, BorderLayout.CENTER)
            }
            card.add(leftWrap, BorderLayout.CENTER)
            card.add(actions, BorderLayout.EAST)
            itemViews.add(card)
            itemHighlighters.add { selected ->
                if (selected) card.setColors(KtvTheme.C_CARD_ALT, KtvTheme.C_GOLD)
                else card.setColors(KtvTheme.C_CARD, KtvTheme.C_BORDER)
            }
            itemActions.add {
                if (realIdx > 0) controller.moveQueueEntry(entry.id, 0)
            }
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    private suspend fun loadHistoryPage() {
        hideInlineFilterBar()
        filterActionSlot.removeAll(); filterActionSlot.revalidate(); filterActionSlot.repaint()

        val (rows, total) = withContext(Dispatchers.IO) {
            val db = controller.database
            val list = db.sungHistoryDao().searchPageRecent("", SONG_PAGE_SIZE, currentPage * SONG_PAGE_SIZE)
            val count = db.sungHistoryDao().countSearch("")
            val songIds = list.map { it.songId }.distinct()
            val favs = db.favoriteDao().pairsForSongs(songIds).keys
            val artistMap = db.artistDao().namesForSongs(songIds)
            Triple(list, count, favs to artistMap)
        }.let { (list, count, extra) ->
            val (favs, artistMap) = extra
            val sdf = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
            val mapped = list.map { h ->
                val song = SongEntity(
                    id = h.songId, path = h.path, volumeId = h.volumeId, fileName = h.fileName,
                    title = h.title, sizeBytes = 0, modifiedAt = 0, durationMs = null,
                    language = h.language, category = h.category, wordCount = h.wordCount,
                    pinyinInitial = "", bopomofoInitial = "", channelMap = h.channelMap,
                    performanceType = null, available = h.available, parseSucceeded = true,
                    addedAt = 0, playCount = h.playCount, songCode = h.songCode,
                    channelMapSource = h.channelMapSource
                )
                SongRowView(song, artistMap[h.songId].orEmpty(), h.songId in favs, subtitleExtra = "唱於 ${sdf.format(Date(h.playedAt))}")
            }
            mapped to count
        }

        totalResultCount = total
        totalPages = ((total + SONG_PAGE_SIZE - 1) / SONG_PAGE_SIZE).coerceAtLeast(1)
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)
        renderSongCards(rows, cols = 2, allowDeleteFile = false, showProminentCodeBadge = false)
    }

    private suspend fun loadLocalFilesPage() {
        filterBar.removeAll()
        filterBar.isVisible = true
        filterActionSlot.removeAll()
        filterBar.add(KtvTheme.label("此頁面僅顯示本機檔案，刪除將永久移除實體影音檔與側掛檔", KtvTheme.FONT_SECONDARY, KtvTheme.C_WARN))
        filterBar.revalidate(); filterBar.repaint()
        filterActionSlot.revalidate(); filterActionSlot.repaint()

        val db = controller.database
        val (songs, total) = withContext(Dispatchers.IO) {
            val list = db.songDao().browseLocalFiles(null, "", SONG_PAGE_SIZE, currentPage * SONG_PAGE_SIZE)
            val count = db.songDao().countLocalFiles(null, "")
            val songIds = list.map { it.id }
            val favs = db.favoriteDao().pairsForSongs(songIds).keys
            val artistMap = db.artistDao().namesForSongs(songIds)
            list.map { SongRowView(it, artistMap[it.id].orEmpty(), it.id in favs, subtitleExtra = it.path) } to count
        }
        totalResultCount = total
        totalPages = ((total + SONG_PAGE_SIZE - 1) / SONG_PAGE_SIZE).coerceAtLeast(1)
        if (currentPage >= totalPages) currentPage = (totalPages - 1).coerceAtLeast(0)
        renderSongCards(songs, cols = 2, allowDeleteFile = true, showProminentCodeBadge = false)
    }

    private suspend fun loadYouTubePage() {
        filterBar.removeAll()
        filterBar.isVisible = true
        filterActionSlot.removeAll()
        filterBar.add(KtvTheme.label("輸入關鍵字或直接貼上 YouTube 影片網址後按 Enter／搜尋", KtvTheme.FONT_SECONDARY, KtvTheme.C_CYAN))
        filterBar.revalidate(); filterBar.repaint()
        filterActionSlot.revalidate(); filterActionSlot.repaint()

        val (cols, pageSize) = currentSongColumnsAndPageSize()
        gridPanel.removeAll()
        gridPanel.layout = GridLayout(0, cols, 12, 10)
        clearSelectionModel()
        if (searchQuery.isBlank()) {
            totalResultCount = 0
            totalPages = 1
            updatePagingLabels()
            showEmpty("請於上方搜尋框輸入 YouTube 關鍵字或貼上 YouTube 連結")
            return
        }

        showEmpty("正在搜尋 YouTube…")
        val token = if (currentPage == 0) null else youtubePageTokens[currentPage]
        val pageResult = runCatching {
            controller.youtubeService.search(searchQuery, token)
        }
        if (pageResult.isFailure) {
            totalResultCount = 0
            totalPages = 1
            updatePagingLabels()
            showEmpty("YouTube 搜尋失敗：${pageResult.exceptionOrNull()?.message ?: "請檢查網路連線"}")
            return
        }

        val page = pageResult.getOrThrow()
        youtubeNextToken = page.nextPageToken
        if (page.nextPageToken != null) {
            youtubePageTokens[currentPage + 1] = page.nextPageToken
        }
        totalResultCount = currentPage * pageSize + page.items.size
        totalPages = if (page.nextPageToken != null) currentPage + 2 else currentPage + 1
        updatePagingLabels()

        if (page.items.isEmpty()) {
            showEmpty("找不到相關 YouTube 影片")
            return
        }
        hideEmpty()
        for (item in page.items) {
            val (card, primaryAction) = buildYouTubeCard(item)
            itemViews.add(card)
            itemHighlighters.add { selected ->
                if (selected) card.setColors(KtvTheme.C_CARD_ALT, KtvTheme.C_GOLD)
                else card.setColors(KtvTheme.C_CARD, KtvTheme.C_BORDER)
            }
            itemActions.add(primaryAction)
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    private fun renderSongCards(
        rows: List<SongRowView>,
        cols: Int,
        allowDeleteFile: Boolean,
        showProminentCodeBadge: Boolean,
        emptyMessage: String = "找不到符合條件的歌曲"
    ) {
        gridPanel.removeAll()
        gridPanel.layout = GridLayout(0, cols, 12, 10)
        clearSelectionModel()
        updatePagingLabels()
        if (rows.isEmpty()) {
            showEmpty(emptyMessage)
            return
        }
        hideEmpty()
        for (row in rows) {
            val (card, primaryAction) = buildSongCard(row, allowDeleteFile, showProminentCodeBadge)
            itemViews.add(card)
            itemHighlighters.add { selected ->
                if (selected) card.setColors(KtvTheme.C_CARD_ALT, KtvTheme.C_GOLD)
                else card.setColors(KtvTheme.C_CARD, KtvTheme.C_BORDER)
            }
            itemActions.add(primaryAction)
            gridPanel.add(card)
        }
        gridPanel.revalidate(); gridPanel.repaint()
    }

    private fun buildSongCard(
        row: SongRowView,
        allowDeleteFile: Boolean,
        showProminentCodeBadge: Boolean
    ): Pair<KtvRoundedPanel, () -> Unit> {
        val song = row.song
        val card = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 14).apply {
            layout = BorderLayout(10, 0)
            border = EmptyBorder(10, 14, 10, 10)
            preferredSize = Dimension(320, if (showProminentCodeBadge) 84 else 94)
        }
        val artistsStr = row.artists.joinToString(" / ").ifBlank {
            if (song.volumeId == "youtube") song.fileName else "未知歌手"
        }

        val leftContent = JPanel(BorderLayout(10, 0)).apply { isOpaque = false }
        if (showProminentCodeBadge) {
            val codeText = song.songCode?.takeIf { it.isNotBlank() } ?: "—"
            val codeBadge = object : JLabel("#$codeText", SwingConstants.CENTER) {
                override fun paintComponent(g: java.awt.Graphics) {
                    val g2 = g.create() as java.awt.Graphics2D
                    g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = KtvTheme.C_CARD_ALT
                    g2.fillRoundRect(0, 0, width - 1, height - 1, 10, 10)
                    g2.color = KtvTheme.C_BORDER
                    g2.drawRoundRect(0, 0, width - 1, height - 1, 10, 10)
                    g2.dispose()
                    super.paintComponent(g)
                }
            }.apply {
                font = KtvTheme.monoFont(16, true)
                foreground = KtvTheme.C_GOLD
                preferredSize = Dimension(96, 44)
                isOpaque = false
            }
            val badgeWrap = JPanel(FlowLayout(FlowLayout.CENTER, 0, 8)).apply {
                isOpaque = false
                add(codeBadge)
            }
            leftContent.add(badgeWrap, BorderLayout.WEST)
        }

        val infoStack = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(Box.createVerticalGlue())
            add(
                KtvTheme.label(
                    song.title,
                    KtvTheme.FONT_SONG_TITLE,
                    if (song.available) KtvTheme.C_TEXT else KtvTheme.C_MUTED,
                    true
                )
            )
            add(Box.createVerticalStrut(4))
            val subParts = buildList {
                add(artistsStr)
                if (!showProminentCodeBadge && !song.songCode.isNullOrBlank()) {
                    add("#${song.songCode}")
                }
                row.subtitleExtra?.let { add(it) }
            }
            add(KtvTheme.label(subParts.joinToString("  ·  "), 13, KtvTheme.C_MUTED))
            add(Box.createVerticalGlue())
        }
        leftContent.add(infoStack, BorderLayout.CENTER)

        val addSongAction: () -> Unit = {
            if (song.available) {
                uiScope.launch {
                    val ok = controller.addSongAsync(song.id, insertFirst = false)
                    if (ok) onToast("已加入待播：《${song.title}》")
                }
            }
        }

        val rightActions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = false
            val addBtn = KtvButton(
                if (song.available) "點歌" else "失效",
                gold = song.available,
                fontSize = 17,
                minHeight = 52
            ).apply {
                margin = Insets(0, 4, 0, 4)
                preferredSize = Dimension(72, 52)
                isEnabled = song.available
                addActionListener { addSongAction() }
            }
            val moreBtn = KtvButton(
                "···",
                fontSize = 20,
                minHeight = 52
            ).apply {
                margin = Insets(0, 0, 0, 0)
                preferredSize = Dimension(52, 52)
                toolTipText = "更多功能"
                addActionListener { showSongMenu(this, row, allowDeleteFile) }
            }
            add(addBtn)
            add(moreBtn)
        }

        card.add(leftContent, BorderLayout.CENTER)
        card.add(rightActions, BorderLayout.EAST)
        return card to addSongAction
    }

    private fun buildYouTubeCard(item: YouTubeSearchItem): Pair<KtvRoundedPanel, () -> Unit> {
        val card = KtvRoundedPanel(KtvTheme.C_CARD, KtvTheme.C_BORDER, 14).apply {
            layout = BorderLayout(10, 0)
            border = EmptyBorder(10, 14, 10, 10)
            preferredSize = Dimension(320, 88)
        }
        val dur = item.durationMs?.let { KtvTheme.formatDuration(it) } ?: if (item.isLive) "直播" else "--:--"
        val left = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(Box.createVerticalGlue())
            add(KtvTheme.label(item.title, KtvTheme.FONT_SONG_TITLE, KtvTheme.C_TEXT, true))
            add(Box.createVerticalStrut(4))
            add(KtvTheme.label("${item.uploader}  ·  $dur", 13, KtvTheme.C_MUTED))
            add(Box.createVerticalGlue())
        }
        val addAction: () -> Unit = {
            if (!item.isLive) {
                uiScope.launch {
                    runCatching {
                        controller.backend.addYouTube(item.videoId, item.title, item.uploader, item.durationMs, false)
                    }.onSuccess { onToast("已加入 YouTube 待播：《${item.title}》") }
                        .onFailure { onToast("點播失敗：${it.message}") }
                }
            }
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(12, 0, 0, 0)
            val addBtn = KtvButton("點歌", gold = !item.isLive, fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                isEnabled = !item.isLive
                addActionListener { addAction() }
            }
            val topBtn = KtvButton("插播", fontSize = KtvTheme.FONT_BODY, minHeight = KtvTheme.MIN_BUTTON_HEIGHT).apply {
                isEnabled = !item.isLive
                addActionListener {
                    uiScope.launch {
                        runCatching {
                            controller.backend.addYouTube(item.videoId, item.title, item.uploader, item.durationMs, true)
                        }.onSuccess { onToast("已插播 YouTube：《${item.title}》") }
                            .onFailure { onToast("插播失敗：${it.message}") }
                    }
                }
            }
            add(addBtn)
            add(topBtn)
        }
        card.add(left, BorderLayout.CENTER)
        card.add(right, BorderLayout.EAST)
        return card to addAction
    }

    private fun showSongMenu(anchor: KtvButton, row: SongRowView, allowDeleteFile: Boolean) {
        val song = row.song
        lateinit var popup: JPopupMenu

        val menuContent = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            preferredSize = Dimension(336, 10)
        }

        val metaTags = listOfNotNull(
            song.songCode?.takeIf { it.isNotBlank() }?.let { "#$it" },
            song.language,
            if (song.wordCount > 0) "${song.wordCount} 字" else null,
            ChannelMap.fromNameOrDefault(song.channelMap).shortLabel(),
            if (!song.lyricsPath.isNullOrBlank()) "含字幕" else null
        ).joinToString(" · ")

        val headerBox = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 64)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, KtvTheme.C_POPUP_BORDER),
                EmptyBorder(4, 12, 10, 12)
            )
            add(KtvTheme.label(song.title, 16, KtvTheme.C_TEXT, true))
            if (metaTags.isNotBlank()) {
                add(Box.createVerticalStrut(3))
                add(KtvTheme.label(metaTags, 13, KtvTheme.C_POPUP_SUB))
            }
        }
        menuContent.add(headerBox)
        menuContent.add(Box.createVerticalStrut(4))

        fun addMenuAction(
            text: String,
            textColor: Color? = null,
            onClick: () -> Unit
        ) {
            menuContent.add(
                KtvButton(
                    text = text,
                    fontSize = 15,
                    minHeight = 46,
                    flatTransparent = true
                ).apply {
                    horizontalAlignment = SwingConstants.LEFT
                    margin = Insets(0, 12, 0, 12)
                    preferredSize = Dimension(336, 46)
                    maximumSize = Dimension(Int.MAX_VALUE, 46)
                    alignmentX = LEFT_ALIGNMENT
                    if (textColor != null) setStyleColors(null, null, textColor)
                    addActionListener {
                        popup.isVisible = false
                        onClick()
                    }
                }
            )
        }

        if (song.available) {
            addMenuAction("優先插播", KtvTheme.C_GOLD) {
                uiScope.launch {
                    val ok = controller.addSongAsync(song.id, insertFirst = true)
                    if (ok) onToast("已優先插播：《${song.title}》")
                }
            }
        }

        addMenuAction(if (row.isFavorite) "管理我的最愛／個人清單…" else "加入我的最愛／個人清單…") {
            openFavoriteMembershipDialog(song)
        }

        if (row.artists.isNotEmpty() && song.volumeId != "youtube") {
            for (artist in row.artists.take(2)) {
                addMenuAction("查看「$artist」全部歌曲") {
                    openArtistSongs(artist)
                }
            }
        }

        if (allowDeleteFile && song.volumeId != "youtube") {
            menuContent.add(Box.createVerticalStrut(4))
            menuContent.add(
                JPanel().apply {
                    isOpaque = true
                    background = KtvTheme.C_POPUP_BORDER
                    preferredSize = Dimension(336, 1)
                    maximumSize = Dimension(Int.MAX_VALUE, 1)
                    alignmentX = LEFT_ALIGNMENT
                }
            )
            menuContent.add(Box.createVerticalStrut(4))
            addMenuAction("[警告] 永久刪除本機實體檔案與紀錄…", KtvTheme.C_DANGER) {
                confirmDeletePhysicalSong(song)
            }
        }

        // Dynamic preferred height calculation so BoxLayout fits cleanly
        menuContent.preferredSize = null
        popup = KtvTheme.darkPopup(menuContent, padV = 8, padH = 8)
        val ps = popup.preferredSize
        val anchorInPanel = SwingUtilities.convertPoint(anchor, 0, 0, this)
        val minXOff = 12 - anchorInPanel.x
        val xOff = (anchor.width - ps.width).coerceAtLeast(minXOff)
        val yOff = if (anchorInPanel.y + anchor.height + 4 + ps.height > this.height - 40) {
            -ps.height - 4
        } else {
            anchor.height + 4
        }
        popup.show(anchor, xOff, yOff)
    }

    private fun openArtistSongs(artistName: String) {
        returnStack.addLast(currentSnapshot())
        currentTab = BrowserTab.ARTISTS
        artistCategoryChosen = true
        selectedArtist = artistName
        currentPage = 0
        searchQuery = ""
        setSearchFieldQuietly("")
        keyboardMode = "hidden"
        syncChromeForCurrentTab()
        reload()
    }

    private fun openFavoriteMembershipDialog(song: SongEntity) {
        uiScope.launch {
            val db = controller.database
            val (lists, memberIds) = withContext(Dispatchers.IO) {
                db.favoriteDao().ensureDefaultList()
                db.favoriteDao().allListsWithCount() to db.favoriteDao().listIdsForSong(song.id).toSet()
            }
            val panel = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
            }
            panel.add(JLabel("選擇《${song.title}》要歸屬的收藏清單："))
            val boxes = lists.map { list ->
                JCheckBox("${list.name} (${list.songCount} 首)", list.id in memberIds).also {
                    panel.add(it)
                }
            }
            val result = JOptionPane.showConfirmDialog(
                this@BrowsePanel, panel, "收藏清單管理", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE
            )
            if (result == JOptionPane.OK_OPTION) {
                val chosen = lists.filterIndexed { i, _ -> boxes[i].isSelected }.map { it.id }
                controller.setSongFavoriteListsAsync(song.id, chosen)
                onToast(if (chosen.isEmpty()) "已從收藏移除" else "已更新收藏清單")
                reload()
            }
        }
    }

    private fun promptCreateFavoriteList() {
        val name = JOptionPane.showInputDialog(this, "輸入個人收藏清單名稱（最多 16 字）：", "新增個人清單", JOptionPane.PLAIN_MESSAGE)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return
        uiScope.launch {
            controller.createFavoriteListAsync(name)
                .onSuccess { newId ->
                    selectedFavoriteListId = newId
                    currentPage = 0
                    onToast("已建立個人清單：$name")
                    reload()
                }
                .onFailure { onToast("建立失敗：${it.message}") }
        }
    }

    private fun promptRenameFavoriteList(list: FavoriteListWithCount) {
        val name = JOptionPane.showInputDialog(this, "輸入新的清單名稱：", list.name)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return
        uiScope.launch {
            controller.renameFavoriteListAsync(list.id, name)
                .onSuccess { onToast("已重新命名為：$name"); reload() }
                .onFailure { onToast("重新命名失敗：${it.message}") }
        }
    }

    private fun promptDeleteFavoriteList(list: FavoriteListWithCount) {
        val ans = JOptionPane.showConfirmDialog(
            this,
            "確定要刪除個人清單「${list.name}」嗎？（清單內歌曲仍保留於曲庫）",
            "刪除個人清單",
            JOptionPane.YES_NO_OPTION
        )
        if (ans == JOptionPane.YES_OPTION) {
            uiScope.launch {
                controller.deleteFavoriteListAsync(list.id)
                    .onSuccess {
                        selectedFavoriteListId = null
                        currentPage = 0
                        onToast("已刪除個人清單：${list.name}")
                        reload()
                    }
                    .onFailure { onToast("刪除失敗：${it.message}") }
            }
        }
    }

    private fun confirmDeletePhysicalSong(song: SongEntity) {
        val ans = JOptionPane.showConfirmDialog(
            this,
            "確定要永久刪除以下實體檔案嗎？此操作無法復原！\n\n${song.path}",
            "永久刪除本機實體檔案",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )
        if (ans == JOptionPane.YES_OPTION) {
            uiScope.launch {
                val res = controller.libraryManager.deleteSongAndFile(song, deleteSidecars = true)
                onToast(res.message)
                reload()
            }
        }
    }

    private fun updatePagingLabels() {
        pageLabel.text = "共 $totalResultCount 筆  ·  第 ${currentPage + 1} / $totalPages 頁"
        prevBtn.isEnabled = currentPage > 0
        nextBtn.isEnabled = currentPage + 1 < totalPages
    }

    private fun showEmpty(msg: String) {
        emptyLabel.text = msg
        emptyLabel.isVisible = true
        gridPanel.revalidate(); gridPanel.repaint()
    }

    private fun hideEmpty() {
        emptyLabel.isVisible = false
    }

    private data class SongRowView(
        val song: SongEntity,
        val artists: List<String>,
        val isFavorite: Boolean,
        val subtitleExtra: String? = null
    )

    companion object {
        private const val CODE_PAGE_SIZE = 5
        private const val SEARCH_KB_PAGE_SIZE = 6
        private const val SONG_PAGE_SIZE = 8
        private const val ARTIST_PAGE_SIZE = 12
        private const val POPULAR_MAX_ITEMS = 30
    }
}
