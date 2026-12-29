package dev.bloodnative.tour;

import android.Manifest.permission;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.ContentObserver;
import android.graphics.*;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import android.content.ContentUris;
import android.util.LruCache;
import java.time.*;
import java.time.format.DateTimeFormatter;
import dev.bloodnative.tour.MediaStoreBridge.*;
import java.util.Arrays;
import android.content.Context;
import android.content.SharedPreferences;

// Thin native Android media grid for the Hybrid architecture:
// - Permissions, MediaStore cursor queries (no JSON bulk transfer), recycled ListView tiles,
//   BitmapBridge.prefetch() thumbnail caching, scroll position save/restore, and VideoBridge launch.
// - All chrome UI (shade, header, borders, menus, bottom bar, icons), navigation, filter state,
//   theme palette, and back stack live in Blood (gallery/src/).
final class MediaStoreBridge extends ListView {
    static final int ACCESS = 8251, VIEWER = 8252;
    static final int COLUMNS = 5, FOLDER_COLUMNS = 2;

    interface StateListener {
        void onState(String kind, int page, String folder, int count, boolean loading);
    }

    private final Activity activity;
    private final ContentResolver resolver;
    private final ExecutorService scanner = Executors.newSingleThreadExecutor();
    private final BitmapBridge previews;
    private volatile int generation;
    private CancellationSignal querySignal, warmSignal;
    private Runnable deferredWarm;
    private FolderLookup lookup;

    // One integer per media item. Reuse the immutable Photos records instead
    // of keeping a second full scan or decoding every thumbnail.
    static final class FolderLookup {
        final MediaIndex.Scan library;
        final Map<String,int[]> members = new HashMap<>();
        final int access;

        private FolderLookup(MediaIndex.Scan source,int permissions) {
            library=source;
            access=permissions;
        }

        static FolderLookup build(MediaIndex.Scan source,MediaIndex.Scan cards,int access) {
            if (source == null || source.cards || source.size != cards.size) return null;
            int[] sizes = new int[cards.directories.size()];
            for (int i=0;i<source.size;i++) {
                int p=i*MediaIndex.STRIDE;
                // Providers need not return the same order on two queries.
                // On any mismatch leave folder reads to the normal query path.
                if (source.data[p]!=cards.data[p]) return null;
                sizes[(int)cards.data[p+4]]++;
            }
            FolderLookup result = new FolderLookup(source,access);
            int[][] groups = new int[sizes.length][];
            cards.directories.forEach((name,id) -> {
                groups[id] = new int[sizes[id]];
                result.members.put(name,groups[id]);
            });
            Arrays.fill(sizes,0);
            for (int i=0;i<source.size;i++) {
                int id=(int)cards.data[i*MediaIndex.STRIDE+4];
                groups[id][sizes[id]++]=i;
            }
            return result;
        }

        MediaIndex.Scan select(String path,boolean classify,int permissions) {
            if (permissions!=access || (classify && !library.classified)) return null;
            int[] positions=members.get(path);
            if (positions==null) return null;
            MediaIndex.Scan folder=new MediaIndex.Scan(false,library.classified);
            folder.reserve(positions.length);
            for (int i:positions) {
                System.arraycopy(library.data,i*MediaIndex.STRIDE,folder.data,
                    folder.size++*MediaIndex.STRIDE,MediaIndex.STRIDE);
            }
            return folder;
        }
    }

    private void cancelWarmup() {
        if (deferredWarm!=null) removeCallbacks(deferredWarm);
        deferredWarm=null;
        if (warmSignal!=null) warmSignal.cancel();
        warmSignal=null;
    }

    private void invalidateLibrary() {
        cancelWarmup();
        lookup=null;
        tabs.clear();
    }

    private void warmFolders(MediaIndex.Scan library,int access,int sort) {
        if (closed || stopped || pending.pending() || scanning || warmSignal!=null ||
                tabs.get(1,0,false)!=null || activity instanceof VideoBridge) return;
        CancellationSignal signal = warmSignal = new CancellationSignal();
        scanner.execute(() -> {
            try {
                MediaIndex.Scan cards = new MediaIndex.Scan(true,false);
                if ((access & 5)!=0) read(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,false,cards,signal,false,null,null);
                if ((access & 6)!=0) read(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,true,cards,signal,false,null,null);
                signal.throwIfCanceled();
                FolderLookup grouped = FolderLookup.build(library,cards,access);
                MediaIndex overview = new MediaIndex(cards,0,false,(access & 3)==3 ? null :
                    "Limited access · Manage photos and videos","No photos or videos yet").sortedFolders(sort);
                activity.runOnUiThread(() -> {
                    if (signal!=warmSignal) return;
                    warmSignal=null;
                    if (closed || pending.pending()) return;
                    lookup=grouped;
                    tabs.put(1,overview);
                    previews.warmCovers(overview);
                });
            } catch (RuntimeException unavailable) {
                activity.runOnUiThread(() -> { if (signal==warmSignal) warmSignal=null; });
            }
        });
    }

    FolderLookup folders() { return lookup; }

    private final MediaIndex.Tabs tabs = new MediaIndex.Tabs();
    private MediaIndex.Scan activeScan;
    private boolean closed;
    private final MediaChanges pending = new MediaChanges();
    private final MediaChanges unpublished = new MediaChanges();
    private boolean scheduled, scanning, stopped;
    private long retryAt;
    private final Runnable retryMissing = () -> {
        if (!stopped && !scanning && !pending.pending() && unpublished.pending())
            refresh(true, false, unpublished.take(SystemClock.uptimeMillis()), true);
    };
    private final Runnable reload = () -> {
        scheduled = false;
        if (!stopped && !scanning && pending.pending()) refresh(true, false, pending.take(SystemClock.uptimeMillis()), false);
    };
    private final ContentObserver changes = new ContentObserver(new android.os.Handler(android.os.Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) { changed(null); }
        @Override public void onChange(boolean selfChange, Uri uri) { changed(uri); }
        @Override public void onChange(boolean selfChange, Uri uri, int flags) { changed(uri); }
        @Override public void onChange(boolean selfChange, Collection<Uri> uris, int flags) {
            if (uris.isEmpty()) changed(null);
            else for (Uri uri : uris) changed(uri);
        }
    };

