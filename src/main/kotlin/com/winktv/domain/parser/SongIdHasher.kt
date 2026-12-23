package com.winktv.domain.parser

import java.security.MessageDigest
import java.util.Locale

/**
 * 統一全專案（MediaLibraryScanner 與 Modern SongMgr）的歌曲／歌手主鍵雜湊規則，
 * 確保同一實體檔案在 Windows 路徑斜線與大小寫不同時仍產生完全一致的 `songs.id`。
 */
object SongIdHasher {
    fun normalizePathForId(path: String): String =
        path.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)

    fun stableSongId(path: String): String =
        sha256Hex12(normalizePathForId(path))

    fun stableArtistId(name: String): String =
        sha256Hex12("artist:${name.trim()}")

    fun sha256Hex12(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
}
