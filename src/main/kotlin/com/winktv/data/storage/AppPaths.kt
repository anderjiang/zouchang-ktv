package com.winktv.data.storage

import java.io.File
import java.net.URISyntaxException

/**
 * 集中管理 zouchang-ktv 可攜式綠色版路徑：
 * 1. 優先檢查程式同目錄下的 `data/`（若啟動目錄可寫入，完全免安裝可攜）。
 * 2. 若程式安裝於唯讀路徑（如 Program Files），自動改用 `%LOCALAPPDATA%\zouchang-ktv\data`。
 * 3. 測試或開發模式可透過 `-Dwinktv.dataDir=...` 指定獨立資料目錄。
 */
object AppPaths {
    const val DATA_DIR_PROPERTY = "winktv.dataDir"
    const val DEFAULT_SONGS_DIR_NAME = "Songs"
    const val DEFAULT_IMPORTED_DIR_NAME = "Imported"

    @Volatile
    private var overrideDataDir: File? = null

    @Volatile
    private var cachedResolvedDataDir: Pair<String?, File>? = null

    fun setOverrideDataDir(dir: File?) {
        overrideDataDir = dir
        cachedResolvedDataDir = null
    }

    fun applicationRootDir(): File {
        val codeLocation = runCatching {
            AppPaths::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { File(it) }
        }.getOrNull()
        if (codeLocation != null) {
            val base = if (codeLocation.isFile) codeLocation.parentFile else codeLocation
            if (base != null) {
                // jpackage app-image 會把 JAR 放在 <appRoot>/app/*.jar
                if (base.name.equals("app", ignoreCase = true) && base.parentFile != null) {
                    return base.parentFile
                }
                return base
            }
        }
        return File(System.getProperty("user.dir")).absoluteFile
    }

    fun dataDir(): File {
        overrideDataDir?.let {
            ensureDir(it)
            return it
        }
        val propRaw = System.getProperty(DATA_DIR_PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
        cachedResolvedDataDir?.let { (cachedProp, cachedDir) ->
            if (cachedProp == propRaw) {
                return cachedDir
            }
        }
        val resolved = synchronized(this) {
            cachedResolvedDataDir?.let { (cachedProp, cachedDir) ->
                if (cachedProp == propRaw) return@synchronized cachedDir
            }
            val dir = if (propRaw != null) {
                File(propRaw).absoluteFile.also { ensureDir(it) }
            } else {
                val appRoot = applicationRootDir()
                val portableData = File(appRoot, "data")
                if (isDirectoryWritable(portableData) || isDirectoryWritable(appRoot)) {
                    ensureDir(portableData)
                    portableData
                } else {
                    val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                        ?: System.getProperty("user.home")
                    File(File(localAppData, "zouchang-ktv"), "data").also { ensureDir(it) }
                }
            }
            cachedResolvedDataDir = propRaw to dir
            dir
        }
        return resolved
    }

    fun databaseFile(): File = File(dataDir(), "ktv.db")

    fun settingsFile(): File = File(dataDir(), "settings.json")

    fun defaultSongsDir(): File = File(dataDir(), DEFAULT_SONGS_DIR_NAME).also { ensureDir(it) }

    fun defaultImportedDir(): File = File(dataDir(), DEFAULT_IMPORTED_DIR_NAME).also { ensureDir(it) }

    fun defaultLocalDirs(): List<File> = listOf(defaultSongsDir(), defaultImportedDir())

    fun nativeLibDirCandidates(): List<File> {
        val root = applicationRootDir()
        val cwd = File(System.getProperty("user.dir")).absoluteFile
        return listOf(
            File(root, "native/win64"),
            File(root, "app/native/win64"),
            root,
            File(cwd, "native/win64"),
            cwd
        ).distinctBy { it.absolutePath.lowercase() }
    }

    private fun ensureDir(dir: File) {
        if (!dir.exists()) {
            runCatching { dir.mkdirs() }
        }
    }

    private fun isDirectoryWritable(dir: File): Boolean = try {
        if (!dir.exists() && !dir.mkdirs()) {
            false
        } else {
            val probe = File(dir, ".write-probe-${System.nanoTime()}")
            val ok = probe.createNewFile()
            if (ok) probe.delete()
            ok
        }
    } catch (_: Exception) {
        false
    }
}