    private void changed(Uri uri) {
        if (closed || !initialized) return;
        long id = 0;
        if (uri != null) {
            String value = uri.toString();
            boolean video = value.startsWith(MediaStore.Video.Media.EXTERNAL_CONTENT_URI + "/");
            if (video || value.startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI + "/")) {
                try {
                    long row = ContentUris.parseId(uri);
                    if (row > 0) id = video ? -row : row;
                } catch (IllegalArgumentException ignored) { /* collection change */ }
            }
        }
        if (!pending.pending()) invalidateLibrary();
        pending.add(id, SystemClock.uptimeMillis());
        scheduleChanges();
    }

    private void scheduleChanges() {
        if (stopped || scheduled || scanning) return;
        removeCallbacks(retryMissing);
        long now = SystemClock.uptimeMillis();
        if (pending.pending()) {
            scheduled = true;
            postDelayed(reload, pending.delay(now));
        } else if (unpublished.pending()) {
            postDelayed(retryMissing, Math.max(0, retryAt-now));
        }
    }

    void stopWatchingScreen() {
        cancelWarmup();
        stopped = true;
        scheduled = false;
        removeCallbacks(reload);
        removeCallbacks(retryMissing);
    }

    void resumeScreen() {
        // Initial sync already starts a scan. When returning from another app,
        // consume the IDs collected while hidden without waiting for a timer.
        if (!stopped) return;
        stopped = false;
        if (pending.pending()) refresh(false, false, pending.take(SystemClock.uptimeMillis()), false);
        else refresh();
    }

    private List<Row> rows = Collections.emptyList();
    private final Timeline adapter = new Timeline();
    private volatile boolean allowRetry;
    StateListener listener;

    private int page, folderSort = 100;
    private final Favourites favourites;
    private String folder = "";
    private boolean oldest;
    private boolean includePhotos = true, includeVideos = true;
    private boolean onlyFavourites, onlyCaptures, hideCustomised;
    private boolean resetPosition;
    private boolean initialized;
    private int lastResetSeq = -1, lastTopSeq = -1;
    private final Row footer = new Row("", false);
    private boolean dark;
    private boolean restored;
    private int headerHeight, footerHeight = 192;
    private final Row spacer = new Row("", false);
    private int previousFirst = -1, previousCount;
    private final TimelineScroll timelineScroll = new TimelineScroll(this);

    private final GridSelection selection = new GridSelection(this);
    private BatchActions batch;
    private int commandSeq = -1;
    boolean systemPrompt;
    private int binCount = -1;

    static boolean needsSystemPrompt(Activity host) {
        return Build.VERSION.SDK_INT>=30 && (Build.VERSION.SDK_INT<31 || !MediaStore.canManageMedia(host));
    }

    private void settings() {
        Uri pkg=Uri.parse("package:"+activity.getPackageName());
        Intent details=new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,pkg);
        if (Build.VERSION.SDK_INT<31) { activity.startActivity(details); return; }
        new android.app.AlertDialog.Builder(activity).setTitle("Gallery settings")
            .setMessage("Media management lets Gallery use its own Bin confirmation. Android can then allow Gallery to change or delete media without another prompt.")
            .setNegativeButton("Cancel",null)
            .setNeutralButton("App info",(d,w) -> activity.startActivity(details))
            .setPositiveButton("Media management",(d,w) -> {
                try { activity.startActivity(new Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA,pkg)); }
                catch (ActivityNotFoundException unavailable) { activity.startActivity(details); }
            }).show();
    }

    MediaIndex media() {
        if (!(rows instanceof MediaIndex)) return null;
        MediaIndex data=(MediaIndex)rows;
        return data.scan.cards || data.count==0 ? null : data;
    }

    int header() { return headerHeight; }

    void selectionChanged(int count, boolean liked, boolean video) {
        emit("selection",page,video ? "video" : "",count,liked);
    }

    void preview(MediaIndex data,int pos) {
        VideoBridge.open(activity,this,data,pos,page==2);
    }

    void cancelGesture(float x,float y) {
        long now=SystemClock.uptimeMillis();
        MotionEvent cancel=MotionEvent.obtain(now,now,MotionEvent.ACTION_CANCEL,x,y,0);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
        timelineScroll.reset();
    }

    void command(int seq,String action) {
        if (commandSeq<0) commandSeq=seq;
        if (seq==commandSeq) return;
        commandSeq=seq;
        if ("settings".equals(action)) {
            settings();
        } else if ("cancel".equals(action)) selection.reset();
        else if ("select".equals(action)) {
            if (media()!=null) selection.begin(media());
            else Toast.makeText(activity,"No items to select",Toast.LENGTH_SHORT).show();
        } else if ("all".equals(action) && page==2 && selection.active()) {
            selection.toggleAll();
        } else if (selection.active() && !selection.range.bits.isEmpty()) {
            if (batch==null) batch=new BatchActions(activity,this);
            batch.run(action,media(),selection.range.bits,selection.allLiked());
        }
    }

    boolean selectionResult(int request,int result,Intent data) {
        return batch!=null && batch.result(request,result,data);
    }

    void finishSelection() { selection.reset(); }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (selection.active() && media()!=null) {
            if (selection.touch(event,media())) return true;
        } else {
            if (timelineScroll.touch(event)) {
                selection.stop();
                return true;
            }
            if (media()!=null && selection.touch(event,media())) return true;
        }
        return super.dispatchTouchEvent(event);
    }

    void cancelListTouch(MotionEvent event) {
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    MediaStoreBridge(Activity activity) {
        super(activity);
        this.activity = activity;
        resolver = activity.getContentResolver();
        favourites = new Favourites(activity);
        MediaStoreBridge parent = activity instanceof VideoBridge ? ((VideoBridge)activity).grid() : null;
        previews = new BitmapBridge(activity,parent==null ? null : parent.previews);
        resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, changes);
        resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, changes);
        page = activity.getPreferences(0).getInt("page", 0);
        if (activity instanceof VideoBridge) dark=isSystemDark();
        else applyTheme(isSystemDark());
        setDivider(null);
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setSelector(android.R.color.transparent);
        setAdapter(adapter);
        setOnScrollListener(new OnScrollListener() {
            public void onScrollStateChanged(AbsListView list, int state) {
                timelineScroll.scrolling(state != SCROLL_STATE_IDLE);
                if (state == SCROLL_STATE_IDLE) savePosition();
            }
            public void onScroll(AbsListView list, int first, int count, int total) {
                if (count == 0 || total != rows.size()) return;
                if (first == previousFirst && count == previousCount) return;
                previousCount = count;
                boolean forward = first >= previousFirst;
                previousFirst = first;
                previews.prefetch(rows, first, count, forward);
            }
        });
        if (activity instanceof VideoBridge) return;
        for (UriPermission grant : resolver.getPersistedUriPermissions()) {
            if (grant.isReadPermission() && android.provider.DocumentsContract.isTreeUri(grant.getUri())) {
                try { resolver.releasePersistableUriPermission(grant.getUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (SecurityException ignored) {}
            }
        }
    }

    private boolean isSystemDark() {
        return (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    private boolean inFolder() { return !folder.isEmpty(); }

    private void emit(String kind, int nextPage, String nextFolder, int count, boolean loading) {
        final StateListener target = listener;
        if (target == null) return;
        post(() -> {
            if (closed || ("count".equals(kind) && (page != nextPage || !folder.equals(nextFolder)))) return;
            target.onState(kind, nextPage, nextFolder, count, loading);
        });
    }

    void dateChanged() {
        invalidateLibrary();
        activeScan = null;
        if (!closed && !stopped) refresh();
    }

    void onStarChanged() {
        // The translucent viewer may never trigger onStop/onStart.
        if (!closed && !stopped) refresh(true,false);
    }

    void viewerResult(Intent data) {
        String path = data == null ? null : data.getStringExtra("folder");
        if (path != null && path.contains(":")) emit("open_folder",1,path,0,true);
    }

    void notifyInitialState() {
        if (page != 0) emit("restore_page", page, "", 0, true);
    }

    void sync(int nextPage, int nextSort, String nextFolder, boolean nextOldest,
              boolean photos, boolean videos, boolean favourites, boolean captures, boolean standard,
              int nextHeaderHeight, int nextFooterHeight, boolean nextDark,
              int resetSeq, int topSeq) {
        String normalizedFolder = nextFolder == null ? "" : nextFolder;
        boolean navChanged = initialized && (page != nextPage || !folder.equals(normalizedFolder));
        boolean sortChanged = folderSort != nextSort;
        folderSort = nextSort;
        boolean queryChanged = sortChanged || !initialized || navChanged || oldest != nextOldest
            || includePhotos != photos || includeVideos != videos
            || onlyFavourites != favourites || onlyCaptures != captures || hideCustomised != standard;
        boolean layoutChanged = headerHeight != nextHeaderHeight || footerHeight != nextFooterHeight;
        boolean themeChanged = dark != nextDark;
        boolean shouldReset = lastResetSeq >= 0 && resetSeq != lastResetSeq;
        boolean shouldScrollTop = lastTopSeq >= 0 && topSeq != lastTopSeq;
        if (queryChanged || shouldReset || layoutChanged) timelineScroll.reset();

        lastResetSeq = resetSeq;
        lastTopSeq = topSeq;
        if (navChanged) {
            selection.reset();
            if (page == 1 && nextPage == 1) {
                if (inFolder() && normalizedFolder.isEmpty()) transitionFolder(folder,false);
                else if (!inFolder() && !normalizedFolder.isEmpty()) transitionFolder(normalizedFolder,true);
            }
            savePosition();
            restored = false;
            activity.getPreferences(0).edit().putInt("page", nextPage >= 2 ? 1 : nextPage).remove("folder").apply();
        }
        initialized = true;
        page = nextPage;
        folder = normalizedFolder;
        oldest = nextOldest;
        includePhotos = photos;
        includeVideos = videos;
        onlyFavourites = favourites;
        onlyCaptures = captures;
        hideCustomised = standard;
        headerHeight = Math.max(0, nextHeaderHeight);
        footerHeight = Math.max(0, nextFooterHeight);

        if (themeChanged) applyTheme(nextDark);
        else if (layoutChanged) post(adapter::notifyDataSetChanged);

        if (shouldReset) {
            resetPosition = true;
            restored = false;
        }
        if (sortChanged && !navChanged && page==1 && !inFolder() && rows instanceof MediaIndex
                && !scanning && !pending.pending()) {
            MediaIndex sorted = ((MediaIndex)rows).sortedFolders(folderSort);
            tabs.put(1,sorted);
            show(sorted);
        } else if (queryChanged) {
            refresh(true, navChanged);
        } else if (shouldScrollTop) {
            smoothScrollToPosition(0);
        }
    }

    void applyTheme() {
        applyTheme(isSystemDark());
    }

    @SuppressWarnings("deprecation")
    private void applyTheme(boolean night) {
        dark = night;
        activity.getWindow().setStatusBarColor(Color.TRANSPARENT);
        activity.getWindow().setNavigationBarColor(dark ? Color.BLACK : 0xfff5f6f8);
        View decor = activity.getWindow().getDecorView();
        int flags = SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        int current = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(dark ? current & ~flags : current | flags);
        if (getAdapter() != null) adapter.notifyDataSetChanged();
    }

    private String pref(String key) {
        if (page == 0) {
            int mask = filterKey();
            return mask == 0 && !oldest ? key : "photos/" + mask + "/" + oldest + "/" + key;
        }
        return page + "//" + key;
    }

    private int filterKey() {
        int key = 0;
        if (!includeVideos) key |= 1;
        if (!includePhotos) key |= 2;
        if (onlyCaptures) key |= 4;
        if (onlyFavourites) key |= 8;
        if (hideCustomised) key |= 16;
        return key;
    }

    void prepareAlbum(String path,boolean night) {
        if (closed) return;
        if (folder.equals(path) && initialized) return;
        sync(1,100,path,false,true,true,false,false,false,0,0,night,0,0);
    }

    void announceAlbum() {
        if (rows instanceof MediaIndex) emit("count",page,folder,((MediaIndex)rows).count,false);
    }

    void savePosition() {
        if (getChildCount()==0) return;
        if (!restored || getChildCount() == 0 || rows.isEmpty()) return;
        int index = getFirstVisiblePosition();
        if (index < 0 || index >= rows.size() || rows.get(index).message) return;
        if (inFolder()) {
            if (rows instanceof MediaIndex) {
                MediaIndex snapshot = (MediaIndex)rows;
                snapshot.savedRow = index;
                snapshot.savedTop = getChildAt(0).getTop();
            }
            return;
        }
        if (index == 0) {
            activity.getPreferences(0).edit().remove(pref("anchor")).putInt(pref("row"), 0)
                .putInt(pref("offset"), getChildAt(0).getTop()).apply();
            return;
        }
        boolean date = rows.get(index).items.isEmpty();
        int media = date ? index + 1 : index;
        if (media >= rows.size() || rows.get(media).items.isEmpty()) return;
        activity.getPreferences(0).edit()
            .putString(pref("anchor"), rows.get(media).items.get(0).uri.toString())
            .putBoolean(pref("day"), date).putInt(pref("row"), index)
            .putInt(pref("offset"), getChildAt(0).getTop()).apply();
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (!restored && headerHeight > 0 && rows.size() >= 4) post(this::restorePosition);
    }

    private void restorePosition() {
        if (restored || rows.size() < 4 || headerHeight == 0 || getWidth() == 0) return;
        restored = true;
        if (inFolder() && rows instanceof MediaIndex) {
            MediaIndex snapshot = (MediaIndex)rows;
            setSelectionFromTop(snapshot.savedRow,snapshot.savedTop);
            return;
        }
        SharedPreferences state = activity.getPreferences(0);
        String anchor = state.getString(pref("anchor"), null);
        int index = anchor == null || !(rows instanceof MediaIndex) ? 0 : ((MediaIndex)rows).locate(anchor, state.getBoolean(pref("day"), false), state.getInt(pref("row"), 0));
        int offset = state.getInt(pref("offset"), 0);
        if (index == 0 && offset == 0 && getFirstVisiblePosition() == 0 && getChildCount() > 0 && getChildAt(0).getTop() == 0) return;
        setSelectionFromTop(index, offset);
        List<Row> target = rows;
        postOnAnimation(() -> {
            if (rows == target && getChildCount() > 0 && getFirstVisiblePosition() != index)
                setSelectionFromTop(index, offset);
        });
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        int save = canvas.save();
        canvas.clipRect(0, 0, getWidth(), getHeight());
        canvas.save();
        canvas.translate(0, selection.active() ? 0 : timelineScroll.pull);
        super.dispatchDraw(canvas);
        if (media()!=null) selection.draw(canvas,media());
        canvas.restore();
        if (!selection.active() && rows instanceof MediaIndex && !((MediaIndex)rows).scan.cards)
            timelineScroll.draw(canvas, (MediaIndex)rows, page == 0, dark, headerHeight, footerHeight);
        canvas.restoreToCount(save);
    }

    private boolean granted(String name) {
        return activity.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED;
    }

    private void ask() {
        String[] permissions = Build.VERSION.SDK_INT >= 34 ?
            new String[]{permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO, permission.READ_MEDIA_VISUAL_USER_SELECTED} :
            Build.VERSION.SDK_INT >= 33 ? new String[]{permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO} :
            new String[]{permission.READ_EXTERNAL_STORAGE};
        activity.getPreferences(0).edit().putBoolean("asked", true).apply();
        activity.requestPermissions(permissions, ACCESS);
    }

    private void accessOptions() {
        String name = Build.VERSION.SDK_INT >= 33 ? permission.READ_MEDIA_IMAGES : permission.READ_EXTERNAL_STORAGE;
        if (activity.shouldShowRequestPermissionRationale(name) ||
            (Build.VERSION.SDK_INT >= 34 && granted(permission.READ_MEDIA_VISUAL_USER_SELECTED))) ask();
        else activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:" + activity.getPackageName())));
    }

    static final class Item {
        final Uri uri;
        final boolean video, cover;
        final String key, duration;
        final int index;
        Item(Uri uri, boolean video, long modified, long millis, boolean cover, int index) {
            this.uri = uri;
            this.video = video;
            this.cover = cover;
            this.index = index;
            key = uri + "/" + modified + (cover ? "/cover" : "");
            duration = video && !cover ? formatDuration(millis) : "";
        }
    }

    private static String two(long n) { return n < 10 ? "0" + n : Long.toString(n); }

    static String formatDuration(long millis) {
        long seconds = Math.max(0, millis / 1000);
        return (seconds >= 3600 ? seconds / 3600 + ":" + two(seconds / 60 % 60) :
            Long.toString(seconds / 60)) + ":" + two(seconds % 60);
    }

    static String folderName(String directory) {
        String path = directory.substring(directory.indexOf(':') + 1);
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path.isEmpty() ? "Storage" : path.substring(path.lastIndexOf('/') + 1);
    }

    static final class Folder {
        final String directory;
        final long bytes;
        final int count;
        Folder(String path, int count, long bytes) {
            directory = path;
            this.count = count;
            this.bytes = bytes;
        }
    }

    static final class Row {
        final List<Folder> folders = new ArrayList<>(FOLDER_COLUMNS);
        final String text;
        final boolean message;
        final List<Item> items = new ArrayList<>(COLUMNS);
        Row(String text, boolean message) { this.text = text; this.message = message; }
    }

    private static int pathFlags(String directory, String name) {
        String path = directory.substring(directory.indexOf(':') + 1).toLowerCase(Locale.ROOT);
        String source = (path + "/" + (name == null ? "" : name.toLowerCase(Locale.ROOT)))
            .replace(" ", "").replace("_", "").replace("-", "");
        boolean capture = source.contains("screenshot") || source.contains("screenrecord")
            || source.contains("screencapture") || source.contains("screencast");
        if (capture) return 4 | 16;
        return path.startsWith("dcim/") || path.startsWith("download/")
            || path.startsWith("android/media/") || path.equals("pictures/") || path.equals("movies/")
            || path.startsWith("whatsapp/media/") ? 16 : 0;
    }

    void refresh() { refresh(false, false); }

    private void refresh(boolean reuse, boolean navigation) {
        refresh(reuse, navigation, null, false);
    }

    private void refresh(boolean reuse, boolean navigation, long[] changes, boolean retry) {
        if (closed || !initialized) return;
        cancelWarmup();
        // Only explicit navigation, lifecycle and filter requests supersede work.
        // A second media notification waits for the running scan to publish.
        if (pending.pending() || scanning) activeScan = null;
        if (changes == null) {
            if (unpublished.pending()) activeScan = null;
            unpublished.clear();
            removeCallbacks(retryMissing);
        }
        pending.clear();
        scanning = scheduled = false;
        removeCallbacks(reload);
        int run = ++generation;
        if (querySignal != null) querySignal.cancel();
        final CancellationSignal signal = querySignal = new CancellationSignal();
        boolean legacy = Build.VERSION.SDK_INT < 33;
        boolean partial = Build.VERSION.SDK_INT >= 34 && granted(permission.READ_MEDIA_VISUAL_USER_SELECTED);
        boolean images = legacy ? granted(permission.READ_EXTERNAL_STORAGE) : granted(permission.READ_MEDIA_IMAGES);
        boolean videos = legacy ? images : granted(permission.READ_MEDIA_VIDEO);
        int access = (images ? 1 : 0) | (videos ? 2 : 0) | (partial ? 4 : 0);
        boolean recheck = !reuse && partial && !(images && videos);
        boolean accessChanged = tabs.checkAccess(access, recheck);
        if ((!reuse && changes == null) || navigation || accessChanged) activeScan = null;
        if (accessChanged || (!reuse && changes == null)) invalidateLibrary();
        allowRetry = !(images && videos);
        if (!images && !videos && !partial) {
            previews.clear();
            show(Collections.singletonList(new Row("Allow access to see your photos and videos.\nTap here to manage access.", true)));
            if (!(activity instanceof VideoBridge) && !activity.getPreferences(0).getBoolean("asked", false)) ask();
            return;
        }
        final boolean trash = page == 2, cards = page == 1 && !inFolder();
        if (cards && Build.VERSION.SDK_INT>=30) updateBinCount(images || partial,videos || partial);
        final String path = inFolder() ? folder : null;
        final int mask = filterKey();
        final boolean classify = (mask & (4 | 16)) != 0;
        final boolean ascending = oldest;
        if (trash && Build.VERSION.SDK_INT < 30) {
            show(Collections.singletonList(new Row("Shared Bin requires Android 11 or later.", true)));
            return;
        }
        final boolean starsChanged = favourites.reload();
        if (starsChanged) {
            tabs.starsChanged();
            lookup=null;
        }
        final int sort = folderSort;
        if (navigation) {
            MediaIndex hit = path == null ? tabs.get(page, mask, ascending) : tabs.folder(path);
            if (hit != null && (hit.mask != mask || hit.ascending != ascending)) {
                activeScan = hit.scan;
                hit = null;
            }
            if (hit==null && (page==3 || page==0) && path==null) activeScan=tabs.library();
            if (hit != null) {
                activeScan = cards ? null : hit.scan;
                show(hit.sortedFolders(sort));
                setSelection(0);
                restorePosition();
                return;
            }
        }
        if ((navigation && activeScan == null) || rows.isEmpty() || accessChanged) {
            show(Collections.singletonList(new Row("Loading\u2026", true)));
            setSelection(0);
        }
        final MediaIndex.Scan existing = activeScan != null && (!classify || activeScan.classified)
            ? activeScan : null;
        final FolderLookup grouped = path == null || changes != null || !reuse || partial && allowRetry ? null :
            activity instanceof VideoBridge ? ((VideoBridge)activity).folders() : lookup;
        final MediaIndex previous = rows instanceof MediaIndex ? (MediaIndex)rows : null;
        final boolean limited = allowRetry;
        final boolean live = changes != null;
        scanning = true;
        scanner.execute(() -> {
            if (run != generation) return;
            MediaIndex.Scan scan = starsChanged && existing != null && !existing.cards
                ? existing.withStars(favourites) : existing;
            if (scan == null && grouped != null) {
                scan=grouped.select(path,classify,access);
                if (scan!=null) favourites.apply(scan.data,0,scan.size);
            }
            boolean failed = false;
            long[] missing = null;
            if (live && scan != null && changes.length > 0) {
                MediaIndex.Scan delta = new MediaIndex.Scan(false, existing.classified);
                try {
                    if (images || partial) read(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, delta, signal, trash, path, changes);
                    if (videos || partial) read(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, delta, signal, trash, path, changes);
                    if (run != generation) return;
                    scan = scan.patch(changes, delta);
                    if (!retry && !trash && path == null && delta.size < changes.length)
                        missing = delta.absent(changes);
                } catch (RuntimeException unsupported) {
                    // Some providers reject or ignore compound selection arguments.
                    scan = null;
                }
            } else if (live) {
                scan = null;
            }
            if (scan == null) {
                if (run != generation) return;
                scan = new MediaIndex.Scan(cards, classify);
                scan.trash=trash;
                try {
                    if (images || partial) read(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, scan, signal, trash, path, null);
                    if (videos || partial) read(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, scan, signal, trash, path, null);
                } catch (RuntimeException error) { failed = true; }
            }
            if (run != generation) return;
            String message = failed ? "Could not read all media. Tap to refresh." :
                limited ? "Limited access \u00b7 Manage photos and videos" : null;
            String empty = failed ? null : mask != 0 ? "No matches. Change the filters or choose All." :
                trash ? "No items in Android\u2019s shared bin.\nPrivate bins in other apps may differ." : "No photos or videos yet";
            boolean identical = live && previous != null && previous.scan == scan;
            MediaIndex result = identical ? previous : new MediaIndex(scan, mask, ascending, message, empty, live ? previous : null).sortedFolders(sort);
            boolean unchanged = identical || result.same(previous);
            boolean complete = !failed;
            final long[] retryIds = missing;
            activity.runOnUiThread(() -> {
                if (run != generation) return;
                scanning = false;
                MediaIndex ready = unchanged ? previous : result;
                activeScan = complete && !cards ? ready.scan : null;
                if (!pending.pending()) {
                    if (path == null) tabs.put(page, complete ? ready : null);
                    else tabs.putFolder(path,complete ? ready : null);
                }
                if (resetPosition || !unchanged) show(result, live && previous != null);
                // A pending insert can be invisible until the writer publishes it.
                // Keep a single bounded retry batch, even across newer notifications.
                if (retryIds != null) {
                    long now = SystemClock.uptimeMillis();
                    if (!unpublished.pending()) retryAt = now + 400;
                    for (long id : retryIds) unpublished.add(id, now);
                }
                scheduleChanges();
                if (complete && page==0 && path==null && retryIds==null && !pending.pending()) {
                    deferredWarm=() -> {
                        deferredWarm=null;
                        if (run==generation) warmFolders(ready.scan,access,sort);
                    };
                    postDelayed(deferredWarm,live ? 1500 : 160);
                }
                if (complete && path!=null && activity instanceof VideoBridge && !isAttachedToWindow())
                    previews.prefetch(ready,0,Math.min(3,ready.size()),true);
            });
        });
    }

    private void read(Uri collection, boolean video, MediaIndex.Scan scan, CancellationSignal signal,
                      boolean trash, String path, long[] ids) {
        signal.throwIfCanceled();
        if (ids != null && (video ? ids[0] >= 0 : ids[ids.length-1] <= 0)) return;
        boolean directory = scan.cards || scan.classified || path != null;
        List<String> fields = new ArrayList<>(Arrays.asList(MediaColumns._ID, MediaColumns.DATE_TAKEN,
            MediaColumns.DATE_MODIFIED, MediaColumns.DATE_ADDED));
        if (video && !scan.cards) fields.add(MediaColumns.DURATION);
        if (directory) {
            fields.add(MediaColumns.RELATIVE_PATH);
            fields.add(MediaColumns.VOLUME_NAME);
        }
        if (scan.cards) fields.add(MediaColumns.SIZE);
        if (trash) fields.add(MediaColumns.DATE_EXPIRES);
        if (scan.classified) fields.add(MediaColumns.DISPLAY_NAME);
        if (Build.VERSION.SDK_INT >= 30) fields.add(MediaColumns.IS_FAVORITE);
        android.os.Bundle query = new android.os.Bundle();
        String selection = MediaColumns.IS_PENDING + "=0";
        List<String> args = new ArrayList<>();
        if (ids != null) {
            StringJoiner placeholders = new StringJoiner(",");
            for (long id : ids) if ((id < 0) == video) {
                placeholders.add("?");
                args.add(Long.toString(Math.abs(id)));
            }
            selection += " AND " + MediaColumns._ID + " IN (" + placeholders + ")";
        }
        if (path != null) {
            int split = path.indexOf(':');
            String relative = path.substring(split+1);
            selection += " AND " + MediaColumns.VOLUME_NAME + "=?";
            if (!relative.isEmpty()) selection += " AND " + MediaColumns.RELATIVE_PATH + "=?";
            args.add(path.substring(0,split));
            if (!relative.isEmpty()) args.add(relative);
        }
        if (!args.isEmpty()) query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toArray(new String[0]));
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
        if (Build.VERSION.SDK_INT >= 30) {
            query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, trash ? MediaStore.MATCH_ONLY : MediaStore.MATCH_EXCLUDE);
        }
        try (Cursor c = resolver.query(collection, fields.toArray(new String[0]), query, signal)) {
            if (c == null) throw new IllegalStateException();
            int records = c.getCount();
            if (ids != null && records > ids.length) throw new IllegalArgumentException("Unbounded result");
            int first = scan.size;
            scan.reserve(scan.size + records);
            int duration = fields.indexOf(MediaColumns.DURATION);
            int relative = fields.indexOf(MediaColumns.RELATIVE_PATH);
            int name = fields.indexOf(MediaColumns.DISPLAY_NAME);
            // Slot 5 is folder size for covers and expiry in epoch seconds for Bin tiles.
            int size = fields.indexOf(trash ? MediaColumns.DATE_EXPIRES : MediaColumns.SIZE);
            int favourite = fields.indexOf(MediaColumns.IS_FAVORITE);
            Map<String,?> dates = activity.getSharedPreferences("capture_dates",0).getAll();
            while (!signal.isCanceled() && c.moveToNext()) {
                int flags = video ? 2 : 1;
                long id = video ? -c.getLong(0) : c.getLong(0);
                if (!scan.cards && favourite >= 0 && c.getInt(favourite)!=0) flags |= 8;
                if (directory) {
                    String dir = c.getString(relative+1) + ":" + (c.isNull(relative) ? "" : c.getString(relative));
                    if (path != null && !path.equals(dir)) continue;
                    if (scan.cards) flags = scan.directories.computeIfAbsent(dir, k -> scan.directories.size());
                    else if (scan.classified) flags |= pathFlags(dir, c.getString(name));
                }
                long modified = c.getLong(2);
                long taken = c.getLong(1);
                long date = taken > 0 ? taken : Math.max(0, modified > 0 ? modified : c.getLong(3)) * 1000;
                if (!dates.isEmpty()) {
                    Object override = dates.get(Long.toString(id));
                    if (override instanceof Long) date = (Long)override;
                }
                scan.add(id, date, modified,
                    duration < 0 ? 0 : c.getLong(duration), flags, size < 0 ? 0 : c.getLong(size));
            }
            if (!scan.cards) favourites.apply(scan.data,first,scan.size);
        }
    }

    private void show(List<Row> messages) { show(messages, false); }

    private void show(List<Row> messages, boolean live) {
        if (rows!=messages) selection.reset();
        boolean atTop = live && getFirstVisiblePosition() == 0 &&
            (getChildCount() == 0 || getChildAt(0).getTop() >= 0);
        if (!atTop) savePosition();
        if (live && inFolder() && rows instanceof MediaIndex && messages instanceof MediaIndex) {
            MediaIndex old=(MediaIndex)rows, next=(MediaIndex)messages;
            next.savedRow=Math.min(old.savedRow,next.size()-1);
            next.savedTop=old.savedTop;
        }
        previousFirst = -1;
        restored = false;
        // Existing reads can follow a tile to its new position. The next
        // viewport callback prunes jobs that actually went offscreen.
        if (!live) previews.resetWindow();
        if (messages instanceof MediaIndex) {
            rows = messages;
            emit("count", page, folder, ((MediaIndex)rows).count, false);
        } else {
            rows = Arrays.asList(spacer, messages.get(0), footer);
            emit("count", page, folder, 0, messages.get(0).text.startsWith("Loading"));
        }
        adapter.notifyDataSetChanged();
        if (resetPosition || atTop) {
            resetPosition = false;
            restored = true;
            setSelectionFromTop(0, 0);
        }
    }

    void trimMemory(int level) {
        previews.trimMemory(level);
        if (level == 15 || level >= 40) invalidateLibrary();
    }

    void close() {
        selection.stop();
        if (batch!=null) batch.close();
        if (transition != null) transition.finish();
        closed = true;
        resolver.unregisterContentObserver(changes);
        stopWatchingScreen();
        invalidateLibrary();
        generation++;
        if (querySignal != null) querySignal.cancel();
        scanner.shutdownNow();
        previews.close();
    }

    private int dp(float size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    private int trashed(Uri collection) {
        android.os.Bundle query=new android.os.Bundle();
        query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,MediaStore.MATCH_ONLY);
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,MediaColumns.IS_PENDING+"=0");
        try (Cursor cursor=resolver.query(collection,new String[]{MediaColumns._ID},query,null)) {
            return cursor==null ? 0 : cursor.getCount();
        } catch (SecurityException | IllegalArgumentException unavailable) { return 0; }
    }

    private void updateBinCount(boolean photos,boolean videos) {
        scanner.execute(() -> {
            int total=(photos ? trashed(MediaStore.Images.Media.EXTERNAL_CONTENT_URI) : 0)
                +(videos ? trashed(MediaStore.Video.Media.EXTERNAL_CONTENT_URI) : 0);
            post(() -> {
                if (closed || binCount==total) return;
                binCount=total;
                if (page==1 && !inFolder() && getFirstVisiblePosition()==0 && getChildAt(0) instanceof LinearLayout) {
                    View button=((LinearLayout)getChildAt(0)).getChildAt(2);
                    if (button instanceof BinButton) button.invalidate();
                }
            });
        });
    }

    private final class BinButton extends TextView {
        private final Paint count=new Paint(Paint.ANTI_ALIAS_FLAG);
        BinButton() {
            super(activity);
            count.setTextSize(dp(14));
            count.setTextAlign(Paint.Align.RIGHT);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (binCount<0) return;
            count.setColor(dark ? 0xffbfc7d3 : 0xff626b7b);
            canvas.drawText(Integer.toString(binCount),getWidth()-dp(14),
                (getHeight()-count.ascent()-count.descent())/2f,count);
        }
    }

    private LinearLayout shortcuts() {
        LinearLayout links = new LinearLayout(activity);
        links.addView(shortcut("Favourites", R.drawable.view_star, 3));
        links.addView(new Space(activity), dp(14), 1);
        links.addView(shortcut("Bin", R.drawable.view_delete, 2));
        return links;
    }

    private TextView shortcut(String title, int icon, int target) {
        TextView link = target==2 ? new BinButton() : new TextView(activity);
        link.setLayoutParams(new LinearLayout.LayoutParams(0, dp(50), 1));
        link.setGravity(Gravity.CENTER_VERTICAL);
        link.setPadding(dp(14), 0, dp(6), 0);
        link.setText(title);
        link.setTextSize(15);
        link.setSingleLine();
        link.setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0);
        link.setCompoundDrawablePadding(dp(12));
        link.setOnClickListener(v -> emit("open_shortcut", target, "", 0, true));
        return link;
    }

    private void styleShortcut(TextView link) {
        link.setTextColor(dark ? Color.WHITE : 0xff191c20);
        link.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(dark ? 0xff96c4ff : 0xff1561be));
        android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
        border.setCornerRadius(dp(9));
        border.setStroke(dp(1), dark ? 0x7ab8bdc6 : 0x7a535967);
        link.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(dark ? 0x33ffffff : 0x22000000), border, null));
    }

    private final class Timeline extends BaseAdapter {
        public int getCount() { return rows.size(); }
        public Row getItem(int i) { return rows.get(i); }
        public long getItemId(int i) { return i; }
        public int getViewTypeCount() { return 5; }
        public int getItemViewType(int i) {
            if (i == 0 && page == 1 && !inFolder()) return 4;
            return i == 0 || i == rows.size() - 1 ? 2 : !getItem(i).folders.isEmpty() ? 3 : getItem(i).text == null ? 0 : 1;
        }

        public View getView(int i, View old, ViewGroup parent) {
            // Use the leading spacer so folder indices and saved scroll positions stay unchanged.
            if (getItemViewType(i) == 4) {
                LinearLayout links = old == null ? shortcuts() : (LinearLayout) old;
                links.setPadding(dp(16), headerHeight + dp(6), dp(16), dp(14));
                styleShortcut((TextView) links.getChildAt(0));
                styleShortcut((TextView) links.getChildAt(2));
                return links;
            }
            Row row = getItem(i);
            if (i == 0 || i == rows.size() - 1) {
                View space = old == null ? new View(activity) : old;
                space.setLayoutParams(new AbsListView.LayoutParams(-1, i != 0 ? Math.max(1, footerHeight) : Math.max(1, headerHeight)));
                return space;
            }
            if (!row.folders.isEmpty()) {
                LinearLayout cards = (LinearLayout) old;
                if (cards == null) {
                    cards = new LinearLayout(activity);
                    cards.setPadding(dp(8), dp(6), dp(8), dp(14));
                    for (int j = 0; j < FOLDER_COLUMNS; j++) cards.addView(new Card(), new LinearLayout.LayoutParams(0, -2, 1));
                }
                for (int j = 0; j < FOLDER_COLUMNS; j++) {
                    Card card = (Card) cards.getChildAt(j);
                    if (j < row.items.size()) card.bind(row.folders.get(j), row.items.get(j));
                    else card.setVisibility(INVISIBLE);
                }
                return cards;
            }
            if (row.text != null) {
                TextView label = old == null ? new TextView(activity) : (TextView) old;
                label.setText(row.text);
                label.setTextSize(16);
                label.setGravity(row.message ? Gravity.CENTER : Gravity.START);
                label.setTextColor(dark ? (row.message ? 0xffbec3ca : 0xfff3f4f6)
                    : (row.message ? 0xff545b64 : 0xff17191b));
                label.setPadding(dp(16), dp(row.message ? 48 : 9), dp(16), dp(7));
                label.setLineSpacing(dp(4), 1);
                label.setOnClickListener(null);
                label.setClickable(false);
                if (row.message && row.text.contains("Tap to refresh")) label.setOnClickListener(v -> refresh());
                else if (row.message && allowRetry) label.setOnClickListener(v -> accessOptions());
                return label;
            }
            LinearLayout strip = (LinearLayout) old;
            if (strip == null) {
                strip = new LinearLayout(activity);
                for (int j = 0; j < COLUMNS; j++)
                    strip.addView(new Tile(), new LinearLayout.LayoutParams(0, -1, 1));
            }
            int size = Math.max(1, parent.getWidth() / COLUMNS);
            if (strip.getLayoutParams() == null || strip.getLayoutParams().height != size)
                strip.setLayoutParams(new AbsListView.LayoutParams(-1, size));
            for (int j = 0; j < COLUMNS; j++)
                ((Tile) strip.getChildAt(j)).bind(j < row.items.size() ? row.items.get(j) : null);
            return strip;
        }
    }

    private final class Card extends LinearLayout {
        final Tile cover = new Tile();
        final TextView name = new TextView(activity), info = new TextView(activity);
        Card() {
            super(activity);
            setOrientation(VERTICAL);
            setPadding(dp(8), 0, dp(8), 0);
            cover.setClickable(false);
            cover.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            cover.setOutlineProvider(new ViewOutlineProvider() {
                public void getOutline(View v, Outline outline) {
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(11));
                }
            });
            cover.setClipToOutline(true);
            addView(cover, new LinearLayout.LayoutParams(-1, 1));
            for (TextView label : new TextView[]{name, info}) {
                label.setSingleLine();
                label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                addView(label, new LinearLayout.LayoutParams(-1, -2));
            }
            name.setTextSize(16);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setPadding(0, dp(6), 0, 0);
            info.setTextSize(13);
        }
        void bind(Folder f, Item item) {
            setVisibility(VISIBLE);
            setTag(f.directory);
            cover.bind(item);
            name.setText(folderName(f.directory));
            String size = android.text.format.Formatter.formatShortFileSize(activity, f.bytes);
            info.setText(f.count + " items \u00b7 " + size);
            setContentDescription(name.getText() + ", " + f.count + (f.count == 1 ? " item, " : " items, ") + size);
            name.setTextColor(dark ? Color.WHITE : 0xff191c20);
            info.setTextColor(dark ? 0xffb8bdc6 : 0xff535967);
            setOnClickListener(v -> emit("open_folder", 1, f.directory, 0, true));
        }
        @Override protected void onMeasure(int w, int h) {
            cover.getLayoutParams().height = Math.max(1, MeasureSpec.getSize(w) - getPaddingLeft() - getPaddingRight());
            super.onMeasure(w, h);
        }
    }

    // Resolve the destination after ListView has restored its scroll anchor.
    private View destination(Uri media, String path) {
        for (int i = 0; i < getChildCount(); i++) {
            View row = getChildAt(i);
            if (!(row instanceof LinearLayout)) continue;
            LinearLayout strip = (LinearLayout)row;
            for (int j = 0; j < strip.getChildCount(); j++) {
                View cell = strip.getChildAt(j);
                if (cell.getVisibility() != VISIBLE) continue;
                if (cell instanceof Tile && media != null) {
                    Tile tile = (Tile)cell;
                    if (tile.current != null && media.equals(tile.current.uri)) return tile;
                } else if (cell instanceof Card && path != null && path.equals(cell.getTag())) {
                    return ((Card)cell).cover;
                }
            }
        }
        return null;
    }

    // Reserve by URI, not by recycled view or list position. Keep the tile
    // measured and its preview cached until the viewer hands the image back.
    private Uri viewerItem;

    void reserveTile(Uri next) {
        if (Objects.equals(viewerItem,next)) return;
        View previous = viewerItem == null ? null : destination(viewerItem,null);
        viewerItem = next;
        View current = next == null ? null : destination(next,null);
        if (previous != null) previous.invalidate();
        if (current != null) current.invalidate();
    }

    Bitmap visiblePreview(Uri media) {
        Tile tile = (Tile)destination(media,null);
        return tile == null ? null : tile.bitmap;
    }

    Rect thumbnail(Uri media) {
        View tile = destination(media, null);
        if (tile == null || !isAttachedToWindow()) return null;
        int[] xy = new int[2];
        tile.getLocationOnScreen(xy);
        return new Rect(xy[0], xy[1], xy[0]+tile.getWidth()-1, xy[1]+tile.getHeight()-1);
    }

    void reveal(MediaIndex album, int index) {
        if (!(rows instanceof MediaIndex) || !isAttachedToWindow()) return;
        View tile = destination(album.uri(index), null);
        if (tile != null) {
            Rect box = new Rect();
            tile.getDrawingRect(box);
            offsetDescendantRectToMyCoords(tile, box);
            if (box.top >= headerHeight && box.bottom <= getHeight()-footerHeight) return;
        }
        MediaIndex displayed = (MediaIndex)rows;
        int row = displayed == album ? album.rowFor(index)
            : displayed.locate(album.uri(index).toString(),false,-1);
        if (row <= 0) return;
        setSelectionFromTop(row, Math.max(headerHeight, getHeight()/2-getWidth()/COLUMNS/2));
    }

    private FolderTransition transition;

    private void transitionFolder(String path, boolean opening) {
        if (transition != null) transition.finish();
        if (!isAttachedToWindow() || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        ViewGroup content = activity.findViewById(android.R.id.content);
        View screen = content.getChildAt(0);
        if (screen == null || screen.getWidth() == 0 || screen.getHeight() == 0) return;
        View cover = destination(null,path);
        if (opening && cover == null) return;
        transition = new FolderTransition(content,screen,opening);
        transition.start(cover,() -> destination(null,path),() -> scanning);
    }

    final class Tile extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect bounds = new Rect();
        private final RectF badge = new RectF();
        private Bitmap bitmap;
        private String label;
        private boolean failed;
        Item current;

        Tile() {
            super(activity);
            paint.setTextSize(dp(11));
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            setOnClickListener(v -> {
                if (current == null || !(rows instanceof MediaIndex) || current.cover) return;
                MediaIndex index = (MediaIndex)rows;
                if (current.index < index.count && current.uri.equals(index.uri(current.index)))
                    VideoBridge.open(activity, MediaStoreBridge.this, index, current.index, page==2);
            });
        }

        void bind(Item item) {
            if (item == current && item != null && bitmap != null) return;
            previews.detach(this);
            current = item;
            setVisibility(item == null ? INVISIBLE : VISIBLE);
            if (item == null) { bitmap = null; return; }
            setContentDescription(item.video ? "Video" : "Photo");
            label = item.video ? "\u25b6 " + item.duration : "";
            previews.bind(this, item);
        }

        void display(Bitmap image) {
            bitmap = image;
            failed = image == null;
            invalidate();
        }

        void pending() {
            bitmap = null;
            failed = false;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (current == null || (!current.cover && current.uri.equals(viewerItem))) return;
            int w = getWidth() - 1, h = getHeight() - 1;
            bounds.set(0, 0, w, h);
            if (bitmap != null) {
                paint.setColor(Color.WHITE);
                canvas.drawBitmap(bitmap, null, bounds, paint);
            } else {
                paint.setColor(dark ? 0xff212326 : 0xffe1e4e8);
                canvas.drawRect(bounds, paint);
                if (failed) {
                    paint.setColor(dark ? 0xffbec3ca : 0xff535967);
                    canvas.drawText("!", w / 2f, h / 2f, paint);
                }
            }
            if (page==2 && media()!=null && current.index<media().count) {
                MediaIndex data=media();
                long expires=data.scan.data[data.order[current.index]*MediaIndex.STRIDE+5];
                if (expires>0) {
                    long days=Math.max(0,(expires-System.currentTimeMillis()/1000+86399)/86400);
                    String remaining=days==0 ? "Today" : days+(days==1 ? " day" : " days");
                    float y=h-dp(5);
                    paint.setTextSize(dp(10));
                    badge.set(dp(3),y-dp(16),dp(11)+paint.measureText(remaining),y);
                    paint.setColor(0x99000000);
                    canvas.drawRoundRect(badge,dp(8),dp(8),paint);
                    paint.setColor(Color.WHITE);
                    canvas.drawText(remaining,dp(7),y-dp(4),paint);
                    paint.setTextSize(dp(11));
                }
            } else if (current.video && !current.cover) {
                float x = dp(4), y = h - dp(4);
                badge.set(x, y - dp(17), x + paint.measureText(label) + dp(8), y);
                paint.setColor(0x96000000);
                canvas.drawRoundRect(badge, dp(4), dp(4), paint);
                paint.setColor(Color.WHITE);
                canvas.drawText(label, x + dp(4), y - dp(4), paint);
            }
        }
    }
}

