package com.winktv.ui

import com.sun.jna.Native
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.Color
import java.awt.Container
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.event.HierarchyEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * 承載 libmpv `wid` 的原生重量級畫布：
 * 透過 `Native.getComponentID(canvas)` 取得 Win32 HWND，並於每次顯示或跨視窗移動後自動重新綁定。
 */
class VideoStageCanvas(
    private val onHwndReady: (Long) -> Unit,
    onCanvasClick: (() -> Unit)? = null,
    private val onSingleClick: (() -> Unit)? = onCanvasClick,
    private val onDoubleClick: (() -> Unit)? = null,
    private val onMouseActivity: (() -> Unit)? = null,
    private val onBeforeDestroyHwnd: (() -> Unit)? = null
) : Canvas() {
    private var lastMouseScreenX: Int = Int.MIN_VALUE
    private var lastMouseScreenY: Int = Int.MIN_VALUE
    private val singleClickTimer = Timer(220) {
        onSingleClick?.invoke()
    }.apply { isRepeats = false }

    init {
        background = Color.BLACK
        isFocusable = false
        addHierarchyListener { e ->
            if ((e.changeFlags and (HierarchyEvent.DISPLAYABILITY_CHANGED or HierarchyEvent.SHOWING_CHANGED).toLong()) != 0L) {
                notifyHwndIfReady()
            }
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                if (onDoubleClick == null) {
                    onSingleClick?.invoke()
                    return
                }
                if (e.clickCount >= 2) {
                    singleClickTimer.stop()
                    onDoubleClick.invoke()
                } else if (e.clickCount == 1) {
                    singleClickTimer.restart()
                }
            }
        })
        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                if (e.xOnScreen != lastMouseScreenX || e.yOnScreen != lastMouseScreenY) {
                    lastMouseScreenX = e.xOnScreen
                    lastMouseScreenY = e.yOnScreen
                    onMouseActivity?.invoke()
                }
            }
        })
    }

    override fun removeNotify() {
        singleClickTimer.stop()
        onBeforeDestroyHwnd?.invoke()
        super.removeNotify()
    }

    fun notifyHwndIfReady() {
        if (!isDisplayable) return
        SwingUtilities.invokeLater {
            if (!isDisplayable) return@invokeLater
            val hwnd = runCatching { Native.getComponentID(this) }.getOrDefault(0L)
            if (hwnd != 0L) {
                onHwndReady(hwnd)
            }
        }
    }
}

data class MonitorInfo(
    val id: String,
    val label: String,
    val device: GraphicsDevice,
    val isPrimary: Boolean
)

/**
 * 管理單螢幕與雙螢幕延伸模式切換：
 * - 單螢幕：VideoStageCanvas 停駐於主視窗的舞台插槽（或主視窗全螢幕插槽）。
 * - 雙螢幕：開啟無邊框全螢幕副螢幕視窗 `StageWindow` 承載 VideoStageCanvas，主螢幕完全交給點歌控制。
 */
class StageDisplayManager(
    private val canvas: VideoStageCanvas,
    private val onBeforeDetach: (() -> Unit)? = null,
    private val onDualScreenClosedByUser: () -> Unit
) {
    private var stageFrame: JFrame? = null
    var isDualScreenActive: Boolean = false
        private set

    fun listMonitors(): List<MonitorInfo> {
        val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val defaultDev = ge.defaultScreenDevice
        return ge.screenDevices.mapIndexed { idx, dev ->
            val bounds = dev.defaultConfiguration.bounds
            val isPrimary = dev == defaultDev
            val id = dev.iDstring.ifBlank { "DISPLAY_${idx + 1}" }
            val tag = if (isPrimary) "主螢幕" else "副螢幕"
            val label = "螢幕 ${idx + 1}（$tag ${bounds.width}×${bounds.height}）"
            MonitorInfo(id = id, label = label, device = dev, isPrimary = isPrimary)
        }
    }

    fun attachToSlot(slot: Container) {
        closeStageWindow()
        isDualScreenActive = false
        moveCanvasTo(slot)
    }

    fun openDualScreen(preferredMonitorId: String): Boolean {
        val monitors = listMonitors()
        if (monitors.size < 2) {
            return false
        }
        val target = monitors.firstOrNull { it.id == preferredMonitorId && !it.isPrimary }
            ?: monitors.firstOrNull { !it.isPrimary }
            ?: return false

        val existing = stageFrame
        if (existing != null && existing.isVisible) {
            val bounds = target.device.defaultConfiguration.bounds
            existing.bounds = bounds
            moveCanvasTo(existing.contentPane)
            isDualScreenActive = true
            return true
        }

        val frame = JFrame("走唱 zouchang-ktv 延伸舞台", target.device.defaultConfiguration).apply {
            isUndecorated = true
            defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
            background = Color.BLACK
            contentPane = JPanel(BorderLayout()).apply { background = Color.BLACK }
            bounds = target.device.defaultConfiguration.bounds
            addWindowListener(object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent?) {
                    closeStageWindow()
                    isDualScreenActive = false
                    onDualScreenClosedByUser()
                }
            })
            addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode == KeyEvent.VK_ESCAPE) {
                        closeStageWindow()
                        isDualScreenActive = false
                        onDualScreenClosedByUser()
                    }
                }
            })
        }
        stageFrame = frame
        frame.isVisible = true
        moveCanvasTo(frame.contentPane)
        isDualScreenActive = true
        return true
    }

    fun closeStageWindow() {
        val frame = stageFrame ?: return
        stageFrame = null
        runCatching {
            if (canvas.parent === frame.contentPane) {
                onBeforeDetach?.invoke()
            }
            frame.contentPane.remove(canvas)
            frame.dispose()
        }
        isDualScreenActive = false
    }

    private fun moveCanvasTo(target: Container) {
        val prevParent = canvas.parent
        if (prevParent !== target) {
            if (prevParent != null) {
                onBeforeDetach?.invoke()
            }
            prevParent?.remove(canvas)
            prevParent?.revalidate()
            prevParent?.repaint()
            target.add(canvas, BorderLayout.CENTER)
        }
        target.revalidate()
        target.repaint()
        canvas.notifyHwndIfReady()
    }
}
