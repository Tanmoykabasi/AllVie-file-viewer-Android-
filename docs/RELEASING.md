# Releasing AllVie

1. Update `versionName` and increment `versionCode` in `app/build.gradle.kts`. Update the README and versioned changelog.
2. Run the unit tests, lint, and builds from the repository root:

   ```powershell
   .\gradlew.bat :app:testQaUnitTest :app:lintRelease :app:assembleRelease :app:assembleQa :app:assembleQaAndroidTest
   ```

3. Install the QA and Android test APKs on the intended phone. Run the focused Recents and original-reference checks:

   ```powershell
   adb install -r app/build/outputs/apk/qa/app-qa.apk
   adb install -r app/build/outputs/apk/androidTest/qa/app-qa-androidTest.apk
   adb shell am instrument -w -r -e class com.allvie.app.RecentsRealtimeTest,com.allvie.app.RecentsUiRealtimeTest,com.allvie.app.ExternalImportDeviceTest com.allvie.app.qa.test/androidx.test.runner.AndroidJUnitRunner
   ```

4. Commit the verified source before building the final release APK. Run `:app:assembleRelease` again so its version-control metadata identifies the release commit.
5. Align and sign `app/build/outputs/apk/release/app-release-unsigned.apk` with the existing release signing identity. Do not publish the unsigned APK or change keys for an ordinary update. The published v4.1 APK uses the existing Android Debug certificate with SHA-256 fingerprint `b60b6c41e37b849faed685f1dae5b8fa38dfae05ea56b55d299dc423ccdae1ca`; v4.2 retains that certificate for compatibility. The keystore stays outside this repository.

   With Android SDK build tools on `PATH` and the private signing values supplied through environment variables:

   ```powershell
   zipalign -P 16 -f 4 app/build/outputs/apk/release/app-release-unsigned.apk app/build/AllVie-aligned.apk
   apksigner sign --ks $env:ALLVIE_KEYSTORE --ks-key-alias $env:ALLVIE_KEY_ALIAS --ks-pass env:ALLVIE_STORE_PASSWORD --key-pass env:ALLVIE_KEY_PASSWORD --out app/build/AllVie-release.apk app/build/AllVie-aligned.apk
   apksigner verify --verbose --print-certs app/build/AllVie-release.apk
   zipalign -c -P 16 4 app/build/AllVie-release.apk
   ```

6. Install the exact signed APK that will be uploaded. `adb install -r` preserves the installed app's data when the signing identity matches.
7. Build the separate release smoke-test APK:

   ```powershell
   .\gradlew.bat :release-smoke:assembleDebug
   adb install -t -r release-smoke/build/outputs/apk/debug/release-smoke-debug.apk
   adb shell am instrument -w -r -e class com.allvie.app.release.ReleaseArtifactSmokeTest com.allvie.app.release.test/androidx.test.runner.AndroidJUnitRunner
   ```

   The independent `release-smoke` module includes its own runner dependencies, which an `androidTest` variant can omit in favor of classes R8 renamed in the target app. Its manifest targets the installed `com.allvie.app` release. It uses Android APIs rather than references to app classes, checks the version, opens synthetic TXT/PDF/XLSX/DOCX documents, and exercises visible Recents reopening. Temporary documents are confined to a unique cache directory and removed afterward. Reopen AllVie after the test so startup validation can prune the removed test references.

8. Remove temporary test packages, leave the regular app installed, and generate the release APK's SHA-256 checksum.
9. Push the release commit, create the matching version tag, and publish the GitHub release with the signed APK and checksum file. Never upload keystores, passwords, `local.properties`, or device-specific caches.

The normal `assembleQaAndroidTest` command continues to build the full QA test suite. The release-smoke module is built only when explicitly requested.
