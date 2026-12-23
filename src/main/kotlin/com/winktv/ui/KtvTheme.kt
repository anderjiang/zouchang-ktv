package com.winktv.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.util.EnumMap
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

object KtvTheme {
    const val FONT_TITLE = 22
    const val FONT_SONG_TITLE = 18
    const val FONT_ACTION = 16
    const val FONT_BODY = 15
    const val FONT_SECONDARY = 13
    const val FONT_CATEGORY_CARD = 22
    const val MIN_TOUCH_HEIGHT = 48
    const val MIN_BUTTON_HEIGHT = 44

    // New winKTV unified palette (based on Main.dc.html)
    val C_BG = Color(0x0F, 0x18, 0x30)           // #0F1830
    val C_BG_MID = Color(0x14, 0x1F, 0x3D)       // #141F3D
    val C_BG_END = Color(0x0D, 0x15, 0x2B)
    val C_SURFACE = Color(0x14, 0x1F, 0x3D)      // #141F3D (header/footer bar)
    val C_CARD = Color(0x1A, 0x26, 0x47)         // #1A2647 (tile/panel surface)
    val C_CARD_SOLID = Color(0x1A, 0x26, 0x47)   // #1A2647
    val C_CARD_ALT = Color(0x22, 0x30, 0x5A)     // #22305A (default button fill)
    val C_BORDER = Color(0x2C, 0x3A, 0x66)       // #2C3A66 (dividers & subtle borders)

    val C_GOLD = Color(0xFF, 0xC2, 0x3D)         // #FFC23D (primary gold highlight)
    val C_GOLD_HOVER = Color(0xFF, 0xD7, 0x75)   // #FFD775
    val C_GOLD_TEXT = Color(0x17, 0x12, 0x00)    // #171200
    val C_LIGHT_BTN = Color(0xF4, 0xF6, 0xFF)    // #F4F6FF
    val C_LIGHT_TEXT = Color(0x0F, 0x18, 0x30)   // #0F1830
    val C_TILE_ICON = Color(0x8F, 0xB4, 0xFF)    // #8FB4FF

    val C_PURPLE = Color(0x63, 0x84, 0xE8)
    val C_PURPLE_GLOW = Color(0x8F, 0xB4, 0xFF)
    val C_PURPLE_FILL = Color(0x2D, 0x42, 0x82)
    val C_PINK = Color(0xEC, 0x48, 0x99)

    val C_CYAN = Color(0x8F, 0xB4, 0xFF)
    val C_CYAN_FILL = Color(0x1D, 0x31, 0x63)

    val C_TEXT = Color(0xF4, 0xF6, 0xFF)         // #F4F6FF
    val C_MUTED = Color(0xAA, 0xB6, 0xDA)        // #AAB6DA
    val C_POPUP_BG = Color(0x26, 0x35, 0x5F)     // #26355F
    val C_POPUP_BORDER = Color(0x4A, 0x5C, 0x94) // #4A5C94
    val C_POPUP_SUB = Color(0xC3, 0xCC, 0xEB)    // #C3CCEB
    val C_SUCCESS = Color(0x34, 0xD3, 0x99)
    val C_SUCCESS_FILL = Color(0x0E, 0x35, 0x30)
    val C_WARN = Color(0xFF, 0xC2, 0x3D)
    val C_WARN_FILL = Color(0x3E, 0x2F, 0x12)
    val C_DANGER = Color(0xF8, 0x71, 0x71)
    val C_DANGER_FILL = Color(0x47, 0x18, 0x25)

    private val fallbackRegular: Font = Font("Microsoft JhengHei UI", Font.PLAIN, 14)
    private val fallbackBold: Font = Font("Microsoft JhengHei UI", Font.BOLD, 14)

    private val notoRegularBase: Font by lazy { loadBundledFont("/fonts/NotoSansTC-Regular.ttf", fallbackRegular) }
    private val notoBoldBase: Font by lazy { loadBundledFont("/fonts/NotoSansTC-Bold.ttf", fallbackBold) }
    private val notoBlackBase: Font by lazy { loadBundledFont("/fonts/NotoSansTC-Black.ttf", fallbackBold) }

    private fun loadBundledFont(resourcePath: String, fallback: Font): Font =
        runCatching {
            KtvTheme::class.java.getResourceAsStream(resourcePath)?.use { stream ->
                Font.createFont(Font.TRUETYPE_FONT, stream).also { f ->
                    runCatching {
                        GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(f)
                    }
                }
            } ?: fallback
        }.getOrElse { fallback }

