# Gallery media pipeline

Run `./build.ps1 -App gallery` at the repository root. It stages
`gallery/src/media` and `gallery/src/motion` in the generated bn_host package and links
`gallery/host/media.c` into libbloodnative.so. Make changes in gallery,
since the next build replaces the generated copies.

## Editing and pinned albums

Recent and Videos are virtual folders keyed by `:Recent` and `:Videos`. Normal keys have a nonempty volume prefix. Blood fills two extra summary triples in the folder scan when bit 64 is set. The adapter keeps only the two cover items and queries the permitted collections without a directory predicate on open. Videos skips images. Bin and pending items stay out of both.

The editor uses 20 visible filter choices including None. The names and group boundaries follow the reference. Matrices approximate the looks. Auto uses the preview luminance and can combine with any preset. The preview fits 1600 pixels on its long edge. Photo copies are sRGB JPEG at quality 96 with a white background for transparency. Export limits the long edge to 8192 pixels and total pixels to the smaller of 16 million or the process heap limit in bytes divided by 20. Very large photos can be downsampled. Original EXIF and animation are not copied.

Video previews use the existing player and ten bounded thumbnails. Save copy exports a temporary MP4 with AndroidX Media3 Transformer, then streams it to a pending MediaStore row. Cancellation removes unfinished output. A successful save opens the copy. The previous viewer remains underneath.

## Source layout

Keep screen composition in `src/ui/viewer.blood` and bar and panel content in
`src/ui/viewer_controls.blood`. The viewer clears the default Blood root
background so the Android stage remains visible between the two opaque bars.
Keep scan and cache rules in `src/media`, and gesture and animation math in
`src/motion`. Both directories use the bn_host namespace for native exports.

| Android file | Responsibilities |
| --- | --- |
| MediaStoreBridge.java | Provider queries, recycled grid, scan storage, preferences and native declarations |
| [BitmapBridge.java](../blood-loading/android/BitmapBridge.java) | Thumbnail decoding, scheduling and caching |
| [PhotoCache.java](../blood-loading/android/PhotoCache.java) | Fitted photo decoding and viewport cache |
| FolderTransition.java | Folder snapshots and animations |
| VideoBridge.java | Viewer activity, media surfaces and shared zoom gestures |
| Playback.java | Seek, mute, playback rate, frame capture and preview |
| GridSelection.java | Range selection, auto-scroll and thumbnail indicators |
| BatchActions.java | Actions on a snapshot of selected media IDs |
| FolderSheet.java | Folder destinations for single and multiple items |
| TimelineScroll.java | Fast scroll and pull-down counts |
| AndroidActions.java | Overlay host, intents, platform dialogs and file operations |

## What runs where

* Blood in `src/media/changes.blood` batches change notifications, calculates scan
  deadlines and plans immutable scan edits. Java applies the edits with
  array copies and schedules the Android callbacks.
* Blood updates sorted favourite overrides and merges them into each cursor
  batch. Java keeps the existing SharedPreferences keys, revision and
  storage format. Photos use positive IDs and videos use negative IDs.
* Blood orders folders, resolves row positions and chooses how many old
  folders to evict. Java supplies case-folded names and owns the cached
  Android rows, scroll offsets and permission state.
* MediaStoreBridge reads MediaStore on a worker. Superseded queries are cancelled.
  A scan records six longs per file (48 bytes before array overhead). The fields
  are signed media ID (negative for video), timestamp, modification time,
  duration, filter bits or folder ID, and folder file size or Bin expiry in epoch seconds. Filenames and paths are
  requested only when needed. Changing sort or filters can reuse the current
  scan. The first path-based filter can require a more detailed scan.
* Photos, Folders, Favourites and Bin each retain one completed index in memory. Returning
  to a matching tab restores its position without a MediaStore query. The
  Folders index retains one cover record per directory plus counts and sizes.
  Opening an individual folder does not replace this index. Up to four recent
  folders retain a snapshot and scroll offset by volume and path. The cache
  targets 6 MiB of index arrays and always keeps the most recent folder.
  Media changes, access changes and severe memory pressure invalidate it.
  Folders has two columns and supports Recent, Name in either direction,
  latest modification and total size. Changing order reuses the cover records.
* Blood filters and orders record indices, aggregates folder counts, bytes and
  cover indices, and produces random-access row offsets. Already ordered and
  reversed scans take a linear path. Unknown dates stay last. Equal timestamps
  use media type and numeric ID, or directory ID for albums.
