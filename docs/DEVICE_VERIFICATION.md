# AllVie 4.1 native build and connected-phone verification

## Result

The native Kotlin app builds successfully. The signed side-by-side **AllVie QA** app is installed on the user's connected realme RMX3388, Android 13/API33, serial `VC8DBAEIBE6LHMDY`. Its final complete device run passed **40/40 tests**, and native unit tests passed **36/36**.

The user-requested **Open document option is removed**. Files still open through scanned lists, Recents/Bookmarks, and external ACTION_VIEW/Open with AllVie.

Original `com.allvie.app` remains installed. Only `com.allvie.app.qa` and `com.allvie.app.qa.test` were installed/updated. No emulator was created or used, no production package was uninstalled/cleared/replaced, no personal document was deleted/renamed/shared, and no content was sent to recipients. QA was cold-launched successfully after testing.

## Source and build

- Repository: `C:/Users/USER/Desktop/Allvie/AllVie-file-viewer-Android-`
- Branch: `fix/native-kotlin-device-ready`
- Baseline commit: `8f2bd31a0c3f6ca074aeb128b6dd0f8b7bc4975e`
- Changes remain uncommitted; nothing pushed or published.
- Version: 4.1, code5; minimum API26, compile/target API35.
- Gradle8.14.5 (official distribution checksum pinned), AGP8.13.2, Kotlin2.0.21, Android Studio JBR21.
- Supported Android build is `app/` Kotlin/Compose/Hilt/Room, not the retired generated WebView.

## Artifacts

| Artifact | Package | Bytes | Status |
|---|---|---:|---|
| `app/build/outputs/apk/debug/app-debug.apk` | com.allvie.app | 29,574,842 | Signed debug; signature verified; not installed over production |
| `app/build/outputs/apk/qa/app-qa.apk` | com.allvie.app.qa | 29,818,481 | Signed QA; verified and installed/tested |
| `app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk` | com.allvie.app.qa.test | 1,116,988 | Signed matching instrumentation; installed and final40test run |
| `app/build/outputs/apk/release/app-release-unsigned.apk` | com.allvie.app | 3,819,717 | R8/resource-shrunk release build succeeds; **unsigned, not installable/distribution-ready** |

Debug and QA verify with APK Signature Scheme v2, sufficient for minimum API26. Release distribution requires the user's private signing configuration; no release key was invented or reused from debug.

Final APK SHA256 values are saved in the external verification artifacts' `final-apk-hashes.json`. Key installed QA hash: `875baef64c721f19d747a4df66e3ef8db3f3ac3372dcb9d9cb0c70422a4338a5`.

## Verified commands and results

From Windows with JAVA_HOME configured:

```powershell
.\gradlew.bat :app:assembleRelease :app:lintQa :app:testQaUnitTest
.\gradlew.bat :app:assembleDebug :app:assembleQa :app:assembleQaAndroidTest
```

Measured results:

- Native release compilation/R8/resource shrinking: **BUILD SUCCESSFUL**.
- Android lint: **0 errors, 64 warnings, 6 hints**. Warnings were not hidden with a lint baseline.
- Kotlin QA unit tests: **36 tests, 0 failures, 0 errors, 0 skipped**.
- Signed normal debug and QA packaging: **BUILD SUCCESSFUL**, both signatures verified with SDK apksigner.
- Final connected AndroidJUnitRunner run: **OK (40 tests)**, no failure stacks.
- Source whitespace verification: `git diff --check` passed.
- APK has no `assets/index.html`/generated WebView application.
- Release preserves 1,601 POI OOXML and 556 XMLBeans `.xsb` schema resources.
- Packaged ARM64 AndroidX/DataStore library LOAD segments have 16KiB alignment; QA APK zipalign16KiB check passed. This is artifact evidence, not a runtime test on a16KiB-page device.

Device command (explicit physical-device serial):

```text
adb -s VC8DBAEIBE6LHMDY shell am instrument -w -r com.allvie.app.qa.test/androidx.test.runner.AndroidJUnitRunner
```

ADB shell exit alone was not used as proof of passing: instrumentation output was checked for all40 terminal test status codes0 and `OK (40 tests)`.

## Device test coverage

| Suite | Tests | Final result |
|---|---:|---|
| ExternalImportDeviceTest | 6 | Passed |
| NativeDeviceSmokeTest | 7 | Passed |
| PdfRendererTest | 1 | Passed |
| RendererRegressionTest | 15 | Passed |
| ShareIntentTest | 4 | Passed |
| ViewerNavigationTest | 1 | Passed |
| FileRepositorySpreadsheetTest | 6 | Passed |

Coverage includes:

- Real content-provider unknown/false lengths, declared oversize refusal, bounded stream copying, read-failure cleanup, cancellation of a slow pipe, recovery after cancellation, and immutable changed-content snapshots.
- Real cold ACTION_VIEW text/CSV/XLSX imports; content rendering, Back, Recents reopening after original fixture removal, bookmarks/history across activity destruction and disk repository reopening.
- No visible Open document option and no automatic storage prompt on startup.
- UI rename, canceled/confirmed deletion, actual byte/file checks, history/bookmark migration and preservation of a sibling fixture.
- Viewer share captures a real content URI/file attachment and verifies readable bytes/grants without opening a recipient.
- Two actual framework-generated PDF pages render; closing the renderer does not recycle UI-owned bitmaps.
- Actual DOCX text/table/raster-image rendering, PPTX colored slide rendering, tall-table line continuations, cache clear/eviction ownership, explicit limit failures, bounded package/XML validation and secure DOC handoff construction.
- Single/batch attachment construction, unsupported/invalid-attachment rejection, and navigation encoding round trip.
- Sparse/inline/shared spreadsheet strings, reference bounds/mismatch, XML above the old512KiB cutoff, complete EOF closure validation, row/output budgets.

