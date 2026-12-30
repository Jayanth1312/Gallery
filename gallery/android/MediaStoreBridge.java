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
    private final Rect tileSource = new Rect();

    private Rect centerSquare(Bitmap image) {
        int w=image.getWidth(), h=image.getHeight(), side=Math.min(w,h);
        int x=(w-side)/2, y=(h-side)/2;
        tileSource.set(x,y,x+side,y+side);
        return tileSource;
    }

    static final int ACCESS = 8251, VIEWER = 8252;
    static final int COLUMNS = 5, FOLDER_COLUMNS = 2;
    static final int PHOTOS_TIMELINE = 32;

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
    MediaStoreBridge folderPage;

    boolean canPage() {
        return !selection.active() && zoom==null && !zoomTouch && !inFolder() && (page==0 || page==1);
    }

    void prepareFolderPage() {
        if (folderPage==null || folderPage.initialized || !initialized) return;
        cancelWarmup();
        folderPage.sync(1,folderSort,"",false,true,true,false,false,false,
            headerHeight,footerHeight,dark,lastResetSeq,lastTopSeq);
    }

    boolean readyForSlide() {
        // Only require structural layout readiness; never freeze tab swipes waiting on cover bitmaps.
        return initialized && getChildCount()>0 && !isLayoutRequested() && (!scanning || rows instanceof MediaIndex);
    }

    // Sequence numbers belong to the shared Blood screen. Never replay a command
    // or a scroll-to-top request that occurred on the other page.
    void activate(int reset,int top,int command) {
        lastResetSeq=reset;
        lastTopSeq=top;
        commandSeq=command;
        if (!initialized) return;
        if (!scanning && captureDates.stale()) dateChanged();
        else if (!scanning && media()!=null && favourites.needsReload()) onStarChanged();
        announceAlbum();
    }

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
        if (folderPage!=null && folderPage.initialized) return;
        if (closed || stopped || pending.pending() || scanning || warmSignal!=null ||
                tabs.get(1,0,false)!=null || activity instanceof VideoBridge) return;
        CancellationSignal signal = warmSignal = new CancellationSignal();
        scanner.execute(() -> {
            try {
                MediaIndex.Scan cards = new MediaIndex.Scan(true,false);
                readCollections(access,cards,signal,false,null,null);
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
                    if (folderPage==null) previews.warmCovers(overview);
                    else if (!folderPage.initialized) {
                        folderPage.tabs.put(1,overview);
                        folderPage.sync(1,sort,"",false,true,true,false,false,false,
                            headerHeight,footerHeight,dark,lastResetSeq,lastTopSeq);
                        folderPage.lookup=grouped;
                    }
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
    private static final int[] PUBLISH_DELAYS = {60, 160, 400, 1000};
    private int retryAttempt;
    private long retryAt;
    private final Runnable retryMissing = () -> {
        if (!stopped && !scanning && !pending.pending() && unpublished.pending())
            refresh(true, false, unpublished.take(SystemClock.uptimeMillis()), retryAttempt);
    };
    private final Runnable reload = () -> {
        scheduled = false;
        if (!stopped && !scanning && pending.pending()) refresh(true, false, pending.take(SystemClock.uptimeMillis()), 0);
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

    private static final Uri PRIMARY_IMAGES = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final Uri PRIMARY_VIDEOS = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

    static long changedId(Uri uri) {
        long id = 0;
        if (uri != null) {
            String value = uri.toString();
            boolean video = value.startsWith(MediaStore.Video.Media.EXTERNAL_CONTENT_URI + "/")
                || value.startsWith(PRIMARY_VIDEOS + "/");
            if (video || value.startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI + "/")
                    || value.startsWith(PRIMARY_IMAGES + "/")) {
                try {
                    long row = ContentUris.parseId(uri);
                    if (row > 0) id = video ? -row : row;
                } catch (IllegalArgumentException ignored) { /* collection change */ }
            }
        }
        return id;
    }

    private void changed(Uri uri) {
        if (closed || !initialized) return;
        long id = changedId(uri);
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
        if (pending.pending()) refresh(false, false, pending.take(SystemClock.uptimeMillis()), 0);
        else refresh();
    }

    private List<Row> rows = Collections.emptyList();
    private final Timeline adapter = new Timeline();
    private volatile boolean allowRetry;
    StateListener listener;

    private int page, folderSort = 100;
    private final Favourites favourites;
    private final CaptureDates captureDates = new CaptureDates();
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
    private boolean scrollForward=true;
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

    void command(int seq,String action,boolean idsOnly) {
        if (commandSeq<0) commandSeq=seq;
        if (seq==commandSeq) return;
        commandSeq=seq;
        if ("settings".equals(action)) {
            settings();
        } else if ("cancel".equals(action)) selection.reset();
        else if ("select".equals(action)) {
            if (!canSelect()) return;
            if (media()!=null) selection.begin(media());
            else Toast.makeText(activity,"No items to select",Toast.LENGTH_SHORT).show();
        } else if (("all".equals(action) || "clear_all".equals(action)) && page==2 && selection.active()) {
            selection.setAll("all".equals(action));
        } else if (selection.active() && !selection.range.bits.isEmpty()) {
            if (batch==null) batch=new BatchActions(activity,this);
            batch.run(action,media(),selection.range.bits,selection.allLiked(),idsOnly);
        }
    }

    boolean selectionResult(int request,int result,Intent data) {
        return batch!=null && batch.result(request,result,data);
    }

    void finishSelection() { selection.reset(); }

    // Activity lifetime only. Keep the Photos setting while browsing other tabs.
    static final int[] LEVELS = {3, 4, COLUMNS, 7, 10, 14, 20, 30};
    private int photoLevel = 2;

    // Four columns bridges the close and default layouts during animation.
    static int settledLevel(float target) {
        return target<1 ? 0 : Math.max(2,Math.round(target));
    }

    static boolean selectableColumns(int columns) {
        return columns==3 || columns==COLUMNS;
    }

    private boolean canSelect() {
        return page!=0 || (zoom==null && selectableColumns(LEVELS[photoLevel]));
    }

    private PhotoZoom zoom;
    private boolean zoomTouch;
    private PhotoZoom bindingZoom;

    // Keep the real ListView and its thumbnail bindings intact until the snap ends.
    private final class PhotoZoom {
        final MediaIndex source = media();
        final int width = getWidth(), height = getHeight();
        final int anchor, dateHeight;
        final float focusX, focusY, fraction, span;
        final Layout[] layouts = new Layout[LEVELS.length];
        final android.util.SparseArray<Bitmap> visible = new android.util.SparseArray<>();
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        final RectF box = new RectF();
        final android.animation.ValueAnimator snap = new android.animation.ValueAnimator();
        float position = photoLevel, target = photoLevel;
        long lastFrame;
        int warmed = -1;
        final Paint video = new Paint(Paint.ANTI_ALIAS_FLAG);

        PhotoZoom(MotionEvent e) {
            focusX = (e.getX(0)+e.getX(1))/2;
            focusY = (e.getY(0)+e.getY(1))/2;
            span = distance(e);
            int best = Integer.MAX_VALUE, index = 0, top = 0, size = 1;
            int label = 0;
            for (int i=0;i<getChildCount();i++) {
                View child = getChildAt(i);
                int row = getFirstVisiblePosition()+i;
                if (row<source.first || row>=source.size()-1) continue;
                if (child instanceof TextView) { label = child.getHeight(); continue; }
                if (!(child instanceof LinearLayout)) continue;
                LinearLayout strip = (LinearLayout)child;
                for (int j=0;j<strip.getChildCount();j++) {
                    Tile tile = (Tile)strip.getChildAt(j);
                    if (tile.current==null) continue;
                    if (tile.bitmap!=null) visible.put(tile.current.index,tile.bitmap);
                    int d = (int)Math.hypot(tile.getLeft()+tile.getWidth()/2f-focusX,
                        child.getTop()+child.getHeight()/2f-focusY);
                    if (d>=best) continue;
                    best = d;
                    index = tile.current.index;
                    top = child.getTop();
                    size = Math.max(1,child.getHeight());
                }
            }
            anchor = index;
            video.setTextSize(dp(11));
            video.setTypeface(Typeface.DEFAULT_BOLD);
            fraction = (focusY-top)/size;
            if (label==0) {
                TextView sample = new TextView(activity);
                sample.setTextSize(16);
                sample.setText("1 Jan");
                sample.setPadding(0,dp(9),0,dp(7));
                sample.measure(0,0);
                label = sample.getMeasuredHeight();
            }
            dateHeight = label;
        }

        float distance(MotionEvent e) {
            return Math.max(dp(12),(float)Math.hypot(e.getX(0)-e.getX(1),e.getY(0)-e.getY(1)));
        }

        void move(MotionEvent e) {
            float columns = LEVELS[photoLevel]*span/distance(e);
            target = zoomPosition(columns);
            postInvalidateOnAnimation();
        }

        void release(boolean cancel) {
            int level = cancel ? photoLevel : settledLevel(target);
            snap.setFloatValues(position,level);
            snap.setDuration(Math.min(320,150+(int)(Math.abs(position-level)*100)));
            snap.setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f));
            snap.addUpdateListener(a -> {
                if (zoom!=this) return;
                position = (float)a.getAnimatedValue();
                if (a.getAnimatedFraction()>=1) commit(level);
                invalidate();
            });
            snap.start();
        }

        void commit(int level) {
            zoom = null;
            if (source!=rows || page!=0) return;
            if (level==photoLevel) {
                previews.prefetch(source,getFirstVisiblePosition(),getChildCount(),true);
                return;
            }
            Layout next = layout(level);
            bindingZoom = this;
            photoLevel = level;
            emit("photo_selection",0,"",canSelect() ? 1 : 0,false);
            rows = next.index;
            restored = true;
            previousFirst = -1;
            adapter.notifyDataSetChanged();
            setSelectionFromTop(next.row,Math.round(next.top));
        }

        Layout layout(int level) {
            if (layouts[level]==null) layouts[level] = new Layout(source.withColumns(LEVELS[level]));
            return layouts[level];
        }

        final class Layout {
            final MediaIndex index;
            final int row, side;
            final float top, drawY, x;
            final ArrayList<Row> lines = new ArrayList<>();

            Layout(MediaIndex data) {
                index = data;
                row = data.rowFor(anchor);
                side = Math.max(1,width/data.columns);
                x = (anchor-data.start(row-data.first)+0.5f)*width/data.columns;
                float y = focusY-fraction*side;
                int from = row;
                float start = y;
                while (from>data.first && start>-height) start -= lineHeight(--from);
                // Match ListView's edge constraints, including libraries shorter than a screen.
                float end = y;
                int to = row;
                while (to<data.size()-1 && end<height*2) end += lineHeight(to++);
                float shift = zoomEdgeShift(start,end,from==data.first,headerHeight,height-footerHeight);
                top = y+shift;
                float lineY = start+shift;
                for (int i=from;i<to && lineY<height*1.35f;i++) {
                    lineY += lineHeight(i);
                    if (lineY>=-height*0.35f) lines.add(data.get(i));
                    else start += lineHeight(i);
                }
                drawY = start+shift;
            }

            int lineHeight(int r) { return index.offsets[r-index.first]<0 ? dateHeight : side; }

            void draw(Canvas c,float cell,float center,float anchorY) {
                float scale = cell/side;
                float left = Math.max(Math.min(0,width-width*scale),
                    Math.min(Math.max(0,width-width*scale),center-x*scale));
                float y = anchorY+(drawY-top)*scale;
                float step = width*scale/index.columns;
                float bottom = -dp(30);
                for (int i=0;i<lines.size() && y<height;i++) {
                    Row line = lines.get(i);
                    if (line.text!=null) {
                        paint.setColor(dark ? 0xfff3f4f6 : 0xff17191b);
                        paint.setTextSize(16*getResources().getDisplayMetrics().scaledDensity*scale);
                        c.drawText(line.text,dp(16),y+dateHeight*0.69f*scale,paint);
                        y += dateHeight*scale;
                        continue;
                    }
                    if (y+cell>0) {
                        for (int j=0;j<line.items.size();j++) {
                            float l = left+j*step;
                            if (l>=width || l+step<=0) continue;
                            Item item = line.items.get(j);
                            Bitmap image = visible.get(item.index);
                            if (image==null) image = previews.cached(item);
                            box.set(l,y,l+step-1,y+cell-1);
                            paint.setColor(image!=null ? Color.WHITE : dark ? 0xff212326 : 0xffe1e4e8);
                            if (image!=null) c.drawBitmap(image,centerSquare(image),box,paint);
                            else c.drawRect(box,paint);
                            if (item.video && step>=dp(50)) {
                                float x = l+dp(4), base = y+cell-dp(5);
                                video.setColor(0x96000000);
                                c.drawRoundRect(x,base-dp(17),x+item.durationWidth(video)+dp(21),
                                    base,dp(4),dp(4),video);
                                video.setColor(Color.WHITE);
                                c.drawText("\u25b6",x+dp(4),base-dp(4),video);
                                c.drawText(item.duration,x+dp(17),base-dp(4),video);
                            }
                        }
                        if (line.period!=null && y>=bottom) {
                            drawPeriod(c,line.period,y+dp(3),1);
                            bottom = y+dp(25);
                        }
                    }
                    y += cell;
                }
            }
        }

        void draw(Canvas c) {
            if (!snap.isStarted()) {
                long now = SystemClock.uptimeMillis();
                float dt = lastFrame==0 ? 16 : Math.min(40,now-lastFrame);
                lastFrame = now;
                position += (target-position)*(1-(float)Math.exp(-dt/32));
                if (Math.abs(target-position)<0.001f) position = target;
                else postInvalidateOnAnimation();
            }
            int lo = (int)position, hi = (int)Math.ceil(position);
            Layout a = layout(lo), b = layout(hi);
            int next = position < photoLevel ? lo : hi;
            if (warmed!=next) {
                warmed = next;
                previews.warmZoom(next==photoLevel ? Collections.emptyList() :
                        (next==lo ? a : b).lines,MediaStoreBridge.this);
            }
            float t = position-lo;
            float cell = a.side+(b.side-a.side)*t;
            float center = a.x+(b.x-a.x)*t;
            float y = a.top+(b.top-a.top)*t;
            // Both grids share the same moving anchor. Fade only near the wrap
            // so most of the pinch shows a single, sharp set of thumbnails.
            float blend = Math.max(0,Math.min(1,(t-0.28f)/0.44f));
            blend *= blend*(3-2*blend);
            if (blend<1) a.draw(c,cell,center,y);
            if (blend>0) {
                if (blend<1) {
                    c.saveLayerAlpha(0,0,width,height,Math.round(255*blend));
                    c.drawColor(dark ? Color.BLACK : Color.WHITE);
                }
                b.draw(c,cell,center,y);
                if (blend<1) c.restore();
            }
        }
    }

    static float zoomEdgeShift(float start,float end,boolean first,float header,float bottom) {
        float shift = Math.max(0,bottom-end);
        return first ? Math.min(shift,header-start) : shift;
    }

    static float zoomPosition(float columns) {
        for (int i=1;i<LEVELS.length;i++) {
            if (columns<=LEVELS[i])
                return i-1+Math.max(0,(columns-LEVELS[i-1])/(LEVELS[i]-LEVELS[i-1]));
        }
        return LEVELS.length-1;
    }

    private void stopZoom() {
        PhotoZoom old = zoom;
        zoom = bindingZoom = null;
        if (old!=null) old.snap.cancel();
        if (zoomTouch) requestDisallowInterceptTouchEvent(false);
        zoomTouch = false;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action==MotionEvent.ACTION_DOWN) zoomTouch = false;
        if (action==MotionEvent.ACTION_DOWN && zoom!=null) {
            if (zoom.snap.isStarted()) zoom.snap.end();
            else stopZoom();
        }
        if (!zoomTouch && action==MotionEvent.ACTION_POINTER_DOWN && event.getPointerCount()==2
                && page==0 && media()!=null && !selection.active() && getChildCount()>0) {
            selection.stop();
            timelineScroll.reset();
            cancelListTouch(event);
            requestDisallowInterceptTouchEvent(true);
            zoom = new PhotoZoom(event);
            zoomTouch = true;
        }
        if (zoomTouch) {
            if (action==MotionEvent.ACTION_MOVE && event.getPointerCount()==2 && zoom!=null && !zoom.snap.isStarted())
                zoom.move(event);
            boolean end = action==MotionEvent.ACTION_CANCEL || action==MotionEvent.ACTION_UP;
            if (end || (action==MotionEvent.ACTION_POINTER_UP && event.getPointerCount()==2)) {
                if (zoom!=null && !zoom.snap.isStarted()) zoom.release(action==MotionEvent.ACTION_CANCEL);
                if (end) {
                    zoomTouch = false;
                    requestDisallowInterceptTouchEvent(false);
                }
            }
            return true;
        }
        if (selection.active() && media()!=null) {
            if (selection.touch(event,media())) return true;
        } else {
            if (timelineScroll.touch(event)) {
                selection.stop();
                return true;
            }
            if (canSelect() && media()!=null && selection.touch(event,media())) return true;
        }
        return super.dispatchTouchEvent(event);
    }

    void cancelListTouch(MotionEvent event) {
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    MediaStoreBridge(Activity activity) { this(activity,null); }

    MediaStoreBridge(Activity activity,MediaStoreBridge sibling) {
        super(activity);
        this.activity = activity;
        resolver = activity.getContentResolver();
        favourites = new Favourites(activity.getSharedPreferences("gallery-stars",0),true);
        MediaStoreBridge parent = activity instanceof VideoBridge ? ((VideoBridge)activity).grid() : sibling;
        previews = new BitmapBridge(activity,parent==null ? null : parent.previews);
        resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, changes);
        resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, changes);
        resolver.registerContentObserver(PRIMARY_IMAGES, true, changes);
        resolver.registerContentObserver(PRIMARY_VIDEOS, true, changes);
        if (!(activity instanceof VideoBridge) && sibling==null)
            scanner.execute(() -> discardLegacyPositions(activity.getPreferences(0)));
        if (activity instanceof VideoBridge || sibling!=null) dark=isSystemDark();
        else applyTheme(isSystemDark());
        setDivider(null);
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setSelector(android.R.color.transparent);
        setAdapter(adapter);
        setOnScrollListener(new OnScrollListener() {
            public void onScrollStateChanged(AbsListView list, int state) {
                timelineScroll.scrolling(state != SCROLL_STATE_IDLE);
                previews.fling(state==SCROLL_STATE_FLING);
                if (state==SCROLL_STATE_IDLE && previousFirst>=0 &&
                        previousCount>0 && previousFirst+previousCount<=rows.size())
                    previews.prefetch(rows,previousFirst,previousCount,scrollForward);
                if (state == SCROLL_STATE_IDLE) savePosition();
            }
            public void onScroll(AbsListView list, int first, int count, int total) {
                if (count == 0 || total != rows.size()) return;
                if (first == previousFirst && count == previousCount) return;
                previousCount = count;
                scrollForward = first >= previousFirst;
                previousFirst = first;
                previews.prefetch(rows, first, count, scrollForward);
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

    // Owned by this grid only. Never pass these anchors into saved activity state.
    private final android.os.Bundle positions = new android.os.Bundle();

    private static void discardLegacyPositions(SharedPreferences prefs) {
        SharedPreferences.Editor cleanup=null;
        for (String key:prefs.getAll().keySet()) {
            if (key.equals("page") || key.equals("folder") ||
                    key.matches("(?:(?:photos/[0-9]+/(?:true|false)/|[1-3]//))?(?:anchor|day|row|offset)")) {
                if (cleanup==null) cleanup=prefs.edit();
                cleanup.remove(key);
            }
        }
        if (cleanup!=null) cleanup.apply();
    }

    void sync(int nextPage, int nextSort, String nextFolder, boolean nextOldest,
              boolean photos, boolean videos, boolean favourites, boolean captures, boolean standard,
              int nextHeaderHeight, int nextFooterHeight, boolean nextDark,
              int resetSeq, int topSeq) {
        String normalizedFolder = nextFolder == null ? "" : nextFolder;
        boolean navChanged = initialized && (page != nextPage || !folder.equals(normalizedFolder));
        boolean sortChanged = nextPage==1 && folderSort != nextSort;
        boolean seeded = !initialized && nextPage==1 && normalizedFolder.isEmpty() && tabs.get(1,0,false)!=null;
        folderSort = nextSort;
        boolean queryChanged = sortChanged || !initialized || navChanged || oldest != nextOldest
            || includePhotos != photos || includeVideos != videos
            || onlyFavourites != favourites || onlyCaptures != captures || hideCustomised != standard;
        boolean layoutChanged = headerHeight != nextHeaderHeight || footerHeight != nextFooterHeight;
        boolean themeChanged = dark != nextDark;
        boolean shouldReset = lastResetSeq >= 0 && resetSeq != lastResetSeq;
        boolean shouldScrollTop = lastTopSeq >= 0 && topSeq != lastTopSeq;
        if (queryChanged || shouldReset || layoutChanged) {
            stopZoom();
            timelineScroll.reset();
        }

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
            refresh(true, navChanged || seeded);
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
            positions.remove(pref("anchor"));
            positions.putInt(pref("row"),0);
            positions.putInt(pref("offset"),getChildAt(0).getTop());
            return;
        }
        boolean date = rows.get(index).items.isEmpty();
        int media = date ? index + 1 : index;
        if (media >= rows.size() || rows.get(media).items.isEmpty()) return;
        positions.putString(pref("anchor"), rows.get(media).items.get(0).uri.toString());
        positions.putBoolean(pref("day"), date);
        positions.putInt(pref("row"), index);
        positions.putInt(pref("offset"), getChildAt(0).getTop());
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        if (changed && zoom!=null) stopZoom();
        super.onLayout(changed, l, t, r, b);
        bindingZoom = null;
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
        android.os.Bundle state = positions;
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
        if (zoom!=null && zoom.source==rows && page==0) {
            zoom.draw(canvas);
            canvas.restoreToCount(save);
            return;
        }
        super.dispatchDraw(canvas);
        MediaIndex data=media();
        if (data!=null && data.columns>COLUMNS && !selection.active()) drawPeriods(canvas,data);
        if (data!=null && (selection.active() || (!data.scan.trash && data.unlikedCount<data.count)))
            selection.draw(canvas,data);
        canvas.restore();
        if (!selection.active() && rows instanceof MediaIndex && !((MediaIndex)rows).scan.cards)
            timelineScroll.draw(canvas, (MediaIndex)rows, page == 0, dark, headerHeight, footerHeight);
        canvas.restoreToCount(save);
    }

    private final Paint periodPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private void drawPeriod(Canvas canvas,String label,float y,float opacity) {
        periodPaint.setTextSize(dp(12));
        periodPaint.setColor(Color.BLACK);
        periodPaint.setAlpha(Math.round(166*opacity));
        canvas.drawRoundRect(dp(5),y,dp(21)+periodPaint.measureText(label),y+dp(22),dp(11),dp(11),periodPaint);
        periodPaint.setColor(Color.WHITE);
        periodPaint.setAlpha(Math.round(255*opacity));
        canvas.drawText(label,dp(13),y+dp(15),periodPaint);
    }

    private void drawPeriods(Canvas canvas, MediaIndex data) {
        periodPaint.setTextSize(dp(12));
        float bottom = -dp(30);
        for (int i=0;i<getChildCount();i++) {
            int row = getFirstVisiblePosition()+i;
            if (row<data.first || row>=data.size()-1) continue;
            String label = data.get(row).period;
            float y = getChildAt(i).getTop()+dp(3);
            if (label==null || y<bottom) continue;
            drawPeriod(canvas,label,y,1);
            bottom = y+dp(25);
        }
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
        final int columns;
        final String key, duration;
        final int index;
        private float measuredSize, measuredWidth;

        float durationWidth(Paint paint) {
            if (measuredSize!=paint.getTextSize()) {
                measuredSize=paint.getTextSize();
                measuredWidth=paint.measureText(duration);
            }
            return measuredWidth;
        }

        Item(Uri uri, boolean video, long modified, long millis, boolean cover, int index, int columns) {
            this.columns = columns;
            this.uri = uri;
            this.video = video;
            this.cover = cover;
            this.index = index;
            key = uri + "/" + modified + (cover ? "/cover" : "/grid"+columns);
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
        String period;
        final List<Folder> folders;
        final String text;
        final boolean message;
        final List<Item> items;

        Row(String text, boolean message) {
            this.text = text;
            this.message = message;
            folders = Collections.emptyList();
            items = Collections.emptyList();
        }

        Row(int size, boolean cards) {
            text = null;
            message = false;
            folders = cards ? new ArrayList<>(size) : Collections.emptyList();
            items = new ArrayList<>(size);
        }
    }

    // The shared scan must still contain every album for Folders and Favourites.
    static int timelineFlag(String relative) {
        String path = relative.toLowerCase(Locale.ROOT);
        return path.startsWith("android/media/com.whatsapp/") || path.startsWith("whatsapp/media/")
            ? 0 : PHOTOS_TIMELINE;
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
        refresh(reuse, navigation, null, 0);
    }

    private void refresh(boolean reuse, boolean navigation, long[] changes, int attempt) {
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
        final int filters = filterKey();
        final int mask = filters | (page==0 && path==null ? PHOTOS_TIMELINE : 0);
        final boolean classify = (mask & (4 | 16 | PHOTOS_TIMELINE)) != 0;
        final boolean ascending = oldest;
        if (trash && Build.VERSION.SDK_INT < 30) {
            show(Collections.singletonList(new Row("Shared Bin requires Android 11 or later.", true)));
            return;
        }
        final boolean starsChanged = favourites.needsReload();
        if (starsChanged) {
            tabs.starsChanged();
            // Folder membership is unchanged. select() reapplies current stars.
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
            if (starsChanged) favourites.reload();
            if (run!=generation) return;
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
                    readCollections(access,delta,signal,trash,path,changes);
                    if (run != generation) return;
                    scan = scan.patch(changes, delta);
                    if (attempt<PUBLISH_DELAYS.length && !trash && path==null && delta.size<changes.length)
                        missing = existing.unpublished(changes,delta);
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
                    readCollections(access,scan,signal,trash,path,null);
                } catch (RuntimeException error) { failed = true; }
            }
            if (run != generation) return;
            String message = failed ? "Could not read all media. Tap to refresh." :
                limited ? "Limited access \u00b7 Manage photos and videos" : null;
            String empty = failed ? null : filters != 0 ? "No matches. Change the filters or choose All." :
                trash ? "No items in Android\u2019s shared bin.\nPrivate bins in other apps may differ." : "No photos or videos yet";
            boolean identical = live && previous != null && previous.scan == scan;
            MediaIndex result = identical ? previous : new MediaIndex(scan, mask, ascending, message, empty, live ? previous : null).sortedFolders(sort);
            boolean unchanged = identical || result.same(previous);
            boolean complete = !failed;
            // Some providers notify the collection before publishing the row.
            // Only repeat a whole-library read once, and only if nothing changed.
            boolean recheckCollection = live && attempt==0 && complete && unchanged
                && path==null && !cards && !trash && changes.length==0;
            final long[] retryIds = recheckCollection ? new long[0] : missing;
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
                if (retryIds != null) {
                    long now = SystemClock.uptimeMillis();
                    long due = now + (recheckCollection ? 250 : PUBLISH_DELAYS[attempt]);
                    if (unpublished.pending()) {
                        retryAt = Math.min(retryAt,due);
                        retryAttempt = Math.min(retryAttempt,attempt+1);
                    } else {
                        retryAt = due;
                        retryAttempt = attempt+1;
                    }
                    if (recheckCollection) unpublished.add(0,now);
                    for (long id : retryIds) unpublished.add(id,now);
                }
                scheduleChanges();
                if (complete && page==0 && path==null && retryIds==null && !pending.pending()
                        && (folderPage==null || !folderPage.initialized)) {
                    deferredWarm=() -> {
                        deferredWarm=null;
                        if (run==generation) warmFolders(ready.scan,access,sort);
                    };
                    postDelayed(deferredWarm,folderPage!=null ? 80 : live ? 1500 : previews.constrained ? 900 : 160);
                }
                if (complete && path!=null && activity instanceof VideoBridge && !isAttachedToWindow())
                    previews.prefetch(ready,0,Math.min(3,ready.size()),true);
            });
        });
    }

    private void readCollections(int access,MediaIndex.Scan scan,CancellationSignal signal,
                                 boolean trash,String path,long[] ids) {
        signal.throwIfCanceled();
        boolean videosOnly = ":Videos".equals(path);
        if (videosOnly || ":Recent".equals(path)) path=null;
        Map<String,?> dates=captureDates.snapshot(activity);
        try {
            if (!videosOnly && (access & 5)!=0) read(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,false,scan,signal,trash,path,ids,dates);
            if ((access & 6)!=0) read(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,true,scan,signal,trash,path,ids,dates);
        } finally {
            // Keep partial results consistent if the second collection fails.
            if (!scan.cards && !signal.isCanceled()) favourites.apply(scan.data,0,scan.size);
        }
    }

    private void read(Uri collection, boolean video, MediaIndex.Scan scan, CancellationSignal signal,
                      boolean trash, String path, long[] ids, Map<String,?> dates) {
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
        if (!scan.cards && Build.VERSION.SDK_INT >= 30) fields.add(MediaColumns.IS_FAVORITE);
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
            scan.reserve(scan.size + records);
            int duration = fields.indexOf(MediaColumns.DURATION);
            int relative = fields.indexOf(MediaColumns.RELATIVE_PATH);
            int name = fields.indexOf(MediaColumns.DISPLAY_NAME);
            // Slot 5 is folder size for covers and expiry in epoch seconds for Bin tiles.
            int size = fields.indexOf(trash ? MediaColumns.DATE_EXPIRES : MediaColumns.SIZE);
            int favourite = fields.indexOf(MediaColumns.IS_FAVORITE);
            String lastVolume=null, lastRelative=null, dir=null;
            int directoryId=-1, timeline=0;
            while (!signal.isCanceled() && c.moveToNext()) {
                int flags = video ? 2 : 1;
                long id = video ? -c.getLong(0) : c.getLong(0);
                if (!scan.cards && favourite >= 0 && c.getInt(favourite)!=0) flags |= 8;
                if (directory) {
                    String volume=c.getString(relative+1);
                    String folder=c.isNull(relative) ? "" : c.getString(relative);
                    if (dir==null || !folder.equals(lastRelative) || !Objects.equals(volume,lastVolume)) {
                        lastVolume=volume;
                        lastRelative=folder;
                        dir=volume+":"+folder;
                        if (scan.cards) directoryId=scan.directories.computeIfAbsent(dir,k -> scan.directories.size());
                        else if (scan.classified) timeline=timelineFlag(folder);
                    }
                    if (path != null && !path.equals(dir)) continue;
                    if (scan.cards) flags=directoryId;
                    else if (scan.classified) flags |= timeline | pathFlags(dir, c.getString(name));
                }
                long modified = c.getLong(2);
                long taken = c.getLong(1);
                long date = taken > 0 ? taken : Math.max(0, modified > 0 ? modified : c.getLong(3)) * 1000;
                long detail = size < 0 ? 0 : c.getLong(size);
                if (!dates.isEmpty()) {
                    String key=Long.toString(id);
                    Object override = dates.get(key);
                    if (override instanceof Long) date = (Long)override;
                    if (!scan.cards && !trash) {
                        CaptureDates.Edit edit=captureDates.edits.get(key);
                        if (edit!=null) {
                            flags |= edit.rank << 8;
                            detail=edit.root;
                        }
                    }
                }
                scan.add(id, date, modified,
                    duration < 0 ? 0 : c.getLong(duration), flags, detail);
            }
        }
    }

    private void show(List<Row> messages) { show(messages, false); }

    private void show(List<Row> messages, boolean live) {
        stopZoom();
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
            rows = page==0 ? ((MediaIndex)messages).withColumns(LEVELS[photoLevel]) : messages;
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
        stopZoom();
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
                    View button=((LinearLayout)((LinearLayout)getChildAt(0)).getChildAt(0)).getChildAt(2);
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
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        links.setPadding(dp(8),0,dp(8),dp(14));
        header.addView(links);
        LinearLayout pinned = new LinearLayout(activity);
        for (int i=0;i<2;i++) pinned.addView(new Card(),new LinearLayout.LayoutParams(0,-2,1));
        header.addView(pinned);
        return header;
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
                LinearLayout header = old == null ? shortcuts() : (LinearLayout) old;
                header.setPadding(dp(8), headerHeight + dp(6), dp(8), dp(14));
                LinearLayout links=(LinearLayout)header.getChildAt(0);
                LinearLayout pinned=(LinearLayout)header.getChildAt(1);
                Row albums=getItem(0);
                pinned.setVisibility(albums.folders.isEmpty() ? GONE : VISIBLE);
                for(int j=0;j<albums.folders.size();j++)
                    ((Card)pinned.getChildAt(j)).bind(albums.folders.get(j),
                        j<albums.items.size() ? albums.items.get(j) : null);
                if (!Boolean.valueOf(dark).equals(links.getTag())) {
                    styleShortcut((TextView) links.getChildAt(0));
                    styleShortcut((TextView) links.getChildAt(2));
                    links.setTag(dark);
                }
                return header;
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
            int columns = ((MediaIndex)rows).columns;
            if (strip == null || strip.getChildCount()!=columns) {
                strip = new LinearLayout(activity);
                for (int j = 0; j < columns; j++)
                    strip.addView(new Tile(), new LinearLayout.LayoutParams(0, -1, 1));
            }
            int size = Math.max(1, parent.getWidth() / columns);
            if (strip.getLayoutParams() == null || strip.getLayoutParams().height != size)
                strip.setLayoutParams(new AbsListView.LayoutParams(-1, size));
            for (int j = 0; j < columns; j++)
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
            cover.snapshotClip = new Path();
            cover.setClickable(false);
            cover.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            cover.setOutlineProvider(new ViewOutlineProvider() {
                public void getOutline(View v, Outline outline) {
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), FolderTransition.corner(v.getWidth()));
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
        if (path != null && path.startsWith(":")) {
            View pinned=findViewWithTag(path);
            if (pinned instanceof Card) return ((Card)pinned).cover;
        }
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

    void reveal(Uri target, MediaIndex album, int index) {
        if (!(rows instanceof MediaIndex) || !isAttachedToWindow()) return;
        View tile = destination(target, null);
        if (tile != null) {
            Rect box = new Rect();
            tile.getDrawingRect(box);
            offsetDescendantRectToMyCoords(tile, box);
            if (box.top >= headerHeight && box.bottom <= getHeight()-footerHeight) return;
        }
        MediaIndex displayed = (MediaIndex)rows;
        int row = displayed == album && index>=0 ? album.rowFor(index)
            : displayed.locate(target.toString(),false,-1);
        if (row <= 0) return;
        setSelectionFromTop(row, Math.max(headerHeight, getHeight()/2-getWidth()/displayed.columns/2));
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
        private String label, remaining;
        private float labelWidth, remainingWidth;
        private long displayedDays=-1;
        private boolean failed;
        Item current;
        Path snapshotClip;

        @Override public void draw(Canvas canvas) {
            // Software snapshots of the outgoing folder grid ignore clipToOutline.
            if (snapshotClip == null || canvas.isHardwareAccelerated()) {
                super.draw(canvas);
                return;
            }
            int save = canvas.save();
            float r = FolderTransition.corner(getWidth());
            snapshotClip.rewind();
            snapshotClip.addRoundRect(0,0,getWidth(),getHeight(),r,r,Path.Direction.CW);
            canvas.clipPath(snapshotClip);
            super.draw(canvas);
            canvas.restoreToCount(save);
        }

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
            // A dense page can hold more tiles than the bitmap LRU. Rebinding
            // the same media version must not replace its live pixels with gray.
            boolean sameImage = bitmap!=null && item!=null && current!=null && current.key.equals(item.key);
            previews.detach(this);
            current = item;
            setVisibility(item == null ? INVISIBLE : VISIBLE);
            if (item == null) { bitmap = null; return; }
            setContentDescription(item.video ? "Video" : "Photo");
            label = item.video ? "\u25b6 " + item.duration : "";
            if (item.video && !item.cover) labelWidth=paint.measureText(label);
            if (sameImage) { invalidate(); return; }
            Bitmap held = bindingZoom==null ? null : bindingZoom.visible.get(item.index);
            previews.bind(this,item);
            if (bitmap==null && held!=null) display(held);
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
                canvas.drawBitmap(bitmap, centerSquare(bitmap), bounds, paint);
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

                    float y=h-dp(5);
                    paint.setTextSize(dp(10));
                    if (displayedDays!=days) {
                        displayedDays=days;
                        remaining=days==0 ? "Today" : days+(days==1 ? " day" : " days");
                        remainingWidth=paint.measureText(remaining);
                    }
                    badge.set(dp(3),y-dp(16),dp(11)+remainingWidth,y);
                    paint.setColor(0x99000000);
                    canvas.drawRoundRect(badge,dp(8),dp(8),paint);
                    paint.setColor(Color.WHITE);
                    canvas.drawText(remaining,dp(7),y-dp(4),paint);
                    paint.setTextSize(dp(11));
                }
            } else if (current.video && !current.cover && w>=dp(50)) {
                float x = dp(4), y = h - dp(4);
                badge.set(x, y - dp(17), x + labelWidth + dp(8), y);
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

        // Never poll a known deletion. Only previously unseen IDs can be new captures.
        long[] unpublished(long[] ids, Scan delta) {
            long[] absent = delta.absent(ids);
            if (absent.length==0) return null;
            boolean[] found = new boolean[absent.length];
            for (int i=0;i<size;i++) {
                int slot = Arrays.binarySearch(absent,data[i*STRIDE]);
                if (slot>=0) found[slot]=true;
            }
            int n=0;
            for (int i=0;i<absent.length;i++) if (!found[i]) absent[n++]=absent[i];
            return n==0 ? null : Arrays.copyOf(absent,n);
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
    final int columns;
    private final MediaIndex original;
    final long[] totals;
    final String[] names;
    final int count, first, videoCount, unlikedCount;
    final String summary;
    private int dateSlot = -1;
    private String dateText;
    final Row notice, empty, pinned;
    private final ZoneId zone = ZoneId.systemDefault();
    private final int year = LocalDate.now(zone).getYear();
    private final DateTimeFormatter recent = DateTimeFormatter.ofPattern("d MMM");
    private final DateTimeFormatter older = DateTimeFormatter.ofPattern("d MMM yyyy");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMM yyyy");

    // Dense rows only need a label when the first tile crosses a local month or year.
    private long periodStart, periodEnd;
    private String periodLabel;

    private String period(int slot, int pos) {
        long time = scan.data[order[pos]*STRIDE+1];
        long previous = slot==0 ? 0 : scan.data[order[start(slot-1)]*STRIDE+1];
        if (time<=0) return slot==0 || previous>0 ? "Unknown date" : null;
        if (time<periodStart || time>=periodEnd) {
            LocalDate date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate();
            boolean yearly = columns>=14;
            LocalDate begin = yearly ? date.withDayOfYear(1) : date.withDayOfMonth(1);
            LocalDate end = yearly ? begin.plusYears(1) : begin.plusMonths(1);
            periodStart = begin.atStartOfDay(zone).toInstant().toEpochMilli();
            periodEnd = end.atStartOfDay(zone).toInstant().toEpochMilli();
            periodLabel = yearly ? Integer.toString(date.getYear()) : date.format(MONTH);
        }
        return previous>0 && previous>=periodStart && previous<periodEnd ? null : periodLabel;
    }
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
        totals = new long[names.length * 3 + (scan.cards ? 6 : 0)];
        int capacity = scan.cards ? names.length : scan.size;
        boolean append = previous != null && scan.appendFrom == previous.scan.size
            && previous.mask == mask && previous.ascending == ascending && !scan.cards;
        int[] work = append ? Arrays.copyOf(previous.order, previous.count + 2*(scan.size-scan.appendFrom))
            : new int[2 * capacity];
        count = MediaPlan.index(scan.data, scan.size, work, totals, scan.cards ? mask | 64 : mask, ascending,
            append ? scan.appendFrom : -1, append ? previous.count : 0);
        order = Arrays.copyOf(work, count);
        pinned = scan.cards ? new Row(2,true) : SPACE;
        if (scan.cards) {
            for (int n=0;n<2;n++) {
                int p=(names.length+n)*3;
                int amount=(int)totals[p+1];
                pinned.folders.add(new Folder(n==0 ? ":Recent" : ":Videos",amount,totals[p+2]));
                if (amount==0) continue;
                int at=(int)totals[p]*STRIDE;
                long id=scan.data[at];
                Uri uri=ContentUris.withAppendedId(id<0 ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI :
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,Math.abs(id));
                pinned.items.add(new Item(uri,id<0,scan.data[at+2],0,true,n,MediaStoreBridge.FOLDER_COLUMNS));
            }
        }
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
        int videos = 0, unliked = 0;
        original = this;
        columns=scan.cards ? MediaStoreBridge.FOLDER_COLUMNS : MediaStoreBridge.COLUMNS;
        boolean headers=!scan.cards && !scan.trash;
        int groups=0;
        if (!scan.cards) {
            // Sorted timestamps usually stay in one local day for many tiles.
            long from = 0, until = 0;
            int day = Integer.MIN_VALUE;
            for (int i=0; i<count; i++) {
                int record = order[i] * STRIDE;
                if (scan.data[record] < 0) videos++;
                if ((scan.data[record+4]&8)==0) unliked++;
                long time = scan.data[record + 1];
                if (!headers) continue;
                if (time == 0) {
                    if (i==0 || days[i-1]!=Integer.MIN_VALUE) groups++;
                    days[i]=Integer.MIN_VALUE;
                    continue;
                }
                if (time < from || time >= until) {
                    LocalDate date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate();
                    day = (int)date.toEpochDay();
                    from = date.atStartOfDay(zone).toInstant().toEpochMilli();
                    until = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
                }
                if (i==0 || days[i-1]!=day) groups++;
                days[i] = day;
            }
        }
        videoCount = videos;
        unlikedCount = unliked;
        int photos = count - videos;
        summary = photos + (photos == 1 ? " photo, " : " photos, ")
            + videos + (videos == 1 ? " video" : " videos");
        // Each day adds one header and at most one partially filled row.
        int capacityRows=Math.min(2*count,(count+columns-1)/columns+2*groups);
        int[] starts = new int[capacityRows+1];
        int rows = MediaPlan.offsets(days,starts,columns,headers);
        if (rows==0 && count!=0) throw new IllegalStateException("Missing media rows");
        offsets = rows==capacityRows ? starts : Arrays.copyOf(starts,rows+1);
    }

    // Blood has already grouped and compacted the albums. Reorder just the
    // cover indices, sharing the immutable totals and row offsets.
    MediaIndex sortedFolders(int sort) {
        if (!scan.cards || sort == folderSort) return this;
        return new MediaIndex(this,sort,columns);
    }

    MediaIndex withColumns(int width) {
        if (width==columns || scan.cards || scan.trash || count==0) return this;
        if (width==original.columns) return original;
        return new MediaIndex(original,folderSort,width);
    }

    // Reuse the sorted library and day boundaries without another MediaStore scan.
    private int[] regroup(int[] days) {
        if (columns>MediaStoreBridge.COLUMNS) {
            int[] packed = new int[(count+columns-1)/columns+1];
            for (int i=0;i<packed.length-1;i++) packed[i]=i*columns;
            packed[packed.length-1]=count;
            return packed;
        }
        int[] result = new int[days.length+count/columns+1];
        int n=0;
        for (int i=0;i<days.length-1;) {
            int header=days[i++];
            while (i<days.length && days[i]>=0) i++;
            int end=i==days.length ? count : ~days[i];
            result[n++]=header;
            for (int pos=~header;pos<end;pos+=columns) result[n++]=pos;
        }
        result[n++]=count;
        return Arrays.copyOf(result,n);
    }

    private MediaIndex(MediaIndex base, int sort, int width) {
        folderSort = sort;
        scan = base.scan;
        mask = base.mask;
        ascending = base.ascending;
        first = base.first;
        count = base.count;
        videoCount = base.videoCount;
        unlikedCount = base.unlikedCount;
        summary = base.summary;
        pinned = base.pinned;
        notice = base.notice;
        empty = base.empty;
        names = base.names;
        columns = width;
        original = scan.cards ? this : base;
        offsets = scan.cards ? base.offsets : regroup(base.offsets);
        totals = base.totals;
        if (!scan.cards) {
            order = base.order;
            return;
        }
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
            // Try the previous row first. Most tab switches have unchanged content.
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
        if (index == 0) return pinned;
        if (index == size()-1) return SPACE;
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
            int end = start(slot+1);
            row = new Row(end-pos,scan.cards);
            if (columns>MediaStoreBridge.COLUMNS) row.period = period(slot,pos);
            for (int i=pos; i<end; i++) {
                int p = order[i]*STRIDE;
                if (scan.cards) {
                    int dir = (int)scan.data[p+4];
                    row.folders.add(new Folder(names[dir], (int)totals[dir*3+1], totals[dir*3+2]));
                }
                row.items.add(new Item(uri(i), id(i)<0, scan.data[p+2], scan.data[p+3], scan.cards, i, columns));
            }
        }
        window.put(index, row);
        return row;
    }
}