* MediaIndex converts local days using the device time zone. Negative offsets
  encode date headers as the complement of the following item position. The
  final offset is a sentinel. Android recycles ListView children and caches at
  most 48 materialized rows. The compact index still grows with library size.
* Blood selects cache budgets, worker count, prefetch order and retention.
  Android handles bitmap ownership, cancellation, priority queues, disk I/O
  and eviction. The low-end profile applies to devices with at most 4 GiB
  physical RAM, Android's low-RAM flag, heaps up to
  192 MiB or at most four CPUs. Following Coil's memory cache sizing, it
  allocates 15% of available heap on constrained devices and 20% otherwise
  (with a 1024 MiB ceiling for signed 32-bit byte counts). The low-end profile
  limits reads to one or two workers, allows four speculative rows and four queued writes,
  and targets 64 MiB on disk. Visible thumbnails take priority. Cache size
  excludes displayed bitmaps, in-flight decodes and queued writes.
* Blood targets the full nominal tile width across all zoom stops. Grid previews cap
  at 410 px for 3–5 columns and 205 px for denser layouts. Two-column folder
  covers cap at 512 px. The destination picker requests three-column covers.
  Photos at 3–5 columns and folder covers use a sampled original when
  available (`detailSquare()` with single-pass `ImageDecoder.setCrop` to avoid
  double-allocating square tiles). Cached disk reads run on a dedicated
  `diskPool` (1–2 threads) separate from heavy original decodes (`pool`), and
  evicted live bitmaps fall back to a `WeakMemoryCache` before hitting disk.
  Android uses provider thumbnails for videos,
  grids with more than five columns and unavailable originals. The destination picker also uses
  provider thumbnails.
* Detailed previews use ARGB_8888 and dense grids use RGB_565. Each grid
  density gets its own cache key. A held zoom frame can display until the
  matching preview arrives. Disk keys distinguish sampled photos, dense previews
  and provider video previews. JPEG quality is 80 on the low-end profile and
  100 otherwise. This affects disk writes only. Video tiles crop at draw time
  so the viewer can reuse the full provider preview until the surface renders.
  The provider may choose a frame other than the first one. The viewer fades
  the preview over 140 ms on rendering start or after checking for a paused
  surface buffer with PixelCopy. Flinging suspends speculative rows and new
  disk writes. Prefetch resumes on idle.
  Older previews age out through normal eviction.
* VideoBridge passes gesture updates and viewport size to Blood. Pinch or
  double-tap to zoom, drag to pan, and swipe horizontally at 1x to change
  items. The Android activity supplies image decoding, touch recognition,
  transitions and video lifecycle. Photo decoding targets up to twice the viewport dimensions with an eight-megapixel budget.
  After process death the saved URI can reopen independently, but swiping
  requires the original in-memory index.

## Video and Bin

Videos start paused and muted. The speed choices range from 0.25x to 2x.
Capture uses PixelCopy on the video surface and writes a JPEG to Pictures/Gallery.
The preview opens a separate viewer so Back returns to the original video.
File copies and captures share the pending MediaStore write and cleanup path.

Bin uses five columns without date headers. Expiry badges use the provider's
DATE_EXPIRES value when available. Restore and permanent deletion use the
same MediaStore request helper as the viewer. Test these operations only
with disposable media.

## Validation

After building, run `blood test app` and `blood test bn_host` in
`build/gallery/project` with a native compiler. The media tests can also run
with `blood test bn_host --engine vm`.

`gallery/tests/IndexBench.java` is a standalone test entry point in the app's
Java package. Compile against android.jar and build/gallery/host.jar. Run
with the gallery classes and the three native libraries on the library path.
It generates 20,003 mixed records, materializes the first 20 rows and checks
the full timeline, anchor lookup, filtering, folder totals and JNI calls.
The timed portion excludes verification. No real media is required.

A local Windows comparison used Java 23, a 96 MiB heap, a native Blood build
and lightweight replacements for Android URI, MediaStore constants and LRU
cache classes. Each implementation ran in three fresh JVMs with 15 warmups
and 11 samples per process. The median of the process medians was 9.40 ms
for the previous eager implementation and 3.53 ms for the virtual index.
Both returned 4,204 rows. These measurements exclude MediaStore I/O,
thumbnail decoding, display and interaction.