    fun font(size: Int, bold: Boolean = false): Font =
        (if (bold) notoBoldBase else notoRegularBase).deriveFont(size.toFloat())

    fun blackFont(size: Int): Font =
        notoBlackBase.deriveFont(size.toFloat())

    fun isBundledFontLoaded(): Boolean =
        notoRegularBase !== fallbackRegular && notoBoldBase !== fallbackBold && notoBlackBase !== fallbackBold

    fun monoFont(size: Int, bold: Boolean = false): Font =
        Font("Consolas", if (bold) Font.BOLD else Font.PLAIN, size)

    fun label(text: String, size: Int = 14, color: Color = C_TEXT, bold: Boolean = false): JLabel =
        JLabel(text).apply {
            font = font(size, bold)
            foreground = color
        }

    fun badge(
        text: String,
        textColor: Color = C_CYAN,
        fillColor: Color = C_CYAN_FILL,
        strokeColor: Color = C_BORDER
    ): JLabel = object : JLabel(text) {
        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = fillColor
            g2.fillRoundRect(0, 0, width - 1, height - 1, 14, 14)
            g2.color = strokeColor
            g2.drawRoundRect(0, 0, width - 1, height - 1, 14, 14)
            g2.dispose()
            super.paintComponent(g)
        }
    }.apply {
        font = font(12, true)
        foreground = textColor
        isOpaque = false
        border = EmptyBorder(4, 10, 4, 10)
    }

    fun button(
        text: String,
        primary: Boolean = false,
        danger: Boolean = false,
        fontSize: Int = 13,
        minHeight: Int = 0,
        gold: Boolean = false,
        light: Boolean = false,
        onClick: (() -> Unit)? = null
    ): KtvButton = KtvButton(text, primary, danger, fontSize, minHeight, gold, light).apply {
        if (onClick != null) addActionListener { onClick() }
    }

    fun textField(placeholder: String = "", fontSize: Int = 14): JTextField =
        JTextField().apply {
            font = font(fontSize, false)
            background = C_CARD
            foreground = C_TEXT
            caretColor = C_GOLD
            selectionColor = C_PURPLE_FILL
            selectedTextColor = Color.WHITE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(C_BORDER, 1, true),
                EmptyBorder(6, 10, 6, 10)
            )
            toolTipText = placeholder.takeIf { it.isNotBlank() }
        }

    fun styleScrollPane(scroll: JScrollPane): JScrollPane = scroll.apply {
        isOpaque = false
        viewport.isOpaque = false
        border = BorderFactory.createEmptyBorder()
        verticalScrollBar.unitIncrement = 20
        horizontalScrollBar.unitIncrement = 20
    }

    fun darkPopup(content: JComponent, padV: Int = 10, padH: Int = 10): JPopupMenu {
        val wrapper = JPanel(java.awt.BorderLayout()).apply {
            isOpaque = true
            background = C_POPUP_BG
            border = EmptyBorder(padV, padH, padV, padH)
            add(content, java.awt.BorderLayout.CENTER)
        }
        return JPopupMenu().apply {
            isOpaque = true
            background = C_POPUP_BG
            border = BorderFactory.createLineBorder(C_POPUP_BORDER, 1)
            add(wrapper)
        }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, mins, secs)
        } else {
            "%02d:%02d".format(mins, secs)
        }
    }

    fun generateQrCode(text: String, sizePx: Int): BufferedImage {
        val hints = EnumMap<EncodeHintType, Any>(EncodeHintType::class.java).apply {
            put(EncodeHintType.MARGIN, 1)
            put(EncodeHintType.CHARACTER_SET, "UTF-8")
        }
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val img = BufferedImage(sizePx, sizePx, BufferedImage.TYPE_INT_RGB)
        val dark = 0x0F1830
        val light = 0xFFFFFF
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                img.setRGB(x, y, if (matrix[x, y]) dark else light)
            }
        }
        return img
    }
}

class KtvGradientPanel : JPanel() {
    init {
        isOpaque = true
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g2.paint = GradientPaint(0f, 0f, KtvTheme.C_BG, 0f, height.toFloat(), KtvTheme.C_BG_END)
        g2.fillRect(0, 0, width, height)
        g2.dispose()
    }
}

