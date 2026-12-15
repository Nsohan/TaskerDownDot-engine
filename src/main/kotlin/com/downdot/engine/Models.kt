package com.downdot.engine

enum class FormatType {
    VIDEO_PROGRESSIVE,
    VIDEO_DASH_MUX,
    AUDIO_ORIGINAL,
    AUDIO_EXTRACT_M4A
}

data class FormatItem(
    val id: String,
    val title: String,
    val extension: String,
    val formatType: FormatType,
    val qualityLabel: String,
    val videoStreamUrl: String? = null,
    val audioStreamUrl: String? = null,
    val estimatedSizeBytes: Long = 0L,
    val itag: Int = 0
) {
    fun displayLabel(): String {
        val sizePart = if (estimatedSizeBytes > 0L) {
            " • ${formatBytes(estimatedSizeBytes)}"
        } else {
            ""
        }
        return "$title$sizePart"
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "Unknown"
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            val gb = mb / 1024.0
            return when {
                gb >= 1.0 -> String.format("%.2f GB", gb)
                mb >= 1.0 -> String.format("%.1f MB", mb)
                else -> String.format("%.0f KB", kb)
            }
        }
    }
}

data class VideoInfo(
    val id: String,
    val platform: String,
    val originalUrl: String,
    val title: String,
    val uploaderName: String,
    val thumbnailUrl: String,
    val durationSeconds: Long,
    val formats: List<FormatItem>
)
