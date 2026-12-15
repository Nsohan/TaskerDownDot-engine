# TaskerDownDot-engine (`downdot-engine`)

Headless Android `app_process` media extraction and download engine (`downdot-engine.jar`) for **Tasker**, supporting **YouTube**, **Instagram**, and **Facebook** with zero installable APK and zero FFmpeg / `.so` native dependencies.

---

## Features

- **Pure Single-File DEX JAR (`~3 MB`):** Bundles `NewPipeExtractor`, `OkHttp`, and Kotlin Coroutines into a standalone `app_process` engine (`downdot-engine.jar`).
- **Multi-Platform Extraction:**
  - **YouTube:** Progressive MP4 (360p/720p), DASH MP4 + M4A muxed (1080p / 2K / 4K), and original M4A (AAC) audio with exact stream byte sizes (`itagItem.contentLength`).
  - **Instagram:** Public Reels, Posts, and Videos (HD MP4 + extracted M4A audio) via Polaris GraphQL & Embed fallback.
  - **Facebook:** Public Watch clips, Reels, and Posts (HD/SD MP4 + extracted M4A audio).
- **Zero FFmpeg / Native Libraries:** Uses Android's built-in `MediaExtractor` + `MediaMuxer` for lossless DASH MP4+M4A muxing and M4A audio extraction.
- **High-Speed Multi-Segment Downloader:** 6-worker parallel HTTP range downloader with resume support.
- **Tasker Scene Ready:** `--mode info` outputs clean JSON for Tasker's `ArraysMergeTemplate` Scene V2 format picker.

---

## Architecture

```text
src/main/kotlin/com/downdot/engine/
├── Main.kt                    # CLI entry point (--mode check | info | download)
├── Models.kt                  # VideoInfo, FormatItem, FormatType
├── OkHttpDownloader.kt        # NewPipe Downloader backed by OkHttp 4.12
├── YouTubeExtractorService.kt # NewPipeExtractor v0.26.5 + exact Content-Length sizing
├── InstagramExtractor.kt      # Polaris GraphQL + Embed HTML extractor
├── FacebookExtractor.kt       # Facebook HD/SD stream extractor
├── MultiSegmentDownloader.kt  # 6-worker parallel chunked downloader
└── MediaMuxerHelper.kt        # Android MediaExtractor + MediaMuxer (DASH & M4A)
```

---

## Build & Deploy (Windows PowerShell)

### Prerequisites
- **JDK 21** (targeting JVM 17)
- **Android SDK** (`platforms/android-36/android.jar` and `build-tools/35.0.0/d8.bat`)

### Build `downdot-engine.jar`
```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```
Output: `build\downdot-engine.jar` (includes `okhttp3/internal/publicsuffix/*` and `org/mozilla/javascript/resources/*`).

### Push to Device
```powershell
adb shell mkdir -p /sdcard/Tasker/DownDot/engine
adb push .\build\downdot-engine.jar /sdcard/Tasker/DownDot/engine/downdot-engine.jar
```

---

## CLI Usage (`app_process`)

### 1. Diagnostics Check
```sh
CLASSPATH=/sdcard/Tasker/DownDot/engine/downdot-engine.jar app_process /sdcard/Tasker/DownDot/engine com.downdot.engine.Main --mode check
```

### 2. Fetch Video Info & Formats (JSON)
```sh
CLASSPATH=/sdcard/Tasker/DownDot/engine/downdot-engine.jar app_process /sdcard/Tasker/DownDot/engine com.downdot.engine.Main --mode info --url "https://youtu.be/..."
```

### 3. Download & Mux/Save
```sh
CLASSPATH=/sdcard/Tasker/DownDot/engine/downdot-engine.jar app_process /sdcard/Tasker/DownDot/engine com.downdot.engine.Main --mode download --url "https://youtu.be/..." --format "yt_1080p" --out "/sdcard/Download/DownDot"
```
Optional flag: `--progressfile /sdcard/Tasker/DownDot/progress.txt`

---

## Tasker Integration Flow

1. Set `%link` in Tasker (YouTube, Instagram, or Facebook URL).
2. **Run Shell** (`Use Root: true`): run `--mode info --url "%link"` and store stdout in `%info_raw`.
3. Parse `%info_raw` with **Variable Set** (`Structure Output (JSON, etc): true`) into `%info_json`.
4. Populate `%fmt_id` (`%info_json.formats.id()`) and `%fmt_label` (`%info_json.formats.label()`), then **Show Scene v2** (`DownDot Picker`, `DialogWithResult`).
5. On format selection (`%chosen_format`), **Run Shell** (`Use Root: true`): run `--mode download --url "%link" --format "%chosen_format" --out "/sdcard/Download/DownDot"`.
6. Downloads are saved to `/sdcard/Download/DownDot/` and indexed via `MEDIA_SCANNER_SCAN_FILE`.