// Each serial scanner owns its snapshot. Both date editors invalidate all
// scanners after apply() publishes the new in-memory preference values.
final class CaptureDates {
    private static volatile Object revision = new Object();
    private volatile Object seen;
    private Map<String,?> values;
    static final class Edit {
        final long root;
        final int rank;
        Edit(long root,int rank){this.root=root;this.rank=rank;}
    }
    final Map<String,Edit> edits=new HashMap<>();

    // One list per original. Insert before the particular version being edited.
    static synchronized void recordCopy(Context context,long source,long copy,long time) {
        SharedPreferences prefs=context.getSharedPreferences("capture_dates",0);
        long root=prefs.getLong("root/"+source,source);
        String key="copies/"+root;
        ArrayList<String> copies=new ArrayList<>();
        String current=prefs.getString(key,"");
        if(!current.isEmpty()) Collections.addAll(copies,current.split(","));
        int at=copies.indexOf(Long.toString(source));
        copies.add(at<0 ? copies.size() : at,Long.toString(copy));
        apply(prefs.edit().putLong(Long.toString(copy),time).putLong("root/"+copy,root)
            .putString(key,String.join(",",copies)));
    }

    static void apply(SharedPreferences.Editor edit) {
        edit.apply();
        revision = new Object();
    }

    boolean stale() { return seen!=null && seen!=revision; }