For device measurements compare builds on the same device and library with
matching access and display settings. Measure cold and warm launches
separately. Record time to first photo, 95th-percentile frame time, blank
tiles during reversals, peak memory and time to open a large photo. Check
partial media access, folder return position, midnight boundaries, rotation,
rapid swipes between photos and videos, and video resume.
## Live updates and burst measurements

Android can deliver one URI, many URIs, or a generic change through
[ContentObserver](https://developer.android.com/reference/android/database/ContentObserver).
The first notification posts an immediate batch when idle. Later events
do not move that deadline. During sustained writes, batch starts are spaced
at least 48 ms apart. One scan can run at a time. An explicit screen change
can supersede a scan. Ordinary writes wait for the running result. When
the screen stops, the gallery collects changes and drains them on return.

For Photos and other file lists with an active scan, up to 64 signed IDs
are grouped by media type. A query reads only those IDs and excludes pending
files. Identical results keep the published scan. New items are sorted and
merged into the old order in Blood. For equal timestamps the newest-first
view puts higher IDs first within the same media type. A changed or removed
record requires reindexing, while the query stays targeted. A previously unseen ID missing from a targeted query is checked again
after successive delays of 60, 160, 400 and 1,000 ms. Known deletions skip
these retries. An unchanged collection-wide notification gets one extra
check after 250 ms. A visible thumbnail that fails retries after 60 and 180 ms. Background jobs for unchanged visible tiles survive live refreshes.

A collection notification without IDs, a large batch, a provider that rejects
the selection, a missing base scan or the Folders overview needs a complete
snapshot. Media changes invalidate cached root tabs. The copy of scan data
and day/row planning still scale with library size. The OS controls when
a screenshot becomes visible to other apps.

Compile and run `gallery/tests/BurstBench.java` with `IndexBench.java`.
The test checks batching deadlines, duplicate notifications, pending files,
edits, deletions and 120 randomized comparisons against a full sort. It
alternates two ways of indexing eight new items in 20,003 existing records.
Both paths include the same scan patch. Only the sorting path differs.

On the local Java 23 / Windows harness with a 96 MiB heap and native Blood,
the median of three per-process medians was 11.68 ms for a full sort and
3.93 ms for the incremental path. Each process used 15 warmup pairs and
41 measured pairs. The corresponding median p95 values were 15.57 ms and
7.53 ms. Host timings varied with machine load. These numbers exclude
MediaStore, Android scheduling, thumbnail reads and rendering.

### Implementation references

* [AOSP Gallery2](https://android.googlesource.com/platform/packages/apps/Gallery2/%2B/5563353/src/com/android/gallery3d/data/MediaSet.java)
  separates change notification from loading media. Here the observer queues
  identifiers and the scanner does the work.
* [Meta's Fresco engineering write-up](https://engineering.fb.com/2015/03/26/android/introducing-fresco-a-new-image-library-for-android/)
  describes tying image requests to visibility. Preserve useful requests and
  cancel those outside the active window.
* [Google Calendar's performance case study](https://developer.android.com/topic/performance/baselineprofiles/case-study-android-calendar)
  focuses on common user journeys. For Gallery, measure screenshot publication
  to first visible tile, returning from another app during a burst, and
  scrolling while a burst lands. Use [Android Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview)
  on hardware for frame timing. The host benchmark covers indexing only.

## Viewer controls and file operations

The viewer opens its own Blood runtime with `gallery_viewer_open`. The overlay
in `src/ui/viewer.blood` and `src/ui/viewer_controls.blood` stays mounted while Android sends item metadata to
the ViewerBridge node. Android handles sharing, storage, the native album
picker and text entry. Toggling controls leaves the media viewport unchanged.
Folder navigation uses one reversible square-to-screen transform. The
outgoing page stays in an Android bitmap until the transition finishes.

Blood in `src/motion/transitions.blood` handles direction locking, edge resistance,
release decisions, settling and the crop back to a thumbnail. Android feeds
touch and velocity samples, drives the animation clock and applies each
frame. Zoom and pan still use `gallery_gesture` in `src/motion/gestures.blood`.

Pinch uses the previous midpoint as its scale anchor and tracks both fingers
as they move. During contact, the media can shrink to 0.75x or grow to 8x.
Release settles the image inside the viewport and restores at least 1x.
Zoom hides controls. Single taps toggle both control bars at any zoom level. Double-tap zoom uses
the same gesture detector and does not trigger a confirmed single tap.
Horizontal release uses a linear Android clock. Blood interpolates position
with a bounded cubic tangent derived from finger velocity and a zero final
velocity. Keep the tile and vertical animations on their separate easing curve.

The control overlay is separate from the zoomable content. The date follows
the media timestamp. Info reads the current file metadata on demand and can
navigate to its source album. Camera and location depend on available EXIF
data. No cloud account or backup state is inferred.

Info raises the fitted media and the scrollable details together, keeping
the footer fixed. Blood marks the animated groups with ViewerLayer children.
Android moves their parents directly to avoid running layout on each frame.
Swipe up on media at 1x or press Info to reveal details. Swipe down on
the raised media, tap it, press Info again or use Back to close. The icon
crossfades with the reveal. EXIF values are optional and missing settings
use dashes. Cloud sync status is unknown. The storage row requests the
directory in a file manager, falling back to the system file picker.
The album row mounts a separate Gallery grid above the viewer, so Back
returns to the same media and Info panel. The pencil is a placeholder.

Adjust opens the Blood calendar in src/ui/calendar.blood. Month and year
buttons open scrollable lists. The year list covers 1970 through 2037. Browsing leaves the selected date unchanged
until a day is tapped. Time uses separate hour and minute fields in 24-hour format. The viewer passes
local year × 12 + zero-based month, day and minutes after midnight. Done
stores a per-item capture time in capture_dates using the signed media ID
and refreshes the timeline. This is local to Gallery, like favourites.
Date changes leave EXIF and MediaStore unchanged. The editable filename
selects all on focus. Done submits any rename through the MediaStore write
flow and keeps the file extension. Android may require confirmation for the
rename. Date and name changes are independent. Cancel and Back discard the draft.

Gallery stores favourite overrides in its own preferences and honours existing
Android favourites until overridden. Other gallery apps do not see local
changes. Clearing Gallery data or uninstalling it removes the overrides.
The Favourites shortcut supports the normal media filters and date ordering.
A star tap notifies the grid directly because a translucent viewer can leave
the grid started. The scanner reapplies overrides to a private copy of the
current scan. The open image stays available for undo. Later swipes skip
removed items when the viewer was opened from a favourites-only list.

Android 11+ uses the shared Bin and supports restore or permanent deletion
from the Bin. The Folders shortcut counts readable trashed photos and videos.
On Android 12+, Settings offers optional media management access. With that
access, the viewer and selection toolbar show the Gallery delete sheet.
Otherwise they request Android confirmation directly. Both flows use
MediaStore requests, and Android decides which changes are allowed.
Android 10 offers permanent deletion only in the viewer, with a warning.

Move and copy use a shared folder sheet with a fixed header and a scrollable
three-column list of destinations on the source volume. PDF export uses
a system destination picker and a software decode capped at 2048 pixels.
Google Lens, wallpaper and contact actions use installed handlers.

Run ViewerChecks alongside IndexBench and BurstBench for local regression
checks. ViewerChecks uses in-memory preferences to exercise state transitions
and validates filenames. Physical-device checks still need an Android device
with actual permissions, a test media library and installed sharing handlers.

## Folder preloading and Info gestures

After the Photos results are visible, the scanner schedules a cancellable
Folders query. Live updates wait for a quiet period. The overview retains
folder covers and totals. When both scans have matching signed IDs in the
same order, FolderLookup retains one integer per item plus folder keys and
array overhead. It copies just the requested records on a worker. Changed
permissions, unsupported filters, mismatched scans or missing membership
fall back to provider queries. Media changes invalidate the lookup.
Only a few album covers are prefetched.

Both entry points call gallery_content in gallery_screen.blood. Info
prepares the current album after metadata arrives. The viewer retains its
grid while the album is offscreen and shares the originating grid's bitmap
cache. Memory pressure can release the hidden grid. Viewer destruction
releases its observer and workers.

The Info scroller clips at the panel bounds and hides its scrollbar.
At the top, a downward drag cancels the child touch and hands off to the
media gesture handler. Blood applies the same bounded cubic interpolation
as horizontal paging. FolderBench.java verifies membership, access checks,
record copying and invalidation. Its timings exclude MediaStore, decoding,
layout, rendering and touch latency.
