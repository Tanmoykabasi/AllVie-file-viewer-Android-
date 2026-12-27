# AllVie 4.1 — Changelog

## Files screen
- Removed the dark gap above the bottom tabs so file lists and grids extend to the navigation bar.
- Temporary messages now appear over the content instead of taking up space below the file list.
- Removed the **Open document** button. Files still open from the scanned list, Recents, Bookmarks, or another app’s **Open with AllVie** option.
- Added file badge colors for light and dark mode: PDF is red, PPT/PPTX orange, DOC/DOCX blue, TXT gray, and XLS/XLSX/CSV green.

## Opening and managing files
- Files opened from another app use their original URI directly, with no copy left in app storage. Fixed a startup crash when an external file opened before navigation was ready.
- Recents records files after they open successfully. Renaming keeps a file in its original folder and preserves its Recents and Bookmarks entries.
- Sharing sends actual file attachments. Confirmed deletion removes the selected file, not just its list entry. Reopening an unavailable file from Recents shows **Selected file not found.**

## Word and Office previews
- Fixed dark-mode color inversion in `.docx` previews. Pages stay white, and text, tables, and images retain their original colors while the app interface follows the selected theme.
- Long DOCX table cells can continue across pages. Fixed DOCX/PPTX previews losing images when the renderer’s cache was cleared or filled up.
- Added limits when reading Office archives and XML so oversized or incomplete input can be rejected instead of passing partial data to the preview.
- Tap a DOCX page to open it full screen with **1–5× pinch zoom**. Close or Back returns to the same position in the page list.
- Zoomed DOCX pages and PowerPoint slides now pan in any direction, including from the margins, without resetting zoom. Zoom back to **1×** to swipe between pages or slides.
- Fixed the toolbar shadow that lingered after navigation auto-hid in DOCX and PowerPoint. PDF behavior was unchanged.

## Excel viewer (`.xlsx` and `.xls`)
- Replaced the old Excel text preview with a **read-only grid** with named sheet tabs, fixed row and column headers, pinch zoom, and two-direction panning. XLSX preserves blank columns and inline text. Legacy `.xls` files use the same viewer, subject to its 8 MiB file limit.
- Pinned the toolbar and moved the sheet tabs directly below it. Removed **Go To**, **Notices**, the **Spreadsheet** and **Read-only** labels, and the extra row for **Scroll for more rows**.
- **Search this sheet** is a square magnifier beside the tabs that expands across the full row. **Find** checks loaded rows by default; **Search entire sheet** remains a separate action when needed.
- Fixed scrollbar dragging and blocked overscroll above **row 1** and left of **column A**. The scroll bubble shows a percentage when the row count is available, or the current row when it is not.
- Reduced drawing work during scrolling. Large XLSX sheets load in batches, and a bounded cache keeps recently viewed cells available when scrolling back.
- Replaced the tap-to-open cell popup with **hold for 1.5 seconds to copy the full value**, followed by a **“cell copied”** toast. AllVie does not edit or save workbooks or recalculate formulas.
- CSV still opens as a table, but automatic scanning does not list CSV files.

## PowerPoint viewer (`.pptx` and `.ppt`)
- Fixed PPTX slide order, rotation, flips, and grouped-object placement. Added support for common SVG pictures and kept the PNG fallback when an SVG cannot be rendered.
- Improved static PPTX charts: scatter plots, filled area charts, stacked and horizontal bars, negative values, doughnut charts, axis labels, and legends. Preserved authored colors for bars, slices, and line strokes, and fixed theme color selection for reordered chart series.
- Legacy PPT now better preserves slide proportions, backgrounds, and the original positions of text, pictures, tables, and common shapes. It can show supported EMF and WMF chart previews without opening embedded workbooks. Charts without a usable saved preview are not rendered.
- Improved table fills, per-side borders, merged cells, and text alignment in both formats. Fixed chart rendering for a legacy EMF preview that understated its record count by one.
- Improved PPTX theme-font matching and legacy PPT font names, sizes, and mixed bold and italic styles. Android fonts are used as fallbacks when needed; embedded fonts are not loaded.
- **Play**, zoom, and slide navigation were unchanged. Slides are still rendered and cached as static visuals.

## PDF viewer
- Replaced the old PDF library with Android’s built-in PDF renderer.
- Replaced Previous/Next-only navigation with continuous vertical scrolling and swipe momentum.
- Added nearby-page preloading and caching to reduce loading pauses, plus pinch and double-tap zoom with bounded panning.
- Fixed zoom positioning: pinching keeps the area under your fingers in place, double-tapping zooms toward the spot you tap, and changing fingers no longer makes the page jump.
- Added a compact current/total page counter (for example, **2/12**) and a draggable page handle. Both hide after **2.3 seconds** of inactivity and reappear when you tap the viewer. There is no numeric page-jump dialog.

## Full screen
- Added **Settings → Full screen**, off by default. The app remembers your choice and hides Android’s status and navigation bars without hiding AllVie’s own controls.
- Swipe from an edge to temporarily reveal Android’s system bars.
- The existing safe area at the top of punch-hole displays remains unchanged.

## Android builds and verification
- Restored the native Kotlin/Compose build and debug signing. Retired the generated WebView app and removed its preview-server startup and host configuration commands from Gradle.
- The repaired build passed **40 tests on a physical Android 13 phone**. The later badge build passed **43 unit tests**. No emulator was used.
- Installed the badge build in **AllVie QA** for visual testing, then updated the main app in place without clearing its data or changing QA.
- The release APK built with shrinking enabled, but still needs a release signing key. The minified release was not tested on the phone.
- The incremental XLSX QA build passed **73 JVM tests and 117 tests on the Android 13 phone**, including regressions for the other viewers.
- The latest presentation QA build passed **63 focused Android checks and 88 unit tests**. The verified Excel and presentation updates were then installed in the regular **AllVie 4.1** app without clearing its data or replacing **AllVie QA**.