// Published once by the scanner. Only the viewport cache is touched on the UI thread.
final class MediaIndex extends AbstractList<Row> {
    static final int STRIDE = 6;
    static final class Scan {
        final boolean cards, classified;
        boolean trash;
        final Map<String,Integer> directories = new HashMap<>();
        long[] data = new long[0];
        int size;
        private int appendFrom = -1;
        Scan(boolean cards, boolean classified) { this.cards = cards; this.classified = classified; }
        void reserve(int records) {
            if (records * STRIDE > data.length) data = Arrays.copyOf(data, records * STRIDE);
        }
        // The viewer can still be paging through the previous scan.
        Scan withStars(Favourites stars) {
            Scan next = new Scan(false,classified);
            next.trash=trash;
            next.data = Arrays.copyOf(data,size*STRIDE);
            next.size = size;
            stars.apply(next.data,0,size);
            return next;
        }

        // Called only on the bounded result of a targeted query.
        long[] absent(long[] ids) {
            long[] missing = new long[ids.length-size];
            int write = 0;
            outer: for (long id : ids) {
                for (int i=0; i<size; i++) if (data[i*STRIDE] == id) continue outer;
                missing[write++] = id;
            }
            return missing;
        }

        // Replace only the requested IDs. Missing rows have been deleted, moved,
        // trashed or are still pending. Published snapshots stay immutable for
        // the viewer. Duplicate notifications return the exact original scan.
        Scan patch(long[] ids, Scan updates) {
            int[] work = new int[ids.length*3];
            int edits = MediaPlan.patch(data,size,updates.data,updates.size,ids,work);
            if (edits < 0) throw new IllegalArgumentException("Provider ignored item selection");
            if (edits == 0) return this;
            Scan result = new Scan(false,classified);
            result.trash=trash;
            result.reserve(size + updates.size);
            int start = 0;
            if (work[ids.length] == size) result.appendFrom = size;
            for (int i=0; i<edits; i++) {
                int at = work[ids.length+2*i], update = work[ids.length+2*i+1];
                result.copy(this,start,at-start);
                if (update >= 0) result.copy(updates,update,1);
                start = at == size ? size : at+1;
            }
            result.copy(this,start,size-start);
            return result;
        }

