# blood-loading

Gallery uses these sources for local photos and video thumbnails on Android 10 and later.

- `src/` contains Blood sizing, memory budgets, retention and prefetch rules with their tests.
- `host/loading.c` connects the Blood exports to Gallery’s MediaPlan through JNI.
- `android/` contains the thumbnail queues, caches, video frame extraction and fitted photo decoding.

Build from the repository root with `pwsh -NoProfile -File ./build.ps1 -App gallery`.
The build stages the Blood files into `bn_host`, links the JNI adapter and compiles
the Android sources in Gallery’s package. Edit the files here. Staged copies are generated.

This first extraction still depends on Gallery’s media records, tiles and native exports.
Gallery manages viewer navigation, adjacent requests, upgrade timing and folder animations.
A standalone package and a Blood and C implementation are planned.
