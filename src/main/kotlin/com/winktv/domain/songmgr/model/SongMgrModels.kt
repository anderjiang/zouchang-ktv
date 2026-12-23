package com.winktv.domain.songmgr.model

import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.songmgr.parser.ParsingProfile
import com.winktv.domain.songmgr.parser.ParsingRule
import com.winktv.domain.songmgr.parser.PresetParsingRules
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import java.util.Locale

/** 加歌處理模式，決定檔案實體位置與資料庫寫入策略。 */
enum class AddSongMode(val displayLabel: String, val description: String) {
    AUTO_MOVE("自動搬移 (AutoMove)", "將檔案搬移至歌庫目錄結構並寫入資料庫"),
    AUTO_COPY("自動複製 (AutoCopy)", "複製檔案至歌庫目錄結構，保留原始檔案"),
    IN_PLACE("原地入庫 (InPlace)", "不搬移不複製，僅將原路徑寫入資料庫"),
    WATCH_FOLDER("監控資料夾 (WatchFolder)", "持續監控指定資料夾，有新檔案時自動觸發解析");

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: AddSongMode = IN_PLACE): AddSongMode =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw.trim())
            } catch (_: Exception) {
                fallback
            }
    }
}

/** 依語系分配 5 碼或 6 碼歌曲編號的區間設定。 */
data class LanguageCodeRange(
    val language: String,
    val startCode: Int,
    val endCode: Int
) {
    init {
        require(language.isNotBlank()) { "語系名稱不可空白" }
        require(startCode > 0 && endCode >= startCode) {
            "語系「$language」編號區間無效：$startCode..$endCode"
        }
    }
}

