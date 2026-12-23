package com.winktv.data.songmgr

import com.winktv.domain.songmgr.files.SongImportPersistence
import com.winktv.domain.songmgr.model.ManagedSong

/** 將 Core 層的 `SongImportPersistence` 介面橋接至 `SongMgrSongRepository`。 */
class SongMgrImportPersistenceAdapter(
    private val songRepository: SongMgrSongRepository
) : SongImportPersistence {
    override suspend fun listAllUsedSongCodes(): Set<String> =
        songRepository.listAllUsedSongCodes()

    override suspend fun existsByPath(path: String): Boolean =
        songRepository.findByPath(path) != null

    override suspend fun existsBySongCode(songCode: String): Boolean =
        songRepository.existsSongCode(songCode)

    override suspend fun saveSong(song: ManagedSong): ManagedSong =
        songRepository.upsert(song)

    override suspend fun listExistingSongsForDuplicateCheck(): List<ManagedSong> =
        songRepository.listAllSongsForMaintenance()
}
