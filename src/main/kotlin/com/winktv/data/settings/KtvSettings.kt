package com.winktv.data.settings

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.PlaybackMode
import com.winktv.domain.player.VocalMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class VolumeStartupStrategy {
    REMEMBER_LAST,
    SAFE_DEFAULT_80
}

enum class PublicPlaybackSource {
    POPULAR,
    FAVORITES,
    ALL_SONGS
}

/**
 * 所有 Windows KTV 系統設定的單一來源與純 JSON 持久化模型（便於跨語言相容）：
 * 保留原 Android 版欄位語意，並擴充 Windows 多資料夾、雙螢幕、音效裝置與 YouTube 畫質設定。
 */
data class KtvSettingsSnapshot(
    val localLibraryFolders: List<String> = emptyList(),
    val excludedPaths: Set<String> = emptySet(),
    val reservedSpaceMb: Long = 512L,
    val removeUnavailableFromQueue: Boolean = false,
    val removeUnmountedFromQueue: Boolean = false,
    val playbackMode: PlaybackMode = PlaybackMode.SEQUENCE,
    val idleFullscreenSeconds: Int = 0,
    val showSongInfoOnOsd: Boolean = true,
    val publicPlaybackEnabled: Boolean = false,
    val publicPlaybackSource: PublicPlaybackSource = PublicPlaybackSource.POPULAR,
    val publicPlaybackVocalMode: VocalMode = VocalMode.ORIGINAL,
    val defaultVocalMode: VocalMode = VocalMode.ACCOMPANIMENT,
    val defaultChannelMap: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
    val autoDetectChannelMap: Boolean = true,
    val resetKeyOnTrackChange: Boolean = true,
    val resetVocalOnTrackChange: Boolean = false,
    val volumeStartupStrategy: VolumeStartupStrategy = VolumeStartupStrategy.REMEMBER_LAST,
    val maxAppVolume: Int = 100,
    val lastAppVolume: Int = 100,
    val serverPort: Int = DEFAULT_PORT,
    val lanPin: String = "",
    val dualScreenEnabled: Boolean = false,
    val stageMonitorId: String = "",
    val audioDevice: String = "auto",
    val youtubeMaxHeight: Int = 1080
) {
    fun normalized(): KtvSettingsSnapshot {
        val cleanMaxVol = maxAppVolume.coerceIn(30, 100)
        return copy(
            localLibraryFolders = localLibraryFolders.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            excludedPaths = excludedPaths.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            reservedSpaceMb = reservedSpaceMb.coerceIn(128L, 8192L),
            idleFullscreenSeconds = idleFullscreenSeconds.coerceIn(0, 300),
            maxAppVolume = cleanMaxVol,
            lastAppVolume = lastAppVolume.coerceIn(0, cleanMaxVol),
            serverPort = serverPort.coerceIn(1024, 65535),
            lanPin = lanPin.trim(),
            stageMonitorId = stageMonitorId.trim(),
            audioDevice = audioDevice.trim().ifEmpty { "auto" },
            youtubeMaxHeight = youtubeMaxHeight.coerceIn(360, 2160)
        )
    }

    companion object {
        const val DEFAULT_PORT = 8765

        fun resolveSavedLastAppVolume(
            snapshotLastVolume: Int,
            newMaxVolume: Int,
            liveStoredVolume: Int?
        ): Int {
            val safeMax = newMaxVolume.coerceIn(30, 100)
            val base = liveStoredVolume ?: snapshotLastVolume
            return base.coerceIn(0, safeMax)
        }
    }
}

class KtvSettingsStore(private val file: File) {
    private val lock = Any()

    @Volatile
    private var cachedSnapshot: KtvSettingsSnapshot? = null
    private var cachedLastModified: Long = -1L
    private var cachedLength: Long = -1L
    private var backedUpCorruptFile: Boolean = false

