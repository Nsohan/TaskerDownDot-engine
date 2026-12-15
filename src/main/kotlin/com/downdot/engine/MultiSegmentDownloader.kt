package com.downdot.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

object MultiSegmentDownloader {

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
    private const val BUFFER_SIZE = 64 * 1024
    private const val CHUNK_SIZE = 1536 * 1024L // 1.5 MB chunks
    private const val WORKER_COUNT = 6

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        })
        .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun download(
        url: String,
        targetFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long, speedText: String) -> Unit
    ) {
        val probeInfo = probeStream(url)
        if (probeInfo.supportsRange && probeInfo.contentLength > 1024 * 1024) {
            downloadDynamicChunked(url, targetFile, probeInfo.contentLength, onProgress)
        } else {
            downloadSingleStream(url, targetFile, probeInfo.contentLength, onProgress)
        }
    }

    private data class ProbeResult(val contentLength: Long, val supportsRange: Boolean)

    private fun probeStream(url: String): ProbeResult {
        return try {
            val probeReq = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Range", "bytes=0-0")
                .header("Accept", "*/*")
                .header("Accept-Encoding", "identity")
                .build()

            httpClient.newCall(probeReq).execute().use { response ->
                if (response.code == 206) {
                    val contentRange = response.header("Content-Range")
                    var totalLength = -1L
                    if (!contentRange.isNullOrBlank()) {
                        val matcher = Pattern.compile("/(\\d+)").matcher(contentRange)
                        if (matcher.find()) {
                            totalLength = matcher.group(1)?.toLongOrNull() ?: -1L
                        }
                    }
                    if (totalLength <= 0L) {
                        totalLength = response.body?.contentLength() ?: -1L
                    }
                    ProbeResult(totalLength, true)
                } else {
                    val len = response.body?.contentLength() ?: -1L
                    val accepts = response.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                    ProbeResult(len, accepts)
                }
            }
        } catch (_: Exception) {
            ProbeResult(-1L, false)
        }
    }

    private suspend fun downloadDynamicChunked(
        url: String,
        targetFile: File,
        totalBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long, speedText: String) -> Unit
    ) = coroutineScope {
        val stateFile = File(targetFile.parentFile, "${targetFile.name}.chunks")
        val totalChunks = ((totalBytes + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
        val completedChunks = BooleanArray(totalChunks)

        var initialDownloaded = 0L
        if (stateFile.exists() && stateFile.length() == totalChunks.toLong() && targetFile.exists() && targetFile.length() == totalBytes) {
            try {
                val stateBytes = stateFile.readBytes()
                for (i in 0 until totalChunks) {
                    if (stateBytes[i] == 1.toByte()) {
                        completedChunks[i] = true
                        val startByte = i * CHUNK_SIZE
                        val endByte = minOf(startByte + CHUNK_SIZE - 1, totalBytes - 1)
                        initialDownloaded += (endByte - startByte + 1)
                    }
                }
            } catch (_: Exception) {
                stateFile.delete()
            }
        }

        if (!stateFile.exists() || stateFile.length() != totalChunks.toLong()) {
            try {
                RandomAccessFile(stateFile, "rw").use { it.setLength(totalChunks.toLong()) }
            } catch (_: Exception) {}
        }

        val raf = RandomAccessFile(targetFile, "rw")
        try {
            if (raf.length() != totalBytes) raf.setLength(totalBytes)
        } catch (_: Exception) {}

        val channel = raf.channel
        val totalDownloaded = AtomicLong(initialDownloaded)
        val nextChunkIndex = AtomicInteger(0)

        fun getNextChunk(): Int {
            while (true) {
                val idx = nextChunkIndex.getAndIncrement()
                if (idx >= totalChunks) return -1
                if (!completedChunks[idx]) return idx
            }
        }

        val activeWorkers = minOf(WORKER_COUNT, totalChunks)
        var lastUpdateTime = System.currentTimeMillis()
        var lastUpdateBytes = initialDownloaded

        fun notifyProgress(currentTotal: Long) {
            val now = System.currentTimeMillis()
            if (now - lastUpdateTime >= 300) {
                synchronized(totalDownloaded) {
                    if (now - lastUpdateTime >= 300) {
                        val durationSec = (now - lastUpdateTime) / 1000.0
                        val deltaBytes = currentTotal - lastUpdateBytes
                        val speedKBps = if (durationSec > 0) (deltaBytes / 1024.0) / durationSec else 0.0
                        val speedText = if (speedKBps >= 1024.0) {
                            String.format("%.1f MB/s", speedKBps / 1024.0)
                        } else {
                            String.format("%.0f KB/s", speedKBps)
                        }
                        lastUpdateTime = now
                        lastUpdateBytes = currentTotal
                        onProgress(currentTotal, totalBytes, speedText)
                    }
                }
            }
        }

        try {
            val workers = (0 until activeWorkers).map {
                async(Dispatchers.IO) {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val chunkIdx = getNextChunk()
                        if (chunkIdx < 0 || chunkIdx >= totalChunks) break

                        val startByte = chunkIdx * CHUNK_SIZE
                        val endByte = minOf(startByte + CHUNK_SIZE - 1, totalBytes - 1)

                        var attempts = 0
                        var success = false
                        var lastError: Exception? = null

                        while (attempts < 3 && !success) {
                            currentCoroutineContext().ensureActive()
                            attempts++
                            try {
                                downloadChunkWithChannel(
                                    url = url,
                                    channel = channel,
                                    startByte = startByte,
                                    endByte = endByte,
                                    onChunkBytes = { bytesRead ->
                                        val cur = totalDownloaded.addAndGet(bytesRead.toLong())
                                        notifyProgress(cur)
                                    }
                                )
                                success = true
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                lastError = e
                                if (attempts < 3) delay(250L * attempts)
                            }
                        }

                        if (!success) throw lastError ?: Exception("Failed chunk $chunkIdx")

                        completedChunks[chunkIdx] = true
                        try {
                            synchronized(stateFile) {
                                RandomAccessFile(stateFile, "rw").use { rafState ->
                                    rafState.seek(chunkIdx.toLong())
                                    rafState.write(1)
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }

            workers.awaitAll()
            try { stateFile.delete() } catch (_: Exception) {}
            onProgress(totalBytes, totalBytes, "Done")
        } finally {
            try { channel.close() } catch (_: Exception) {}
            try { raf.close() } catch (_: Exception) {}
        }
    }

    private suspend fun downloadChunkWithChannel(
        url: String,
        channel: java.nio.channels.FileChannel,
        startByte: Long,
        endByte: Long,
        onChunkBytes: (Int) -> Unit
    ) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Range", "bytes=$startByte-$endByte")
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
            .header("Connection", "keep-alive")
            .build()

        val response = httpClient.newCall(request).execute()
        if (!response.isSuccessful && response.code != 206) {
            throw Exception("HTTP ${response.code}: ${response.message}")
        }

        val body = response.body ?: throw Exception("Empty response body")
        val inputStream: InputStream = body.byteStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var bytesRead: Int
        var currentWritePos = startByte

        try {
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                currentCoroutineContext().ensureActive()
                val byteBuffer = ByteBuffer.wrap(buffer, 0, bytesRead)
                while (byteBuffer.hasRemaining()) {
                    val written = channel.write(byteBuffer, currentWritePos)
                    currentWritePos += written
                }
                onChunkBytes(bytesRead)
            }
        } finally {
            try { inputStream.close() } catch (_: Exception) {}
            try { body.close() } catch (_: Exception) {}
        }
    }

    private suspend fun downloadSingleStream(
        url: String,
        targetFile: File,
        knownLength: Long,
        onProgress: (bytesRead: Long, totalBytes: Long, speedText: String) -> Unit
    ) {
        val existingBytes = if (targetFile.exists()) targetFile.length() else 0L
        val canResume = existingBytes > 0 && knownLength > 0 && existingBytes < knownLength

        val rangeHeader = if (canResume) "bytes=$existingBytes-" else "bytes=0-"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Range", rangeHeader)
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
            .header("Connection", "keep-alive")
            .build()

        val response = httpClient.newCall(request).execute()
        if (!response.isSuccessful && response.code != 206) {
            throw Exception("HTTP ${response.code}: ${response.message}")
        }

        val body = response.body ?: throw Exception("Empty response body")
        val isAppending = canResume && response.code == 206
        val totalLength = if (knownLength > 0) knownLength else body.contentLength()
        val inputStream: InputStream = body.byteStream()
        val outputStream = FileOutputStream(targetFile, isAppending)

        val buffer = ByteArray(BUFFER_SIZE)
        var totalBytesRead = if (isAppending) existingBytes else 0L
        var bytesRead: Int
        var lastUpdateTime = System.currentTimeMillis()
        var bytesSinceLastUpdate = 0L

        try {
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                currentCoroutineContext().ensureActive()
                outputStream.write(buffer, 0, bytesRead)
                totalBytesRead += bytesRead
                bytesSinceLastUpdate += bytesRead

                val now = System.currentTimeMillis()
                if (now - lastUpdateTime >= 300) {
                    val durationSec = (now - lastUpdateTime) / 1000.0
                    val speedKBps = if (durationSec > 0) (bytesSinceLastUpdate / 1024.0) / durationSec else 0.0
                    val speedText = if (speedKBps >= 1024.0) {
                        String.format("%.1f MB/s", speedKBps / 1024.0)
                    } else {
                        String.format("%.0f KB/s", speedKBps)
                    }
                    onProgress(totalBytesRead, totalLength, speedText)
                    lastUpdateTime = now
                    bytesSinceLastUpdate = 0L
                }
            }
            outputStream.flush()
            onProgress(totalBytesRead, totalLength, "Done")
        } finally {
            try { outputStream.close() } catch (_: Exception) {}
            try { inputStream.close() } catch (_: Exception) {}
            try { body.close() } catch (_: Exception) {}
        }
    }
}