open class KtvRoundedPanel(
    private var fillColor: Color = KtvTheme.C_CARD,
    private var strokeColor: Color = KtvTheme.C_BORDER,
    private val radius: Int = 14,
    private val strokeWidth: Float = 1f
) : JPanel() {
    init {
        isOpaque = false
    }

    fun setColors(fill: Color, stroke: Color) {
        fillColor = fill
        strokeColor = stroke
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val shape = RoundRectangle2D.Float(
            strokeWidth / 2f,
            strokeWidth / 2f,
            (width - strokeWidth).coerceAtLeast(1f),
            (height - strokeWidth).coerceAtLeast(1f),
            radius.toFloat(),
            radius.toFloat()
        )
        g2.color = fillColor
        g2.fill(shape)
        if (strokeWidth > 0f) {
            g2.stroke = BasicStroke(strokeWidth)
            g2.color = strokeColor
            g2.draw(shape)
        }
        g2.dispose()
    }
}

class KtvButton(
    text: String,
    private var primary: Boolean = false,
    private var danger: Boolean = false,
    fontSize: Int = 15,
    private val minHeight: Int = 0,
    private var gold: Boolean = false,
    private var light: Boolean = false,
    private var flatTransparent: Boolean = false
) : JButton(text) {
    private var customFill: Color? = null
    private var customStroke: Color? = null
    private var customText: Color? = null
    private var hovered = false

    init {
        isContentAreaFilled = false
        isFocusPainted = false
        isBorderPainted = false
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        font = KtvTheme.font(fontSize, true)
        foreground = when {
            danger -> KtvTheme.C_DANGER
            gold -> KtvTheme.C_GOLD_TEXT
            light -> KtvTheme.C_LIGHT_TEXT
            else -> KtvTheme.C_TEXT
        }
        margin = Insets(6, 12, 6, 12)
        horizontalAlignment = SwingConstants.CENTER
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent?) {
                hovered = true
                repaint()
            }
            override fun mouseExited(e: MouseEvent?) {
                hovered = false
                repaint()
            }
        })
    }

    override fun getPreferredSize(): Dimension {
        val d = super.getPreferredSize()
        return if (minHeight > 0 && d.height < minHeight) Dimension(d.width, minHeight) else d
    }

    override fun getMinimumSize(): Dimension {
        val d = super.getMinimumSize()
        return if (minHeight > 0 && d.height < minHeight) Dimension(d.width, minHeight) else d
    }

    fun setStyleColors(fill: Color?, stroke: Color?, textColor: Color?) {
        customFill = fill
        customStroke = stroke
        customText = textColor
        repaint()
    }

    fun setAccent(
        primary: Boolean = false,
        danger: Boolean = false,
        gold: Boolean = false,
        light: Boolean = false
    ) {
        this.primary = primary
        this.danger = danger
        this.gold = gold
        this.light = light
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

        if (flatTransparent && customFill == null && !gold && !light && !danger && !primary) {
            if (hovered && isEnabled) {
                g2.color = Color(0x22, 0x30, 0x5A, 180)
                g2.fill(RoundRectangle2D.Float(1f, 1f, (width - 2).toFloat(), (height - 2).toFloat(), 10f, 10f))
            }
            g2.dispose()
            val fg = when {
                !isEnabled -> KtvTheme.C_MUTED
                hovered -> Color.WHITE
                else -> customText ?: KtvTheme.C_TEXT
            }
            if (foreground != fg) foreground = fg
            super.paintComponent(g)
            return
        }

        val baseFill = customFill ?: when {
            danger -> KtvTheme.C_DANGER_FILL
            gold -> KtvTheme.C_GOLD
            light -> KtvTheme.C_LIGHT_BTN
            primary -> KtvTheme.C_PURPLE_FILL
            else -> KtvTheme.C_CARD_ALT
        }
        val baseStroke = customStroke ?: when {
            danger -> KtvTheme.C_DANGER
            gold -> KtvTheme.C_GOLD
            light -> KtvTheme.C_LIGHT_BTN
            primary -> KtvTheme.C_TILE_ICON
            else -> KtvTheme.C_BORDER
        }
        val activeFill = when {
            !isEnabled -> Color(baseFill.red, baseFill.green, baseFill.blue, 100)
            hovered || isFocusOwner -> when {
                customFill != null -> baseFill.brighter()
                danger -> Color(0x6B, 0x20, 0x33)
                gold -> KtvTheme.C_GOLD_HOVER
                light -> Color.WHITE
                primary -> Color(0x39, 0x52, 0x9C)
                else -> Color(0x2D, 0x3F, 0x73)
            }
            else -> baseFill
        }
        val activeStroke = when {
            !isEnabled -> Color(baseStroke.red, baseStroke.green, baseStroke.blue, 80)
            hovered || isFocusOwner -> when {
                danger -> KtvTheme.C_DANGER
                gold -> KtvTheme.C_GOLD_HOVER
                light -> Color.WHITE
                else -> KtvTheme.C_GOLD
            }
            else -> baseStroke
        }

        val shape = RoundRectangle2D.Float(1f, 1f, (width - 2).toFloat(), (height - 2).toFloat(), 10f, 10f)
        g2.color = activeFill
        g2.fill(shape)
        if (hovered || isFocusOwner || danger || primary || customStroke != null) {
            g2.stroke = BasicStroke(if (hovered || isFocusOwner) 1.8f else 1f)
            g2.color = activeStroke
            g2.draw(shape)
        }
        g2.dispose()

        val desiredFg = when {
            !isEnabled -> KtvTheme.C_MUTED
            customText != null -> customText
            danger -> KtvTheme.C_DANGER
            gold -> KtvTheme.C_GOLD_TEXT
            light -> KtvTheme.C_LIGHT_TEXT
            hovered || isFocusOwner || primary -> Color.WHITE
            else -> KtvTheme.C_TEXT
        }
        if (foreground != desiredFg) {
            foreground = desiredFg
        }
        super.paintComponent(g)
    }
}

