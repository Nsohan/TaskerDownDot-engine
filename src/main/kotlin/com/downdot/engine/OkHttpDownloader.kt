package com.downdot.engine

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class OkHttpDownloader : Downloader() {

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    }

    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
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
                val host = url.host
                val cookies = mutableListOf<Cookie>()
                cookieStore[host]?.let { synchronized(it) { cookies.addAll(it) } }

                if (host.contains("youtube.com")) {
                    if (cookies.none { it.name == "SOCS" }) {
                        Cookie.parse(url, "SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg; Path=/; Domain=.youtube.com")
                            ?.let { cookies.add(it) }
                    }
                    if (cookies.none { it.name == "CONSENT" }) {
                        Cookie.parse(url, "CONSENT=PENDING+999; Path=/; Domain=.youtube.com")
                            ?.let { cookies.add(it) }
                    }
                }
                return cookies
            }
        })
        .addInterceptor { chain ->
            val original = chain.request()
            val reqBuilder = original.newBuilder()
            if (original.header("User-Agent") == null) {
                reqBuilder.header("User-Agent", USER_AGENT)
            }
            if (original.header("Accept-Language") == null) {
                reqBuilder.header("Accept-Language", "en-US,en;q=0.9")
            }
            chain.proceed(reqBuilder.build())
        }
        .build()

    @Throws(IOException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val reqBuilder = okhttp3.Request.Builder().url(url)
        headers.forEach { (headerName, headerValues) ->
            if (headerValues.isNotEmpty()) {
                reqBuilder.header(headerName, headerValues[0])
            }
        }

        when {
            httpMethod.equals("POST", ignoreCase = true) -> {
                val body = dataToSend?.toRequestBody() ?: ByteArray(0).toRequestBody()
                reqBuilder.post(body)
            }
            httpMethod.equals("HEAD", ignoreCase = true) -> reqBuilder.head()
            else -> reqBuilder.get()
        }

        val okResponse = client.newCall(reqBuilder.build()).execute()
        val responseBody = okResponse.body?.string() ?: ""
        val responseHeaders = mutableMapOf<String, List<String>>()
        okResponse.headers.names().forEach { name ->
            responseHeaders[name] = okResponse.headers.values(name)
        }

        return Response(
            okResponse.code,
            okResponse.message,
            responseHeaders,
            responseBody,
            okResponse.request.url.toString()
        )
    }
}