        private void copy(Scan source, int start, int records) {
            System.arraycopy(source.data, start*STRIDE, data, size*STRIDE, records*STRIDE);
            size += records;
        }

        void add(long id, long time, long modified, long duration, int flags, long bytes) {
            if (size * STRIDE == data.length) reserve(size + Math.max(64, size / 4));
            int p = size++ * STRIDE;
            data[p] = id;
            data[p+1] = time;
            data[p+2] = modified;
            data[p+3] = duration;
            data[p+4] = flags;
            data[p+5] = bytes;
        }
    }

    // UI-thread only. Retain one completed result per root and a small
    // access-ordered set of individual folders.
    static final class Tabs {
        private final MediaIndex[] pages = new MediaIndex[4];
        private final LinkedHashMap<String,MediaIndex> folders = new LinkedHashMap<>(4,0.75f,true);

        void putFolder(String path, MediaIndex index) {
            folders.remove(path);
            if (index == null) return;
            folders.put(path,index);
            long[] sizes = new long[folders.size()];
            int i = 0;
            for (MediaIndex item : folders.values())
                sizes[i++] = item.scan.data.length*8L + (item.order.length + item.offsets.length)*4L;
            int drop = MediaPlan.evict(sizes);
            while (drop-- > 0) folders.remove(folders.keySet().iterator().next());
        }