## Repairs delivered

1. Restored normal Android settings/plugin repositories and `:app`; removed container paths, shell startup loops, PID/nginx edits and generated APK build.
2. Default debug signing, distinct QA identity/label/provider authority, executable Linux wrapper, portable SDK configuration and explicit release-signing documentation.
3. Retired browser prototype as unsupported non-executable reference text under `docs/archive/` rather than pretending browser-only defects were fixed.
4. Bounded complete ZIP/XML traversal including ignored/trailing entries; per-entry8MiB, expanded32MiB,2048entry limits; no silent truncated XML input.
5. Spreadsheet coordinate validation, blank-column preservation, rich strings and explicit bounded preview omissions.
6. Basename/canonical-parent rename protection and consistent discovery identities. Canonical paths validate safety without changing returned URI spelling.
7. Cancellable off-main external imports with64MiB document ceiling, immutable source+content snapshots,256MiB/32 committed ceiling and bounded staging; no transient fallback or automatic committed eviction.
8. Correct URI transport decoding and successful-rendering history insertion; permission-dependent scanning is separate from external opening.
9. Real all-or-error file attachments and temporary read grants without package-visibility false negatives.
10. Shared bitmap cache values are no longer recycled while Compose owns them. DOCX table continuation preserves whole lines and oversized structures fail visibly.
11. Replaced unavailable third-party PDF viewer with Android PdfRenderer and native Compose page controls/zoom/pan.
12. Scoped release shrinker rules for schema reflection and optional desktop/backend references; R8 remained enabled.
13. Removed Open document/picker UI and unused plumbing as explicitly requested.

## Failures encountered and corrected

Earlier results are preserved, not rewritten as passes:

- First full phone run: **32/40**, failures from cold NavHost readiness, malformed worksheet tail accepted, and test polling before Compose roots existed.
- Second: **34/40**, remaining navigation selected-item test matcher used the icon rather than selectable parent.
- Third: **39/40**, rename/history lookup expected lexical URI while canonicalized returned URI used Android `/data/data` alias.
- Targeted diagnostics confirmed correct file bytes and actual migrated rows under the alias; returned URI spelling fixed, canonical containment retained.
- First no-picker run: **38/40**, two immediate RESUMED assertions raced lifecycle startup; tests now wait for the actual resumed state without relaxing assertions.
- Final unchanged application + corrected lifecycle-aware instrumentation: **40/40**.
- Initial release failed on missing optional POI/XMLBeans desktop/backend references; scoped rules repaired R8.
- Initial lint failed on local.properties Windows property escaping; corrected path syntax. Final lint has no errors.
- Some initial build attempts were stopped to prioritize exclusive QA rebuilds; final successful debug/QA/release and test runs replace no skipped result claims.
- An auxiliary test-authoring agent hit a service rate limit after writing provider fixtures; the files were inspected, compiled and all six actual provider tests passed. No pending agent result was treated as evidence.

## Remaining limits and warnings

This is a **verified debug/QA build on one Android13 realme phone**, not a claim that every issue or device scenario is universally solved.

- Release APK compiles and shrinks, but its minified runtime was **not** separately installed/tested. Only signed QA/debug native runtime was tested. Private release signing and minified release validation remain before production distribution.
- No Android8/16, other OEM, emulator,16KiB-page runtime, or complete Office-fidelity matrix was tested.
- DOCX/PPTX/XLSX are bounded previews, not full desktop Office engines. Oversized documents/structures receive explicit errors. Legacy DOC requires a compatible installed handler; actual legacy binary DOC/PPT rendering matrix was not executed.
- Unsupported vector image payloads such as SVG/WMF/EMF may still be skipped by BitmapFactory-based rendering. Full vector fidelity/image-level fallback is not claimed.
- Removing the picker intentionally limits access on Android10 scoped storage; use existing scanned/accessible items or external Open with AllVie.
- Actual OS process-death persistence and every provider metadata-stall scenario were not covered. Activity destruction/disk reopening and slow stream cancellation were covered.
- Lint warnings include dependency updates, older target API, KTX/style/performance suggestions and unused POI TLS helper warnings. The native app does not request INTERNET; that does not make arbitrary future network usage of those helpers safe.
- Kapt fallback/deprecation warnings remain; the final builds succeeded with them.
- No dependency security-audit or production release certification was performed.

## Evidence paths

External durable verification workspace:
`C:/Users/USER/Desktop/Allvie/verification-2026-11-15/artifacts/`

- `connected-device-tests-final.log`: final40test pass output.
- `final-device-results.json`: all40 terminal statuses.
- `native-build-resumed-release-lint.log`: successful release/lint/unit run.
- `native-build-no-picker-final.log`: signed native final packaging.
- `native-build-lifecycle-test.log`: final testAPK rebuild.
- `final-apk-hashes.json`, `debug-signature-final.log`, `qa-signature-final.log`.
- Earlier phone logs and targeted alias diagnostics document actual RED failures.

Repository unit/lint artifacts remain in `app/build/test-results/testQaUnitTest` and `app/build/reports/`. Full APK build instructions are in README.md.
