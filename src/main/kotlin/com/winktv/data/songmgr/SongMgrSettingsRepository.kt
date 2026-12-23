package com.winktv.data.songmgr

import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.executeUpdate
import com.winktv.data.db.queryList
import com.winktv.data.db.queryOne
import com.winktv.domain.songmgr.model.AddSongMode
import com.winktv.domain.songmgr.model.LanguageCodeRange
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.ParsingProfile
import com.winktv.domain.songmgr.parser.PresetParsingRules
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Modern SongMgr SQLite Key-Value 設定讀寫模組（儲存於 `songmgr_settings` 資料表）。
 */
class SongMgrSettingsRepository(
    private val database: KtvDatabase,
    private val defaultLibraryRoot: String = ""
) {
    suspend fun load(): SongMgrSettings {
        val rawMap = database.runDb { conn ->
            val rows = conn.queryList("SELECT `key`, `value` FROM `songmgr_settings`") { rs ->
                rs.getString("key") to rs.getString("value")
            }
            rows.toMap()
        }

        if (rawMap.isEmpty()) {
            return SongMgrSettings(libraryRootPath = defaultLibraryRoot.trim()).normalized()
        }

        val digits = rawMap[KEY_SONG_CODE_DIGITS]?.toIntOrNull()?.let { if (it == 6) 6 else 5 } ?: 5
        val parsedExtensions = rawMap[KEY_ALLOWED_EXTENSIONS]?.let { parseStringArray(it).toSet() }
            ?: SongMgrSettings.DEFAULT_ALLOWED_EXTENSIONS
        val libraryRoot = rawMap[KEY_LIBRARY_ROOT_PATH]?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultLibraryRoot.trim()
        val addMode = AddSongMode.fromNameOrDefault(rawMap[KEY_ADD_SONG_MODE], AddSongMode.IN_PLACE)
        val watchFolder = rawMap[KEY_WATCH_FOLDER_PATH].orEmpty()
        val folderTemplate = rawMap[KEY_TARGET_FOLDER_TEMPLATE]?.takeIf { it.isNotBlank() } ?: "{language}/{singer}"
        val fileTemplate = rawMap[KEY_TARGET_FILE_NAME_TEMPLATE]?.takeIf { it.isNotBlank() }
            ?: "{code}_{language}_{singer}_{title}"
        val openCcEnabled = rawMap[KEY_OPENCC_ENABLED]?.toBooleanStrictOrNull() ?: true
        val scriptMode = ScriptConversionMode.fromNameOrDefault(
            rawMap[KEY_SCRIPT_CONVERSION_MODE],
            ScriptConversionMode.TO_TRADITIONAL
        )
        val defaultVocal = VocalTrackSetting.fromNameOrDefault(
            rawMap[KEY_DEFAULT_VOCAL_TRACK],
            VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL
        )
        val enrichFolders = rawMap[KEY_ENRICH_FROM_PARENT_FOLDERS]?.toBooleanStrictOrNull() ?: true
        val codeRanges = rawMap[KEY_LANGUAGE_CODE_RANGES]?.let { parseCodeRanges(it, digits) }
            ?: SongMgrSettings.defaultCodeRanges(digits)

        val profileFromJson = rawMap[KEY_PARSING_RULES_JSON]?.let { rawJson ->
            runCatching { ParsingProfile.fromJson(rawJson) }.getOrNull()
        }
        val parsingRules = profileFromJson?.rules ?: PresetParsingRules.defaultRules()
        val noiseWords = profileFromJson?.noiseWords ?: TagNormalizer.DEFAULT_NOISE_WORDS
        val ffprobePath = rawMap[KEY_FFPROBE_PATH].orEmpty()
        val ffmpegPath = rawMap[KEY_FFMPEG_PATH].orEmpty()

        return SongMgrSettings(
            allowedExtensions = parsedExtensions,
            songCodeDigits = digits,
            libraryRootPath = libraryRoot,
            addSongMode = addMode,
            watchFolderPath = watchFolder,
            targetFolderTemplate = folderTemplate,
            targetFileNameTemplate = fileTemplate,
            openCcEnabled = openCcEnabled,
            scriptConversionMode = scriptMode,
            defaultVocalTrack = defaultVocal,
            enrichFromParentFolders = enrichFolders,
            languageCodeRanges = codeRanges,
            parsingRules = parsingRules,
            noiseWords = noiseWords,
            ffprobePath = ffprobePath,
            ffmpegPath = ffmpegPath
        ).normalized()
    }

    suspend fun save(settings: SongMgrSettings): SongMgrSettings {
        val clean = settings.normalized()
        val now = System.currentTimeMillis()
        val parsingJson = clean.toParsingProfile().toJson()
        val entries = listOf(
            KEY_ALLOWED_EXTENSIONS to JSONArray(clean.allowedExtensions.sorted()).toString(),
            KEY_SONG_CODE_DIGITS to clean.songCodeDigits.toString(),
            KEY_LIBRARY_ROOT_PATH to clean.libraryRootPath,
            KEY_ADD_SONG_MODE to clean.addSongMode.name,
            KEY_WATCH_FOLDER_PATH to clean.watchFolderPath,
            KEY_TARGET_FOLDER_TEMPLATE to clean.targetFolderTemplate,
            KEY_TARGET_FILE_NAME_TEMPLATE to clean.targetFileNameTemplate,
            KEY_OPENCC_ENABLED to clean.openCcEnabled.toString(),
            KEY_SCRIPT_CONVERSION_MODE to clean.scriptConversionMode.name,
            KEY_DEFAULT_VOCAL_TRACK to clean.defaultVocalTrack.name,
            KEY_ENRICH_FROM_PARENT_FOLDERS to clean.enrichFromParentFolders.toString(),
            KEY_LANGUAGE_CODE_RANGES to serializeCodeRanges(clean.languageCodeRanges),
            KEY_PARSING_RULES_JSON to parsingJson,
            KEY_FFPROBE_PATH to clean.ffprobePath,
            KEY_FFMPEG_PATH to clean.ffmpegPath
        )

        database.withTransaction {
            database.runDb(KtvDatabase.TableTopic.SETTINGS) { conn ->
                val sql = "INSERT OR REPLACE INTO `songmgr_settings` (`key`, `value`, `updatedAt`) VALUES (?, ?, ?)"
                conn.prepareStatement(sql).use { ps ->
                    for ((k, v) in entries) {
                        ps.setString(1, k)
                        ps.setString(2, v)
                        ps.setLong(3, now)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
            }
        }
        return clean
    }

    suspend fun getRaw(key: String): String? = database.runDb { conn ->
        conn.queryOne(
            "SELECT `value` FROM `songmgr_settings` WHERE `key` = ? LIMIT 1",
            { it.setString(1, key) }
        ) { rs -> rs.getString("value") }
    }

    suspend fun setRaw(key: String, value: String) {
        require(key.isNotBlank()) { "設定鍵名不可空白" }
        val now = System.currentTimeMillis()
        database.runDb(KtvDatabase.TableTopic.SETTINGS) { conn ->
            conn.executeUpdate(
                "INSERT OR REPLACE INTO `songmgr_settings` (`key`, `value`, `updatedAt`) VALUES (?, ?, ?)"
            ) { ps ->
                ps.setString(1, key)
                ps.setString(2, value)
                ps.setLong(3, now)
            }
        }
    }

    suspend fun resetToDefaults(): SongMgrSettings {
        val defaults = SongMgrSettings(libraryRootPath = defaultLibraryRoot.trim()).normalized()
        return save(defaults)
    }

    fun observeSettings(): Flow<SongMgrSettings> =
        database.observe(KtvDatabase.TableTopic.SETTINGS) { load() }

    private fun parseStringArray(raw: String): List<String> =
        runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }.getOrDefault(emptyList())

    private fun parseCodeRanges(raw: String, digits: Int): List<LanguageCodeRange> =
        runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val lang = obj.optString("language", "").trim()
                    val start = obj.optInt("startCode", 0)
                    val end = obj.optInt("endCode", 0)
                    if (lang.isNotEmpty() && start > 0 && end >= start) {
                        add(LanguageCodeRange(lang, start, end))
                    }
                }
            }.ifEmpty { SongMgrSettings.defaultCodeRanges(digits) }
        }.getOrDefault(SongMgrSettings.defaultCodeRanges(digits))

    private fun serializeCodeRanges(ranges: List<LanguageCodeRange>): String {
        val arr = JSONArray()
        for (item in ranges) {
            arr.put(
                JSONObject().apply {
                    put("language", item.language)
                    put("startCode", item.startCode)
                    put("endCode", item.endCode)
                }
            )
        }
        return arr.toString()
    }

    companion object {
        const val KEY_ALLOWED_EXTENSIONS = "allowed_extensions"
        const val KEY_SONG_CODE_DIGITS = "song_code_digits"
        const val KEY_LIBRARY_ROOT_PATH = "library_root_path"
        const val KEY_ADD_SONG_MODE = "add_song_mode"
        const val KEY_WATCH_FOLDER_PATH = "watch_folder_path"
        const val KEY_TARGET_FOLDER_TEMPLATE = "target_folder_template"
        const val KEY_TARGET_FILE_NAME_TEMPLATE = "target_file_name_template"
        const val KEY_OPENCC_ENABLED = "opencc_enabled"
        const val KEY_SCRIPT_CONVERSION_MODE = "script_conversion_mode"
        const val KEY_DEFAULT_VOCAL_TRACK = "default_vocal_track"
        const val KEY_ENRICH_FROM_PARENT_FOLDERS = "enrich_from_parent_folders"
        const val KEY_LANGUAGE_CODE_RANGES = "language_code_ranges"
        const val KEY_PARSING_RULES_JSON = "parsing_rules_json"
        const val KEY_FFPROBE_PATH = "ffprobe_path"
        const val KEY_FFMPEG_PATH = "ffmpeg_path"
    }
}