/**
 * 橫向圖文大卡片（對應 Main.dc.html `.tile` 設計：左側 #8FB4FF 大字標 ＋ 右側粗體標題與淡色副標）
 */
class KtvMenuCard(
    val titleText: String,
    val subtitleText: String = "",
    val watermarkText: String = "",
    private val accentColor: Color = KtvTheme.C_TILE_ICON,
    private val titleFontSize: Int = 24,
    private val subtitleFontSize: Int = 13,
    private val watermarkFontSize: Int = 42,
    @Suppress("UNUSED_PARAMETER") private val compactLeftAlign: Boolean = true,
    onClick: () -> Unit
) : JButton(titleText) {
    private var hovered = false
    private var pressed = false
    private var cardSelected = false

    init {
        isContentAreaFilled = false
        isFocusPainted = false
        isBorderPainted = false
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        foreground = KtvTheme.C_TEXT
        font = KtvTheme.font(titleFontSize, true)
        preferredSize = Dimension(180, 120)
        minimumSize = Dimension(110, 64)
        addActionListener { onClick() }
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent?) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent?) { hovered = false; pressed = false; repaint() }
            override fun mousePressed(e: MouseEvent?) { pressed = true; repaint() }
            override fun mouseReleased(e: MouseEvent?) { pressed = false; repaint() }
        })
    }

    fun setCardSelected(selected: Boolean) {
        if (cardSelected != selected) {
            cardSelected = selected
            repaint()
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

        val active = hovered || isFocusOwner || cardSelected
        val w = width.toFloat()
        val h = height.toFloat()
        val shape = RoundRectangle2D.Float(1.5f, 1.5f, (w - 3f).coerceAtLeast(1f), (h - 3f).coerceAtLeast(1f), 14f, 14f)

        g2.color = when {
            pressed -> Color(0x2B, 0x3C, 0x6E)
            active -> KtvTheme.C_CARD_ALT
            else -> KtvTheme.C_CARD
        }
        g2.fill(shape)

        val oldClip = g2.clip
        g2.clip(shape)

        val hasIcon = watermarkText.isNotBlank()
        val iconSlotW = if (hasIcon) (if (width < 200) 40 else 52) else 0
        val padLeft = if (width < 200) 12 else 18
        val gap = if (hasIcon) (if (width < 200) 10 else 14) else 0

        if (hasIcon) {
            val iconSize = watermarkFontSize.coerceAtMost((height * 0.56f).toInt().coerceAtLeast(24))
            g2.font = KtvTheme.blackFont(iconSize)
            val iFm = g2.fontMetrics
            val iw = iFm.stringWidth(watermarkText)
            val ix = padLeft + (iconSlotW - iw) / 2
            val iy = (height - iFm.height) / 2 + iFm.ascent
            g2.color = if (active) KtvTheme.C_GOLD else accentColor
            g2.drawString(watermarkText, ix, iy)
        }

        val textX = padLeft + iconSlotW + gap
        val maxTextW = (width - textX - 12).coerceAtLeast(24)
        var actualTitleSize = titleFontSize
        var titleFont = KtvTheme.font(actualTitleSize, true)
        g2.font = titleFont
        while (actualTitleSize > 14 && g2.fontMetrics.stringWidth(titleText) > maxTextW) {
            actualTitleSize -= 1
            titleFont = KtvTheme.font(actualTitleSize, true)
            g2.font = titleFont
        }
        val tFm = g2.fontMetrics
        val hasSub = subtitleText.isNotBlank()
        val sFont = KtvTheme.font(subtitleFontSize, false)
        val sFm = g2.getFontMetrics(sFont)
        val blockH = if (hasSub) tFm.ascent + tFm.descent + 4 + sFm.ascent + sFm.descent else tFm.ascent + tFm.descent
        val blockTop = (height - blockH) / 2
        val titleBaseY = blockTop + tFm.ascent

        g2.font = titleFont
        g2.color = if (active) Color.WHITE else KtvTheme.C_TEXT
        g2.drawString(titleText, textX, titleBaseY)

        if (hasSub) {
            val subBaseY = titleBaseY + tFm.descent + 4 + sFm.ascent
            g2.font = sFont
            g2.color = KtvTheme.C_MUTED
            g2.drawString(subtitleText, textX, subBaseY)
        }

        g2.clip = oldClip
        if (active) {
            g2.stroke = BasicStroke(2f)
            g2.color = KtvTheme.C_GOLD
            g2.draw(shape)
        }
        g2.dispose()
    }
}

