package com.downdot.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.UUID

object YouTubeExtractorService {

    init {
        NewPipe.init(OkHttpDownloader())
    }

    suspend fun extract(rawUrl: String): Result<VideoInfo> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = cleanYouTubeUrl(rawUrl)
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, cleanUrl)

            val audioStreams = streamInfo.audioStreams.sortedByDescending { it.averageBitrate }
            val m4aStream = audioStreams.find { it.format?.suffix.equals("m4a", ignoreCase = true) }
                ?: audioStreams.firstOrNull()

            val formats = mutableListOf<FormatItem>()

            // 1. Progressive MP4 streams (typically 360p / 720p)
            streamInfo.videoStreams
                .filter { it.format?.suffix.equals("mp4", ignoreCase = true) }
                .distinctBy { it.getResolution() }
                .forEach { prog ->
                    val res = prog.getResolution()
                    val resNum = parseResolution(res)
                    val id = "yt_${resNum}p_prog"
                    formats.add(
                        FormatItem(
                            id = id,
                            title = "$res (Direct MP4)",
                            extension = "mp4",
                            formatType = FormatType.VIDEO_PROGRESSIVE,
                            qualityLabel = res,
                            videoStreamUrl = prog.content,
                            estimatedSizeBytes = exactOrEstimatedSize(
                                prog.itagItem?.contentLength,
                                prog.bitrate.toLong(),
                                streamInfo.duration
                            ),
                            itag = prog.itag
                        )
                    )
                }

            // 2. DASH MP4 video-only streams (1080p, 1440p, 2160p 4K) paired with M4A audio for MediaMuxer
            if (m4aStream != null) {
                streamInfo.videoOnlyStreams
                    .filter { it.format?.suffix.equals("mp4", ignoreCase = true) }
                    .distinctBy { it.getResolution() }
                    .sortedByDescending { parseResolution(it.getResolution()) }
                    .forEach { dash ->
                        val res = dash.getResolution()
                        val resNum = parseResolution(res)
                        if (resNum >= 720 && formats.none { it.qualityLabel == res }) {
                            val label = when {
                                resNum >= 2160 -> "4K Ultra HD ($res)"
                                resNum >= 1440 -> "2K Quad HD ($res)"
                                resNum >= 1080 -> "Full HD ($res)"
                                else -> res
                            }
                            formats.add(
                                FormatItem(
                                    id = "yt_${resNum}p",
                                    title = "$label (Muxed MP4)",
                                    extension = "mp4",
                                    formatType = FormatType.VIDEO_DASH_MUX,
                                    qualityLabel = res,
                                    videoStreamUrl = dash.content,
                                    audioStreamUrl = m4aStream.content,
                                    estimatedSizeBytes = dashSizeBytes(
                                        dash.itagItem?.contentLength,
                                        m4aStream.itagItem?.contentLength,
                                        dash.bitrate.toLong(),
                                        m4aStream.averageBitrate.toLong() * 1000L,
                                        streamInfo.duration
                                    ),
                                    itag = dash.itag
                                )
                            )
                        }
                    }
            }

            // Sort video formats highest resolution first
            formats.sortByDescending { parseResolution(it.qualityLabel) }

            // 3. Native M4A audio option
            if (m4aStream != null) {
                formats.add(
                    FormatItem(
                        id = "yt_m4a",
                        title = "M4A Audio (Original AAC ${m4aStream.averageBitrate}k)",
                        extension = "m4a",
                        formatType = FormatType.AUDIO_ORIGINAL,
                        qualityLabel = "${m4aStream.averageBitrate} kbps",
                        audioStreamUrl = m4aStream.content,
                        estimatedSizeBytes = exactOrEstimatedSize(
                            m4aStream.itagItem?.contentLength,
                            m4aStream.averageBitrate.toLong() * 1000L,
                            streamInfo.duration
                        ),
                        itag = m4aStream.itag
                    )
                )
            }

            Result.success(
                VideoInfo(
                    id = streamInfo.id ?: UUID.randomUUID().toString(),
                    platform = "YouTube",
                    originalUrl = cleanUrl,
                    title = streamInfo.name ?: "YouTube Video",
                    uploaderName = streamInfo.uploaderName ?: "YouTube",
                    thumbnailUrl = streamInfo.thumbnails.maxByOrNull { it.width }?.url ?: "",
                    durationSeconds = streamInfo.duration,
                    formats = formats
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun cleanYouTubeUrl(url: String): String {
        val trimmed = url.trim()
        val match = Regex("""https?://[^\s<>"'\)\]]+""").find(trimmed)
        val found = match?.value ?: trimmed
        return when {
            found.contains("youtu.be/") -> {
                val id = found.substringAfter("youtu.be/").substringBefore("?").substringBefore("&").substringBefore("/")
                if (id.isNotBlank()) "https://www.youtube.com/watch?v=$id" else found
            }
            found.contains("/shorts/") -> {
                val id = found.substringAfter("/shorts/").substringBefore("?").substringBefore("&").substringBefore("/")
                if (id.isNotBlank()) "https://www.youtube.com/watch?v=$id" else found
            }
            found.contains("/live/") -> {
                val id = found.substringAfter("/live/").substringBefore("?").substringBefore("&").substringBefore("/")
                if (id.isNotBlank()) "https://www.youtube.com/watch?v=$id" else found
            }
            found.contains("watch?") && found.contains("v=") -> {
                val id = found.substringAfter("v=").substringBefore("&").substringBefore("?")
                if (id.isNotBlank()) "https://www.youtube.com/watch?v=$id" else found
            }
            else -> found
        }
    }

    private fun parseResolution(resolution: String): Int =
        resolution.filter { it.isDigit() }.toIntOrNull() ?: 0

    private fun exactOrEstimatedSize(contentLength: Long?, bitrateBps: Long, durationSeconds: Long): Long {
        if (contentLength != null && contentLength > 0L) return contentLength
        if (bitrateBps > 0L && durationSeconds > 0L) return (bitrateBps / 8L) * durationSeconds
        return 0L
    }

    private fun dashSizeBytes(
        videoLen: Long?,
        audioLen: Long?,
        videoBitrateBps: Long,
        audioBitrateBps: Long,
        durationSeconds: Long
    ): Long {
        val vSize = exactOrEstimatedSize(videoLen, videoBitrateBps, durationSeconds)
        val aSize = exactOrEstimatedSize(audioLen, audioBitrateBps, durationSeconds)
        return if (vSize > 0L) vSize + aSize else 0L
    }
}