        MediaIndex folder(String path) { return folders.get(path); }
        Scan library() {
            MediaIndex root=pages[0]!=null ? pages[0] : pages[3];
            return root==null ? null : root.scan;
        }
        private int access = -1;

        boolean checkAccess(int current, boolean recheckSelection) {
            // Selected images can change without changing the permission bits.
            boolean changed = access != -1 && (current != access || recheckSelection);
            if (changed) clear();
            access = current;
            return changed;
        }

        void put(int page, MediaIndex index) { pages[page] = index; }

        MediaIndex get(int page, int mask, boolean ascending) {
            MediaIndex index = pages[page];
            return index != null && index.mask == mask && index.ascending == ascending ? index : null;
        }

        void starsChanged() {
            // Star status cannot change an album cover, item count or size.
            pages[0] = pages[3] = null;
            folders.clear();
        }
        void clear() { Arrays.fill(pages, null); folders.clear(); }
    }

    // A saved offset belongs to this exact folder snapshot. It disappears
    // with the cached rows when the media library changes.
    int savedRow, savedTop;
    final int folderSort;
    final int mask;
    final boolean ascending;
    final Scan scan;
    final int[] order, offsets;
    final long[] totals;
    final String[] names;
    final int count, first;
    final String summary;
    private int dateSlot = -1;
    private String dateText;
    final Row notice, empty;
    private final ZoneId zone = ZoneId.systemDefault();
    private final int year = LocalDate.now(zone).getYear();
    private final DateTimeFormatter recent = DateTimeFormatter.ofPattern("d MMM");
    private final DateTimeFormatter older = DateTimeFormatter.ofPattern("d MMM yyyy");
    private final LruCache<Integer,Row> window = new LruCache<>(48);
    private static final Row SPACE = new Row("", false);

