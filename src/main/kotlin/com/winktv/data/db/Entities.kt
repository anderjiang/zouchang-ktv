package com.winktv.data.db

data class SongEntity(
    val id: String,
    val path: String,
    val volumeId: String,
    val fileName: String,
    val title: String,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val durationMs: Long?,
    val language: String?,
    val category: String?,
    val wordCount: Int,
    val pinyinInitial: String,
    val bopomofoInitial: String,
    val channelMap: String,
    val performanceType: String?,
    val available: Boolean,
    val parseSucceeded: Boolean,
    val addedAt: Long,
    val lastSeenScanId: Long = 0,
    val playCount: Long = 0,
    val lastPlayedAt: Long? = null,
    val accompanimentPath: String? = null,
    val lyricsPath: String? = null,
    val songCode: String? = null,
    val channelMapSource: String = "DEFAULT",
    val vocalTrack: Int = 0,
    val volumeOffset: Int = 0,
    val preferredKeySemitones: Int? = null
)

data class ArtistEntity(
    val id: String,
    val name: String,
    val nameKey: String,
    val pinyinInitial: String,
    val bopomofoInitial: String,
    val category: String?
)

data class SongArtistEntity(
    val songId: String,
    val artistId: String,
    val position: Int
)

data class StorageVolumeEntity(
    val volumeId: String,
    val rootPath: String,
    val label: String,
    val removable: Boolean,
    val mounted: Boolean,
    val lastScanAt: Long?
)

data class QueueEntryEntity(
    val id: String,
    val songId: String,
    val position: Int,
    val queuedAt: Long,
    val insertedFirst: Boolean,
    val availableSnapshot: Boolean,
    val requestedBy: String? = null,
    val keySemitones: Int? = null
)

data class FavoriteListEntity(
    val id: String,
    val name: String,
    val sortOrder: Int = 0,
    val createdAt: Long = 0L
) {
    companion object {
        const val DEFAULT_LIST_ID = "default"
        const val DEFAULT_LIST_NAME = "預設收藏"
    }
}

data class FavoriteEntity(
    val listId: String = FavoriteListEntity.DEFAULT_LIST_ID,
    val songId: String,
    val addedAt: Long
)

data class SungHistoryEntity(
    val id: Long = 0,
    val songId: String,
    val playedAt: Long
)
