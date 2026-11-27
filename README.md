# Conduit

Conduit is an Android app powered by the Concord proxy core. Its Flutter UI uses Prism UI and includes components adapted from FlClash rs.

Conduit requires Android 8.0 (API 26) or later. The APKs for arm64-v8a and x86_64 both use `com.wanghe.conduit`. Android installs this package alongside earlier `org.concord.android` builds. To migrate, export your profiles from the old app and import them into the new one.

## Using Conduit

- **VPN switch.** The blue button is a still circle when the VPN is off. When the VPN is on, its wavy outline rotates around a stationary pause icon. The switch has no visible on/off caption.
- **Profiles.** The FlClash `rs`-style list accepts local files and subscription links. Refresh subscriptions individually or together and drag profiles to reorder them. Each card shows its source and marks the current profile. Tap another card to switch, or long-press a card to replace its contents from a file or export the saved original.
- **Management panel.** When the VPN is running and its external controller is ready, tap the panel button on the home screen to open the bundled local panel in the system browser. Use it to change modes or select nodes. Android serves the page locally. The core does not host `external-ui`. [Controller compatibility](https://github.com/Vialibrex/concord/blob/main/docs/compatibility.md)
- **Background.** The interface can release its process after about 15 seconds in the background while an active VPN keeps running. The app waits for system file selection or permission prompts and pending writes, and saves per-app proxy edits as drafts. Android may delay release if it freezes the interface process.

## Build

Use Flutter **3.50.1** (framework revision `ae9b586f34a8443573f82ef57c3bf914a908cbf7`, Dart 3.14.0), JDK 17, and PowerShell 7. Install Flutter outside this repository and set `FLUTTER_ROOT`, `JAVA_HOME` and `ANDROID_HOME` to the respective SDK directories. The Gradle wrapper uses Gradle 9.5.0 with Android Gradle Plugin 9.2.1.

```sh
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;28.2.13676358" "cmake;3.22.1"
```

Gradle builds the JNI adapter with CMake, compiles the Flutter UI in release AOT mode, and packages the two `libconcord.so` files from `app/src/main/jniLibs/`. The core lock records the exact `Vialibrex/concord` commit, Rust toolchain, source archive hash, and CA bundle name and hash. The build verifies both downloads and caches them in `target/android-core/`. [Core lock](core.lock.json)

From the repository root in PowerShell, run `./tools/build-core.ps1 -SourceOnly` to download and verify both inputs without invoking Cargo or requiring an Android SDK or NDK. On a fresh checkout, install the Rust toolchain from the core lock with the `rustfmt` component and the `aarch64-linux-android` and `x86_64-linux-android` targets, then run `./tools/build-core.ps1` before packaging. It builds with NDK 28.2.13676358 for Android API 24, uses a fresh Cargo target directory, and replaces the JNI libraries together after both pass validation. The script prints the path to a JSON record with the source and CA hashes and both the JNI library hash and the expected APK entry hash after stripping for each built ABI.

Run the following from the repository root to build and archive local update APKs. Use the default two-ABI core build above when rebuilding the core for this package pair.

```powershell
$flutter = Join-Path $env:FLUTTER_ROOT $(if ($IsWindows) { 'bin/flutter.bat' } else { 'bin/flutter' })
& $flutter precache --android
Push-Location flutter
& $flutter pub get --enforce-lockfile
Pop-Location
if ($IsWindows) {
    ./gradlew.bat -PconcordLocalSigning=true '-Ptarget-platform=android-arm64,android-x64' :app:assembleRelease :app:lintRelease
} else {
    sh ./gradlew -PconcordLocalSigning=true '-Ptarget-platform=android-arm64,android-x64' :app:assembleRelease :app:lintRelease
}
./tools/archive-apks.ps1 -OutputDirectory build/distributions/local-rebuild
```

The archive script checks signatures, package metadata, 16 KiB ZIP alignment, ELF architecture and segment alignment, and bundled license files. It also checks that each packaged `libconcord.so` matches the corresponding `jniLibs` file after `llvm-strip --strip-unneeded`. Pass `-PreviousApk <path>` to require the same signing certificate as an existing APK.

The archive command writes an APK for each ABI and `SHA256SUMS` to `build/distributions/local-rebuild/`. The APK filenames include the release version from `flutter/pubspec.yaml`.

`-PconcordLocalSigning=true` uses the Gradle debug signing configuration. To update a prior build with the same application ID and signing key and retain its data, run `adb install -r <apk>` with the APK for the device ABI. The same debug keystore is required to reproduce the signing identity on another machine. Keep it private. For production, omit this Gradle property and sign the resulting unsigned APKs with your release key.

For a single-ABI development build, use `-PconcordAbis=arm64-v8a -Ptarget-platform=android-arm64` or `-PconcordAbis=x86_64 -Ptarget-platform=android-x64`. `:app:assembleDebug` uses Flutter's debug runtime for Dart diagnostics.

The Android host owns VPN startup and runs the VPN service in `:core`. The UI uses the Flutter package in `flutter/`. See the upstream revisions, source links and notices in [third-party/SOURCES.md](third-party/SOURCES.md).

## GitHub Actions

Every six hours, **Sync Concord core** checks the `main` branch of `Vialibrex/concord`. Each new core update increments the Conduit patch version and Android version code. GitHub builds the core on a separate runner, signs and verifies both APKs, then advances Conduit's `main` to the exact commit it built. An unchanged core or a documentation-only change skips the build. A failed candidate leaves the last verified version on `main` for the next scheduled check. [Check now or download a signed core update](https://github.com/5anghe/Conduit/actions/workflows/sync-core.yml)

Pushes to `main` and tags matching `v*` build and sign release APKs for arm64-v8a and x86_64 with the Conduit release key. The workflow verifies both APKs against the release certificate before uploading them. Open the run summary and download the `.apk` for your device. Choose **手机平板版 (arm64-v8a)** for most Android phones and tablets, or **模拟器版 (x86_64)** for an x86_64 Android emulator or device. `SHA256SUMS` is a separate download for checking file integrity.

The signing step uses two GitHub Actions secrets. `CONDUIT_SIGNING_KEYSTORE` contains the base64-encoded PKCS#12 keystore with alias `conduit`, and `CONDUIT_SIGNING_PASSWORD` unlocks it.

**Run workflow** starts the same build on demand. Select **Verify dependencies and run Flutter tests only** for a shorter check of the toolchain, locked Flutter dependencies, tests and pinned core inputs. [Build Android APKs](https://github.com/5anghe/Conduit/actions/workflows/android.yml)
