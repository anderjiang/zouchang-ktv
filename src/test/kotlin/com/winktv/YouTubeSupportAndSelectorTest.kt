package com.winktv

import com.winktv.domain.youtube.YouTubeSongSupport
import com.winktv.domain.youtube.YouTubeStreamSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YouTubeSupportAndSelectorTest {
    @Test
    fun extractsVideoIdsFromVariousUrls() {
        assertEquals("dQw4w9WgXcQ", YouTubeSongSupport.extractVideoIdFromUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeSongSupport.extractVideoIdFromUrl("https://youtu.be/dQw4w9WgXcQ?t=10"))
        assertEquals("dQw4w9WgXcQ", YouTubeSongSupport.extractVideoIdFromUrl("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeSongSupport.extractVideoIdFromUrl("https://www.youtube.com/embed/dQw4w9WgXcQ"))
        assertNull(YouTubeSongSupport.extractVideoIdFromUrl("https://example.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun selects1080pH264VideoAndAacAudioOnWindows() {
        val videoOnly = listOf(
            YouTubeStreamSelector.VideoCandidate("https://v/1080-avc", 1080, 30, "avc1.640028", "video/mp4", 3_000_000, true),
            YouTubeStreamSelector.VideoCandidate("https://v/720-avc", 720, 30, "avc1.4d401f", "video/mp4", 1_500_000, true),
            YouTubeStreamSelector.VideoCandidate("https://v/2160-vp9", 2160, 60, "vp9", "video/webm", 9_000_000, true)
        )
        val audio = listOf(
            YouTubeStreamSelector.AudioCandidate("https://a/opus", "opus", "audio/webm", 160_000, true),
            YouTubeStreamSelector.AudioCandidate("https://a/aac", "mp4a.40.2", "audio/mp4", 128_000, true)
        )
        val selected = YouTubeStreamSelector.select(videoOnly, emptyList(), audio, maxHeight = 1080)!!
        assertEquals("https://v/1080-avc", selected.videoUrl)
        assertEquals("https://a/aac", selected.separateAudioUrl)

        val cap720 = YouTubeStreamSelector.select(videoOnly, emptyList(), audio, maxHeight = 720)!!
        assertEquals("https://v/720-avc", cap720.videoUrl)
    }

    @Test
    fun fallsBackToMuxedThenHls() {
        val muxed = listOf(
            YouTubeStreamSelector.VideoCandidate("https://m/720", 720, 30, "avc1", "video/mp4", 1_000_000, false)
        )
        val picked = YouTubeStreamSelector.select(emptyList(), muxed, emptyList(), hlsUrl = "https://hls/live.m3u8")!!
        assertEquals("https://m/720", picked.videoUrl)
        assertNull(picked.separateAudioUrl)

        val hlsOnly = YouTubeStreamSelector.select(emptyList(), emptyList(), emptyList(), hlsUrl = "https://hls/master.m3u8")!!
        assertEquals("https://hls/master.m3u8", hlsOnly.videoUrl)
    }

    @Test
    fun prefersHigherResolutionOverLowerResH264WhilePreferringH264AtSameHeight() {
        val mixedCodecs = listOf(
            YouTubeStreamSelector.VideoCandidate("https://v/360-avc", 360, 30, "avc1.42001E", "video/mp4", 600_000, true),
            YouTubeStreamSelector.VideoCandidate("https://v/1080-vp9", 1080, 30, "vp9", "video/webm", 3_200_000, true)
        )
        val audio = listOf(
            YouTubeStreamSelector.AudioCandidate("https://a/aac", "mp4a.40.2", "audio/mp4", 128_000, true)
        )
        val pickedHigher = YouTubeStreamSelector.select(mixedCodecs, emptyList(), audio, maxHeight = 1080)!!
        assertEquals("https://v/1080-vp9", pickedHigher.videoUrl)

        val sameHeight = listOf(
            YouTubeStreamSelector.VideoCandidate("https://v/1080-vp9", 1080, 30, "vp9", "video/webm", 4_000_000, true),
            YouTubeStreamSelector.VideoCandidate("https://v/1080-avc", 1080, 30, "avc1.640028", "video/mp4", 3_000_000, true)
        )
        val pickedSame = YouTubeStreamSelector.select(sameHeight, emptyList(), audio, maxHeight = 1080)!!
        assertEquals("https://v/1080-avc", pickedSame.videoUrl)
    }
}