    fun load(): KtvSettingsSnapshot = synchronized(lock) {
        if (!file.isFile) {
            cachedSnapshot = KtvSettingsSnapshot()
            cachedLastModified = -1L
            cachedLength = -1L
            return@synchronized cachedSnapshot!!
        }
        val lm = file.lastModified()
        val len = file.length()
        cachedSnapshot?.let { cached ->
            if (lm == cachedLastModified && len == cachedLength) {
                return@synchronized cached
            }
        }
        return@synchronized try {
            val raw = file.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) {
                val emptySnap = cachedSnapshot ?: KtvSettingsSnapshot()
                cachedSnapshot = emptySnap
                cachedLastModified = lm
                cachedLength = len
                return@synchronized emptySnap
            }
            val json = JSONObject(raw)
            val maxVol = json.optInt("maxAppVolume", 100).coerceIn(30, 100)
            val parsed = KtvSettingsSnapshot(
                localLibraryFolders = jsonArrayToList(json.optJSONArray("localLibraryFolders")),
                excludedPaths = jsonArrayToList(json.optJSONArray("excludedPaths")).toSet(),
                reservedSpaceMb = json.optLong("reservedSpaceMb", 512L),
                removeUnavailableFromQueue = json.optBoolean("removeUnavailableFromQueue", false),
                removeUnmountedFromQueue = json.optBoolean("removeUnmountedFromQueue", false),
                playbackMode = parseEnum(json.optString("playbackMode", ""), PlaybackMode.SEQUENCE),
                idleFullscreenSeconds = json.optInt("idleFullscreenSeconds", 0),
                showSongInfoOnOsd = json.optBoolean("showSongInfoOnOsd", true),
                publicPlaybackEnabled = json.optBoolean("publicPlaybackEnabled", false),
                publicPlaybackSource = parseEnum(json.optString("publicPlaybackSource", ""), PublicPlaybackSource.POPULAR),
                publicPlaybackVocalMode = parseEnum(json.optString("publicPlaybackVocalMode", ""), VocalMode.ORIGINAL),
                defaultVocalMode = parseEnum(json.optString("defaultVocalMode", ""), VocalMode.ACCOMPANIMENT),
                defaultChannelMap = parseEnum(json.optString("defaultChannelMap", ""), ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL),
                autoDetectChannelMap = json.optBoolean("autoDetectChannelMap", true),
                resetKeyOnTrackChange = json.optBoolean("resetKeyOnTrackChange", true),
                resetVocalOnTrackChange = json.optBoolean("resetVocalOnTrackChange", false),
                volumeStartupStrategy = parseEnum(json.optString("volumeStartupStrategy", ""), VolumeStartupStrategy.REMEMBER_LAST),
                maxAppVolume = maxVol,
                lastAppVolume = json.optInt("lastAppVolume", 100).coerceIn(0, maxVol),
                serverPort = json.optInt("serverPort", KtvSettingsSnapshot.DEFAULT_PORT),
                lanPin = json.optString("lanPin", ""),
                dualScreenEnabled = json.optBoolean("dualScreenEnabled", false),
                stageMonitorId = json.optString("stageMonitorId", ""),
                audioDevice = json.optString("audioDevice", "auto"),
                youtubeMaxHeight = json.optInt("youtubeMaxHeight", 1080)
            ).normalized()
            cachedSnapshot = parsed
            cachedLastModified = lm
            cachedLength = len
            backedUpCorruptFile = false
            parsed
        } catch (_: Exception) {
            cachedSnapshot?.let { return@synchronized it }
            backupCorruptFileOnce()
            KtvSettingsSnapshot()
        }
    }

    fun save(snapshot: KtvSettingsSnapshot, preserveLiveAppVolume: Boolean = true) {
        synchronized(lock) {
            val clean = snapshot.normalized()
            require(clean.lanPin.isEmpty() || clean.lanPin.matches(Regex("^[0-9]{4}$"))) {
                "PIN 必須為 4 位數字或留空關閉"
            }
            val liveStoredVol = if (preserveLiveAppVolume) {
                cachedSnapshot?.lastAppVolume ?: if (file.isFile) {
                    runCatching {
                        val existing = JSONObject(file.readText(StandardCharsets.UTF_8))
                        if (existing.has("lastAppVolume")) existing.getInt("lastAppVolume") else null
                    }.getOrNull()
                } else null
            } else {
                null
            }
            val effectiveLastVol = KtvSettingsSnapshot.resolveSavedLastAppVolume(
                snapshotLastVolume = clean.lastAppVolume,
                newMaxVolume = clean.maxAppVolume,
                liveStoredVolume = liveStoredVol
            )
            val finalSnapshot = clean.copy(lastAppVolume = effectiveLastVol)
            writeJsonAtomically(finalSnapshot)
        }
    }

    fun saveLastAppVolume(volume: Int) {
        synchronized(lock) {
            val current = load()
            val clamped = volume.coerceIn(0, current.maxAppVolume)
            if (current.lastAppVolume == clamped && file.isFile) return
            writeJsonAtomically(current.copy(lastAppVolume = clamped))
        }
    }

    fun saveLanPin(pin: String?) {
        val clean = pin?.trim().orEmpty()
        require(clean.isEmpty() || clean.matches(Regex("^[0-9]{4}$"))) { "PIN 必須為 4 位數字" }
        synchronized(lock) {
            val current = load()
            writeJsonAtomically(current.copy(lanPin = clean))
        }
    }

    private fun backupCorruptFileOnce() {
        if (backedUpCorruptFile || !file.isFile || file.length() == 0L) return
        backedUpCorruptFile = true
        runCatching {
            val backup = File(file.parentFile, "${file.name}.corrupt.${System.currentTimeMillis()}")
            Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeJsonAtomically(snapshot: KtvSettingsSnapshot) {
        file.parentFile?.mkdirs()
        val json = JSONObject().apply {
            put("localLibraryFolders", JSONArray(snapshot.localLibraryFolders))
            put("excludedPaths", JSONArray(snapshot.excludedPaths.sorted()))
            put("reservedSpaceMb", snapshot.reservedSpaceMb)
            put("removeUnavailableFromQueue", snapshot.removeUnavailableFromQueue)
            put("removeUnmountedFromQueue", snapshot.removeUnmountedFromQueue)
            put("playbackMode", snapshot.playbackMode.name)
            put("idleFullscreenSeconds", snapshot.idleFullscreenSeconds)
            put("showSongInfoOnOsd", snapshot.showSongInfoOnOsd)
            put("publicPlaybackEnabled", snapshot.publicPlaybackEnabled)
            put("publicPlaybackSource", snapshot.publicPlaybackSource.name)
            put("publicPlaybackVocalMode", snapshot.publicPlaybackVocalMode.name)
            put("defaultVocalMode", snapshot.defaultVocalMode.name)
            put("defaultChannelMap", snapshot.defaultChannelMap.name)
            put("autoDetectChannelMap", snapshot.autoDetectChannelMap)
            put("resetKeyOnTrackChange", snapshot.resetKeyOnTrackChange)
            put("resetVocalOnTrackChange", snapshot.resetVocalOnTrackChange)
            put("volumeStartupStrategy", snapshot.volumeStartupStrategy.name)
            put("maxAppVolume", snapshot.maxAppVolume)
            put("lastAppVolume", snapshot.lastAppVolume)
            put("serverPort", snapshot.serverPort)
            put("lanPin", snapshot.lanPin)
            put("dualScreenEnabled", snapshot.dualScreenEnabled)
            put("stageMonitorId", snapshot.stageMonitorId)
            put("audioDevice", snapshot.audioDevice)
            put("youtubeMaxHeight", snapshot.youtubeMaxHeight)
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.toString(2), StandardCharsets.UTF_8)
        runCatching {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        cachedSnapshot = snapshot
        cachedLastModified = file.lastModified()
        cachedLength = file.length()
        backedUpCorruptFile = false
    }

    private fun jsonArrayToList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) add(item)
            }
        }
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T =
        try {
            if (raw.isNullOrBlank()) fallback else enumValueOf<T>(raw)
        } catch (_: Exception) {
            fallback
        }
}
