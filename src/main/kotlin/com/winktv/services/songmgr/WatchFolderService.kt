package com.winktv.services.songmgr

import com.winktv.domain.parser.NameInitials
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.ChineseScriptConverter
import com.winktv.domain.songmgr.parser.OpenCcScriptConverter
import com.winktv.domain.songmgr.parser.SongFileNameEngine
import com.winktv.domain.songmgr.parser.SongParseResult
import com.winktv.domain.songmgr.parser.TagNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

/** WatchFolder 偵測到新歌曲檔案並完成初步解析後的事件。 */
data class WatchFolderEvent(
    val file: File,
    val parseResult: SongParseResult,
    val detectedAt: Long = System.currentTimeMillis()
)

/**
 * Services 層資料夾監控服務（對應 `AddSongMode.WATCH_FOLDER`）：
 * 使用 Java NIO `WatchService` 監控目標資料夾（含子目錄），
 * 於新檔案寫入穩定並通過副檔名白名單檢查後，自動以 `SongFileNameEngine` 解析並回報事件。
 */
class WatchFolderService(
    private val watchDir: File,
    private val settingsProvider: () -> SongMgrSettings,
    private val initials: NameInitials = TinyPinyinInitials(),
    private val scriptConverter: ChineseScriptConverter = OpenCcScriptConverter(),
    private val watchSubdirectories: Boolean = true,
    private val settleDelayMs: Long = 350L,
    private val onEvent: suspend (WatchFolderEvent) -> Unit,
    private val onError: (String, Throwable?) -> Unit = { _, _ -> }
) : Closeable {

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val keyToDir = ConcurrentHashMap<WatchKey, Path>()
    private val pendingFiles = ConcurrentHashMap<String, CandidateState>()
    private val emittedSignatures = ConcurrentHashMap<String, FileSignature>()

    @Volatile
    private var watchService: WatchService? = null

    @Volatile
    private var watchJob: Job? = null

    fun isRunning(): Boolean = running.get()

    fun start(scanExistingOnStart: Boolean = false) {
        if (!running.compareAndSet(false, true)) return
        var service: WatchService? = null
        try {
            require(watchDir.isDirectory) { "監控資料夾不存在或非目錄：${watchDir.absolutePath}" }

            val createdService = FileSystems.getDefault().newWatchService()
            service = createdService
            watchService = createdService
            val rootPath = watchDir.toPath().toAbsolutePath().normalize()
            registerPathTree(createdService, rootPath)

            if (scanExistingOnStart) {
                enqueueExistingFiles(watchDir)
            }

            watchJob = scope.launch {
                try {
                    while (isActive && running.get()) {
                        val key = try {
                            createdService.poll(120, TimeUnit.MILLISECONDS)
                        } catch (_: ClosedWatchServiceException) {
                            break
                        } catch (_: InterruptedException) {
                            break
                        }

                        if (key != null) {
                            processWatchKey(createdService, key)
                        }
                        flushSettledCandidates()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (ex: Exception) {
                    if (running.get()) {
                        onError("監控資料夾服務發生異常：${ex.message}", ex)
                    }
                } finally {
                    running.set(false)
                }
            }
        } catch (t: Throwable) {
            running.set(false)
            runCatching { service?.close() }
            watchService = null
            keyToDir.clear()
            pendingFiles.clear()
            throw t
        }
    }

    fun stop() {
        running.set(false)
        runCatching { watchService?.close() }
        watchService = null
        val job = watchJob
        watchJob = null
        if (job != null) {
            if (SwingUtilities.isEventDispatchThread()) {
                job.cancel()
            } else {
                runBlocking {
                    runCatching { job.cancelAndJoin() }
                }
            }
        }
        keyToDir.clear()
        pendingFiles.clear()
        emittedSignatures.clear()
    }

    override fun close() {
        stop()
        scope.cancel()
    }

    private fun processWatchKey(service: WatchService, key: WatchKey) {
        val dir = keyToDir[key]
        if (dir == null) {
            key.reset()
            return
        }
        for (event in key.pollEvents()) {
            val kind = event.kind()
            if (kind == OVERFLOW) {
                runCatching { registerPathTree(service, dir) }
                enqueueExistingFiles(dir.toFile())
                continue
            }

            @Suppress("UNCHECKED_CAST")
            val name = (event.context() as? Path) ?: continue
            val fullPath = dir.resolve(name).toAbsolutePath().normalize()
            val file = fullPath.toFile()

            if (file.isDirectory) {
                if (watchSubdirectories && kind == ENTRY_CREATE) {
                    runCatching { registerPathTree(service, fullPath) }
                    enqueueExistingFiles(file)
                }
            } else {
                enqueueCandidate(file)
            }
        }
        val valid = key.reset()
        if (!valid) {
            keyToDir.remove(key)
        }
    }

    private fun registerPathTree(service: WatchService, root: Path) {
        if (!watchSubdirectories) {
            registerSingleDir(service, root)
            return
        }
        val visited = HashSet<Path>()
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = dir.fileName?.toString().orEmpty()
                    if (name.startsWith(".") || attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                    val canonical = runCatching { dir.toRealPath() }.getOrElse { dir.toAbsolutePath().normalize() }
                    if (!visited.add(canonical)) return FileVisitResult.SKIP_SUBTREE
                    registerSingleDir(service, dir)
                    return FileVisitResult.CONTINUE
                }
            }
        )
    }

    private fun registerSingleDir(service: WatchService, dir: Path) {
        if (keyToDir.containsValue(dir)) return
        val key = dir.register(service, ENTRY_CREATE, ENTRY_MODIFY)
        keyToDir[key] = dir
    }

    private fun enqueueExistingFiles(root: File, visitedDirs: MutableSet<String> = HashSet()) {
        val canonicalRoot = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
        if (!visitedDirs.add(normalizeKey(canonicalRoot))) return
        val children = canonicalRoot.listFiles() ?: return
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory && watchSubdirectories) {
                val isSymlink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                if (!isSymlink) {
                    enqueueExistingFiles(child, visitedDirs)
                }
            } else if (child.isFile) {
                enqueueCandidate(child)
            }
        }
    }

    private fun enqueueCandidate(file: File) {
        val lower = file.name.lowercase(Locale.ROOT)
        if (lower.startsWith(".") || lower.endsWith(".part") || lower.endsWith(".tmp")) return
        val key = normalizeKey(file)
        val size = if (file.isFile) file.length() else -1L
        pendingFiles[key] = CandidateState(file, System.currentTimeMillis(), size)
    }

    private suspend fun flushSettledCandidates() {
        if (pendingFiles.isEmpty()) return
        val now = System.currentTimeMillis()
        val settings = runCatching { settingsProvider().normalized() }.getOrNull() ?: return
        val readyKeys = ArrayList<String>()

        for ((key, state) in pendingFiles) {
            if (now - state.lastChangedAt >= settleDelayMs) {
                readyKeys.add(key)
            }
        }
        if (readyKeys.isEmpty()) return

        val engine = SongFileNameEngine(settings.toParsingProfile(), initials, scriptConverter)
        for (key in readyKeys) {
            val state = pendingFiles.remove(key) ?: continue
            val file = state.file
            if (!file.isFile || !file.canRead()) continue

            val sizeBefore = file.length()
            delay(50)
            if (!file.isFile) continue
            val sizeAfter = file.length()
            if (sizeBefore != sizeAfter) {
                // 檔案仍在寫入中，延後再檢查
                pendingFiles[key] = CandidateState(file, System.currentTimeMillis(), sizeAfter)
                continue
            }

            if (file.canWrite()) {
                val locked = runCatching {
                    FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { false }
                }.getOrElse { true }
                if (locked) {
                    pendingFiles[key] = CandidateState(file, System.currentTimeMillis(), sizeAfter)
                    continue
                }
            }

            if (!isEligibleMediaFile(file, settings)) continue

            val signature = FileSignature(sizeAfter, file.lastModified())
            val prevSig = emittedSignatures[key]
            if (prevSig == signature) continue

            val parsed = engine.parse(file, watchDir)
            emittedSignatures[key] = signature
            try {
                onEvent(WatchFolderEvent(file = file, parseResult = parsed))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: Exception) {
                onError("處理監控檔案「${file.name}」事件時失敗：${ex.message}", ex)
            }
        }
    }

    private fun isEligibleMediaFile(file: File, settings: SongMgrSettings): Boolean {
        val lowerName = file.name.lowercase(Locale.ROOT)
        if (lowerName.endsWith(".part") || lowerName.endsWith(".tmp")) return false
        val (_, ext) = TagNormalizer.splitFileExtension(file.name)
        if (ext.isEmpty() || ext !in settings.allowedExtensions) return false
        val lowerStem = file.nameWithoutExtension.lowercase(Locale.ROOT)
        if (ACCOMPANIMENT_SUFFIXES.any { lowerStem.endsWith(it) }) return false
        return true
    }

    private fun normalizeKey(file: File): String =
        file.absolutePath.replace('\\', '/').lowercase(Locale.ROOT)

    private data class CandidateState(val file: File, val lastChangedAt: Long, val lastSize: Long)
    private data class FileSignature(val sizeBytes: Long, val modifiedAt: Long)

    companion object {
        private val ACCOMPANIMENT_SUFFIXES = listOf(".accompaniment", "_伴唱", "_伴奏", ".inst", "_inst")
    }
}
