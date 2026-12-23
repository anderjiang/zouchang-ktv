package com.winktv.domain.youtube

object YouTubeStreamSelector {
    const val DEFAULT_MAX_HEIGHT = 1080

    data class VideoCandidate(
        val url: String,
        val height: Int,
        val fps: Int,
        val codec: String?,
        val formatMime: String?,
        val bitrate: Int,
        val isVideoOnly: Boolean
    )

    data class AudioCandidate(
        val url: String,
        val codec: String?,
        val formatMime: String?,
        val averageBitrate: Int,
        val isOriginalOrDefaultTrack: Boolean = true
    )

    data class SelectedMedia(
        val videoUrl: String,
        val separateAudioUrl: String?
    )

    fun select(
        videoOnlyStreams: List<VideoCandidate>,
        muxedVideoStreams: List<VideoCandidate>,
        audioStreams: List<AudioCandidate>,
        hlsUrl: String? = null,
        maxHeight: Int = DEFAULT_MAX_HEIGHT
    ): SelectedMedia? {
        val validAudio = pickBestAudio(audioStreams)
        val validVideoOnly = videoOnlyStreams.filter { it.url.isNotBlank() }
        val validMuxed = muxedVideoStreams.filter { it.url.isNotBlank() }

        if (validAudio != null && validVideoOnly.isNotEmpty()) {
            val pickedVideo = pickBestVideo(validVideoOnly, maxHeight)
            if (pickedVideo != null) {
                return SelectedMedia(videoUrl = pickedVideo.url, separateAudioUrl = validAudio.url)
            }
        }

        if (validMuxed.isNotEmpty()) {
            val pickedMuxed = pickBestVideo(validMuxed, maxHeight)
            if (pickedMuxed != null) {
                return SelectedMedia(videoUrl = pickedMuxed.url, separateAudioUrl = null)
            }
        }

        if (validAudio != null && validVideoOnly.isNotEmpty()) {
            val lowestOverCap = validVideoOnly
                .sortedWith(compareBy<VideoCandidate>({ !isH264(it) }, { effectiveHeight(it) }, { it.fps }))
                .firstOrNull()
            if (lowestOverCap != null) {
                return SelectedMedia(videoUrl = lowestOverCap.url, separateAudioUrl = validAudio.url)
            }
        }

        val cleanHls = hlsUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanHls != null) {
            return SelectedMedia(videoUrl = cleanHls, separateAudioUrl = null)
        }
        return null
    }

    private fun pickBestVideo(candidates: List<VideoCandidate>, maxHeight: Int): VideoCandidate? {
        val withinCap = candidates.filter { effectiveHeight(it) in 1..maxHeight }
        val pool = withinCap.ifEmpty {
            candidates.filter { effectiveHeight(it) == 0 }
        }
        if (pool.isEmpty()) return null

        return pool.sortedWith(
            compareByDescending<VideoCandidate> { effectiveHeight(it) }
                .thenBy { if (!isAv1(it)) 0 else 1 }
                .thenBy { if (isH264(it)) 0 else 1 }
                .thenBy { if (it.fps in 1..35) 0 else 1 }
                .thenByDescending { it.bitrate }
        ).firstOrNull()
    }

    private fun pickBestAudio(candidates: List<AudioCandidate>): AudioCandidate? {
        val valid = candidates.filter { it.url.isNotBlank() }
        if (valid.isEmpty()) return null
        val originalPool = valid.filter { it.isOriginalOrDefaultTrack }.ifEmpty { valid }
        return originalPool.sortedWith(
            compareByDescending<AudioCandidate> { audioCodecPriority(it) }
                .thenByDescending { it.averageBitrate }
        ).firstOrNull()
    }

    private fun effectiveHeight(v: VideoCandidate): Int = v.height.coerceAtLeast(0)

    internal fun isH264(v: VideoCandidate): Boolean {
        val codec = v.codec?.lowercase().orEmpty()
        val mime = v.formatMime?.lowercase().orEmpty()
        if (codec.startsWith("avc") || codec.contains("h264") || codec.contains("h.264")) return true
        if (codec.isEmpty() && mime.contains("mp4")) return true
        return false
    }

    internal fun isAv1(v: VideoCandidate): Boolean {
        val codec = v.codec?.lowercase().orEmpty()
        return codec.startsWith("av01") || codec.contains("av1")
    }

    private fun audioCodecPriority(a: AudioCandidate): Int {
        val codec = a.codec?.lowercase().orEmpty()
        val mime = a.formatMime?.lowercase().orEmpty()
        return when {
            codec.startsWith("mp4a") || mime.contains("mp4") || mime.contains("m4a") -> 3
            codec.contains("opus") || mime.contains("webm") -> 2
            else -> 1
        }
    }
}
