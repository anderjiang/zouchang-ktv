package com.winktv.ui

import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Point
import javax.swing.BorderFactory
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * 統一的升降調氣泡彈窗元件：
 * 供底部控制列、全螢幕 OSD、首頁右側待播清單與「已點」全頁待播清單共用。
 */
object KeyBubblePopup {

    fun formatQueueKeyButtonText(keySemitones: Int?): String = when {
        keySemitones == null || keySemitones == 0 -> "原調"
        keySemitones > 0 -> "+$keySemitones"
        else -> "$keySemitones"
    }

    fun formatKeyValueText(k: Int): String = when {
        k > 0 -> "+$k"
        k == 0 -> "原調 (0)"
        else -> "$k"
    }

    fun show(
        anchor: Component,
        title: String = "升降調設定",
        initialKey: Int,
        songId: String? = null,
        songTitle: String? = null,
        rememberedKey: Int? = null,
        onKeyChange: (Int) -> Unit,
        onSaveRememberedKey: ((Int) -> Unit)? = null,
        onClearRememberedKey: (() -> Unit)? = null,
        preferAbove: Boolean = true,
        onPopupVisibilityChanged: ((Boolean) -> Unit)? = null
    ): JPopupMenu {
        var currentKey = initialKey.coerceIn(-6, 6)
        var currentRemembered = rememberedKey?.coerceIn(-6, 6)

        val statusLbl = KtvTheme.label("", 13, KtvTheme.C_GOLD, true)
        lateinit var downBtn: KtvButton
        lateinit var femaleBtn: KtvButton
        lateinit var resetBtn: KtvButton
        lateinit var maleBtn: KtvButton
        lateinit var upBtn: KtvButton

        val memLabel = KtvTheme.label("", 12, KtvTheme.C_MUTED)
        var clearMemBtn: KtvButton? = null

        fun refreshKeyUi(k: Int) {
            currentKey = k.coerceIn(-6, 6)
            statusLbl.text = "目前升降調：${formatKeyValueText(currentKey)}"
            femaleBtn.setAccent(light = (currentKey == 3))
            resetBtn.setAccent(light = (currentKey == 0))
            maleBtn.setAccent(light = (currentKey == -3))
        }

        fun refreshMemoryUi() {
            val mem = currentRemembered
            if (mem != null) {
                memLabel.text = "已記憶：${formatKeyValueText(mem)}"
                memLabel.foreground = KtvTheme.C_GOLD
                clearMemBtn?.isVisible = true
            } else {
                memLabel.text = "尚未記憶此歌調性"
                memLabel.foreground = KtvTheme.C_MUTED
                clearMemBtn?.isVisible = false
            }
            clearMemBtn?.parent?.let {
                it.revalidate()
                it.repaint()
            }
        }

        fun applyKey(next: Int) {
            val clamped = next.coerceIn(-6, 6)
            refreshKeyUi(clamped)
            onKeyChange(clamped)
        }

        val row = JPanel(GridLayout(1, 5, 8, 0)).apply {
            isOpaque = false
            downBtn = KtvButton("< 降調", fontSize = 13, minHeight = 48).apply {
                margin = Insets(0, 4, 0, 4)
                preferredSize = Dimension(78, 48)
                addActionListener { applyKey(currentKey - 1) }
            }
            femaleBtn = KtvButton("女調", fontSize = 13, minHeight = 48).apply {
                margin = Insets(0, 4, 0, 4)
                preferredSize = Dimension(78, 48)
                toolTipText = "設為女調 (+3)"
                addActionListener { applyKey(3) }
            }
            resetBtn = KtvButton("原調 0", fontSize = 13, minHeight = 48).apply {
                margin = Insets(0, 4, 0, 4)
                preferredSize = Dimension(78, 48)
                toolTipText = "恢復原調 (0)"
                addActionListener { applyKey(0) }
            }
            maleBtn = KtvButton("男調", fontSize = 13, minHeight = 48).apply {
                margin = Insets(0, 4, 0, 4)
                preferredSize = Dimension(78, 48)
                toolTipText = "設為男調 (-3)"
                addActionListener { applyKey(-3) }
            }
            upBtn = KtvButton("升調 >", fontSize = 13, minHeight = 48).apply {
                margin = Insets(0, 4, 0, 4)
                preferredSize = Dimension(78, 48)
                addActionListener { applyKey(currentKey + 1) }
            }
            add(downBtn)
            add(femaleBtn)
            add(resetBtn)
            add(maleBtn)
            add(upBtn)
        }

        val container = JPanel(BorderLayout(0, 8)).apply {
            isOpaque = false
            val head = JPanel(BorderLayout(12, 0)).apply {
                isOpaque = false
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, KtvTheme.C_POPUP_BORDER),
                    EmptyBorder(0, 2, 8, 2)
                )
                add(KtvTheme.label(title, 14, KtvTheme.C_TEXT, true), BorderLayout.WEST)
                add(statusLbl, BorderLayout.EAST)
            }
            add(head, BorderLayout.NORTH)
            add(row, BorderLayout.CENTER)

