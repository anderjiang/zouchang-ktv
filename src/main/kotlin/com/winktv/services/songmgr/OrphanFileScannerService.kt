package com.winktv.services.songmgr

import com.winktv.domain.songmgr.model.SongDuplicateMatcher
import com.winktv.domain.songmgr.parser.TagNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class OrphanFileItem(
    val file: File,
    val fileName: String,
    val extension: String,
    val sizeBytes: Long,
    val modifiedAt: Long
)

data class OrphanScanProgress(
    val visitedFiles: Int,
    val orphanCount: Int,
    val emptyDirCount: Int,
    val currentDirName: String
)

data class OrphanScanReport(
    val scannedDirs: List<File>,
    val totalCandidateFiles: Int,
    val orphans: List<OrphanFileItem>,
    val emptyDirs: List<File>,
    val cancelled: Boolean,
    val scannedAt: Long = System.currentTimeMillis()
) {
    fun exportToCsv(outputFile: File) {
        outputFile.parentFile?.mkdirs()
        val content = buildString {
            append('\uFEFF')
            appendLine("檔名,副檔名,檔案大小(Bytes),檔案大小,完整路徑")
            for (item in orphans) {
                append(csvCell(item.fileName)).append(',')
                append(csvCell(item.extension.uppercase(Locale.ROOT))).append(',')
                append(item.sizeBytes).append(',')
                append(csvCell(SongDuplicateMatcher.formatFileSize(item.sizeBytes))).append(',')
                appendLine(csvCell(item.file.absolutePath))
            }
        }
        CsvExportSupport.writeTextAtomically(outputFile, content)
    }

    private fun csvCell(raw: String): String = CsvExportSupport.formatCsvCell(raw)
}

/**
 * 反向歌庫對帳服務（參考 CrazyKTV_SongMgr 之「偵測歌庫多餘檔案」與「移除空資料夾」）：
 * 掃描指定歌庫目錄下存在於磁碟但尚未寫入資料庫的影音孤兒檔，以及空子資料夾。
 */
class OrphanFileScannerService {

