package com.winktv.data.storage

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

data class StorageRoot(
    val volumeId: String,
    val root: File,
    val label: String,
    val removable: Boolean,
    val mounted: Boolean
)

interface StorageVolumeProvider {
    fun mountedRoots(): List<StorageRoot>
    fun localDirectories(): List<File>
    fun importTargetDirectory(): File
    fun rootFromMediaPath(path: String?): File?
}

/**
 * Windows 儲存裝置提供者：
 * - 本機曲庫：預設 `data/Songs`、`data/Imported`，再加上使用者在設定中自訂的新增資料夾。
 * - 外接 USB 裝置：透過 Win32 `GetDriveTypeW` 偵測 `DRIVE_REMOVABLE`（隨身碟）與 `IOCTL_STORAGE_QUERY_PROPERTY` 偵測 `BusTypeUsb`（外接 SSD/HDD），
 *   並以磁碟區序號 (`GetVolumeInformationW`) 產生跨插槽／跨磁碟代號不變的穩定 `volumeId`。
 */
class WindowsStorageVolumeProvider(
    private val customLocalFoldersProvider: () -> List<String> = { emptyList() },
    private val defaultDirsProvider: () -> List<File> = { AppPaths.defaultLocalDirs() },
    private val importDirProvider: () -> File = { AppPaths.defaultImportedDir() }
) : StorageVolumeProvider {

    private interface Kernel32DriveApi : StdCallLibrary {
        fun GetDriveTypeW(lpRootPathName: String): Int
        fun GetVolumeInformationW(
            lpRootPathName: String,
            lpVolumeNameBuffer: CharArray,
            nVolumeNameSize: Int,
            lpVolumeSerialNumber: IntByReference?,
            lpMaximumComponentLength: IntByReference?,
            lpFileSystemFlags: IntByReference?,
            lpFileSystemNameBuffer: CharArray?,
            nFileSystemNameSize: Int
        ): Boolean

        fun CreateFileW(
            lpFileName: String,
            dwDesiredAccess: Int,
            dwShareMode: Int,
            lpSecurityAttributes: Pointer?,
            dwCreationDisposition: Int,
            dwFlagsAndAttributes: Int,
            hTemplateFile: Pointer?
        ): Pointer?

        fun DeviceIoControl(
            hDevice: Pointer,
            dwIoControlCode: Int,
            lpInBuffer: ByteArray,
            nInBufferSize: Int,
            lpOutBuffer: ByteArray,
            nOutBufferSize: Int,
            lpBytesReturned: IntByReference,
            lpOverlapped: Pointer?
        ): Boolean

        fun CloseHandle(hObject: Pointer): Boolean

        companion object {
            const val DRIVE_REMOVABLE = 2
            const val DRIVE_FIXED = 3
            const val FILE_SHARE_READ = 0x00000001
            const val FILE_SHARE_WRITE = 0x00000002
            const val OPEN_EXISTING = 3
            const val IOCTL_STORAGE_QUERY_PROPERTY = 0x002D1400
            val INSTANCE: Kernel32DriveApi? = runCatching {
                Native.load("kernel32", Kernel32DriveApi::class.java, W32APIOptions.DEFAULT_OPTIONS)
            }.getOrNull()
        }
    }

    private data class VolumeMeta(val label: String?, val serialNumber: Int?)

    override fun importTargetDirectory(): File = importDirProvider()

    override fun localDirectories(): List<File> {
        val dirs = LinkedHashMap<String, File>()
        for (dir in defaultDirsProvider()) {
            runCatching { if (!dir.exists()) dir.mkdirs() }
            if (dir.isDirectory && dir.canRead()) {
                dirs[canonicalKey(dir)] = canonicalFile(dir)
            }
        }
        for (raw in customLocalFoldersProvider()) {
            val dir = File(raw)
            if (dir.isDirectory && dir.canRead()) {
                dirs[canonicalKey(dir)] = canonicalFile(dir)
            }
        }
        // 移除彼此重疊的子資料夾，避免父資料夾與子資料夾重複掃描並互相覆寫 volumeId
        val sorted = dirs.entries.sortedBy { it.key.length }
        val nonNested = LinkedHashMap<String, File>()
        for ((key, file) in sorted) {
            val coveredByAncestor = nonNested.keys.any { ancestorKey ->
                key == ancestorKey || key.startsWith("$ancestorKey/")
            }
            if (!coveredByAncestor) {
                nonNested[key] = file
            }
        }
        return nonNested.values.toList()
    }

    override fun mountedRoots(): List<StorageRoot> {
        val found = LinkedHashMap<String, StorageRoot>()

        // 1. 本機專屬目錄與使用者自訂本機資料夾（各自以穩定的 local:<hash> 作為 volumeId）
        val defaultSongs = runCatching { AppPaths.defaultSongsDir() }.getOrNull()
        val defaultImported = importTargetDirectory()
        for (dir in localDirectories()) {
            val canon = canonicalFile(dir)
            val key = canonicalKey(canon)
            val label = when {
                defaultSongs != null && key == canonicalKey(defaultSongs) -> "本機歌曲資料夾 (${canon.name})"
                key == canonicalKey(defaultImported) -> "本機匯入資料夾 (${canon.name})"
                else -> "本機資料夾 (${canon.name.ifBlank { canon.absolutePath }})"
            }
            found[key] = StorageRoot(
                volumeId = "local:${stableId(key)}",
                root = canon,
                label = label,
                removable = false,
                mounted = true
            )
        }

        // 2. Windows 外接 USB 隨身碟（DRIVE_REMOVABLE）與外接 USB 硬碟／SSD（DRIVE_FIXED + BusTypeUsb）
        val systemDrive = (System.getenv("SystemDrive") ?: "C:").trimEnd('\\', '/').uppercase(Locale.ROOT)
        val appDrive = runCatching { AppPaths.applicationRootDir().canonicalPath.take(2).uppercase(Locale.ROOT) }.getOrNull()
        val roots = File.listRoots()?.toList().orEmpty()
        for (drive in roots) {
            val driveLetter = drive.absolutePath.trimEnd('\\', '/').uppercase(Locale.ROOT)
            val key = canonicalKey(drive)
            if (key in found) continue

            val driveType = driveType(drive)
            val isUsb = when (driveType) {
                Kernel32DriveApi.DRIVE_REMOVABLE -> true
                Kernel32DriveApi.DRIVE_FIXED -> {
                    val hasLocalDirHere = found.keys.any { localKey ->
                        localKey == key || localKey.startsWith("$key/")
                    }
                    driveLetter != systemDrive &&
                        driveLetter != appDrive &&
                        !hasLocalDirHere &&
                        isUsbStorageBus(driveLetter)
                }
                else -> false
            }
            if (!isUsb) continue
            if (!drive.isDirectory || !drive.canRead()) continue

            val meta = queryVolumeMetadata(drive)
            val label = meta.label?.let { "$it ($driveLetter)" } ?: "USB ($driveLetter)"
            found[key] = StorageRoot(
                volumeId = buildUsbVolumeId(driveLetter, meta.serialNumber),
                root = drive,
                label = label,
                removable = true,
                mounted = true
            )
        }

        return found.values.toList()
    }

    override fun rootFromMediaPath(path: String?): File? {
        if (path.isNullOrBlank()) return null
        val incoming = canonicalKey(File(path))
        return mountedRoots()
            .map { it.root }
            .filter { root ->
                val r = canonicalKey(root)
                incoming == r || incoming.startsWith("$r/") || r.startsWith("$incoming/")
            }
            .maxByOrNull { it.absolutePath.length }
    }

    private fun driveType(drive: File): Int {
        val api = Kernel32DriveApi.INSTANCE ?: return 0
        val rootPath = drive.absolutePath.let { if (it.endsWith("\\")) it else "$it\\" }
        return runCatching { api.GetDriveTypeW(rootPath) }.getOrDefault(0)
    }

    private fun queryVolumeMetadata(drive: File): VolumeMeta {
        val api = Kernel32DriveApi.INSTANCE ?: return VolumeMeta(null, null)
        val rootPath = drive.absolutePath.let { if (it.endsWith("\\")) it else "$it\\" }
        val nameBuf = CharArray(261)
        val serialRef = IntByReference()
        val ok = runCatching {
            api.GetVolumeInformationW(rootPath, nameBuf, nameBuf.size, serialRef, null, null, null, 0)
        }.getOrDefault(false)
        if (!ok) return VolumeMeta(null, null)
        val nullIdx = nameBuf.indexOf('\u0000')
        val label = (if (nullIdx >= 0) String(nameBuf, 0, nullIdx) else String(nameBuf)).trim().ifEmpty { null }
        return VolumeMeta(label = label, serialNumber = serialRef.value)
    }

    private fun isUsbStorageBus(driveLetter: String): Boolean {
        val api = Kernel32DriveApi.INSTANCE ?: return false
        if (driveLetter.length < 2 || driveLetter[1] != ':') return false
        val devicePath = "\\\\.\\${driveLetter.take(2)}"
        val handle = runCatching {
            api.CreateFileW(
                devicePath,
                0,
                Kernel32DriveApi.FILE_SHARE_READ or Kernel32DriveApi.FILE_SHARE_WRITE,
                null,
                Kernel32DriveApi.OPEN_EXISTING,
                0,
                null
            )
        }.getOrNull() ?: return false
        if (Pointer.nativeValue(handle) == -1L || Pointer.nativeValue(handle) == 0L) return false
        return try {
            val query = ByteArray(12)
            val outBuf = ByteArray(1024)
            val bytesReturned = IntByReference()
            val ok = api.DeviceIoControl(
                handle,
                Kernel32DriveApi.IOCTL_STORAGE_QUERY_PROPERTY,
                query,
                query.size,
                outBuf,
                outBuf.size,
                bytesReturned,
                null
            )
            ok && isUsbBusDescriptor(outBuf, bytesReturned.value)
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { api.CloseHandle(handle) }
        }
    }

    private fun canonicalFile(file: File): File = try {
        file.canonicalFile
    } catch (_: Exception) {
        file.absoluteFile
    }

    private fun canonicalKey(file: File): String =
        canonicalFile(file).absolutePath.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)

    companion object {
        internal const val BUS_TYPE_USB = 7

        internal fun isUsbBusDescriptor(buffer: ByteArray, bytesReturned: Int): Boolean {
            if (bytesReturned < 32 || buffer.size < 32) return false
            val busType = ByteBuffer.wrap(buffer, 28, 4).order(ByteOrder.LITTLE_ENDIAN).int
            return busType == BUS_TYPE_USB
        }

        internal fun buildUsbVolumeId(driveLetter: String, volumeSerial: Int?): String {
            if (volumeSerial != null && volumeSerial != 0) {
                return "usb:sn_${"%08x".format(volumeSerial)}"
            }
            return "usb:${stableId(driveLetter.trimEnd('\\', '/').uppercase(Locale.ROOT))}"
        }

        private fun stableId(key: String): String =
            MessageDigest.getInstance("SHA-1")
                .digest(key.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
    }
}
