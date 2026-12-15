package com.downdot.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

object InstagramExtractor {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                val host = url.host
                val existing = cookieStore.getOrPut(host) { mutableListOf() }
                synchronized(existing) {
                    existing.removeAll { old -> cookies.any { it.name == old.name } }
                    existing.addAll(cookies)
                }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                val cookies = mutableListOf<Cookie>()
                cookieStore[url.host]?.let { synchronized(it) { cookies.addAll(it) } }
                return cookies
            }
        })
        .build()

    suspend fun extract(rawUrl: String): Result<VideoInfo> = withContext(Dispatchers.IO) {
        try {
            val shortcode = extractShortcode(rawUrl)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Could not extract Instagram shortcode from URL: $rawUrl")
                )

            val errors = mutableListOf<String>()
            tryPolarisGraphQL(shortcode, errors)?.let { return@withContext Result.success(it) }
            tryEmbedHtml(shortcode, rawUrl, errors)?.let { return@withContext Result.success(it) }

            val detail = if (errors.isNotEmpty()) " (${errors.joinToString("; ")})" else ""
            Result.failure(Exception("Unable to extract Instagram video. The post might be private or removed.$detail"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun extractShortcode(url: String): String? {
        val matcher = Pattern.compile("/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)").matcher(url)
        return if (matcher.find()) matcher.group(1) else null
    }

    private fun shortcodeToMediaId(shortcode: String): String {
        var mediaId = 0L
        for (ch in shortcode) {
            val idx = ALPHABET.indexOf(ch)
            if (idx != -1) mediaId = mediaId * 64 + idx
        }
        return mediaId.toString()
    }

    private fun tryPolarisGraphQL(shortcode: String, errors: MutableList<String>): VideoInfo? {
        return try {
            val mediaId = shortcodeToMediaId(shortcode)

            val homeReq = Request.Builder()
                .url("https://www.instagram.com/")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            val homeHtml = client.newCall(homeReq).execute().use { it.body?.string() ?: "" }
            val lsdToken = extractLsdToken(homeHtml) ?: ""

            var csrfToken = ""
            for ((_, cookies) in cookieStore) {
                val csrf = cookies.find { it.name == "csrftoken" }
                if (csrf != null) {
                    csrfToken = csrf.value
                    break
                }
            }

            val rulingReq = Request.Builder()
                .url("https://i.instagram.com/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=$mediaId")
                .header("User-Agent", USER_AGENT)
                .header("Origin", "https://www.instagram.com")
                .header("Referer", "https://www.instagram.com/")
                .header("Accept", "*/*")
                .header("X-IG-App-ID", "936619743392459")
                .header("X-ASBD-ID", "198387")
                .header("X-IG-WWW-Claim", "0")
                .build()
            client.newCall(rulingReq).execute().close()

            val formBody = FormBody.Builder()
                .add("lsd", lsdToken)
                .add("fb_api_caller_class", "RelayModern")
                .add("fb_api_req_friendly_name", "PolarisLoggedOutDesktopWWWPostRootContentQuery")
                .add("server_timestamps", "true")
                .add("doc_id", "27130156389949648")
                .add("variables", "{\"media_id\":\"$mediaId\"}")
                .build()

            val postReq = Request.Builder()
                .url("https://www.instagram.com/api/graphql")
                .post(formBody)
                .header("User-Agent", USER_AGENT)
                .header("Origin", "https://www.instagram.com")
                .header("Referer", "https://www.instagram.com/reel/$shortcode/")
                .header("Accept", "*/*")
                .header("Sec-Fetch-Dest", "empty")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Site", "same-site")
                .header("X-IG-App-ID", "936619743392459")
                .header("X-ASBD-ID", "198387")
                .header("X-FB-Friendly-Name", "PolarisLoggedOutDesktopWWWPostRootContentQuery")
                .apply { if (csrfToken.isNotBlank()) header("X-CSRFToken", csrfToken) }
                .header("X-FB-LSD", lsdToken)
                .header("X-Requested-With", "XMLHttpRequest")
                .build()

            val postResponse = client.newCall(postReq).execute().use { it.body?.string() ?: "" }
            val item = JSONObject(postResponse)
                .optJSONObject("data")
                ?.optJSONObject("xig_polaris_media")
                ?.optJSONObject("if_not_gated_logged_out")
                ?: return null

            val title = item.optJSONObject("caption")?.optString("text")?.ifBlank { null }
                ?: "Instagram Reel ($shortcode)"
            val uploader = item.optJSONObject("user")?.optString("username")?.ifBlank { null }
                ?: "Instagram"

            val videoVersions = item.optJSONArray("video_versions")
            val bestVideoUrl = if (videoVersions != null && videoVersions.length() > 0) {
                videoVersions.getJSONObject(0).optString("url")
            } else null
            if (bestVideoUrl.isNullOrBlank()) return null

            val imageCandidates = item.optJSONObject("image_versions2")?.optJSONArray("candidates")
            val thumbnail = if (imageCandidates != null && imageCandidates.length() > 0) {
                imageCandidates.getJSONObject(0).optString("url")
            } else ""

            buildVideoInfo(
                id = shortcode,
                originalUrl = "https://www.instagram.com/reel/$shortcode/",
                title = title.take(120),
                uploaderName = uploader,
                thumbnailUrl = thumbnail,
                videoStreamUrl = bestVideoUrl
            )
        } catch (e: Exception) {
            errors.add("polaris: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun tryEmbedHtml(shortcode: String, rawUrl: String, errors: MutableList<String>): VideoInfo? {
        return try {
            val embedReq = Request.Builder()
                .url("https://www.instagram.com/p/$shortcode/embed/")
                .header("User-Agent", USER_AGENT)
                .build()

            val html = client.newCall(embedReq).execute().use { it.body?.string() ?: "" }
            val matcher = Pattern.compile("https?://[^\"'\\s]+\\.mp4[^\"'\\s]*").matcher(html)
            if (!matcher.find()) return null

            val videoUrl = (matcher.group(0) ?: return null).replace("\\/", "/")
            val tMatcher = Pattern.compile("<title>(.*?)</title>").matcher(html)
            val title = if (tMatcher.find()) {
                tMatcher.group(1)?.substringBefore("on Instagram")?.trim() ?: "Instagram Video"
            } else "Instagram Video"

            buildVideoInfo(
                id = shortcode,
                originalUrl = rawUrl,
                title = title,
                uploaderName = "Instagram",
                thumbnailUrl = "",
                videoStreamUrl = videoUrl
            )
        } catch (e: Exception) {
            errors.add("embed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun extractLsdToken(html: String): String? {
        for (p in listOf(
            "\\[\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\"",
            "\"LSD\",\\[\\],\\{\"token\":\"([^\"]+)\""
        )) {
            val m = Pattern.compile(p).matcher(html)
            if (m.find()) return m.group(1)
        }
        return null
    }

    private fun buildVideoInfo(
        id: String,
        originalUrl: String,
        title: String,
        uploaderName: String,
        thumbnailUrl: String,
        videoStreamUrl: String
    ): VideoInfo {
        val formats = listOf(
            FormatItem(
                id = "ig_hd_mp4",
                title = "Direct HD MP4 (Video + Audio)",
                extension = "mp4",
                formatType = FormatType.VIDEO_PROGRESSIVE,
                qualityLabel = "HD MP4",
                videoStreamUrl = videoStreamUrl
            ),
            FormatItem(
                id = "ig_m4a",
                title = "Original Audio (M4A/AAC)",
                extension = "m4a",
                formatType = FormatType.AUDIO_EXTRACT_M4A,
                qualityLabel = "M4A Audio",
                videoStreamUrl = videoStreamUrl
            )
        )

        return VideoInfo(
            id = id,
            platform = "Instagram",
            originalUrl = originalUrl,
            title = title,
            uploaderName = uploaderName,
            thumbnailUrl = thumbnailUrl,
            durationSeconds = 0L,
            formats = formats
        )
    }
}
