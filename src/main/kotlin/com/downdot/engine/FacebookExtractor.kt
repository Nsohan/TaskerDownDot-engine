package com.downdot.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

object FacebookExtractor {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun extract(rawUrl: String): Result<VideoInfo> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = cleanFacebookUrl(rawUrl)
            val request = Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Sec-Fetch-User", "?1")
                .build()

            val response = client.newCall(request).execute()
            val finalUrl = response.request.url.toString()
            val html = response.use { it.body?.string() ?: "" }

            if (html.isBlank()) {
                return@withContext Result.failure(
                    Exception("Facebook returned an empty response. The video might be private or deleted.")
                )
            }

            val hdUrl = findUrl(
                html,
                listOf(
                    "[\"']?playable_url_quality_hd[\"']?\\s*:\\s*[\"']([^\"']+)[\"']",
                    "[\"']?browser_native_hd_url[\"']?\\s*:\\s*[\"']([^\"']+)[\"']",
                    "[\"']?hd_src[\"']?\\s*:\\s*[\"']([^\"']+)[\"']"
                )
            )
            val sdUrl = findUrl(
                html,
                listOf(
                    "[\"']?playable_url[\"']?\\s*:\\s*[\"']([^\"']+)[\"']",
                    "[\"']?browser_native_sd_url[\"']?\\s*:\\s*[\"']([^\"']+)[\"']",
                    "[\"']?sd_src[\"']?\\s*:\\s*[\"']([^\"']+)[\"']"
                )
            )
            val ogVideo = findRegex(
                html,
                "<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']"
            )

            val chosenVideoUrl = hdUrl ?: sdUrl ?: ogVideo
                ?: return@withContext Result.failure(
                    Exception("Could not find playable video streams. Please ensure the Facebook video is public.")
                )

            val rawTitle = findRegex(
                html,
                "<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']"
            ) ?: findRegex(html, "<title>(.*?)</title>") ?: "Facebook Video"
            val cleanTitle = cleanHtmlEntities(rawTitle).substringBefore(" | Facebook").trim()

            val thumbnail = findRegex(
                html,
                "<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']"
            ) ?: findUrl(
                html,
                listOf("[\"']?preferred_thumbnail[\"']?\\s*:\\s*\\{[^}]*[\"']uri[\"']\\s*:\\s*[\"']([^\"']+)[\"']")
            ) ?: ""

            val formats = mutableListOf<FormatItem>()
            if (!hdUrl.isNullOrBlank()) {
                formats.add(
                    FormatItem(
                        id = "fb_hd_mp4",
                        title = "HD High Definition (720p/1080p)",
                        extension = "mp4",
                        formatType = FormatType.VIDEO_PROGRESSIVE,
                        qualityLabel = "HD MP4",
                        videoStreamUrl = hdUrl
                    )
                )
            }
            if (!sdUrl.isNullOrBlank() && sdUrl != hdUrl) {
                formats.add(
                    FormatItem(
                        id = "fb_sd_mp4",
                        title = "SD Standard Definition (360p/480p)",
                        extension = "mp4",
                        formatType = FormatType.VIDEO_PROGRESSIVE,
                        qualityLabel = "SD MP4",
                        videoStreamUrl = sdUrl
                    )
                )
            } else if (formats.isEmpty()) {
                formats.add(
                    FormatItem(
                        id = "fb_mp4",
                        title = "Direct MP4 Video",
                        extension = "mp4",
                        formatType = FormatType.VIDEO_PROGRESSIVE,
                        qualityLabel = "MP4",
                        videoStreamUrl = chosenVideoUrl
                    )
                )
            }

            formats.add(
                FormatItem(
                    id = "fb_m4a",
                    title = "Original Audio (M4A/AAC)",
                    extension = "m4a",
                    formatType = FormatType.AUDIO_EXTRACT_M4A,
                    qualityLabel = "M4A Audio",
                    videoStreamUrl = chosenVideoUrl
                )
            )

            Result.success(
                VideoInfo(
                    id = UUID.randomUUID().toString(),
                    platform = "Facebook",
                    originalUrl = finalUrl,
                    title = cleanTitle.take(120),
                    uploaderName = "Facebook",
                    thumbnailUrl = cleanHtmlEntities(thumbnail),
                    durationSeconds = 0L,
                    formats = formats
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun cleanFacebookUrl(url: String): String {
        val trimmed = url.trim()
        return Regex("""https?://[^\s"]+""").find(trimmed)?.value ?: trimmed
    }

    private fun findUrl(html: String, regexes: List<String>): String? {
        for (patternStr in regexes) {
            val matcher = Pattern.compile(patternStr).matcher(html)
            if (matcher.find()) {
                val matched = matcher.group(1) ?: continue
                return unescapeUrl(matched)
            }
        }
        return null
    }

    private fun findRegex(html: String, regex: String): String? {
        val matcher = Pattern.compile(regex).matcher(html)
        return if (matcher.find()) matcher.group(1) else null
    }

    private fun unescapeUrl(raw: String): String =
        raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")

    private fun cleanHtmlEntities(text: String): String =
        text.replace("&#xb7;", "·")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
}
