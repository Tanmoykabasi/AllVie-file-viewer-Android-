<div align="center">
  <img src="app_icon.svg" alt="AllVie app icon" width="128" height="128" />
  <h1>AllVie v4.2 📁</h1>
  <p><strong>Android reader for PDFs, documents, spreadsheets, and presentations</strong></p>
  <p>
    <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-1E5EFF?style=for-the-badge&amp;logo=android&amp;logoColor=white" alt="Minimum Android version: 8.0 (API 26)" />
    <img src="https://img.shields.io/badge/Version-4.2-16A34A?style=for-the-badge" alt="Version 4.2" />
  </p>
</div>

---

## ✨ What’s new in 4.2

- **Live Recents updates.** Newly opened documents appear in Recents and reopened files move to the top. Leaving the viewer no longer cancels a pending history save; file checks run in the background.
- **Open the original file.** External documents retain their original URI. Verified file identities avoid duplicate Recents entries when opening the same document through different routes. Confirmed missing files are removed from Recents; temporary access failures preserve the reference.
- **Resume PDFs.** PDF reading positions are saved per document and shared across verified file aliases.

See the [v4.2 changelog](CHANGELOG-4.2.md) for release details.

### Included viewer features

| Open a... | What’s new |
| --- | --- |
| **PDF** | Scroll continuously, pinch or double-tap to zoom, and drag the page handle to jump to a page. |
| **Spreadsheet** (`.xls`, `.xlsx`, `.csv`) | Use the same read-only grid across all three formats, with fixed row and column headers, pinch zoom, search, and press-and-hold to copy a cell. |
| **Word document** (`.docx`) | Tap a page to open it full screen and zoom up to 5×. Pages keep their original colors in dark mode. |
| **PowerPoint** (`.ppt`, `.pptx`) | Slide layouts, charts, and tables stay closer to the original. `.pptx` slides can display common SVG images. |
| **Text file** (`.txt`) | Read selectable text with tabs and line breaks preserved. Supports UTF‐8, UTF‐16 with a byte-order mark, and Windows‐1252. |

- **Find files at a glance.** Color-coded badges work in light and dark mode. CSV shows up under **Files → Office** and shares the green badge used by Excel files.
- **Make more room.** Turn on **Full screen** in Settings to hide Android’s system bars while keeping AllVie’s controls visible.

## 🖼️ Screenshots

| Files | Settings |
| --- | --- |
| ![Files screen showing color-coded CSV, TXT, and PPT badges](docs/screenshots/files.png) | ![Settings in dark theme showing theme choice and Full screen toggle](docs/screenshots/settings-dark.png) |

<!-- More screenshots: save each image in docs/screenshots/ and uncomment this table when the files exist.

| PDF | Spreadsheets | Word documents | PowerPoint |
| --- | --- | --- | --- |
| ![PDF viewer with page counter](docs/screenshots/pdf.png) | ![Spreadsheet grid with sheet tabs](docs/screenshots/spreadsheet.png) | ![Word document page viewer](docs/screenshots/docx.png) | ![PowerPoint slide viewer](docs/screenshots/pptx.png) |

-->

## 📦 Download

[Download AllVie v4.2](https://github.com/Tanmoykabasi/AllVie-file-viewer-Android-/releases/tag/v4.2).

## 🚀 Using AllVie

### 📁 Browse and manage files

- **Open and organize.** Browse **Files**, reopen documents from **Recents**, or keep frequently used files in **Bookmarks**. You can also open documents from another app with **Open with AllVie**; AllVie reads the original file directly and keeps its URI. Recent files and bookmarks are stored on your device. If a file from Recents has been moved, deleted, or is no longer accessible, AllVie shows **Selected file not found.**
- **Select multiple files.** Press and hold a file in **Files**, **Recents**, or **Bookmarks** to select several items. Share them as attachments or delete them after confirming.
- **Choose your layout and theme.** Switch between a grid and a list from **Files**. In **Settings**, choose **System**, **Light**, or **Dark**. AllVie remembers both choices.

### 👀 Viewer controls

- **PDF:** Tap the page to bring back the page counter and draggable page handle.
- **Spreadsheets:** Switch between named sheets in Excel workbooks. CSV opens as a single sheet. In `.xlsx`, use **Find** to search loaded rows or **Search entire sheet** to look beyond them.
- **PowerPoint:** Browse slide thumbnails, tap one to open it, and swipe between slides. Tap **Play** to present full screen, then tap the left or right side to go back or forward.

### ⚙️ Compatibility and file limits

- **Legacy Word and encrypted PDFs:** Open `.doc` files in a compatible installed app. If AllVie can’t open an encrypted PDF, choose **Open with app**.
- **Large plain-text files:** TXT previews show the first **512 KiB** and indicate when the rest is cut off.
- **CSV files:** The viewer supports up to **512 KiB**, **240 rows**, **128 columns**, and **65,536 characters per cell**. Files beyond those limits show an error instead of a partial grid.

## 🛠 Build from source

AllVie is built with Kotlin and Jetpack Compose. Use Android Studio with JDK 17 or 21 and Android SDK Platform 35. From the repository root:

```sh
./gradlew :app:assembleDebug
```

On Windows, run `.\gradlew.bat :app:assembleDebug`. The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`.

To build the side-by-side QA copy (`com.allvie.app.qa`, label **AllVie QA**), run `:app:assembleQa` instead.

For an optimized, signed release APK and the installed-release smoke check, follow [Releasing AllVie](docs/RELEASING.md). Keep the existing signing key to preserve upgrade compatibility.

---

> Built with 💙 by [Tanmoy Kabasi](https://github.com/Tanmoykabasi) using Kotlin & Jetpack Compose.
