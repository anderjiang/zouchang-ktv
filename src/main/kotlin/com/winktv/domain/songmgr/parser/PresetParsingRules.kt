package com.winktv.domain.songmgr.parser

/** 快速歌庫來源預設集，對應不同常見 KTV 歌庫整理習慣。 */
enum class PresetPack(val displayLabel: String, val description: String) {
    DEFAULT_MIXED(
        "綜合通用歌庫（推薦）",
        "同時支援多欄標準格式、編號前綴、歌手 - 歌名與資料夾階層，依最精確格式優先比對。"
    ),
    TITLE_FIRST(
        "歌名在前格式（歌名 - 歌手）",
        "優先以「歌名 - 歌手」解析雙欄連字號檔名，適合個人下載或歐美日韓歌名在前的歌庫。"
    ),
    FOLDER_STRUCTURED(
        "資料夾階層優先（語系/歌手/歌名）",
        "優先依據資料夾結構（語系/類別/歌手/歌名）解析，適合檔名僅有歌名的整理型歌庫。"
    )
}

/** 內建台灣／華語圈常見 KTV 歌庫命名預設規則庫。 */
object PresetParsingRules {

    fun defaultRules(): List<ParsingRule> = listOf(
        ParsingRule(
            id = "preset_bracket_full",
            name = "方括號四欄（[語系][類別][歌手][歌名]）",
            description = "例如：[國語][男][周杰倫][晴天].mp4",
            pattern = "[{language}][{singer_type}][{singer}][{title}]",
            priority = 10,
            stripBracketsBeforeMatch = false
        ),
        ParsingRule(
            id = "preset_code_lang_type_singer_title_u",
            name = "編號_語系_類別_歌手_歌名（底線分隔）",
            description = "例如：10023_國_男_周杰倫_晴天.mpg",
            pattern = "{code}_{language}_{singer_type}_{singer}_{title}",
            priority = 20
        ),
        ParsingRule(
            id = "preset_code_lang_type_singer_title_d",
            name = "編號-語系-類別-歌手-歌名（連字號分隔）",
            description = "例如：10023-國語-男歌手-周杰倫-晴天.mkv",
            pattern = "{code}-{language}-{singer_type}-{singer}-{title}",
            priority = 21
        ),
        ParsingRule(
            id = "preset_lang_type_singer_title_u",
            name = "語系_類別_歌手_歌名（底線分隔）",
            description = "例如：國語_男_周杰倫_晴天.mp4",
            pattern = "{language}_{singer_type}_{singer}_{title}",
            priority = 30
        ),
        ParsingRule(
            id = "preset_lang_type_singer_title_d",
            name = "語系-類別-歌手-歌名（連字號分隔）",
            description = "例如：台語-女-江蕙-家後.dat",
            pattern = "{language}-{singer_type}-{singer}-{title}",
            priority = 31
        ),
        ParsingRule(
            id = "preset_crazyktv_5col",
            name = "CrazyKTV 五欄（語系-歌手-歌名-字數-聲道）",
            description = "例如：國語-周杰倫-晴天-2-左伴右原.mkv",
            pattern = "{language}-{singer}-{title}-{word_count}-{vocal}",
            priority = 35
        ),
        ParsingRule(
            id = "preset_code_lang_singer_title_u",
            name = "編號_語系_歌手_歌名（底線分隔）",
            description = "例如：05012_台語_伍佰_浪人情歌.mpg",
            pattern = "{code}_{language}_{singer}_{title}",
            priority = 40
        ),
        ParsingRule(
            id = "preset_code_lang_singer_title_d",
            name = "編號-語系-歌手-歌名（連字號分隔）",
            description = "例如：05012-台語-伍佰-浪人情歌.mpg",
            pattern = "{code}-{language}-{singer}-{title}",
            priority = 41
        ),
        ParsingRule(
            id = "preset_lang_singer_title_u",
            name = "語系_歌手_歌名（底線分隔）",
            description = "例如：粵語_陳奕迅_浮誇.mp4",
            pattern = "{language}_{singer}_{title}",
            priority = 50
        ),
        ParsingRule(
            id = "preset_lang_singer_title_d",
            name = "語系-歌手-歌名（連字號分隔）",
            description = "例如：粵語-陳奕迅-浮誇.mp4",
            pattern = "{language}-{singer}-{title}",
            priority = 51
        ),
        ParsingRule(
            id = "preset_code_singer_title_dash",
            name = "編號 - 歌手 - 歌名",
            description = "例如：10023 - 周杰倫 - 晴天.mp4",
            pattern = "{code} - {singer} - {title}",
            priority = 60
        ),
        ParsingRule(
            id = "preset_code_dot_singer_title",
            name = "編號.歌手 - 歌名",
            description = "例如：10023.周杰倫 - 晴天.mp4",
            pattern = "{code}.{singer} - {title}",
            priority = 61
        ),
        ParsingRule(
            id = "preset_code_singer_title_u",
            name = "編號_歌手_歌名",
            description = "例如：10023_周杰倫_晴天.mp4",
            pattern = "{code}_{singer}_{title}",
            priority = 62
        ),
        ParsingRule(
            id = "preset_singer_dash_title",
            name = "歌手 - 歌名（空白連字號）",
            description = "例如：周杰倫 - 晴天.mp4、A-Lin - 有一種悲傷.mp4",
            pattern = "{singer} - {title}",
            priority = 70
        ),
        ParsingRule(
            id = "preset_singer_underscore_title",
            name = "歌手_歌名（底線分隔）",
            description = "例如：張學友_吻別.mpg",
            pattern = "{singer}_{title}",
            priority = 75
        ),
        ParsingRule(
            id = "preset_title_dash_singer",
            name = "歌名 - 歌手（需手動啟用或使用歌名在前預設集）",
            description = "例如：晴天 - 周杰倫.mp4（因與「歌手 - 歌名」互為鏡像，預設停用）",
            pattern = "{title} - {singer}",
            enabled = false,
            priority = 78
        ),
        ParsingRule(
            id = "preset_path_lang_type_singer_title",
            name = "路徑：語系/類別/歌手/歌名",
            description = "例如：國語/男歌手/周杰倫/晴天.mp4",
            target = RuleTarget.RELATIVE_PATH,
            pattern = "{language}/{singer_type}/{singer}/{title}",
            priority = 80
        ),
        ParsingRule(
            id = "preset_path_lang_singer_title",
            name = "路徑：語系/歌手/歌名",
            description = "例如：國語/周杰倫/晴天.mp4",
            target = RuleTarget.RELATIVE_PATH,
            pattern = "{language}/{singer}/{title}",
            priority = 82
        ),
        ParsingRule(
            id = "preset_path_singer_title",
            name = "路徑：歌手/歌名",
            description = "例如：周杰倫/晴天.mp4",
            target = RuleTarget.RELATIVE_PATH,
            pattern = "{singer}/{title}",
            priority = 85
        )
    )

    fun profileFor(pack: PresetPack): ParsingProfile {
        val base = defaultRules()
        val adjustedRules = when (pack) {
            PresetPack.DEFAULT_MIXED -> base
            PresetPack.TITLE_FIRST -> base.map { rule ->
                when (rule.id) {
                    "preset_title_dash_singer" -> rule.copy(enabled = true, priority = 68)
                    else -> rule
                }
            }
            PresetPack.FOLDER_STRUCTURED -> base.map { rule ->
                when (rule.id) {
                    "preset_path_lang_type_singer_title" -> rule.copy(priority = 5)
                    "preset_path_lang_singer_title" -> rule.copy(priority = 6)
                    "preset_path_singer_title" -> rule.copy(priority = 7)
                    else -> rule
                }
            }
        }
        return ParsingProfile(rules = adjustedRules)
    }
}
