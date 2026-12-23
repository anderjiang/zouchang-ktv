package com.winktv.server

import com.winktv.domain.player.KtvPlaybackState
import com.winktv.domain.player.KtvPlayerState

/**
 * 累計目前使用者的實際播放時長，於達到門檻（預設 15 秒，短歌為曲長一半且至少 3 秒；或短片自然播畢且累積至少 3 秒）時，
 * 才回傳應寫入 `playCount` 與 `sung_history` 的歌曲 ID（每首只會計數一次；公播歌曲永不計數）。
 */
class PlaybackPlayCountTracker(
    private val defaultThresholdMs: Long = DEFAULT_THRESHOLD_MS,
    private val minThresholdMs: Long = MIN_THRESHOLD_MS,
    private val maxSampleDeltaMs: Long = MAX_SAMPLE_DELTA_MS
) {
    private var activeTrackId: String? = null
    private var activeIsPublic: Boolean = false
    private var lastSampleMs: Long = 0L
    private var accumulatedPlayMs: Long = 0L
    private var wasReadyPlaying: Boolean = false
    private var counted: Boolean = false

    fun onPlayerState(state: KtvPlayerState, nowMs: Long = System.currentTimeMillis()): String? {
        val track = state.currentTrack
        if (track == null) {
            reset()
            return null
        }

        if (track.id != activeTrackId || track.isPublicPlayback != activeIsPublic) {
            activeTrackId = track.id
            activeIsPublic = track.isPublicPlayback
            lastSampleMs = nowMs
            accumulatedPlayMs = 0L
            wasReadyPlaying = false
            counted = false
        }

        if (track.isPublicPlayback || counted) {
            lastSampleMs = nowMs
            wasReadyPlaying = false
            return null
        }

        val isPlayingReady = state.playbackState == KtvPlaybackState.READY && state.isPlaying
        if (isPlayingReady || (state.playbackState == KtvPlaybackState.ENDED && wasReadyPlaying)) {
            accumulatedPlayMs += (nowMs - lastSampleMs).coerceIn(0L, maxSampleDeltaMs)
        }
        lastSampleMs = nowMs
        wasReadyPlaying = isPlayingReady

        val thresholdMs = if (state.durationMs > 0L) {
            minOf(defaultThresholdMs, (state.durationMs / 2L).coerceAtLeast(minThresholdMs))
        } else {
            defaultThresholdMs
        }

        val qualified = (isPlayingReady && accumulatedPlayMs >= thresholdMs) ||
            (state.playbackState == KtvPlaybackState.ENDED && accumulatedPlayMs >= minThresholdMs)
        if (!qualified) return null

        counted = true
        return track.id
    }

    fun reset() {
        activeTrackId = null
        activeIsPublic = false
        lastSampleMs = 0L
        accumulatedPlayMs = 0L
        wasReadyPlaying = false
        counted = false
    }

    companion object {
        const val DEFAULT_THRESHOLD_MS = 15_000L
        const val MIN_THRESHOLD_MS = 3_000L
        const val MAX_SAMPLE_DELTA_MS = 5_000L
    }
}
