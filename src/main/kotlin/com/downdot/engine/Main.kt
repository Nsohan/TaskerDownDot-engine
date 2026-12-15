package com.downdot.engine

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

object Main {

    @JvmStatic
    fun main(args: Array<String>) {
        var mode = "check"
        var url: String? = null
        var formatId: String? = null
        var outDirPath = "/sdcard/Download/DownDot"
        var progressFile: String? = null

        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--mode" -> if (i + 1 < args.size) mode = args[++i]
                "--url" -> if (i + 1 < args.size) url = args[++i]
                "--format" -> if (i + 1 < args.size) formatId = args[++i]
                "--out" -> if (i + 1 < args.size) outDirPath = args[++i]
                "--progressfile" -> if (i + 1 < args.size) progressFile = args[++i]
                "--help" -> {
                    printUsage()
                    return
                }
            }
            i++
        }

        when (mode) {
            "check" -> {
                val out = JSONObject().apply {
                    put("ok", true)
                    put("engine", "downdot-engine")
                    put("version", "1.0.0")
                    put("platforms", JSONArray(listOf("YouTube", "Instagram", "Facebook")))
                }
                println(out.toString())
            }

            "info" -> {
                val rawUrl = url?.trim().orEmpty()
                if (rawUrl.isEmpty()) {
                    printErrorAndExit("Missing --url")
                }
                val info = runBlocking { extractByUrl(rawUrl) }.getOrElse { err ->
                    printErrorAndExit(err.message ?: err.javaClass.simpleName)
                }

                val formatsJson = JSONArray()
                info.formats.forEach { fmt ->
                    formatsJson.put(
                        JSONObject().apply {
                            put("id", fmt.id)
                            put("title", fmt.title)
                            put("ext", fmt.extension)
                            put("quality", fmt.qualityLabel)
                            put("type", fmt.formatType.name)
                            put("sizeBytes", fmt.estimatedSizeBytes)
                            put("label", fmt.displayLabel())
                        }
                    )
                }

                val out = JSONObject().apply {
                    put("ok", true)
                    put("id", info.id)
                    put("platform", info.platform)
                    put("title", info.title)
                    put("uploader", info.uploaderName)
                    put("duration", info.durationSeconds)
                    put("thumbnail", info.thumbnailUrl)
                    put("formats", formatsJson)
                }
                println(out.toString())
            }

            "download" -> {
                val rawUrl = url?.trim().orEmpty()
                if (rawUrl.isEmpty()) {
                    printErrorAndExit("Missing --url")
                }

                val info = runBlocking { extractByUrl(rawUrl) }.getOrElse { err ->
                    printErrorAndExit(err.message ?: err.javaClass.simpleName)
                }

                if (info.formats.isEmpty()) {
                    printErrorAndExit("No downloadable formats found.")
                }

                val chosen = if (formatId.isNullOrBlank() || formatId == "best") {
                    info.formats.first()
                } else {
                    info.formats.find { it.id == formatId }
                        ?: printErrorAndExit("Format '$formatId' not found.")
                }

                val outDir = File(outDirPath)
                if (!outDir.exists() && !outDir.mkdirs()) {
                    printErrorAndExit("Cannot create output directory: $outDirPath")
                }

                val baseName = sanitizeFileName(info.title).ifBlank { "DownDot_${System.currentTimeMillis()}" }
                val finalFile = uniqueTargetFile(outDir, baseName, chosen.extension)
                val tmpDir = File(outDir, ".tmp_${System.currentTimeMillis()}").apply { mkdirs() }
                val prog = progressFile?.let { File(it) }

                try {
                    runBlocking {
                        when (chosen.formatType) {
                            FormatType.VIDEO_PROGRESSIVE -> {
                                val srcUrl = chosen.videoStreamUrl ?: error("Missing video stream URL")
                                val tmpOut = File(tmpDir, "video.${chosen.extension}")
                                MultiSegmentDownloader.download(srcUrl, tmpOut) { read, total, speed ->
                                    writeProgress(prog, "Downloading", read, total, speed)
                                }
                                moveOrCopy(tmpOut, finalFile)
                            }

                            FormatType.AUDIO_ORIGINAL -> {
                                val srcUrl = chosen.audioStreamUrl ?: error("Missing audio stream URL")
                                val tmpOut = File(tmpDir, "audio.${chosen.extension}")
                                MultiSegmentDownloader.download(srcUrl, tmpOut) { read, total, speed ->
                                    writeProgress(prog, "Downloading audio", read, total, speed)
                                }
                                moveOrCopy(tmpOut, finalFile)
                            }

                            FormatType.VIDEO_DASH_MUX -> {
                                val vUrl = chosen.videoStreamUrl ?: error("Missing DASH video URL")
                                val aUrl = chosen.audioStreamUrl ?: error("Missing DASH audio URL")
                                val tmpVideo = File(tmpDir, "video.mp4")
                                val tmpAudio = File(tmpDir, "audio.m4a")

                                MultiSegmentDownloader.download(vUrl, tmpVideo) { read, total, speed ->
                                    writeProgress(prog, "Downloading video", read, total, speed)
                                }
                                MultiSegmentDownloader.download(aUrl, tmpAudio) { read, total, speed ->
                                    writeProgress(prog, "Downloading audio", read, total, speed)
                                }
                                writeProgress(prog, "Muxing MP4", 1, 1, "")
                                MediaMuxerHelper.muxVideoAndAudio(tmpVideo, tmpAudio, finalFile)
                            }

                            FormatType.AUDIO_EXTRACT_M4A -> {
                                val vUrl = chosen.videoStreamUrl ?: error("Missing video URL")
                                val tmpVideo = File(tmpDir, "source.mp4")
                                MultiSegmentDownloader.download(vUrl, tmpVideo) { read, total, speed ->
                                    writeProgress(prog, "Downloading", read, total, speed)
                                }
                                writeProgress(prog, "Extracting M4A", 1, 1, "")
                                MediaMuxerHelper.extractAudioToM4a(tmpVideo, finalFile)
                            }
                        }
                    }
                } catch (e: Exception) {
                    tmpDir.deleteRecursively()
                    printErrorAndExit(e.message ?: e.javaClass.simpleName)
                } finally {
                    tmpDir.deleteRecursively()
                }

                scanMediaFile(finalFile)
                writeProgress(prog, "Complete", finalFile.length(), finalFile.length(), "Done")

                val out = JSONObject().apply {
                    put("ok", true)
                    put("platform", info.platform)
                    put("title", info.title)
                    put("format", chosen.id)
                    put("ext", chosen.extension)
                    put("file", finalFile.absolutePath)
                    put("sizeBytes", finalFile.length())
                }
                println(out.toString())
            }

            else -> printErrorAndExit("Unknown --mode '$mode'")
        }
    }

    private suspend fun extractByUrl(rawUrl: String): Result<VideoInfo> {
        val lower = rawUrl.lowercase()
        return when {
            lower.contains("instagram.com") || lower.contains("instagr.am") -> InstagramExtractor.extract(rawUrl)
            lower.contains("facebook.com") || lower.contains("fb.watch") || lower.contains("fb.com") -> FacebookExtractor.extract(rawUrl)
            else -> YouTubeExtractorService.extract(rawUrl)
        }
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
    }

    private fun uniqueTargetFile(dir: File, baseName: String, ext: String): File {
        var candidate = File(dir, "$baseName.$ext")
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "${baseName}_$idx.$ext")
            idx++
        }
        return candidate
    }

    private fun moveOrCopy(src: File, dst: File) {
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun writeProgress(file: File?, stage: String, read: Long, total: Long, speed: String) {
        if (file == null) return
        try {
            val pct = if (total > 0) ((read * 100) / total).toInt().coerceIn(0, 100) else 0
            file.writeText("$stage: $pct% ($speed)")
        } catch (_: Exception) {}
    }

    private fun scanMediaFile(file: File) {
        try {
            ProcessBuilder(
                "am", "broadcast",
                "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                "-d", "file://${file.absolutePath}"
            ).start()
        } catch (_: Exception) {}
    }

    private fun printErrorAndExit(message: String): Nothing {
        val err = JSONObject().apply {
            put("ok", false)
            put("error", message)
        }
        println(err.toString())
        exitProcess(1)
    }

    private fun printUsage() {
        println(
            """
            downdot-engine CLI (app_process)
              --mode check
              --mode info --url <url>
              --mode download --url <url> [--format <id|best>] [--out <dir>] [--progressfile <path>]
            """.trimIndent()
        )
    }
}
