# Gallery contributor guide

## Blood first

- Write app behaviour, state, UI and portable computation in Blood. Use C for JNI and measured native bottlenecks. Add Java only when the Android boundary or an existing Java test harness requires it. Reuse existing adapters.
- Plan for Android 8 (API 26). The current Gallery manifest requires Android 10 (API 29). Keep the minimum SDK change and older-platform fallbacks for a separate compatibility pass.
- Update `migration_plan.md` with every migration. Tick completed changes and verified checks separately. Record the test results and leave pending device checks open.
- Keep this map current when moving code. Paths below are relative to the repository root.

## Build and verification

Run `pwsh -NoProfile -File ./build.ps1 -App gallery` from the root. The default target is Pulse. Add `-Release` for a release build. Edit sources below. The build regenerates staged files under `build/gallery/`.

After building, run `blood test app` with a native compiler and `blood test bn_host --engine vm` in `build/gallery/project` using the repository's `.tools/bin/blood.exe`. App tests involving host effects need native execution. Use device checks for rendering, I/O and playback.

| Path                                                         | Responsibility                                                             |
| ------------------------------------------------------------ | -------------------------------------------------------------------------- |
| `migration_plan.md`                                          | Migration order, current experiments and acceptance criteria               |
| `gallery/MEDIA.md`, `gallery/PERFORMANCE.md`                 | Pipeline and test notes, then performance audit findings to verify         |
| `build.ps1`                                                  | Stages Blood packages, lists native exports, compiles and packages the APK |
| `gallery/media3.ps1`, `gallery/media3.sha256`                | Resolve verified AndroidX video export dependencies and compile resources  |
| `gallery/prepare.ps1`                                        | Integrates Gallery with generated Android host sources                     |
| `gallery/plasma.json`, `gallery/plasma.name`, `gallery/res/` | App configuration, name and Android resources                              |
| `blood-native/`                                              | Shared runtime, layout and Android host templates                          |
| `gallery/host/media.c`                                       | JNI adapters between MediaPlan and Blood exports, viewer entry point       |

## Image loading under blood-loading/

| Path | Responsibility |
| --- | --- |
| `src/previews.blood`, `src/sizing.blood` | Thumbnail budgets, retention, prefetch order, image fitting and crop sizes |
| `host/loading.c` | JNI adapters for the image loading exports |
| `android/BitmapBridge.java` | Thumbnail scheduling, memory and disk caches, photo decoding and video frames |
| `android/PhotoCache.java` | Viewer photo decoding, viewport matching and preview cache |

## Blood sources under gallery/src/

| File                                                               | Responsibility                                                                                                                  |
| ------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------- |
| `package.blood`, `main.blood`, `model.blood`                       | Package definition, messages and update logic, shared state and constants                                                       |
| `ui/gallery_screen.blood`                                          | Screen and content composition                                                                                                  |
| `ui/header.blood`, `ui/bottom_bar.blood`                           | Header and tab navigation                                                                                                       |
| `ui/menu.blood`, `ui/selection.blood`                              | Menus, grid options, selection UI and Bin select/clear decisions                                                                |
| `ui/icons.blood`, `ui/shade.blood`                                 | Icon drawing and header shading                                                                                                 |
| `ui/editor.blood`, `media/looks.blood`                             | Editor tools, filter names, export eligibility and color matrices                                                               |
| `ui/viewer.blood`, `ui/viewer_controls.blood`, `ui/calendar.blood` | Viewer overlay, actions and date picker                                                                                         |
| `media/index.blood`                                                | Sorting, incremental indexing, row offsets, folder ordering and eviction                                                        |
| `media/membership.blood`                                           | Experimental flat folder membership planner                                                                                     |
| `media/changes.blood`, `media/favourites.blood`                    | Media change batching and favourite overrides                                                                                   |
| `media/files.blood` | Filename and batch year validation |
| `motion/gestures.blood`, `motion/transitions.blood`                | Viewer gestures and paging, transition frames and root tab swipe rules                                                          |

## Android adapters under gallery/android/

| File                                        | Responsibility                                                                                                                          |
| ------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `MediaStoreBridge.java`                     | Provider queries, observers and recycled lists. FolderLookup groups records, MediaIndex stores scans and MediaPlan declares JNI methods |
| `GalleryPager.java`                         | Retained Photos and Folders views, touch dispatch, readiness and animation clock                                                        |
| `GridSelection.java`, `TimelineScroll.java` | Selection touch handling and timeline scrubber                                                                                          |
| `AndroidActions.java`, `BatchActions.java`  | Viewer file operations, Android intents and multi-item actions                                                                          |
| `FolderSheet.java`                          | Destination picker and lazy covers                                                                                                      |
| `FolderTransition.java` | Folder snapshots and transition animation |
| `EditorStage.java`, `EditCopy.java`         | Android preview surfaces, crop and trim handles, Media3 export and MediaStore copy publication                                          |
| `Playback.java`, `VideoBridge.java`         | Player integration and viewer activity                                                                                                  |

## Standalone checks under gallery/tests/

- `EditorChecks.ps1 -Run` uses `EditorChecks.java` to verify pinned album summaries and exercise editing with synthetic images and video in a separate test APK.

- `DeviceBench.ps1` and `DeviceBench.java` build a separate device benchmark for rendering, thumbnail work and playback.
- `DeviceBench.ps1` and `DeviceBench.java` build a separate device benchmark for rendering, thumbnail work and playback.

- `IndexBench.java` exercises indexing and rows. `FolderBench.java` compares grouping and checks cache reuse. `BurstBench.java` checks change batches. Compile the latter two with IndexBench.
- `ViewerChecks.java` covers viewer and pager behaviour. `SelectionBench.java` covers grid selection. `ResourceChecks.java` checks row offsets and resource handling.
