package com.winktv.services.songmgr

import com.winktv.data.db.KtvDatabase
import com.winktv.data.songmgr.SongMgrSettingsRepository
import com.winktv.data.songmgr.SongMgrSingerRepository
import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.LanguageCodeRange
import com.winktv.domain.songmgr.model.ManagedSinger
import com.winktv.domain.songmgr.model.ManagedSong
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.model.SongQueryFilter
import com.winktv.domain.songmgr.parser.ParsingProfile
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

data class BackupExportSummary(
    val outputFile: File,
    val songCount: Int,
    val singerCount: Int,
    val exportedAt: Long
)

data class BackupInspectResult(
    val schemaVersion: Int,
    val exportedAt: Long,
    val songCount: Int,
    val singerCount: Int,
    val hasSettings: Boolean
)

data class BackupRestoreResult(
    val restoredSongs: Int,
    val skippedExistingSongs: Int,
    val restoredSingers: Int,
    val restoredSettings: Boolean
)

/**
 * Phase 3 — 歌庫轉移與備份服務：
 * 支援完整資料庫 JSON 備份／安全還原（保留所有編號、自訂分類、聲道與音量微調），
 * 以及與台灣 Windows Excel 相容的 UTF-8 BOM CSV 清冊匯出。
 */
class LibraryBackupExportService(
    private val songRepo: SongMgrSongRepository,
    private val singerRepo: SongMgrSingerRepository,
    private val settingsRepo: SongMgrSettingsRepository,
    private val database: KtvDatabase? = null
) {
    suspend fun exportLibraryToJson(outputFile: File): BackupExportSummary = withContext(Dispatchers.IO) {
        val exportedAt = System.currentTimeMillis()
        val (settings, allSongs, allSingers) = if (database != null) {
            database.withReadTransaction {
                Triple(
                    settingsRepo.load(),
                    loadAllSongs(SongQueryFilter(includeYouTube = false)),
                    loadAllSingers()
                )
            }
        } else {
            Triple(
                settingsRepo.load(),
                loadAllSongs(SongQueryFilter(includeYouTube = false)),
                loadAllSingers()
            )
        }

        val root = JSONObject().apply {
            put("schemaVersion", BACKUP_SCHEMA_VERSION)
            put("exportedAt", exportedAt)
            put("settings", serializeSettings(settings))

            val singersArr = JSONArray()
            for (singer in allSingers) {
                singersArr.put(
                    JSONObject().apply {
                        put("id", singer.id)
                        put("name", singer.name)
                        put("aliases", JSONArray(singer.aliases))
                        put("type", singer.type ?: JSONObject.NULL)
                        put("strokeCount", singer.strokeCount)
                        put("pinyinInitial", singer.pinyinInitial)
                        put("bopomofoInitial", singer.bopomofoInitial)
                    }
                )
            }
            put("singers", singersArr)

            val songsArr = JSONArray()
            for (song in allSongs) {
                songsArr.put(
                    JSONObject().apply {
                        put("id", song.id)
                        put("songCode", song.songCode ?: JSONObject.NULL)
                        put("title", song.title)
                        put("singers", JSONArray(song.singers))
                        put("language", song.language ?: JSONObject.NULL)
                        put("singerType", song.singerType ?: JSONObject.NULL)
                        put("versionCategory", song.versionCategory ?: JSONObject.NULL)
                        put("vocalTrack", song.vocalTrack.name)
                        put("vocalTrackCode", song.vocalTrack.code)
                        put("channelMapSource", song.channelMapSource.name)
                        put("filePath", song.filePath)
                        put("fileName", song.fileName)
                        put("fileFormat", song.fileFormat)
                        put("sizeBytes", song.sizeBytes)
                        put("modifiedAt", song.modifiedAt)
                        put("durationMs", song.durationMs ?: JSONObject.NULL)
                        put("volumeOffset", song.volumeOffset)
                        put("playCount", song.playCount)
                        put("wordCount", song.wordCount)
                        put("pinyinInitial", song.pinyinInitial)
                        put("bopomofoInitial", song.bopomofoInitial)
                        put("available", song.available)
                        put("parseSucceeded", song.parseSucceeded)
                        put("volumeId", song.volumeId)
                        put("accompanimentPath", song.accompanimentPath ?: JSONObject.NULL)
                        put("lyricsPath", song.lyricsPath ?: JSONObject.NULL)
                        put("createdAt", song.createdAt)
                    }
                )
            }
            put("songs", songsArr)
        }

        CsvExportSupport.writeTextAtomically(outputFile, root.toString(2))

        BackupExportSummary(
            outputFile = outputFile,
            songCount = allSongs.size,
            singerCount = allSingers.size,
            exportedAt = exportedAt
        )
    }

    suspend fun exportSongsToCsv(
        outputFile: File,
        filter: SongQueryFilter = SongQueryFilter()
    ): BackupExportSummary = withContext(Dispatchers.IO) {
        val exportedAt = System.currentTimeMillis()
        val songs = loadAllSongs(filter)

        val content = buildString {
            append('\uFEFF')
            appendLine("編號,歌名,歌手,語系,歌手類別,分類/版本,伴唱聲道,副檔名,音量微調,點播次數,時長(秒),檔案路徑")
            for (s in songs) {
                val durationSec = s.durationMs?.let { String.format(Locale.ROOT, "%.1f", it / 1000.0) }.orEmpty()
                append(csvCell(s.songCode.orEmpty())).append(',')
                append(csvCell(s.title)).append(',')
                append(csvCell(s.singerDisplay)).append(',')
                append(csvCell(s.language.orEmpty())).append(',')
                append(csvCell(s.singerType.orEmpty())).append(',')
                append(csvCell(s.versionCategory.orEmpty())).append(',')
                append(csvCell(s.vocalTrack.displayLabel)).append(',')
                append(csvCell(s.fileFormat)).append(',')
                append(csvCell(s.volumeOffset.toString())).append(',')
                append(csvCell(s.playCount.toString())).append(',')
                append(csvCell(durationSec)).append(',')
                appendLine(csvCell(s.filePath))
            }
        }

        CsvExportSupport.writeTextAtomically(outputFile, content)

        BackupExportSummary(
            outputFile = outputFile,
            songCount = songs.size,
            singerCount = 0,
            exportedAt = exportedAt
        )
    }

    fun inspectJsonBackup(backupFile: File): BackupInspectResult {
        require(backupFile.isFile) { "找不到備份檔案：${backupFile.absolutePath}" }
        val json = JSONObject(backupFile.readText(StandardCharsets.UTF_8))
        val schemaVersion = json.optInt("schemaVersion", 0)
        val exportedAt = json.optLong("exportedAt", 0L)
        val songsArr = json.optJSONArray("songs") ?: JSONArray()
        val singersArr = json.optJSONArray("singers") ?: JSONArray()
        return BackupInspectResult(
            schemaVersion = schemaVersion,
            exportedAt = exportedAt,
            songCount = songsArr.length(),
            singerCount = singersArr.length(),
            hasSettings = json.optJSONObject("settings") != null
        )
    }

    suspend fun restoreFromJson(
        backupFile: File,
        overwriteExistingPaths: Boolean = false,
        restoreSettings: Boolean = false
    ): BackupRestoreResult = withContext(Dispatchers.IO) {
        require(backupFile.isFile) { "找不到備份檔案：${backupFile.absolutePath}" }
        val json = JSONObject(backupFile.readText(StandardCharsets.UTF_8))
        val localSettings = settingsRepo.load()

        songRepo.db.withTransaction {
            var settingsRestored = false
            if (restoreSettings) {
                json.optJSONObject("settings")?.let { sObj ->
                    settingsRepo.save(deserializeSettings(sObj, preserveToolPathsFrom = localSettings))
                    settingsRestored = true
                }
            }

            var restoredSingers = 0
            val singersArr = json.optJSONArray("singers") ?: JSONArray()
            for (i in 0 until singersArr.length()) {
                val obj = singersArr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val aliases = jsonArrayToList(obj.optJSONArray("aliases"))
                val existing = singerRepo.findByName(name)
                val mergedAliases = if (existing != null) {
                    (existing.aliases + aliases).distinct()
                } else {
                    aliases
                }
                val singer = ManagedSinger(
                    id = existing?.id ?: obj.optString("id", ""),
                    name = name,
                    aliases = mergedAliases,
                    type = optNullableString(obj, "type") ?: existing?.type,
                    strokeCount = obj.optInt("strokeCount", existing?.strokeCount ?: 0),
                    pinyinInitial = obj.optString("pinyinInitial", existing?.pinyinInitial.orEmpty()),
                    bopomofoInitial = obj.optString("bopomofoInitial", existing?.bopomofoInitial.orEmpty())
                )
                singerRepo.upsert(singer)
                restoredSingers++
            }

            var restoredSongs = 0
            var skippedSongs = 0
            val songsArr = json.optJSONArray("songs") ?: JSONArray()
            for (i in 0 until songsArr.length()) {
                val obj = songsArr.optJSONObject(i) ?: continue
                val filePath = obj.optString("filePath", "").trim()
                val title = obj.optString("title", "").trim()
                if (filePath.isEmpty() || title.isEmpty()) continue

                val existingByPath = songRepo.findByPath(filePath)
                if (existingByPath != null && !overwriteExistingPaths) {
                    skippedSongs++
                    continue
                }

                val rawId = obj.optString("id", "").trim()
                val resolvedId = if (existingByPath != null) {
                    existingByPath.id
                } else if (rawId.isNotEmpty()) {
                    val existingById = songRepo.findById(rawId)
                    if (existingById != null && !overwriteExistingPaths) {
                        if (existingById.filePath.equals(filePath, ignoreCase = true)) {
                            skippedSongs++
                            continue
                        }
                        // 不同路徑卻撞到同一 id，且未允許覆蓋：改以新路徑雜湊重新配置 id，防止覆寫既有歌曲
                        ""
                    } else {
                        rawId
                    }
                } else {
                    ""
                }

                val vocalTrack = if (obj.has("vocalTrack")) {
                    VocalTrackSetting.fromNameOrDefault(obj.optString("vocalTrack", ""))
                } else {
                    VocalTrackSetting.fromCode(obj.optInt("vocalTrackCode", 0))
                }

                val song = ManagedSong(
                    id = resolvedId,
                    songCode = optNullableString(obj, "songCode"),
                    title = title,
                    singers = jsonArrayToList(obj.optJSONArray("singers")),
                    language = optNullableString(obj, "language"),
                    singerType = optNullableString(obj, "singerType"),
                    versionCategory = optNullableString(obj, "versionCategory"),
                    vocalTrack = vocalTrack,
                    channelMapSource = ChannelMapSource.fromNameOrDefault(obj.optString("channelMapSource", "")),
                    filePath = filePath,
                    fileName = obj.optString("fileName", ""),
                    fileFormat = obj.optString("fileFormat", ""),
                    sizeBytes = obj.optLong("sizeBytes", 0L),
                    modifiedAt = obj.optLong("modifiedAt", 0L),
                    durationMs = if (obj.isNull("durationMs")) null else obj.optLong("durationMs").takeIf { it > 0L },
                    volumeOffset = obj.optInt("volumeOffset", 0),
                    playCount = obj.optLong("playCount", 0L),
                    wordCount = obj.optInt("wordCount", 0),
                    pinyinInitial = obj.optString("pinyinInitial", ""),
                    bopomofoInitial = obj.optString("bopomofoInitial", ""),
                    available = obj.optBoolean("available", true),
                    parseSucceeded = obj.optBoolean("parseSucceeded", true),
                    volumeId = obj.optString("volumeId", "local_songmgr"),
                    accompanimentPath = optNullableString(obj, "accompanimentPath"),
                    lyricsPath = optNullableString(obj, "lyricsPath"),
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                )
                songRepo.upsert(song, updatePlayCountOnConflict = true)
                restoredSongs++
            }

            BackupRestoreResult(
                restoredSongs = restoredSongs,
                skippedExistingSongs = skippedSongs,
                restoredSingers = restoredSingers,
                restoredSettings = settingsRestored
            )
        }
    }

    private suspend fun loadAllSongs(filter: SongQueryFilter): List<ManagedSong> {
        val all = ArrayList<ManagedSong>()
        var page = 1
        while (true) {
            val res = songRepo.queryPage(filter = filter, page = page, pageSize = 500)
            all.addAll(res.items)
            if (!res.hasNext || res.items.isEmpty()) break
            page++
        }
        return all
    }

    private suspend fun loadAllSingers(): List<ManagedSinger> {
        val all = ArrayList<ManagedSinger>()
        var page = 1
        while (true) {
            val res = singerRepo.queryPage(page = page, pageSize = 500)
            all.addAll(res.items)
            if (!res.hasNext || res.items.isEmpty()) break
            page++
        }
        return all
    }

    private fun serializeSettings(s: SongMgrSettings): JSONObject = JSONObject().apply {
        put("allowedExtensions", JSONArray(s.allowedExtensions.sorted()))
        put("songCodeDigits", s.songCodeDigits)
        put("libraryRootPath", s.libraryRootPath)
        put("addSongMode", s.addSongMode.name)
        put("watchFolderPath", s.watchFolderPath)
        put("targetFolderTemplate", s.targetFolderTemplate)
        put("targetFileNameTemplate", s.targetFileNameTemplate)
        put("openCcEnabled", s.openCcEnabled)
        put("scriptConversionMode", s.scriptConversionMode.name)
        put("defaultVocalTrack", s.defaultVocalTrack.name)
        put("enrichFromParentFolders", s.enrichFromParentFolders)
        put("ffprobePath", s.ffprobePath)
        put("ffmpegPath", s.ffmpegPath)
        val ranges = JSONArray()
        for (r in s.languageCodeRanges) {
            ranges.put(
                JSONObject().apply {
                    put("language", r.language)
                    put("startCode", r.startCode)
                    put("endCode", r.endCode)
                }
            )
        }
        put("languageCodeRanges", ranges)
        put("parsingProfileJson", s.toParsingProfile().toJson())
    }

    private fun deserializeSettings(obj: JSONObject, preserveToolPathsFrom: SongMgrSettings): SongMgrSettings {
        val digits = if (obj.optInt("songCodeDigits", 5) == 6) 6 else 5
        val exts = jsonArrayToList(obj.optJSONArray("allowedExtensions")).toSet()
            .ifEmpty { SongMgrSettings.DEFAULT_ALLOWED_EXTENSIONS }
        val profile = obj.optString("parsingProfileJson", "")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { ParsingProfile.fromJson(it) }.getOrNull() }
        val rangesArr = obj.optJSONArray("languageCodeRanges")
        val ranges = if (rangesArr != null) {
            buildList {
                for (i in 0 until rangesArr.length()) {
                    val item = rangesArr.optJSONObject(i) ?: continue
                    val lang = item.optString("language", "").trim()
                    val start = item.optInt("startCode", 0)
                    val end = item.optInt("endCode", 0)
                    if (lang.isNotEmpty() && start > 0 && end >= start) {
                        add(LanguageCodeRange(lang, start, end))
                    }
                }
            }.ifEmpty { SongMgrSettings.defaultCodeRanges(digits) }
        } else {
            SongMgrSettings.defaultCodeRanges(digits)
        }

        return SongMgrSettings(
            allowedExtensions = exts,
            songCodeDigits = digits,
            libraryRootPath = obj.optString("libraryRootPath", ""),
            addSongMode = AddSongMode.fromNameOrDefault(obj.optString("addSongMode", "")),
            watchFolderPath = obj.optString("watchFolderPath", ""),
            targetFolderTemplate = obj.optString("targetFolderTemplate", "{language}/{singer}"),
            targetFileNameTemplate = obj.optString("targetFileNameTemplate", "{code}_{language}_{singer}_{title}"),
            openCcEnabled = obj.optBoolean("openCcEnabled", true),
            scriptConversionMode = ScriptConversionMode.fromNameOrDefault(obj.optString("scriptConversionMode", "")),
            defaultVocalTrack = VocalTrackSetting.fromNameOrDefault(
                obj.optString("defaultVocalTrack", ""),
                VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL
            ),
            enrichFromParentFolders = obj.optBoolean("enrichFromParentFolders", true),
            languageCodeRanges = ranges,
            parsingRules = profile?.rules ?: SongMgrSettings().parsingRules,
            noiseWords = profile?.noiseWords ?: SongMgrSettings().noiseWords,
            // 安全性防護：不從外部 JSON 備份還原任意外部執行檔路徑，保留本機設定
            ffprobePath = preserveToolPathsFrom.ffprobePath,
            ffmpegPath = preserveToolPathsFrom.ffmpegPath
        ).normalized()
    }

    private fun optNullableString(obj: JSONObject, key: String): String? =
        if (!obj.has(key) || obj.isNull(key)) null else obj.optString(key, "").trim().ifEmpty { null }

    private fun jsonArrayToList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "").trim()
                if (v.isNotEmpty()) add(v)
            }
        }
    }

    private fun csvCell(raw: String): String = CsvExportSupport.formatCsvCell(raw)

    companion object {
        const val BACKUP_SCHEMA_VERSION = 1
    }
}