    MediaIndex(Scan scan, int mask, boolean ascending, String message, String emptyText) {
        this(scan,mask,ascending,message,emptyText,null);
    }

    MediaIndex(Scan scan, int mask, boolean ascending, String message, String emptyText, MediaIndex previous) {
        folderSort = 100;
        this.mask = mask;
        this.ascending = ascending;
        notice = message == null ? null : new Row(message, true);
        first = notice == null ? 1 : 2;
        names = new String[scan.directories.size()];
        scan.directories.forEach((name,id) -> names[id] = name);
        totals = new long[names.length * 3];
        int capacity = scan.cards ? names.length : scan.size;
        boolean append = previous != null && scan.appendFrom == previous.scan.size
            && previous.mask == mask && previous.ascending == ascending && !scan.cards;
        int[] work = append ? Arrays.copyOf(previous.order, previous.count + 2*(scan.size-scan.appendFrom))
            : new int[2 * capacity];
        count = MediaPlan.index(scan.data, scan.size, work, totals, mask, ascending,
            append ? scan.appendFrom : -1, append ? previous.count : 0);
        order = Arrays.copyOf(work, count);
        // Keep only covers once Blood has computed the folder totals. Retaining
        // every file here would duplicate the Photos scan across tab switches.
        if (scan.cards) {
            long[] modified = new long[names.length];
            for (int i=0; i<scan.size*STRIDE; i+=STRIDE) {
                int dir = (int)scan.data[i+4];
                modified[dir] = Math.max(modified[dir],scan.data[i+2]);
            }
            Scan covers = new Scan(true, false);
            covers.reserve(count);
            covers.size = count;
            for (int i=0; i<count; i++) {
                System.arraycopy(scan.data, order[i]*STRIDE, covers.data, i*STRIDE, STRIDE);
                order[i] = i;
                int dir = (int)covers.data[i*STRIDE+4];
                totals[dir*3] = i;
                covers.data[i*STRIDE+3] = modified[dir];
            }
            this.scan = covers;
        } else {
            this.scan = scan;
        }
        empty = count == 0 && emptyText != null ? new Row(emptyText, true) : null;
        int[] days = new int[count];
        int videos = 0;
        if (!scan.cards) {
            // Sorted timestamps usually stay in one local day for many tiles.
            long from = 0, until = 0;
            int day = Integer.MIN_VALUE;
            for (int i=0; i<count; i++) {
                if (id(i) < 0) videos++;
                long time = scan.data[order[i] * STRIDE + 1];
                if (time == 0) { days[i] = Integer.MIN_VALUE; continue; }
                if (time < from || time >= until) {
                    LocalDate date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate();
                    day = (int)date.toEpochDay();
                    from = date.atStartOfDay(zone).toInstant().toEpochMilli();
                    until = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
                }
                days[i] = day;
            }
        }
        int photos = count - videos;
        summary = photos + (photos == 1 ? " photo, " : " photos, ")
            + videos + (videos == 1 ? " video" : " videos");
        int[] starts = new int[2 * count + 1];
        int rows = MediaPlan.offsets(days, starts, scan.cards ? MediaStoreBridge.FOLDER_COLUMNS : MediaStoreBridge.COLUMNS, !scan.cards && !scan.trash);
        offsets = Arrays.copyOf(starts, rows + 1);
    }

