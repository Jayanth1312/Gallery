# Gallery

Gallery is a Blood-first Android app for browsing photos, videos, folders, favourites and the Bin. It has a recycled media timeline, a photo viewer with zoom and swipe navigation, video playback, and batch actions. Media access and file changes follow Android's permission and confirmation flows.

## Build and run

From the repository root on Windows, with the requirements below set up and an Android device connected:

```powershell
pwsh -NoProfile -File .\build.ps1 -App gallery
adb devices
adb install -r .\build\gallery\Gallery.apk
adb shell am start -n dev.bloodnative.plasma.gallery/dev.bloodnative.tour.MainActivity
```

The APK is built for `arm64-v8a` and requires Android 10 (API 29) or later. Use an ARM64 phone with USB debugging enabled or an ARM64 Android emulator. Tap **Gallery** in the launcher if you prefer to start it on the device. Grant photo and video access when prompted and use a device with a few photos and videos for the first run. [ADB setup and device authorization](https://developer.android.com/tools/adb)

## Requirements

| Requirement | Version or setup | Source |
| --- | --- | --- |
| PowerShell | 7.4 or later. Run the build with `pwsh`. | [Microsoft PowerShell for Windows](https://learn.microsoft.com/en-us/powershell/scripting/install/install-powershell-on-windows) |
| Git | Used to clone this repository and Blood Native. | [Git for Windows](https://git-scm.com/download/win) |
| Blood | 0.0.25 on `PATH` or installed under `.tools/` with its standard library. | [Blood 0.0.25 Windows install guide](https://github.com/anomalyco/blood/blob/v0.0.25/docs/windows-bootstrap.md#install-it) |
| Blood Native | A separate checkout at `blood-native/`. Use the revision below. | [Blood Native](https://github.com/erkamyaman/blood-native) |
| JDK | Temurin JDK 17 is the local reference. Set `JAVA_HOME` to the JDK folder. The build invokes `javac --release 11`. | [Eclipse Temurin JDK](https://adoptium.net/temurin/releases/), select 17 |
| Python | Python 3 available as `python`. The packaging script uses the standard library. | [Python for Windows](https://www.python.org/downloads/windows/) |
| Android tools | Command-line Tools, Platform 36, Build Tools 36.0.0, NDK 27.0.12077973 and Platform Tools. Set `ANDROID_HOME` to the SDK folder. | [Android Studio and command-line tools](https://developer.android.com/studio) · [SDK package manager](https://developer.android.com/tools/sdkmanager) |
| ZXing Core | 3.5.3 at `.tools/zxing.jar`. The build verifies the SHA-256. | [ZXing Core on Maven Central](https://central.sonatype.com/artifact/com.google.zxing/core/3.5.3) |

This build uses Blood Native's standalone Android host and produces an APK directly. Gradle, Node.js, Expo and Metro are unnecessary for this workflow.

### First-time setup

After installing PowerShell, Git, Python and a JDK, follow the Blood install guide for version `0.0.25`. Open a new PowerShell 7 session after installation if the installer updates your user `PATH`. Check the compiler with `blood --version`.

From the Gallery repository root, clone the upstream host and fetch ZXing:

```powershell
git clone https://github.com/erkamyaman/blood-native.git blood-native
git -C blood-native checkout --detach f8bc7e90383596b5afe74d278a7dca087c867185

New-Item -ItemType Directory -Force .tools | Out-Null
Invoke-WebRequest `
  -Uri 'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar' `
  -OutFile '.tools/zxing.jar'
```

The expected SHA-256 is `8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82`. The pinned Blood Native revision matches the host hooks used by [gallery/prepare.ps1](gallery/prepare.ps1).

Install Android SDK Command-line Tools through Android Studio's SDK Manager, or use the standalone command-line download. Set these paths for your machine and install the SDK packages in PowerShell. If you installed the command-line tools into a versioned folder, substitute its folder name for `latest`.

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:ANDROID_HOME = 'C:\path\to\Android\Sdk'
$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"

$sdkManager = Join-Path $env:ANDROID_HOME 'cmdline-tools\latest\bin\sdkmanager.bat'
& $sdkManager --sdk_root="$env:ANDROID_HOME" --licenses
& $sdkManager --sdk_root="$env:ANDROID_HOME" 'platform-tools' 'platforms;android-36' 'build-tools;36.0.0' 'ndk;27.0.12077973'
```

The build sets `ANDROID_NDK_HOME` from `ANDROID_HOME`. You can set `JAVA_HOME`, `ANDROID_HOME` and the relevant `PATH` entries in Windows user environment settings to reuse them across sessions. [Android SDK package manager](https://developer.android.com/tools/sdkmanager)

## Project layout

| Path | Purpose |
| --- | --- |
| [gallery/src/](gallery/src/) | Blood app state, navigation, screen composition, media algorithms and motion |
| [gallery/android/](gallery/android/) | Android activity, recycled grid, media access, thumbnails, playback and system actions |
| [gallery/host/media.c](gallery/host/media.c) | JNI bridge between the Android host and compiled Blood functions |
| [gallery/res/](gallery/res/) | Android icons, drawables and theme resources packaged in the APK |
| [gallery/tests/](gallery/tests/) | Media index, update burst, folder and viewer regression checks |
| [build.ps1](build.ps1) and [gallery/prepare.ps1](gallery/prepare.ps1) | Build the native libraries and APK, and prepare the generated Android host |
| `build/gallery/` | Generated sources, compiled outputs and APKs |

Edit Gallery sources under `gallery/`. Each build regenerates its staged sources under `build/gallery/`. The separate Blood Native checkout supplies the shared runtime and Android host.

## Tests

After building once to stage the Blood workspace, run the tests from the repository root. If using a repo-local Blood installation, add `.tools/bin` to your current shell's `PATH` first.

```powershell
Push-Location .\build\gallery\project
try {
    blood test app
    blood test bn_host
} finally {
    Pop-Location
}
```

These commands use the local Blood test runner. The media package can also run with `blood test bn_host --engine vm` from the same directory. For Java/JNI benchmark setup and what those results measure, see [gallery/MEDIA.md](gallery/MEDIA.md#validation).

For a device smoke test, open Photos and scroll, open a folder and return, swipe through a few images, and play and seek a video. Try a batch action on disposable media and check that Android shows the expected confirmation. Device checks cover scoped storage, playback and rendering.

## Release builds

```powershell
pwsh -NoProfile -File .\build.ps1 -App gallery -Release
```

The output is `build/gallery/Gallery-release.apk`. The script reads the signing password from `GALLERY_KEYSTORE_PASS` or a local `build/gallery/release.pass` file. Set `GALLERY_KEYSTORE` and `GALLERY_KEY_ALIAS` to override the defaults of `build/gallery/release.keystore` and `gallery`. Keep the signing key and password local. Use the same key when building updates for an already installed release.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Build looks for Pulse | Pass `-App gallery` explicitly. |
| Blood or Java tools cannot be found | Check `blood --version`, `javac -version` and `JAVA_HOME`. |
| Android compiler or SDK tool is missing | Check `ANDROID_HOME` and the exact SDK and NDK versions listed above. |
| Missing host hook or missing upstream file | Check `git -C blood-native rev-parse HEAD` against the pinned revision. |
| ZXing is missing or has the wrong hash | Fetch the versioned JAR above and check it with `Get-FileHash .tools/zxing.jar`. |
| Device is unauthorized or there are multiple devices | Authorize USB debugging on the device or use `adb -s <serial>` with the serial from `adb devices`. |
| APK ABI mismatch | Check `adb shell getprop ro.product.cpu.abilist` for `arm64-v8a`. |
| APK signature mismatch | Install an APK signed with the same key as the installed copy. |
| Gallery is empty | Check Android's photo and video permissions, including which items were granted under partial access. |

See [the media pipeline notes](gallery/MEDIA.md) for the current implementation and [the migration plan](migration_plan.md) for the path toward more Blood ownership.
