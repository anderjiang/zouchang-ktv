package com.winktv

import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.winktv.data.db.KtvDatabase
import com.winktv.data.storage.AppPaths
import com.winktv.playback.mpv.LibMpv
import com.winktv.server.KtvController
import com.winktv.ui.KtvTheme
import com.winktv.ui.MainFrame
import com.winktv.ui.songmgr.SongMgrFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.awt.Font
import javax.swing.JFrame
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.UIManager

fun main(args: Array<String>) {
    System.setProperty("file.encoding", "UTF-8")
    System.setProperty("jna.encoding", "UTF-8")
    System.setProperty("sun.awt.noerasebackground", "true")

    if ("--self-check" in args) {
        runSelfCheck()
        return
    }

    // 避免輕量 PopupMenu / ToolTip 被原生重量級 VideoStageCanvas 遮擋
    JPopupMenu.setDefaultLightWeightPopupEnabled(false)
    ToolTipManager.sharedInstance().isLightWeightPopupEnabled = false

    runCatching {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
    }
    setGlobalSwingFont(KtvTheme.font(13, bold = false))

    if ("--songmgr" in args) {
        val db = KtvDatabase(AppPaths.databaseFile())
        SwingUtilities.invokeLater {
            val frame = SongMgrFrame(
                database = db,
                defaultLibraryRoot = AppPaths.defaultSongsDir().absolutePath,
                exitOnClose = true
            )
            bringWindowToFrontOnLaunch(frame)
        }
        return
    }

    val controller = KtvController()
    controller.start(startHttpServer = true, runInitialScan = true, scanLocalOnStartup = false)

    SwingUtilities.invokeLater {
        val frame = MainFrame(controller)
        bringWindowToFrontOnLaunch(frame)
    }
}

private fun bringWindowToFrontOnLaunch(frame: JFrame) {
    frame.isAlwaysOnTop = true
    frame.isVisible = true
    frame.toFront()
    frame.requestFocus()
    runCatching {
        val ptr = Native.getComponentPointer(frame)
        if (ptr != null) {
            val hwnd = WinDef.HWND(ptr)
            User32.INSTANCE.ShowWindow(hwnd, WinUser.SW_SHOW)
            User32.INSTANCE.SetForegroundWindow(hwnd)
        }
    }
    Timer(180) {
        if (frame.isDisplayable) {
            frame.isAlwaysOnTop = false
            frame.toFront()
            frame.requestFocusInWindow()
        }
    }.apply { isRepeats = false }.start()
}

private fun runSelfCheck() {
    println("zouchang-ktv self-check starting...")
    println("Data dir: ${AppPaths.dataDir().absolutePath}")
    println("libmpv available: ${LibMpv.isAvailable()} (${LibMpv.loadedDllPath ?: LibMpv.loadError})")
    val controller = KtvController()
    try {
        controller.start(startHttpServer = true, runInitialScan = false)
        runBlocking {
            var waited = 0
            while (controller.serverPort() <= 0 && waited < 3000) {
                delay(100)
                waited += 100
            }
        }
        val port = controller.serverPort()
        println("HTTP/WS server port: $port")
        println("Player state: ${controller.player.state.value}")
        check(port > 0) { "HTTP server failed to start" }
        check(controller.player.state.value.nativeAvailable) { "libmpv failed to initialize" }
        println("zouchang-ktv self-check PASSED")
    } finally {
        controller.close()
    }
}

private fun setGlobalSwingFont(font: Font) {
    val keys = UIManager.getDefaults().keys()
    while (keys.hasMoreElements()) {
        val key = keys.nextElement()
        val value = UIManager.get(key)
        if (value is Font) {
            UIManager.put(key, font)
        }
    }
}