    // Blood has already grouped and compacted the albums. Reorder just the
    // cover indices, sharing the immutable totals and row offsets.
    MediaIndex sortedFolders(int sort) {
        if (!scan.cards || sort == folderSort) return this;
        return new MediaIndex(this,sort);
    }

    private MediaIndex(MediaIndex base, int sort) {
        folderSort = sort;
        scan = base.scan;
        mask = base.mask;
        ascending = base.ascending;
        first = base.first;
        count = base.count;
        summary = base.summary;
        notice = base.notice;
        empty = base.empty;
        names = base.names;
        offsets = base.offsets;
        totals = base.totals;
        String[] labels = new String[count];
        int capacity = 4*count;
        for (int i=0; i<count; i++) {
            labels[i] = MediaStoreBridge.folderName(names[(int)scan.data[i*STRIDE+4]]);
            capacity += labels[i].length();
        }
        long[] keys = new long[capacity];
        int pos = 4*count;
        for (int i=0; i<count; i++) {
            int dir = (int)scan.data[i*STRIDE+4];
            keys[i*4] = scan.data[i*STRIDE+3];
            keys[i*4+1] = totals[dir*3+2];
            keys[i*4+2] = pos;
            String label = labels[i];
            for (int j=0; j<label.length();) {
                int cp = label.codePointAt(j);
                keys[pos++] = Character.toLowerCase(Character.toUpperCase(cp));
                j += Character.charCount(cp);
            }
            keys[i*4+3] = pos;
        }
        int[] work = new int[2*count];
        if (MediaPlan.folders(keys,work,sort) != count) throw new IllegalStateException("Invalid folder keys");
        order = Arrays.copyOf(work,count);
    }

