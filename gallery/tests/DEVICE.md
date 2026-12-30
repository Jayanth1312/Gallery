# Gallery device measurements · 30 December 2026

## Video thumbnail source comparison

Run `pwsh -NoProfile -File gallery/tests/DeviceBench.ps1 -Name video-preview -Modes videoThumb -Repeat 2 -Run`. Each process inserts one pending synthetic 720p clip and removes it after testing. Nine iterations each request a 216 px MediaStore thumbnail and then open the same clip with MediaMetadataRetriever to extract frame zero within 432 px. The provider returned a 270 × 152 preview.

| Run | First provider read | Provider median | Frame extraction median | Combined process peak RSS |
| --- | ---: | ---: | ---: | ---: |
| 1 | 267.0 ms | 5.0 ms | 135.4 ms | 165532 KiB |
| 2 | 215.4 ms | 5.9 ms | 161.9 ms | 164444 KiB |

The provider median includes the initial read. It measures reuse of the same file in Android's cache. A grid of newly imported clips may still incur first-read costs for every clip. These timings exclude Gallery's own memory and disk cache, queue delays and rendering. Peak RSS covers both methods together.

## Earlier benchmarks

OnePlus DN2101, Android 13, 7.31 GiB reported RAM, arm64 debug builds, Blood 0.0.28. The [30 valid samples](device-results.txt) compare f8bc7e9 and the previous thumbnail scheduler with de33a32 and the updated scheduler. Renderer and thumbnail tests exercise separate paths. Both APKs include the benchmark player dependencies. The shipping Gallery build excludes them.

Each entry is the median of five fresh-process runs. The last two rounds reverse comparison order. A dozing pilot with zero frames and incomplete attempts are excluded. Filesystem caches and CPU frequency were uncontrolled. Allocations are ART bytes allocated across the process during the test. Peak RAM is the process lifetime RSS high-water mark from /proc/self/status, including shared pages. End PSS is a separate snapshot. These measurements exclude memory in other processes such as system codecs.

## Rendering

| Metric | Previous | Updated |
| --- | ---: | ---: |
| Window frame median | 9.453 ms | 9.459 ms |
| Window frame p95 | 12.468 ms | 12.483 ms |
| Renderer call median | 3.053 ms | 2.769 ms |
| Managed allocation volume | 47.11 MiB | 45.45 MiB |
| Peak RSS | 201.9 MiB | 191.9 MiB |

The real Android renderer lays out 100 synthetic fixed tiles with alternating root widths. After 30 warm-up calls, the activity times 180 renders and collects window FrameMetrics, including queued callbacks. Per-run frame p95 ranged from 11.7 to 40.8 ms before and 11.7 to 33.6 ms after. The modest drop in allocation volume is repeatable. Overall frame timing is effectively unchanged. This exercises the layout cache without text measurement. Gallery’s recycled ListView and actual tab transitions still need separate checks.

## Thumbnail work

| Metric | Previous | Updated |
| --- | ---: | ---: |
| Final 18 tiles ready | 821.7 ms | 506.1 ms |
| Managed allocation volume | 480 KiB | 320 KiB |
| Peak RSS | 166.9 MiB | 154.6 MiB |

The real BitmapBridge processes 16 successive fling viewports, then 48 speculative four-column items immediately followed by 18 three-column items. Cache keys differ but each read uses the same synthetic 2048 × 1536 JPEG. Fling mode suppresses disk writes. Time runs from the final request until all 18 items are in memory, polled every 5 ms. All updated runs (375–559 ms) finished sooner than the quickest previous run (606 ms). This measures cancellation and cache readiness, excluding real provider I/O, touch latency and drawing. Retain the existing decode quality and memory limits.

## Playback

| Metric | Android MediaPlayer | Media3 ExoPlayer 1.11.2 |
| --- | ---: | ---: |
| First texture update | 213.7 ms | 200.0 ms |
| Median paused seek | 226.5 ms | 148.3 ms |
| Managed allocation volume | 0.095 MiB | 6.469 MiB |
| Peak RSS | 120.2 MiB | 138.3 MiB |
| End PSS | 26.6 MiB | 46.2 MiB |

Both engines use the same TextureView and silent local 12 s H.264 720p30 test pattern with a 60-frame GOP. Startup includes player creation after fixture copy. Each player pauses after the first texture update and seeks to 7.5, 1.5, 9.5, 3.5 and 5.5 seconds. Seek latency pools 25 requests per engine and ends at the next texture update. The harness does not verify exact frame timestamps. Startup ranges overlap. This isolates the engines from VideoView and the viewer controls.

Keep Gallery’s player for now. Media3 improves seek latency but adds 18.1 MiB peak RSS here. Upstream Media3Playback lacks Gallery’s seek and playback speed controls. Check long clips, audio, lifecycle, codec coverage and low-memory behaviour before considering a switch.

## Reproduce

Build Gallery first. With one authorized phone attached, run from the repository root in PowerShell. The script uses FFmpeg on PATH or a locally staged imageio-ffmpeg executable, and verifies downloaded dependencies against the upstream Media3 lockfile.

```powershell
pwsh -NoProfile -File ./build.ps1 -App gallery
./gallery/tests/DeviceBench.ps1 -Run -Name updated -Repeat 5
```

Use -Gallery to point at a separately built baseline output containing host.jar and apk/. The script writes APKs and results.log under build/perf. The benchmark package dev.bloodnative.gallerybench has no media permissions. It wakes its own window and runs over the lock screen without unlocking the phone. Remove it after testing with `adb uninstall dev.bloodnative.gallerybench`.
