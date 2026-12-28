package com.lagradost.cloudstream3.extractors

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

actual open class YoutubeExtractor actual constructor() : ExtractorApi() {

    actual override val mainUrl = "https://www.youtube.com"
    actual override val name = "YouTube"
    actual override val requiresReferer = false

    private fun headersForYouTubeStream(streamUrl: String): Map<String, String> {
        val lower = streamUrl.lowercase()
        val ua = when {
            lower.contains("c=android_vr") ->
                "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; GB) gzip"
            YoutubeParsingHelper.isVisionOsStreamingUrl(streamUrl) || lower.contains("visionos") ->
                YoutubeParsingHelper.getVisionOsUserAgent(null)
            YoutubeParsingHelper.isIosStreamingUrl(streamUrl) ->
                YoutubeParsingHelper.getIosUserAgent(null)
            YoutubeParsingHelper.isAndroidStreamingUrl(streamUrl) ->
                YoutubeParsingHelper.getAndroidUserAgent(null)
            else ->
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        }
        val map = mutableMapOf("User-Agent" to ua)
        if (YoutubeParsingHelper.isWebStreamingUrl(streamUrl) ||
            YoutubeParsingHelper.isWebEmbeddedPlayerStreamingUrl(streamUrl)
        ) {
            map["Origin"] = mainUrl
            map["Referer"] = mainUrl
            map["Sec-Fetch-Dest"] = "empty"
            map["Sec-Fetch-Mode"] = "cors"
            map["Sec-Fetch-Site"] = "cross-site"
        }
        return map
    }

    actual override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val videoId = extractYouTubeId(url)
        val watchUrl = "$mainUrl/watch?v=$videoId"

        val info = StreamInfo.getInfo(watchUrl)
        val isLive = info.streamType == StreamType.LIVE_STREAM
            || info.streamType == StreamType.AUDIO_LIVE_STREAM
            || info.streamType == StreamType.POST_LIVE_STREAM
            || info.streamType == StreamType.POST_LIVE_AUDIO_STREAM

        if (isLive && !info.hlsUrl.isNullOrBlank()) {
            val hls = info.hlsUrl
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube Live",
                    url = hls
                ) {
                    type = ExtractorLinkType.M3U8
                    headers = headersForYouTubeStream(hls)
                }
            )
        } else {
            processVideo(info, subtitleCallback, callback)
        }
    }

    private suspend fun processVideo(
        info: StreamInfo,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // VisionOS adaptive HLS manifest (added in NewPipeExtractor v0.26.3+ to bypass SABR 403/throttling).
        // Emitted first so playback starts immediately with adaptive quality and zero HTTP 2004/403 errors.
        val hlsManifest = info.hlsUrl
        if (!hlsManifest.isNullOrBlank()) {
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube HLS (Adaptive HD)",
                    url = hlsManifest,
                    type = ExtractorLinkType.M3U8
                ) {
                    quality = Qualities.P1080.value
                    headers = headersForYouTubeStream(hlsManifest)
                }
            )
        }

        val progressiveStreams = info.videoStreams.orEmpty().filter { !it.content.isNullOrBlank() }
        progressiveStreams.forEach { video ->
            val streamUrl = video.content
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube Direct ${video.resolution ?: "${video.height}p"}",
                    url = streamUrl
                ) {
                    quality = video.height
                    headers = headersForYouTubeStream(streamUrl)
                }
            )
        }

        // Prioritize hardware-accelerated H.264 (AVC) streams first, followed by VP9, and lastly AV1
        // to prevent 100% CPU software decoding spikes and buffering on Android TVs and FireSticks
        val videoStreams = info.videoOnlyStreams.orEmpty()
            .filter { !it.content.isNullOrBlank() }
            .sortedWith(
                compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> {
                    val c = it.codec?.lowercase() ?: ""
                    when {
                        c.startsWith("avc1") || c.startsWith("h264") -> 3
                        c.startsWith("vp9") -> 2
                        c.startsWith("av01") -> 1
                        else -> 0
                    }
                }.thenByDescending { it.height }
            )

        // Select only the single best audio stream per language (preferring hardware-friendly AAC/M4A)
        // instead of merging 6-12 duplicate bitrate/codec variants into ExoPlayer simultaneously.
        val dedupedAudioTracks = info.audioStreams.orEmpty()
            .filter { !it.content.isNullOrBlank() }
            .groupBy { it.audioLocale?.toLanguageTag() ?: "default" }
            .values
            .mapNotNull { group ->
                group.sortedWith(
                    compareByDescending<org.schabi.newpipe.extractor.stream.AudioStream> {
                        val c = it.codec?.lowercase() ?: ""
                        val mime = it.format?.mimeType?.lowercase() ?: ""
                        if (c.contains("mp4a") || mime.contains("mp4")) 1 else 0
                    }.thenByDescending { it.averageBitrate }
                ).firstOrNull()
            }
            .take(3)
            .map { audio ->
                newAudioFile(audio.content) {
                    this.headers = headersForYouTubeStream(audio.content)
                }
            }

        videoStreams.forEach { video ->
            val streamUrl = video.content
            callback(
                newExtractorLink(
                    source = name,
                    name = "YouTube ${normalizeCodec(video.codec)} ${video.resolution ?: "${video.height}p"}",
                    url = streamUrl
                ) {
                    quality = video.height
                    headers = headersForYouTubeStream(streamUrl)
                    audioTracks = dedupedAudioTracks
                }
            )
        }

        info.subtitles.forEach { subtitle ->
            if (!subtitle.content.isNullOrBlank()) {
                subtitleCallback(
                    newSubtitleFile(
                        lang = subtitle.displayLanguageName
                            ?: subtitle.languageTag
                            ?: "Unknown",
                        url = subtitle.content
                    )
                )
            }
        }

        return true
    }

    private fun extractYouTubeId(url: String): String {
        val regex = Regex(
            "(?:youtu\\.be/|youtube(?:-nocookie)?\\.com/(?:.*v=|v/|u/\\w/|embed/|shorts/|live/))([\\w-]{11})"
        )

        return regex.find(url)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Invalid YouTube URL: $url")
    }

    private fun normalizeCodec(codec: String?): String {
        if (codec.isNullOrBlank()) return ""
        val c = codec.lowercase()
        return when {
            c.startsWith("av01") -> "AV1"
            c.startsWith("vp9") -> "VP9"
            c.startsWith("avc1") || c.startsWith("h264") -> "H264"
            c.startsWith("hev1") || c.startsWith("hvc1") || c.startsWith("hevc") -> "H265"
            else -> codec.substringBefore('.').uppercase()
        }
    }
}