/**
 * 全寬細長金黃色可拖曳進度條（6px 視覺軌道，10px 點擊感應區）
 */
class KtvSeekBar(
    private val onSeekPreviewChanged: (Boolean) -> Unit,
    private val onSeekCommitted: (Double) -> Unit
) : JPanel() {
    var progress: Double = 0.0
        set(value) {
            val clamped = value.coerceIn(0.0, 1.0)
            if (field != clamped) {
                field = clamped
                repaint()
            }
        }
    private var hovered = false
    private var dragging = false

    init {
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        preferredSize = Dimension(1024, 10)
        minimumSize = Dimension(100, 10)
        maximumSize = Dimension(Int.MAX_VALUE, 10)

        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent?) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent?) { hovered = false; repaint() }
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                dragging = true
                onSeekPreviewChanged(true)
                updateFromX(e.x)
            }
            override fun mouseReleased(e: MouseEvent) {
                if (!dragging) return
                updateFromX(e.x)
                dragging = false
                onSeekPreviewChanged(false)
                onSeekCommitted(progress)
            }
        })
        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                if (dragging) updateFromX(e.x)
            }
        })
    }

    private fun updateFromX(x: Int) {
        if (width <= 0) return
        progress = (x.toDouble() / width.toDouble()).coerceIn(0.0, 1.0)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val barH = if (hovered || dragging) 8 else 6
        val y = (height - barH) / 2
        g2.color = KtvTheme.C_BORDER
        g2.fillRect(0, y, width, barH)
        val fillW = (width * progress).toInt().coerceIn(0, width)
        if (fillW > 0) {
            g2.color = KtvTheme.C_GOLD
            g2.fillRect(0, y, fillW, barH)
        }
        if ((hovered || dragging) && fillW > 0) {
            val knobSize = 10
            val kx = (fillW - knobSize / 2).coerceIn(0, (width - knobSize).coerceAtLeast(0))
            g2.color = Color.WHITE
            g2.fillOval(kx, (height - knobSize) / 2, knobSize, knobSize)
        }
        g2.dispose()
    }
}

class KtvCategoryCard(
    val titleText: String,
    private val accentColor: Color,
    onClick: () -> Unit
) : JButton(titleText) {
    private var hovered = false

    init {
        isContentAreaFilled = false
        isFocusPainted = false
        isBorderPainted = false
        isOpaque = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        foreground = KtvTheme.C_TEXT
        font = KtvTheme.font(KtvTheme.FONT_CATEGORY_CARD, true)
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
        preferredSize = Dimension(112, 68)
        minimumSize = Dimension(96, 56)
        addActionListener { onClick() }
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent?) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent?) { hovered = false; repaint() }
        })
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val fill = if (hovered || isFocusOwner) KtvTheme.C_CARD_ALT else KtvTheme.C_CARD
        val stroke = if (hovered || isFocusOwner) KtvTheme.C_GOLD else accentColor
        val shape = RoundRectangle2D.Float(1.5f, 1.5f, (width - 3).toFloat(), (height - 3).toFloat(), 14f, 14f)
        g2.color = fill
        g2.fill(shape)
        g2.stroke = BasicStroke(if (hovered || isFocusOwner) 2f else 1.3f)
        g2.color = stroke
        g2.draw(shape)
        g2.dispose()
        super.paintComponent(g)
    }
}
