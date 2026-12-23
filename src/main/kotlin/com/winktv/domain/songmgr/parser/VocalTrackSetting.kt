package com.winktv.domain.songmgr.parser

import com.winktv.domain.parser.ChannelMap

/**
 * 伴唱聲道／音軌設定，對應資料庫 `vocal_track` 欄位與 `winKTV` 的 `ChannelMap`。
 */
enum class VocalTrackSetting(val code: Int, val displayLabel: String) {
    UNSPECIFIED(0, "未指定（依系統預設）"),
    LEFT_VOCAL_RIGHT_ORIGINAL(1, "左伴唱 / 右原唱"),
    LEFT_ORIGINAL_RIGHT_VOCAL(2, "左原唱 / 右伴唱"),
    TRACK_1_VOCAL(3, "音軌 1 伴唱 / 音軌 2 原唱"),
    TRACK_2_VOCAL(4, "音軌 2 伴唱 / 音軌 1 原唱"),
    STEREO_VOCAL_CANCEL(5, "立體聲（消人聲）");

    /** 轉換為現有 winKTV 播放器使用的 `ChannelMap`。 */
    fun toChannelMap(defaultChannelMap: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL): ChannelMap =
        when (this) {
            LEFT_VOCAL_RIGHT_ORIGINAL -> ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
            LEFT_ORIGINAL_RIGHT_VOCAL -> ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL
            STEREO_VOCAL_CANCEL -> ChannelMap.STEREO_VOCAL_CANCEL
            TRACK_1_VOCAL, TRACK_2_VOCAL, UNSPECIFIED -> defaultChannelMap
        }

    companion object {
        fun fromCode(code: Int): VocalTrackSetting =
            entries.firstOrNull { it.code == code } ?: UNSPECIFIED

        fun fromNameOrDefault(raw: String?, fallback: VocalTrackSetting = UNSPECIFIED): VocalTrackSetting =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw.trim())
            } catch (_: Exception) {
                fallback
            }

        fun fromChannelMapName(raw: String?): VocalTrackSetting = when (raw?.trim()) {
            ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name -> LEFT_VOCAL_RIGHT_ORIGINAL
            ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL.name -> LEFT_ORIGINAL_RIGHT_VOCAL
            ChannelMap.STEREO_VOCAL_CANCEL.name -> STEREO_VOCAL_CANCEL
            else -> UNSPECIFIED
        }
    }
}