    suspend fun scanOrphanFiles(
        scanDirs: List<File>,
        allowedExtensions: Set<String>,
        indexedFilePaths: Set<String>,
        cancelFlag: AtomicBoolean? = null,
        onProgress: (OrphanScanProgress) -> Unit = {}
    ): OrphanScanReport = withContext(Dispatchers.IO) {
        val normalizedExts = allowedExtensions
            .map { it.trim().trimStart('.').lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()

        val indexedKeys = HashSet<String>(indexedFilePaths.size * 2)
        for (raw in indexedFilePaths) {
            indexedKeys.add(SongDuplicateMatcher.normalizePathKey(raw))
            runCatching { File(raw).canonicalPath }.getOrNull()?.let { canonical ->
                indexedKeys.add(SongDuplicateMatcher.normalizePathKey(canonical))
            }
        }

        val rootDirKeys = scanDirs
            .filter { it.isDirectory }
            .mapTo(HashSet()) { SongDuplicateMatcher.normalizePathKey(canonicalOrAbs(it).absolutePath) }

        val orphans = ArrayList<OrphanFileItem>()
        val emptyDirs = ArrayList<File>()
        val seenOrphanKeys = HashSet<String>()
        var totalCandidates = 0
        var cancelled = false

        val stack = java.util.ArrayDeque<File>()
        val visitedDirs = HashSet<String>()
        for (dir in scanDirs) {
            if (dir.isDirectory) {
                val canonical = canonicalOrAbs(dir)
                if (visitedDirs.add(SongDuplicateMatcher.normalizePathKey(canonical.absolutePath))) {
                    stack.add(canonical)
                }
            }
        }

        while (!stack.isEmpty()) {
            if (!currentCoroutineContext().isActive || cancelFlag?.get() == true) {
                cancelled = true
                break
            }

            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            val dirKey = SongDuplicateMatcher.normalizePathKey(dir.absolutePath)
            if (children.isEmpty()) {
                if (dirKey !in rootDirKeys) {
                    emptyDirs.add(dir)
                }
                continue
            }

            val siblingVideoStems = HashSet<String>()
            for (child in children) {
                if (child.isFile) {
                    val (_, ext) = TagNormalizer.splitFileExtension(child.name)
                    if (ext in TagNormalizer.VIDEO_EXTENSIONS) {
                        siblingVideoStems.add(child.nameWithoutExtension.lowercase(Locale.ROOT))
                    }
                }
            }

            for (child in children.sortedBy { it.name.lowercase(Locale.ROOT) }) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    if (child.name.lowercase(Locale.ROOT) in IGNORED_DIRS) continue
                    val isSymlink = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)
                    if (isSymlink) continue
                    val canonicalChild = canonicalOrAbs(child)
                    val childKey = SongDuplicateMatcher.normalizePathKey(canonicalChild.absolutePath)
                    if (visitedDirs.add(childKey)) {
                        stack.add(canonicalChild)
                    }
                    continue
                }
                if (!child.isFile) continue
                val lowerName = child.name.lowercase(Locale.ROOT)
                if (lowerName in IGNORED_FILES || lowerName.endsWith(".part") || lowerName.endsWith(".tmp")) continue

                val (_, ext) = TagNormalizer.splitFileExtension(child.name)
                if (ext !in normalizedExts) continue
                if (ext in TagNormalizer.STANDALONE_AUDIO_EXTENSIONS) {
                    val stemLower = child.nameWithoutExtension.lowercase(Locale.ROOT)
                    if (stemLower in siblingVideoStems || ACCOMPANIMENT_SUFFIXES.any { stemLower.endsWith(it) }) {
                        continue
                    }
                }

                totalCandidates++
                val absFile = canonicalOrAbs(child)
                val absKey = SongDuplicateMatcher.normalizePathKey(absFile.absolutePath)
                val rawKey = SongDuplicateMatcher.normalizePathKey(child.absolutePath)
                if (absKey !in indexedKeys && rawKey !in indexedKeys && seenOrphanKeys.add(absKey)) {
                    orphans.add(
                        OrphanFileItem(
                            file = absFile,
                            fileName = absFile.name,
                            extension = ext,
                            sizeBytes = absFile.length(),
                            modifiedAt = absFile.lastModified()
                        )
                    )
                }
            }

            onProgress(
                OrphanScanProgress(
                    visitedFiles = totalCandidates,
                    orphanCount = orphans.size,
                    emptyDirCount = emptyDirs.size,
                    currentDirName = dir.name.ifBlank { dir.absolutePath }
                )
            )
        }

        val sortedEmptyDirs = emptyDirs
            .distinctBy { SongDuplicateMatcher.normalizePathKey(it.absolutePath) }
            .sortedByDescending { it.absolutePath.length }

        OrphanScanReport(
            scannedDirs = scanDirs.filter { it.isDirectory },
            totalCandidateFiles = totalCandidates,
            orphans = orphans.sortedBy { it.file.absolutePath.lowercase(Locale.ROOT) },
            emptyDirs = sortedEmptyDirs,
            cancelled = cancelled
        )
    }

    suspend fun deleteEmptyDirectories(emptyDirs: List<File>): Int = withContext(Dispatchers.IO) {
        var deleted = 0
        for (dir in emptyDirs.sortedByDescending { it.absolutePath.length }) {
            if (dir.isDirectory && dir.listFiles().let { it != null && it.isEmpty() }) {
                if (runCatching { dir.delete() }.getOrDefault(false)) {
                    deleted++
                }
            }
        }
        deleted
    }

    private fun canonicalOrAbs(file: File): File =
        try { file.canonicalFile } catch (_: Exception) { file.absoluteFile }

    companion object {
        private val IGNORED_DIRS = setOf("@eadir", "\$recycle.bin", "system volume information", ".thumbnails", ".git")
        private val IGNORED_FILES = setOf("thumbs.db", "desktop.ini", ".ds_store")
        private val ACCOMPANIMENT_SUFFIXES = listOf(".accompaniment", "_伴唱", "_伴奏", ".inst", "_inst")
    }
}