    boolean same(MediaIndex other) {
        return other != null && folderSort == other.folderSort && mask == other.mask && ascending == other.ascending
            && scan.cards == other.scan.cards && count == other.count && Arrays.equals(totals, other.totals)
            && year == other.year && zone.equals(other.zone) && Arrays.equals(names, other.names)
            && Objects.equals(text(notice), text(other.notice)) && Objects.equals(text(empty), text(other.empty))
            && Arrays.equals(order, other.order) && Arrays.equals(offsets, other.offsets)
            && scan.size == other.scan.size && Arrays.equals(scan.data, other.scan.data);
    }

    private static String text(Row row) { return row == null ? null : row.text; }
    public int size() { return first + offsets.length + (empty == null ? 0 : 1); }
    long id(int index) { return scan.data[order[index] * STRIDE]; }
    Uri uri(int index) {
        long id = id(index);
        return ContentUris.withAppendedId(id < 0 ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI :
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Math.abs(id));
    }

    int locate(String anchor, boolean day, int fallback) {
        try {
            Uri uri = Uri.parse(anchor);
            long id = ContentUris.parseId(uri);
            if (anchor.startsWith(MediaStore.Video.Media.EXTERNAL_CONTENT_URI.toString())) id = -id;
            // Try the previous row first. Most relaunches have unchanged content.
            int slot = fallback - first + (day ? 1 : 0);
            if (slot >= 0 && slot < offsets.length-1 && offsets[slot] >= 0
                    && id(offsets[slot]) == id && (!day || (slot > 0 && offsets[slot-1] < 0))) return fallback;
            for (int i=0; i<count; i++) {
                if (id(i) != id) continue;
                int lo = rowFor(i) - first;
                return first + lo - (day && lo > 0 && offsets[lo-1] < 0 ? 1 : 0);
            }
        } catch (IllegalArgumentException ignored) {}
        return Math.max(0, Math.min(fallback, size()-1));
    }

    int rowFor(int i) {
        return first + MediaPlan.row(offsets,i);
    }

    String scrollDate(int row) {
        int slot = Math.max(0, Math.min(row-first, offsets.length-2));
        if (slot != dateSlot) {
            long time = scan.data[order[start(slot)]*STRIDE+1];
            dateText = time > 0 ? Instant.ofEpochMilli(time).atZone(zone).toLocalDate().format(older) : "Unknown date";
            dateSlot = slot;
        }
        return dateText;
    }

    int start(int row) { return offsets[row] < 0 ? ~offsets[row] : offsets[row]; }
    public Row get(int index) {
        if (index == 0 || index == size()-1) return SPACE;
        if (index < first) return notice;
        if (empty != null) return empty;
        Row cached = window.get(index);
        if (cached != null) return cached;
        int slot = index - first;
        int pos = start(slot);
        Row row;
        if (offsets[slot] < 0) {
            long time = scan.data[order[pos]*STRIDE+1];
            String title = "Unknown date";
            if (time > 0) {
                LocalDate date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate();
                title = date.format(date.getYear() == year ? recent : older);
            }
            row = new Row(title, false);
        } else {
            row = new Row(null, false);
            int end = start(slot+1);
            for (int i=pos; i<end; i++) {
                int p = order[i]*STRIDE;
                if (scan.cards) {
                    int dir = (int)scan.data[p+4];
                    row.folders.add(new Folder(names[dir], (int)totals[dir*3+1], totals[dir*3+2]));
                }
                row.items.add(new Item(uri(i), id(i)<0, scan.data[p+2], scan.data[p+3], scan.cards, i));
            }
        }
        window.put(index, row);
        return row;
    }
}

// UI-thread adapter. Blood owns timing, deduplication and bulk fallback.
final class MediaChanges {
    static final int LIMIT = 64;
    private static final int ADD = 0, DELAY = 1, TAKE = 2, CLEAR = 3;
    private final long[] queue = new long[3 + LIMIT];

    boolean pending() { return queue[0] != 0; }
    void add(long id, long now) { MediaPlan.changes(queue, ADD, id, now); }
    long delay(long now) { return MediaPlan.changes(queue, DELAY, 0, now); }
    void clear() { MediaPlan.changes(queue, CLEAR, 0, 0); }

    long[] take(long now) {
        int count = (int)MediaPlan.changes(queue, TAKE, 0, now);
        return Arrays.copyOfRange(queue, 3, 3 + count);
    }
}

// Gallery-local overrides preserve imported MediaStore stars without requesting
// write access to a photo each time its star is tapped.
final class Favourites {
    private final SharedPreferences prefs;
    private volatile long[] overrides;
    private long revision = -1;

    Favourites(Context context) {
        this(context.getSharedPreferences("gallery-stars", Context.MODE_PRIVATE));
    }

    Favourites(SharedPreferences prefs) {
        this.prefs = prefs;
        reload();
    }

    boolean reload() {
        long current = prefs.getLong("revision",0);
        if (revision == current) return false;
        Map<Long,Boolean> next = new TreeMap<>();
        for (Map.Entry<String,?> e:prefs.getAll().entrySet()) {
            if (e.getValue() instanceof Boolean) next.put(Long.parseLong(e.getKey()), (Boolean)e.getValue());
        }
        long[] pairs = new long[next.size()*2];
        int i = 0;
        for (Map.Entry<Long,Boolean> e : next.entrySet()) {
            pairs[i++] = e.getKey();
            pairs[i++] = e.getValue() ? 1 : 0;
        }
        overrides = pairs;
        revision = current;
        return true;
    }

    void apply(long[] records, int first, int end) {
        long[] pairs = overrides;
        if (pairs.length > 0) MediaPlan.stars(records, first, end, pairs);
    }

    boolean contains(long id, boolean system) {
        long[] item = {id,0,0,0,system ? 8 : 0,0};
        apply(item,0,1);
        return (item[4] & 8) != 0;
    }

    void set(long id, boolean value) {
        reload();
        long[] pairs = Arrays.copyOf(overrides,overrides.length+2);
        int used = MediaPlan.starSet(pairs,id,value);
        overrides = used == pairs.length ? pairs : Arrays.copyOf(pairs,used);
        long next = ++revision;
        prefs.edit().putBoolean(Long.toString(id),value).putLong("revision",next).apply();
    }
}

// Stateless Blood exports. VideoBridge can be recreated before the UI engine.
final class MediaPlan {
    static { System.loadLibrary("bloodnative"); }
    private MediaPlan() {}

    static native int patch(long[] old, int size, long[] delta, int updates, long[] ids, int[] work);
    static native int starSet(long[] pairs, long id, boolean value);
    static native long changes(long[] queue, int op, long id, long now);
    static native void stars(long[] data, int first, int end, long[] pairs);
    static native int row(int[] offsets, int index);
    static native int evict(long[] sizes);
    static native int folders(long[] keys, int[] order, int sort);
    static native int index(long[] data, int records, int[] order, long[] totals, int mask, boolean oldest,
                            int prefix, int visible);
    static native int offsets(int[] days, int[] offsets, int columns, boolean headers);
    static native boolean budget(int[] profile);
    static native boolean motion(float[] frame, int op);
    static native boolean gesture(float[] transform);
    static native int retention(int level);
    static native int page(int index, int count, int delta, int threshold);
    static native int previews(int[] order, int first, int count, int total, boolean forward);
    static native boolean fit(int[] size);
}
