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
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

object InstagramExtractor {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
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
            val ssrResult = trySsrHtml(shortcode, rawUrl, errors)
            if (ssrResult.video != null) return@withContext Result.success(ssrResult.video)
            tryPolarisGraphQL(shortcode, errors)?.let { return@withContext Result.success(it) }
            tryEmbedHtml(shortcode, rawUrl, errors)?.let { return@withContext Result.success(it) }
            val ogResult = tryOpenGraph(shortcode, rawUrl, errors)
            if (ogResult.video != null) return@withContext Result.success(ogResult.video)
            if (ogResult.isImageOnly) {
                return@withContext Result.failure(Exception("This Instagram post is an image, not a video."))
            }
            if (!ssrResult.gatingReason.isNullOrBlank()) {
                return@withContext Result.failure(
                    Exception("Instagram gated this post: ${ssrResult.gatingReason}. Add your sessionid to /sdcard/Tasker/DownDot/engine/ig_session.txt to download.")
                )
            }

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
                .withOptionalSessionCookie()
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

            val queries = listOf(
                Triple(
                    "PolarisPostActionLoadPostQueryQuery",
                    "8845758582119845",
                    "{\"shortcode\":\"$shortcode\",\"fetch_tagged_user_count\":null,\"hoisted_comment_id\":null,\"hoisted_reply_id\":null}"
                ),
                Triple(
                    "PolarisLoggedOutDesktopWWWPostRootContentQuery",
                    "27130156389949648",
                    "{\"media_id\":\"$mediaId\"}"
                )
            )