    Map<String,?> snapshot(Context context) {
        Object current = revision;
        if (seen!=current) {
            values = context.getSharedPreferences("capture_dates",0).getAll();
            edits.clear();
            for(Map.Entry<String,?> entry:values.entrySet()){
                if(!entry.getKey().startsWith("copies/"))continue;
                long root=Long.parseLong(entry.getKey().substring(7));
                int rank=0;
                for(String copy:((String)entry.getValue()).split(","))
                    edits.put(copy,new Edit(root,++rank));
            }
            seen = current;
        }
        return values;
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
    private volatile long[] overrides = new long[0];
    private volatile long revision = -1;

    Favourites(Context context) {
        this(context.getSharedPreferences("gallery-stars", Context.MODE_PRIVATE));
    }

    Favourites(SharedPreferences prefs) { this(prefs,false); }

    Favourites(SharedPreferences prefs, boolean defer) {
        this.prefs = prefs;
        if (!defer) reload();
    }

    // The grid loads and sorts overrides on its serial scanner. Avoid waiting
    // for the initial preferences file on the UI thread.
    boolean needsReload() {
        return revision<0 || revision!=prefs.getLong("revision",0);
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
        // Viewer paging checks one ID at a time. Avoid JNI and temporary records.
        long[] pairs=overrides;
        int lo=0, hi=pairs.length/2;
        while (lo<hi) {
            int mid=(lo+hi)>>>1;
            long key=pairs[2*mid];
            if (key==id) return pairs[2*mid+1]!=0;
            if (key<id) lo=mid+1;
            else hi=mid;
        }
        return system;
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
    static native boolean looks(float[] output,float mean);
    static native int previewSide(int width,int columns);
    static native boolean cropSize(int[] size);
    static native boolean validName(String name);
    static native boolean validYear(int year);
    static native boolean horizontal(int page, float dx, float dy);
    static native int destination(int page, float position, float velocity, float density, boolean interrupted);
    static native boolean membership(long[] library, long[] cards, int records, int[] output);
    static native int page(int index, int count, int delta, int threshold);
    static native int previews(int[] order, int first, int count, int total, boolean forward,
            int ahead, boolean flinging);
    static native boolean fit(int[] size);
}
