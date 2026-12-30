<div align="center">

# Gallery

**[Download Gallery v0.1.0 APK](https://github.com/Jayanth1312/Gallery/releases/download/v0.1.0/Gallery-v0.1.0-arm64-v8a.apk)** · [Public alpha release notes](https://github.com/Jayanth1312/Gallery/releases/tag/v0.1.0)

Android 10+ · ARM64

**A fast, Blood-first Android gallery app built for smooth scrolling and low memory overhead.**

<p>
  <img src="https://img.shields.io/badge/platform-Android%2010%2B%20(API%2029)-3DDC84?logo=android&logoColor=white" alt="Android 10+ (API 29)" />
  <img src="https://img.shields.io/badge/ABI-arm64--v8a-informational" alt="ABI arm64-v8a" />
  <img src="https://img.shields.io/badge/Blood-0.0.28-8A2BE2" alt="Blood 0.0.28" />
  <img src="https://img.shields.io/badge/NDK-27.0.12077973-orange" alt="NDK 27" />
</p>

<p>
  <a href="#overview">Overview</a> •
  <a href="#features">Features</a> •
  <a href="#architecture">Architecture</a> •
  <a href="#getting-started">Getting Started</a> •
  <a href="#testing">Testing</a> •
  <a href="#release-builds">Release Builds</a> •
  <a href="#troubleshooting">Troubleshooting</a> •
  <a href="#upcoming">Upcoming</a>
</p>

</div>

---

## Gallery editing

The viewer's Edit action opens photo tools or the video trimmer. Save copy creates JPEG files in Pictures/Gallery or MP4 files in Movies/Gallery. The source stays intact. Recent and Videos are pinned in the first folder row and reflect the library access granted to Gallery.

The first Gallery build downloads checksum-pinned Media3 Transformer dependencies to `.tools/media3` using curl and tar. The build uses the upstream Android Media3 lock plus `gallery/media3.sha256`. Playback continues to use Android MediaPlayer.

## Overview

**Gallery** is a native Android photo and video browser whose core state, UI composition, media indexing, and gesture logic are written in [Blood](https://github.com/anomalyco/blood), paired with a lightweight C/JNI bridge and thin Android platform adapters.

It is engineered with constrained hardware in mind—specifically - by keeping caches bounded, recycling visible timeline rows, avoiding per-frame allocations, and batching work across JNI.

> **No Gradle, Node.js, Expo, or Metro required.** Builds run directly through Blood Native's standalone Android host to produce a signed APK.

---

## Features

- **Recycled Media Timeline** — Browse photos and videos with incremental indexing, stable sorting, folder grouping, and fast scrubbing.
- **Full-Screen Viewer** — Smooth horizontal paging, pinch-to-zoom, swipe gestures, and integrated video playback with seek and mute controls.
- **Folders, Favourites & Bin** — Organize media across folders, toggle favourites with instant overrides, and manage deleted items in the Bin.
- **Multi-Select & Batch Actions** — Range selection with auto-scroll for batch favourite, date adjustment, move/folder picker, share, and delete operations.
- **Scoped Storage & Permissions** — Respects Android photo/video permission flows (including partial media access) and system confirmation dialogs for file changes.

---

## Architecture

Gallery follows a **Blood-first** separation of concerns:

```mermaid
flowchart LR
    UI["Blood UI & State\ngallery/src/"] <--> JNI["C / JNI Bridge\ngallery/host/media.c"]
    Logic["Blood Media & Motion\ngallery/src/media, motion"] <--> JNI
    JNI <--> Android["Android Adapters\ngallery/android/"]
    Android <--> OS["Android OS\nMediaStore · Playback · Intents"]
```

| Layer               | Location                                                                                 | Responsibility                                                                                                         |
| ------------------- | ---------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| **App UI & State**  | [`gallery/src/`](gallery/src/)                                                           | Screen composition, navigation, menus, selection UI, viewer overlays, messages, and shared state                       |
| **Media & Motion**  | [`gallery/src/media/`](gallery/src/media/), [`gallery/src/motion/`](gallery/src/motion/) | Sorting, incremental indexing, row offsets, change batching, thumbnail budgets, gesture math, and transitions          |
| **JNI Bridge**      | [`gallery/host/media.c`](gallery/host/media.c)                                           | Native adapter connecting Android's `MediaPlan` interface to compiled Blood exports                                    |
| **Android Host**    | [`gallery/android/`](gallery/android/)                                                   | `MediaStore` queries, recycled grid & pager views, bitmap loading/caching, video playback, intents, and system dialogs |
| **Resources**       | [`gallery/res/`](gallery/res/)                                                           | Vector drawables, app icons, and viewer theme XML                                                                      |
| **Build & Staging** | [`build.ps1`](build.ps1), [`gallery/prepare.ps1`](gallery/prepare.ps1)                   | Stages Blood packages, wires host hooks into `blood-native/`, compiles native libraries, and packages the APK          |

> All editable Gallery code lives under `gallery/`. Each build regenerates staged outputs under `build/gallery/`.

---

## Tech Stack

| Component              | Technology                                                 |
| ---------------------- | ---------------------------------------------------------- |
| App & portable logic   | Blood `0.0.28`                                             |
| Runtime & Android host | [Blood Native](https://github.com/erkamyaman/blood-native) |
| Native bridge          | C via Android NDK `27.0.12077973`                          |
| Platform layer         | Java (`javac --release 11`) / Android SDK Platform `36`    |
| Packaging & tooling    | PowerShell `7.4+`, Python `3`, ZXing Core `3.5.3`          |

---

## Getting Started

### Prerequisites

| Tool           | Version / Notes                                                                                                                                                                                               | Link                                                                                                                  |
| -------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------- |
| **PowerShell** | `7.4+` (run scripts with `pwsh`)                                                                                                                                                                              | [Install PowerShell](https://learn.microsoft.com/en-us/powershell/scripting/install/install-powershell-on-windows)    |
| **Git**        | For cloning this repo and Blood Native                                                                                                                                                                        | [Git for Windows](https://git-scm.com/download/win)                                                                   |
| **Blood**      | `0.0.28` on `PATH` or under `.tools/` with stdlib                                                                                                                                                             | [Windows install guide](https://github.com/anomalyco/blood/blob/v0.0.28/docs/windows-bootstrap.md#install-it)         |
| **JDK**        | Temurin JDK `17` (`JAVA_HOME` set; builds target Java 11 bytecode)                                                                                                                                            | [Eclipse Temurin](https://adoptium.net/temurin/releases/)                                                             |
| **Python**     | Python `3` available as `python` (stdlib only)                                                                                                                                                                | [Python for Windows](https://www.python.org/downloads/windows/)                                                       |
| **Android**    | [Android Studio](https://developer.android.com/studio) (recommended) or standalone Command-line Tools. Required packages: `platform-tools`, `platforms;android-36`, `build-tools;36.0.0`, `ndk;27.0.12077973` | [Android Studio](https://developer.android.com/studio) · [sdkmanager](https://developer.android.com/tools/sdkmanager) |
| **ZXing Core** | `3.5.3` saved to `.tools/zxing.jar`                                                                                                                                                                           | [Maven Central](https://central.sonatype.com/artifact/com.google.zxing/core/3.5.3)                                    |

### 1. Recommended Setup (Android Studio + `setup.ps1`)

1. Install **PowerShell 7.4+**, **Git**, **Python 3**, and **Blood `0.0.28`** (verify with `blood --version`).
2. Install **[Android Studio](https://developer.android.com/studio)** (recommended for most users).
   - Open it once to finish the SDK setup wizard.
   - Go to **Settings → Languages & Frameworks → Android SDK → SDK Tools**, enable **Android SDK Command-line Tools (latest)**, and click **Apply**.
   - _(Don't use Android Studio? You can install JDK 17 and the standalone Android Command-line Tools separately and set `JAVA_HOME` / `ANDROID_HOME` — `setup.ps1` will detect them automatically.)_
3. From the repository root, run:

```powershell
pwsh -NoProfile -File .\setup.ps1
```

`setup.ps1` automatically:

- Checks `git`, `python`, `blood`, and `JDK` (falls back to Android Studio's bundled JBR if `JAVA_HOME` isn't set).
- Scans for **Android Studio** or a standalone Android SDK / `sdkmanager` (and prompts you to install Android Studio if neither is found).
- Installs the required Android SDK & NDK packages (`platform-tools`, `platforms;android-36`, `build-tools;36.0.0`, `ndk;27.0.12077973`).
- Clones the latest `blood-native` checkout.
- Downloads `.tools/zxing.jar` (`3.5.3`).

> **Why is `blood-native` cloned separately?** It is the upstream runtime and standalone Android host that compiles Blood UI code, runs layout (`liblayout.so`), bridges Blood to Android (`bridge.c`), and packages the APK (`standalone/package.py`). Keeping it as an external checkout avoids vendoring upstream code inside this repo.

> **Tip:** Persist `JAVA_HOME`, `ANDROID_HOME`, and the corresponding `PATH` entries in Windows user environment variables to reuse them across sessions. The build script automatically derives `ANDROID_NDK_HOME` from `ANDROID_HOME`.

<details>
<summary><strong>Manual setup (without <code>setup.ps1</code>)</strong></summary>

```powershell
# Clone Blood Native
git clone https://github.com/erkamyaman/blood-native.git blood-native

# Download ZXing Core 3.5.3
New-Item -ItemType Directory -Force .tools | Out-Null
Invoke-WebRequest `
  -Uri 'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar' `
  -OutFile '.tools/zxing.jar'

# Install Android SDK/NDK packages (adjust paths if using Android Studio defaults)
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:Path = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"

$sdkManager = Join-Path $env:ANDROID_HOME 'cmdline-tools\latest\bin\sdkmanager.bat'
& $sdkManager --sdk_root="$env:ANDROID_HOME" --licenses
& $sdkManager --sdk_root="$env:ANDROID_HOME" 'platform-tools' 'platforms;android-36' 'build-tools;36.0.0' 'ndk;27.0.12077973'
```

</details>

### 2. Build & Install

Connect an `arm64-v8a` Android 10 (API 29+) device with USB debugging enabled (or start an ARM64 emulator), then run from the repository root:

```powershell
pwsh -NoProfile -File .\build.ps1 -App gallery
adb devices
adb install -r .\build\gallery\Gallery.apk
adb shell am start -n dev.bloodnative.plasma.gallery/dev.bloodnative.tour.MainActivity
```

On first launch, grant photo and video access when prompted. See [Android's ADB documentation](https://developer.android.com/tools/adb) if your device does not appear under `adb devices`.

---

## Testing

Build once first to stage `build/gallery/project`. If Blood is installed locally under `.tools/`, add `.tools/bin` to your shell's `PATH`.

```powershell
Push-Location .\build\gallery\project
try {
    blood test app
    blood test bn_host --engine vm
} finally {
    Pop-Location
}
```

- `blood test app` runs application tests (use native execution for tests involving host effects).
- `blood test bn_host` / `--engine vm` validates the media and motion packages.

### Device Smoke Checklist

- Open **Photos**, scroll through the timeline, and verify row recycling and thumbnails.
- Open a folder, return to the timeline, and swipe between tabs.
- Open an image in the viewer, zoom/pan, and swipe through adjacent items.
- Play and seek a video; toggle mute.
- Run a batch action on disposable media and confirm Android shows the expected confirmation prompt.

---

## Release Builds

```powershell
pwsh -NoProfile -File .\build.ps1 -App gallery -Release
```

Outputs `build/gallery/Gallery-release.apk`.

Gallery release builds run R8 from Android Build Tools 36.0.0 to shrink and
obfuscate library code. The host keeps its JNI and device-test entry points.
Archive `build/gallery/mapping.txt` privately with each signed APK for crash
diagnostics. Debug builds use D8.

| Variable                | Default                            | Purpose                       |
| ----------------------- | ---------------------------------- | ----------------------------- |
| `GALLERY_KEYSTORE_PASS` | Reads `build/gallery/release.pass` | Keystore signing password     |
| `GALLERY_KEYSTORE`      | `build/gallery/release.keystore`   | Path to release keystore      |
| `GALLERY_KEY_ALIAS`     | `gallery`                          | Key alias inside the keystore |

Keep signing keys and passwords strictly local (`.keystore` and `.jks` files are gitignored). Reuse the same signing key for subsequent updates to an installed release.

---

## Project Layout

```text
.
├── build.ps1                 # Top-level build and APK packaging script
├── setup.ps1                 # One-command first-time setup script
├── gallery/
│   ├── android/              # Java Android adapters (MediaStore, pager, playback, intents)
│   ├── host/media.c          # C/JNI bridge to compiled Blood exports
│   ├── res/                  # Android drawables, icons, and values
│   ├── src/
│   │   ├── media/            # Indexing, sorting, change batching, previews, favourites
│   │   ├── motion/           # Gestures, paging, selection, and transitions
│   │   ├── ui/               # Screens, headers, menus, viewer overlays, calendar, icons
│   │   ├── main.blood        # App messages and update loop
│   │   ├── model.blood       # Shared state and constants
│   │   └── package.blood     # Blood package manifest
│   ├── plasma.json           # App configuration
│   ├── plasma.name           # App identifier
│   └── prepare.ps1           # Integrates Gallery with Blood Native host templates
├── .tools/                   # (gitignored) Local Blood toolchain and zxing.jar
├── blood-native/             # (gitignored) Upstream Blood Native checkout
└── build/                    # (gitignored) Generated sources, intermediates, and APKs
```

---

## Troubleshooting

| Symptom                                    | Resolution                                                                                     |
| ------------------------------------------ | ---------------------------------------------------------------------------------------------- |
| Build targets Pulse instead of Gallery     | Pass `-App gallery` explicitly to `build.ps1`.                                                 |
| `blood`, `javac`, or `JAVA_HOME` not found | Verify `blood --version`, `javac -version`, and `$env:JAVA_HOME`.                              |
| Missing SDK or NDK tool                    | Check `ANDROID_HOME` and confirm Platform `36`, Build Tools `36.0.0`, and NDK `27.0.12077973`. |
| Missing host hook or upstream file         | Pull the latest `blood-native` checkout or re-run `.\setup.ps1`.                               |
| ZXing JAR is missing                       | Re-run `.\setup.ps1` or download `core-3.5.3.jar` to `.tools/zxing.jar`.                       |
| Device unauthorized / multiple devices     | Accept the USB debugging prompt on the device, or pass `-s <serial>` to `adb`.                 |
| APK ABI mismatch                           | Confirm `arm64-v8a` is supported via `adb shell getprop ro.product.cpu.abilist`.               |
| APK signature mismatch                     | Reinstall using an APK signed with the same key, or uninstall the previous copy first.         |
| Gallery shows no media                     | Check Android photo and video permissions, including items selected under partial access.      |

---

## Upcoming

- [x] Image and video editor.
      Wallpaper and contact avatar application support.
