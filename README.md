# ⚡ MediaOrganizer (`v1.1.0`)

MediaOrganizer is an intelligent, automated Android application built with Kotlin and Jetpack Compose (Material 3) that takes the hassle out of organizing your downloaded movies and TV series. It scans unstructured media folders, automatically fetches accurate metadata and IMDb ratings, aligns rating columns cleanly inside destination folders, renames files with customizable templates, and organizes everything with one-tap undo.

**Developed by [Dastgir Siddiq](https://github.com/Dastgir-Siddiq)**

---

## 🆕 What's New in v1.1.0

- **⭐ Full IMDb Rating Integration (Movies, TV Seasons & Episodes):**
  - Streams official IMDb datasets (`title.episode.tsv.gz` & `title.ratings.tsv.gz`) in a single low-memory batched pass with atomic caching, live progress reporting, and 7-day TTL.
  - Multi-layer ID resolution & fallbacks: IMDb Suggestion API, Cinemeta catalogs/meta, TVMaze `externals.imdb`, optional OMDb API, and WAF-safe direct IMDb HTML fallbacks (never caching HTTP 202 WAF or network failures permanently).
  - Whole-season arithmetic mean episode ratings (`01 [★ IMDb - 8.8]/`) and multi-episode range averages (`S01E01-E02`).
  - Automatic IMDb tag stripping (`[...IMDb...]` / `【...IMDb...】`) when re-running or toggling ratings off.
- **📐 Visual Column Alignment Engine:**
  - Two-pass folder calculation measuring clean stems (including existing files in destination folders) to align `[★ IMDb - X.X]` badges in a clean vertical column.
  - Supports **Proportional (`android.graphics.Paint`)** for file managers/players and **Monospace** mode for terminals, with configurable column gap and strict 240-byte UTF-8 filename safety cap.
  - Automatically re-aligns pre-existing files and synchronized subtitles (including `.en.forced.srt`, `.en.sdh.srt`) without unnecessary re-fetches.
- **🧭 Developer About & In-App Update Checker:**
  - Tap **Dastgir Siddiq** in the top-right header on any tab to view build details, repository overview, direct GitHub link, and check/download updates directly from GitHub Releases.

---

## ✨ Features

### 🔍 Intelligent Media Scanning & Camera Exclusion
- **Smart Classification:** Automatically distinguishes between Movies (`Title (Year)`) and TV Series (`S01E01`, `1x01`) based on release patterns while stripping any prior IMDb tags.
- **Camera & Recording Filter:** Excludes personal camera recordings, DCIM folders, screen captures, voice notes, and burst photos (`Recording (1) 2024.mp4`, `VID_2024...`, `PXL_...`, `IMG_...`).

### ⭐ IMDb Ratings & Column Alignment
- **Movies:** `Movie Name (2024)    [★ IMDb - 8.2].mkv`
- **TV Season Folder:** `01 [★ IMDb - 8.8]/` (when TV season rating is enabled; otherwise `01/`)
- **TV Episodes:** `Show Name S01E01 - Episode Title    [★ IMDb - 9.0].mkv` (episode-only rating, aligned per season folder)
- **Settings Controls:** Toggle Movie/Season/Episode ratings independently, toggle column alignment, switch Proportional vs. Monospace measurement, adjust column gap spacing, customize the rating badge pattern, and refresh IMDb dataset cache on demand.

### 🏷️ Custom Naming Templates & Audio Languages
- **Dynamic Placeholders:** `{title}`, `{year}`, `{show}`, `{season}`, `{episode}`, `{episode_title}`, `{resolution}`, `{codec}`, `{audio}`, `{audio_languages}`, `{source}`, `{hdr}`, `{edition}`.
- **Audio Language Extraction:** Detects audio track languages accurately while ignoring subtitle-only language markers.

### 🔄 One-Tap Undo & Transaction History
- **Organize Undo:** Every organize batch (including re-aligned existing folder files and companion subtitles) is stored in a local Room SQLite database and can be reverted cleanly in one tap.
- **Cleanup Undo:** Junk cleanup batches stage removed files in a secure trash directory and track deleted empty folders for full restoration.

### 🌐 Live Online Metadata Fetching (TVMaze + Wikipedia)
- Cross-checks TVMaze and Wikipedia episode tables with title-hint validation and uniform offset detection so season splits (such as Fox vs. TBS or missing premiere episodes) always resolve accurately.

### 🐕 Background Watchdog (WorkManager) & 🎛️ Quick Settings Tile
- Periodic background scanning when idle or charging with interactive **Preview** and **Organize Now** notifications.
- Quick Settings tile (`Scan Media`) for one-tap background scanning from Android Quick Settings.

### 📋 Live Terminal Logs, Config Backup/Restore & Localization
- Export live terminal logs as `.txt` or `.json`.
- Import/export all paths, exclusions, junk folders, templates, watchdog settings, and IMDb preferences in a single JSON backup file.
- Localized in **English, Hindi (हिन्दी), Telugu (తెలుగు), Tamil (தமிழ்), Kannada (ಕನ್ನಡ), Malayalam (മലയാളം), and Simplified Chinese (简体中文)**.

---

## 🛠️ Architecture & Tech Stack

- **Language:** Kotlin 1.9.22
- **UI Framework:** Jetpack Compose with Material 3 (Cyberpunk Neon Dark Theme)
- **Database:** AndroidX Room 2.6.1 (KSP, schema v4 with non-destructive migrations)
- **Background Tasks:** AndroidX WorkManager 2.9.0
- **Networking & Parsing:** OkHttp 4.12.0, Gson 2.10.1, Jsoup 1.17.2, GZIP streaming (`java.util.zip.GZIPInputStream`)
- **Testing:** JUnit 4 unit test suite (`./gradlew test lintDebug assembleDebug`)

---

## 📦 Building and Testing

### Prerequisites
- JDK 17 or JDK 21
- Android SDK 34 (Android 14)

### Run Tests & Lint
```bash
./gradlew test lintDebug
```

### Build Debug APK
```bash
./gradlew assembleDebug
```
The compiled APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.

---

## 📄 License
This project is developed and maintained by **Dastgir Siddiq**. All rights reserved.