            for ((friendlyName, docId, variables) in queries) {
                val formBody = FormBody.Builder()
                    .add("lsd", lsdToken)
                    .add("fb_api_caller_class", "RelayModern")
                    .add("fb_api_req_friendly_name", friendlyName)
                    .add("server_timestamps", "true")
                    .add("doc_id", docId)
                    .add("variables", variables)
                    .build()

                val postReq = Request.Builder()
                    .url("https://www.instagram.com/graphql/query")
                    .post(formBody)
                    .header("User-Agent", USER_AGENT)
                    .header("Origin", "https://www.instagram.com")
                    .header("Referer", "https://www.instagram.com/p/$shortcode/")
                    .header("Accept", "*/*")
                    .header("X-IG-App-ID", "936619743392459")
                    .header("X-ASBD-ID", "198387")
                    .header("X-FB-Friendly-Name", friendlyName)
                    .apply { if (csrfToken.isNotBlank()) header("X-CSRFToken", csrfToken) }
                    .header("X-FB-LSD", lsdToken)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .withOptionalSessionCookie()
                    .build()

                val (code, postResponse) = client.newCall(postReq).execute().use { resp ->
                    resp.code to (resp.body?.string() ?: "")
                }
                if (code !in 200..299 || !postResponse.trimStart().startsWith("{")) {
                    errors.add("gql($friendlyName): HTTP $code")
                    continue
                }

                val data = JSONObject(postResponse).optJSONObject("data") ?: continue
                parsePolarisMedia(data, shortcode)?.let { return it }
            }
            null
        } catch (e: Exception) {
            errors.add("polaris: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun parsePolarisMedia(data: JSONObject, shortcode: String): VideoInfo? {
        data.optJSONObject("xdt_shortcode_media")?.let { media ->
            val videoUrl = media.optString("video_url").ifBlank { null }
            if (videoUrl != null) {
                val caption = media.optJSONObject("edge_media_to_caption")
                    ?.optJSONArray("edges")
                    ?.optJSONObject(0)
                    ?.optJSONObject("node")
                    ?.optString("text")
                    ?.ifBlank { null } ?: "Instagram Reel ($shortcode)"
                val uploader = media.optJSONObject("owner")?.optString("username")?.ifBlank { null } ?: "Instagram"
                val thumb = media.optString("display_url", "")
                return buildVideoInfo(
                    id = shortcode,
                    originalUrl = "https://www.instagram.com/p/$shortcode/",
                    title = caption.take(120),
                    uploaderName = uploader,
                    thumbnailUrl = thumb,
                    videoStreamUrl = videoUrl
                )
            }
        }

        val item = data.optJSONObject("xig_polaris_media")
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

        return buildVideoInfo(
            id = shortcode,
            originalUrl = "https://www.instagram.com/reel/$shortcode/",
            title = title.take(120),
            uploaderName = uploader,
            thumbnailUrl = thumbnail,
            videoStreamUrl = bestVideoUrl
        )
    }

    private fun loadOptionalSessionCookie(): String? {
        return try {
            val file = File("/sdcard/Tasker/DownDot/engine/ig_session.txt")
            if (!file.isFile || !file.canRead()) return null
            val raw = file.readText().trim()
            if (raw.isEmpty()) return null
            if (raw.contains("=")) raw else "sessionid=$raw"
        } catch (_: Exception) {
            null
        }
    }

    private fun Request.Builder.withOptionalSessionCookie(): Request.Builder {
        loadOptionalSessionCookie()?.let { header("Cookie", it) }
        return this
    }

    private fun Request.Builder.browserNavigationHeaders(): Request.Builder = this
        .header("User-Agent", USER_AGENT)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        .header("Accept-Language", "en-US,en;q=0.9")
        .header("Sec-Fetch-Dest", "document")
        .header("Sec-Fetch-Mode", "navigate")
        .header("Sec-Fetch-Site", "none")
        .header("Sec-Fetch-User", "?1")
        .header("Upgrade-Insecure-Requests", "1")
        .withOptionalSessionCookie()

    private fun normalizeEscapedHtml(html: String): String = html
        .replace("\\\\/", "/")
        .replace("\\/", "/")
        .replace("\\\\\"", "\"")
        .replace("\\\"", "\"")
        .replace("\\\\u0026", "&")
        .replace("\\u0026", "&")
        .replace("&amp;", "&")

    private data class SsrResult(val video: VideoInfo? = null, val gatingReason: String? = null)

    private fun trySsrHtml(shortcode: String, rawUrl: String, errors: MutableList<String>): SsrResult {
        val urls = listOf(
            "https://www.instagram.com/reel/$shortcode/",
            "https://www.instagram.com/p/$shortcode/"
        )
        var gatingReason: String? = null
        for (pageUrl in urls) {
            try {
                val req = Request.Builder()
                    .url(pageUrl)
                    .browserNavigationHeaders()
                    .build()
                val html = client.newCall(req).execute().use { it.body?.string() ?: "" }
                val normalized = normalizeEscapedHtml(html)

                val videoUrl = listOf(
                    Pattern.compile("\"video_versions\"\\s*:\\s*\\[\\s*\\{[^}]*?\"url\"\\s*:\\s*\"(https?://[^\"]+)\""),
                    Pattern.compile("\"video_url\"\\s*:\\s*\"(https?://[^\"]+)\"")
                ).firstNotNullOfOrNull { p ->
                    val m = p.matcher(normalized)
                    if (m.find()) m.group(1) else null
                }
                if (videoUrl == null) {
                    if (gatingReason == null) {
                        val gatingMatcher = Pattern.compile(
                            "\"gating_ruling\"\\s*:\\s*\\{[^}]*?\"title\"\\s*:\\s*\"([^\"]+)\""
                        ).matcher(normalized)
                        if (gatingMatcher.find()) {
                            gatingReason = gatingMatcher.group(1)?.ifBlank { null }
                        }
                    }
                    continue
                }

                val userMatcher = Pattern.compile("\"username\"\\s*:\\s*\"([^\"]+)\"").matcher(normalized)
                val uploader = if (userMatcher.find()) userMatcher.group(1)?.ifBlank { null } ?: "Instagram" else "Instagram"

                val titleMatcher = Pattern.compile("\"caption\"\\s*:\\s*\\{[^}]*?\"text\"\\s*:\\s*\"([^\"]+)\"").matcher(normalized)
                val title = if (titleMatcher.find()) {
                    titleMatcher.group(1)?.ifBlank { null } ?: "Instagram Reel ($shortcode)"
                } else "Instagram Reel ($shortcode)"

                return SsrResult(
                    video = buildVideoInfo(
                        id = shortcode,
                        originalUrl = rawUrl,
                        title = title.take(120),
                        uploaderName = uploader,
                        thumbnailUrl = "",
                        videoStreamUrl = videoUrl
                    )
                )
            } catch (e: Exception) {
                errors.add("ssr: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return SsrResult(gatingReason = gatingReason)
    }

    private fun tryEmbedHtml(shortcode: String, rawUrl: String, errors: MutableList<String>): VideoInfo? {
        val urls = listOf(
            "https://www.instagram.com/reel/$shortcode/embed/captioned/",
            "https://www.instagram.com/p/$shortcode/embed/captioned/",
            "https://www.instagram.com/p/$shortcode/embed/",
            "https://www.instagram.com/reel/$shortcode/embed/"
        )
        for (embedUrl in urls) {
            try {
                val embedReq = Request.Builder()
                    .url(embedUrl)
                    .browserNavigationHeaders()
                    .build()

                val html = client.newCall(embedReq).execute().use { it.body?.string() ?: "" }
                val normalized = normalizeEscapedHtml(html)

                val videoUrl = listOf(
                    Pattern.compile("\"video_url\"\\s*:\\s*\"(https?://[^\"]+)\""),
                    Pattern.compile("https?://[^\"'\\s<>]+\\.mp4[^\"'\\s<>]*")
                ).firstNotNullOfOrNull { p ->
                    val m = p.matcher(normalized)
                    if (m.find()) (if (m.groupCount() >= 1) m.group(1) else m.group(0)) else null
                } ?: continue

                val tMatcher = Pattern.compile("<title>(.*?)</title>").matcher(html)
                val title = if (tMatcher.find()) {
                    tMatcher.group(1)?.substringBefore("on Instagram")?.trim()?.ifBlank { null } ?: "Instagram Video"
                } else "Instagram Video"

                return buildVideoInfo(
                    id = shortcode,
                    originalUrl = rawUrl,
                    title = title,
                    uploaderName = "Instagram",
                    thumbnailUrl = "",
                    videoStreamUrl = videoUrl
                )
            } catch (e: Exception) {
                errors.add("embed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return null
    }

    private data class OpenGraphResult(val video: VideoInfo? = null, val isImageOnly: Boolean = false)

    private fun tryOpenGraph(shortcode: String, rawUrl: String, errors: MutableList<String>): OpenGraphResult {
        return try {
            val req = Request.Builder()
                .url("https://www.instagram.com/p/$shortcode/")
                .header("User-Agent", "WhatsApp/2.23.20.0")
                .header("Accept", "text/html")
                .build()

            val html = client.newCall(req).execute().use { it.body?.string() ?: "" }
            val videoMatcher = Pattern.compile(
                "<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']"
            ).matcher(html)
            if (videoMatcher.find()) {
                val videoUrl = videoMatcher.group(1)?.replace("&amp;", "&") ?: ""
                if (videoUrl.isBlank()) return OpenGraphResult()
                val titleMatcher = Pattern.compile(
                    "<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']"
                ).matcher(html)
                val title = if (titleMatcher.find()) {
                    titleMatcher.group(1)?.substringBefore(":")?.trim()?.ifBlank { "Instagram Video" } ?: "Instagram Video"
                } else "Instagram Video"
                return OpenGraphResult(
                    video = buildVideoInfo(
                        id = shortcode,
                        originalUrl = rawUrl,
                        title = title.take(120),
                        uploaderName = "Instagram",
                        thumbnailUrl = "",
                        videoStreamUrl = videoUrl
                    )
                )
            }

            val isSingleImage = html.contains("wa:post_type\" content=\"single_image\"") ||
                html.contains("wa:post_type' content='single_image'")
            OpenGraphResult(isImageOnly = isSingleImage)
        } catch (e: Exception) {
            errors.add("og: ${e.javaClass.simpleName}: ${e.message}")
            OpenGraphResult()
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