/** Modern SongMgr 系統設定模型，支援序列化至 SQLite Key-Value 設定表。 */
data class SongMgrSettings(
    val allowedExtensions: Set<String> = DEFAULT_ALLOWED_EXTENSIONS,
    val songCodeDigits: Int = 5,
    val libraryRootPath: String = "",
    val addSongMode: AddSongMode = AddSongMode.IN_PLACE,
    val watchFolderPath: String = "",
    val targetFolderTemplate: String = "{language}/{singer}",
    val targetFileNameTemplate: String = "{code}_{language}_{singer}_{title}",
    val openCcEnabled: Boolean = true,
    val scriptConversionMode: ScriptConversionMode = ScriptConversionMode.TO_TRADITIONAL,
    val defaultVocalTrack: VocalTrackSetting = VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL,
    val enrichFromParentFolders: Boolean = true,
    val languageCodeRanges: List<LanguageCodeRange> = defaultCodeRanges(5),
    val parsingRules: List<ParsingRule> = PresetParsingRules.defaultRules(),
    val noiseWords: Set<String> = TagNormalizer.DEFAULT_NOISE_WORDS,
    val ffprobePath: String = "",
    val ffmpegPath: String = ""
) {
    fun normalized(): SongMgrSettings {
        val digits = if (songCodeDigits == 6) 6 else 5
        val cleanExtensions = allowedExtensions
            .map { it.trim().trimStart('.').lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { DEFAULT_ALLOWED_EXTENSIONS }
        val cleanNoise = noiseWords.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val cleanRanges = languageCodeRanges
            .distinctBy { it.language.trim() }
            .ifEmpty { defaultCodeRanges(digits) }

        return copy(
            allowedExtensions = cleanExtensions,
            songCodeDigits = digits,
            libraryRootPath = libraryRootPath.trim(),
            watchFolderPath = watchFolderPath.trim(),
            targetFolderTemplate = targetFolderTemplate.trim().ifEmpty { "{language}/{singer}" },
            targetFileNameTemplate = targetFileNameTemplate.trim().ifEmpty { "{code}_{language}_{singer}_{title}" },
            languageCodeRanges = cleanRanges,
            noiseWords = cleanNoise,
            ffprobePath = ffprobePath.trim(),
            ffmpegPath = ffmpegPath.trim()
        )
    }

    /** 轉換為彈性檔名解析引擎使用的設定檔（受 `openCcEnabled` 開關控制）。 */
    fun toParsingProfile(): ParsingProfile {
        val clean = normalized()
        val effectiveScriptMode = if (clean.openCcEnabled) {
            clean.scriptConversionMode
        } else {
            ScriptConversionMode.NONE
        }
        return ParsingProfile(
            rules = clean.parsingRules,
            scriptConversionMode = effectiveScriptMode,
            allowedExtensions = clean.allowedExtensions,
            noiseWords = clean.noiseWords,
            defaultVocalTrack = clean.defaultVocalTrack,
            enrichFromParentFolders = clean.enrichFromParentFolders,
            songCodeDigits = clean.songCodeDigits
        )
    }

    companion object {
        val DEFAULT_ALLOWED_EXTENSIONS: Set<String> = linkedSetOf(
            "mp4", "mkv", "mpg", "avi", "dat", "vob", "ts", "wmv"
        )

        fun defaultCodeRanges(digits: Int = 5): List<LanguageCodeRange> {
            val scale = if (digits == 6) 10 else 1
            val maxEnd = if (digits == 6) 999_999 else 99_999
            return listOf(
                LanguageCodeRange("國語", 10_000 * scale, 50_000 * scale - 1),
                LanguageCodeRange("台語", 50_000 * scale, 70_000 * scale - 1),
                LanguageCodeRange("粵語", 70_000 * scale, 80_000 * scale - 1),
                LanguageCodeRange("英語", 80_000 * scale, 90_000 * scale - 1),
                LanguageCodeRange("日語", 90_000 * scale, 95_000 * scale - 1),
                LanguageCodeRange("韓語", 95_000 * scale, 97_000 * scale - 1),
                LanguageCodeRange("客語", 97_000 * scale, 98_000 * scale - 1),
                LanguageCodeRange("兒歌", 98_000 * scale, 99_000 * scale - 1),
                LanguageCodeRange("其他", 99_000 * scale, maxEnd)
            )
        }
    }
}

/** 歌庫管理核心歌曲實體。 */
data class ManagedSong(
    val id: String = "",
    val songCode: String? = null,
    val title: String,
    val singers: List<String> = emptyList(),
    val language: String? = null,
    val singerType: String? = null,
    val versionCategory: String? = null,
    val vocalTrack: VocalTrackSetting = VocalTrackSetting.UNSPECIFIED,
    val channelMapSource: ChannelMapSource = ChannelMapSource.DEFAULT,
    val filePath: String,
    val fileName: String = "",
    val fileFormat: String = "",
    val sizeBytes: Long = 0L,
    val modifiedAt: Long = 0L,
    val durationMs: Long? = null,
    val volumeOffset: Int = 0,
    val playCount: Long = 0L,
    val wordCount: Int = 0,
    val pinyinInitial: String = "",
    val bopomofoInitial: String = "",
    val available: Boolean = true,
    val parseSucceeded: Boolean = true,
    val volumeId: String = "local_songmgr",
    val accompanimentPath: String? = null,
    val lyricsPath: String? = null,
    val createdAt: Long = System.currentTimeMillis()
) {
    val singerDisplay: String
        get() = if (singers.isEmpty()) "未知" else singers.joinToString(" & ")
}

/** 歌庫管理核心歌手實體。 */
data class ManagedSinger(
    val id: String = "",
    val name: String,
    val aliases: List<String> = emptyList(),
    val type: String? = null,
    val strokeCount: Int = 0,
    val pinyinInitial: String = "",
    val bopomofoInitial: String = "",
    val songCount: Int = 0
)

enum class SongSortField {
    SONG_CODE,
    TITLE,
    CREATED_AT,
    PLAY_COUNT,
    LANGUAGE,
    FILE_FORMAT
}

enum class SingerSortField {
    STROKE_COUNT,
    NAME,
    SONG_COUNT,
    BOPOMOFO
}

/** 歌庫查詢頁一鍵異常篩選條件。 */
enum class SongAnomalyFilter(val displayLabel: String) {
    ALL("全部歌曲"),
    MISSING_METADATA("缺關鍵欄位"),
    DUPLICATE_EXACT("重複歌曲（同語系+歌手+歌名+版本）"),
    DUPLICATE_IGNORE_VERSION("重複歌曲（忽略括號與版本）"),
    DUPLICATE_SAME_TITLE("同名歌曲（同語系+歌名）"),
    DUPLICATE_SAME_FILE("同檔案重複索引"),
    MISSING_FILE("遺失實體檔");

    override fun toString(): String = displayLabel
}

/** 歌庫分頁查詢條件。 */
data class SongQueryFilter(
    val keyword: String = "",
    val songCode: String? = null,
    val language: String? = null,
    val singerName: String? = null,
    val fileFormat: String? = null,
    val versionCategory: String? = null,
    val vocalTrack: VocalTrackSetting? = null,
    val availableOnly: Boolean? = null,
    val missingMetadataOnly: Boolean = false,
    val anomalyFilter: SongAnomalyFilter = SongAnomalyFilter.ALL,
    val includeYouTube: Boolean = false,
    val sortBy: SongSortField = SongSortField.SONG_CODE,
    val ascending: Boolean = true
) {
    val effectiveAnomalyFilter: SongAnomalyFilter
        get() = when {
            anomalyFilter != SongAnomalyFilter.ALL -> anomalyFilter
            missingMetadataOnly -> SongAnomalyFilter.MISSING_METADATA
            else -> SongAnomalyFilter.ALL
        }
}

/** 分頁查詢結果包裝。 */
data class PageResult<T>(
    val items: List<T>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int
) {
    val totalPages: Int
        get() = if (totalCount <= 0 || pageSize <= 0) 0 else (totalCount + pageSize - 1) / pageSize

    val hasPrevious: Boolean
        get() = page > 1

    val hasNext: Boolean
        get() = page < totalPages
}

/** 明確區分「保持不變」與「覆寫（含設為 null 清空）」的批次修補欄位值。 */
sealed class PatchValue<out T> {
    data object Unchanged : PatchValue<Nothing>()
    data class Set<T>(val value: T) : PatchValue<T>()
}

/** 多選歌曲批次修改內容。 */
data class BatchSongPatch(
    val language: PatchValue<String?> = PatchValue.Unchanged,
    val singerType: PatchValue<String?> = PatchValue.Unchanged,
    val versionCategory: PatchValue<String?> = PatchValue.Unchanged,
    val vocalTrack: PatchValue<VocalTrackSetting> = PatchValue.Unchanged,
    val volumeOffset: PatchValue<Int> = PatchValue.Unchanged,
    val playCount: PatchValue<Long> = PatchValue.Unchanged
)

/** 批次取代根目錄路徑之乾跑（Dry Run）預覽項目。 */
data class PathReplacementPreview(
    val songId: String,
    val title: String,
    val oldPath: String,
    val newPath: String,
    val conflict: Boolean,
    val conflictReason: String? = null
)

/** 合併重複歌手前的乾跑（Dry Run）預覽摘要。 */
data class SingerMergePreview(
    val targetSinger: ManagedSinger,
    val sourceSingers: List<ManagedSinger>,
    val affectedSongCount: Int,
    val mergedAliases: List<String>
)

/** 合併重複歌手執行結果。 */
data class SingerMergeResult(
    val targetSingerId: String,
    val mergedSourceCount: Int,
    val updatedSongLinks: Int,
    val finalAliases: List<String>
)