            if (songId != null && onSaveRememberedKey != null) {
                val saveBtn = KtvButton("記住此歌調性", fontSize = 12, minHeight = 32).apply {
                    margin = Insets(0, 10, 0, 10)
                    toolTipText = if (!songTitle.isNullOrBlank()) "將目前調性記為《$songTitle》的預設調性" else "將目前調性記為此歌預設調性"
                    addActionListener {
                        currentRemembered = currentKey
                        refreshMemoryUi()
                        onSaveRememberedKey(currentKey)
                    }
                }
                val clearBtn = KtvButton("清除記憶", fontSize = 12, minHeight = 32).apply {
                    margin = Insets(0, 8, 0, 8)
                    isVisible = currentRemembered != null
                    addActionListener {
                        currentRemembered = null
                        refreshMemoryUi()
                        onClearRememberedKey?.invoke()
                    }
                }
                clearMemBtn = clearBtn

                val footerBtns = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                    isOpaque = false
                    add(saveBtn)
                    add(clearBtn)
                }
                val footer = JPanel(BorderLayout(10, 0)).apply {
                    isOpaque = false
                    border = BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(1, 0, 0, 0, KtvTheme.C_POPUP_BORDER),
                        EmptyBorder(8, 2, 0, 2)
                    )
                    add(memLabel, BorderLayout.WEST)
                    add(footerBtns, BorderLayout.EAST)
                }
                add(footer, BorderLayout.SOUTH)
            }
        }

        refreshKeyUi(currentKey)
        refreshMemoryUi()

        val popup = KtvTheme.darkPopup(container, padV = 10, padH = 12).apply {
            if (onPopupVisibilityChanged != null) {
                addPopupMenuListener(object : PopupMenuListener {
                    override fun popupMenuWillBecomeVisible(e: PopupMenuEvent?) {
                        onPopupVisibilityChanged(true)
                    }
                    override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent?) {
                        onPopupVisibilityChanged(false)
                    }
                    override fun popupMenuCanceled(e: PopupMenuEvent?) {
                        onPopupVisibilityChanged(false)
                    }
                })
            }
        }

        val ps = popup.preferredSize
        val rootWin = SwingUtilities.getWindowAncestor(anchor)
        val anchorInWin = if (rootWin != null) SwingUtilities.convertPoint(anchor, 0, 0, rootWin) else Point(0, 0)
        val winW = rootWin?.width ?: 1024
        val winH = rootWin?.height ?: 768

        val minXOff = 10 - anchorInWin.x
        val maxXOff = (winW - 10 - ps.width) - anchorInWin.x
        val centered = (anchor.width - ps.width) / 2
        val xOff = if (minXOff <= maxXOff) centered.coerceIn(minXOff, maxXOff) else minXOff

        val canShowAbove = anchorInWin.y - ps.height - 6 >= 10
        val canShowBelow = anchorInWin.y + anchor.height + 6 + ps.height <= winH - 10
        val yOff = when {
            preferAbove && canShowAbove -> -ps.height - 6
            !preferAbove && canShowBelow -> anchor.height + 6
            canShowAbove -> -ps.height - 6
            else -> anchor.height + 6
        }

        popup.show(anchor, xOff, yOff)
        return popup
    }
}
