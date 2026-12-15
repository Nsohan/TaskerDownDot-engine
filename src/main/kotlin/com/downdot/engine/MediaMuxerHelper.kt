package com.downdot.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

object MediaMuxerHelper {

    private const val BUFFER_SIZE = 1024 * 1024 // 1 MB sample buffer

    /**
     * Losslessly muxes a video-only MP4 stream and an audio-only M4A stream into a single MP4 file
     * using Android's native MediaExtractor + MediaMuxer (zero FFmpeg / .so dependencies).
     */
    fun muxVideoAndAudio(videoFile: File, audioFile: File, outputMp4: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIdx = findTrack(videoExtractor, "video/")
            if (videoTrackIdx < 0) throw IllegalStateException("No video track in ${videoFile.name}")
            videoExtractor.selectTrack(videoTrackIdx)
            val videoFormat = videoExtractor.getTrackFormat(videoTrackIdx)

            val audioTrackIdx = findTrack(audioExtractor, "audio/")
            if (audioTrackIdx < 0) throw IllegalStateException("No audio track in ${audioFile.name}")
            audioExtractor.selectTrack(audioTrackIdx)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIdx)

            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            copySamples(videoExtractor, muxer, outVideoTrack)
            copySamples(audioExtractor, muxer, outAudioTrack)
        } finally {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Extracts the audio track from a video container (e.g. IG/FB MP4) into a standalone M4A file.
     */
    fun extractAudioToM4a(inputVideo: File, outputM4a: File) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        try {
            extractor.setDataSource(inputVideo.absolutePath)
            val audioTrackIdx = findTrack(extractor, "audio/")
            if (audioTrackIdx < 0) throw IllegalStateException("No audio track in ${inputVideo.name}")
            extractor.selectTrack(audioTrackIdx)
            val audioFormat = extractor.getTrackFormat(audioTrackIdx)

            muxer = MediaMuxer(outputM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            copySamples(extractor, muxer, outAudioTrack)
        } finally {
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun copySamples(extractor: MediaExtractor, muxer: MediaMuxer, outTrackIndex: Int) {
        val buffer = ByteBuffer.allocate(BUFFER_SIZE)
        val info = MediaCodec.BufferInfo()
        while (true) {
            info.offset = 0
            info.size = extractor.readSampleData(buffer, 0)
            if (info.size < 0) break
            info.presentationTimeUs = extractor.sampleTime
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(outTrackIndex, buffer, info)
            extractor.advance()
        }
    }
}
