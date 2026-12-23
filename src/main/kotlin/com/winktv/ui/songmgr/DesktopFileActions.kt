package com.winktv.ui.songmgr

import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.util.Locale
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.SwingUtilities

/**
 * 桌面檔案總管開啟、剪貼簿複製與表格右鍵快捷選單輔助工具。
 */
object DesktopFileActions {

    fun isWindowsOs(osName: String = System.getProperty("os.name", "")): Boolean =
        osName.lowercase(Locale.ROOT).contains("win")

    /**
     * 依檔案／資料夾狀態組裝開啟系統檔案總管之命令：
     * - Windows 檔案存在：`explorer.exe /select,<file>`（精準選取該檔案）
     * - 資料夾或檔案遺失但父資料夾存在：直接開啟該資料夾
     */
    fun buildExplorerCommand(
        file: File,
        isWindows: Boolean = isWindowsOs()
    ): List<String>? {
        val absFile = file.absoluteFile
        if (!isWindows) {
            return when {
                absFile.isDirectory -> listOf(absFile.absolutePath)
                absFile.parentFile?.isDirectory == true -> listOf(absFile.parentFile.absolutePath)
                else -> null
            }
        }
        return when {
            absFile.isFile -> listOf("explorer.exe", "/select,${absFile.absolutePath}")
            absFile.isDirectory -> listOf("explorer.exe", absFile.absolutePath)
            absFile.parentFile?.isDirectory == true -> listOf("explorer.exe", absFile.parentFile.absolutePath)
            else -> null
        }
    }

    fun openInFileExplorer(filePath: String): Result<String> = runCatching {
        val target = File(filePath.trim())
        val cmd = buildExplorerCommand(target)
            ?: throw IllegalStateException("找不到檔案與所屬資料夾：${target.absolutePath}")

        if (isWindowsOs()) {
            ProcessBuilder(cmd).start()
        } else {
            val dir = File(cmd.first())
            if (!Desktop.isDesktopSupported()) {
                throw IllegalStateException("目前系統不支援開啟桌面檔案總管")
            }
            Desktop.getDesktop().open(dir)
        }
        if (target.isFile) {
            "已在檔案總管選取：${target.name}"
        } else {
            "檔案已遺失，已開啟所屬資料夾：${target.parentFile?.absolutePath ?: target.absolutePath}"
        }
    }

    fun openWithSystemApp(filePath: String): Result<String> = runCatching {
        val target = File(filePath.trim())
        if (!target.isFile) {
            throw IllegalStateException("找不到檔案：${target.absolutePath}")
        }
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            Desktop.getDesktop().open(target)
        } else if (isWindowsOs()) {
            ProcessBuilder("cmd", "/c", "start", "", target.absolutePath).start()
        } else {
            throw IllegalStateException("目前系統不支援以預設程式開啟檔案")
        }
        "已交由系統預設程式播放：${target.name}"
    }

    fun copyToClipboard(text: String): Boolean = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        true
    }.getOrDefault(false)

    fun installTableContextMenu(
        table: JTable,
        popupFactory: (clickedModelRow: Int) -> JPopupMenu?
    ) {
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                maybeShowPopup(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                maybeShowPopup(e)
            }

            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger && !SwingUtilities.isRightMouseButton(e)) return
                if (!e.isPopupTrigger) return
                val viewRow = table.rowAtPoint(e.point)
                if (viewRow < 0) return
                if (!table.isRowSelected(viewRow)) {
                    table.setRowSelectionInterval(viewRow, viewRow)
                }
                val modelRow = table.convertRowIndexToModel(viewRow)
                val popup = popupFactory(modelRow) ?: return
                if (popup.componentCount > 0) {
                    popup.show(e.component, e.x, e.y)
                }
            }
        })
    }
}
