package dev.bloodnative.tour;

import android.content.*;
import android.graphics.*;
import android.os.*;
import android.util.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import dev.bloodnative.tour.MediaStoreBridge.*;
import android.animation.*;
import android.view.*;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

final class BitmapBridge {
    static final int JPEG_QUALITY = 80;
    private final int ahead;
    private final int[] sides = new int[MediaStoreBridge.LEVELS[MediaStoreBridge.LEVELS.length-1]+1];
    private final long diskLimit;
    private final int cacheBytes;
    private volatile int epoch;
    private final ContentResolver resolver;
    private final File directory;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor pool;
    private final ThreadPoolExecutor writer;
    private final Map<String,Job> jobs = new HashMap<>();
    final boolean constrained;
    private int viewport;
    private int zoomGeneration;
    private volatile boolean flinging;
    private int[] order = new int[0];
    private long diskBytes = -1;
    private volatile boolean closed;
    private final LruCache<String,Bitmap> memory;

    private final boolean ownsMemory;
    private final String temporaryName = "pending-"+UUID.randomUUID();

    BitmapBridge(Context context, BitmapBridge parent) {
        ownsMemory = parent==null;
        Runtime runtime = Runtime.getRuntime();
        android.app.ActivityManager manager = context.getSystemService(android.app.ActivityManager.class);
        int[] p = {(int)(runtime.maxMemory() >> 20), runtime.availableProcessors(),
            manager.isLowRamDevice() ? 1 : 0, context.getResources().getDisplayMetrics().widthPixels, 0, 0, 0};
        if (!MediaPlan.budget(p)) throw new IllegalStateException("Invalid cache profile");
        cacheBytes = p[0] << 20;
        int width=context.getResources().getDisplayMetrics().widthPixels;
        for (int columns:MediaStoreBridge.LEVELS)
            sides[columns]=columns==MediaStoreBridge.COLUMNS ? p[2] : MediaPlan.previewSide(width,columns);
        sides[MediaStoreBridge.FOLDER_COLUMNS]=p[3];
        ahead = p[4];
        constrained = ahead<=4;
        diskLimit = (long)p[5] << 20;
        pool = new ThreadPoolExecutor(p[1],p[1],10,TimeUnit.SECONDS,new PriorityBlockingQueue<>());
        pool.allowCoreThreadTimeOut(true);
        writer = new ThreadPoolExecutor(1,1,10,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(p[6]),new ThreadPoolExecutor.DiscardPolicy());
        writer.allowCoreThreadTimeOut(true);
        memory = ownsMemory ? new LruCache<String,Bitmap>(cacheBytes) {
            protected int sizeOf(String key,Bitmap b) { return b.getAllocationByteCount(); }
        } : parent.memory;
        resolver = context.getContentResolver();
        directory = new File(context.getCacheDir(),"previews");
        // Defer the directory scan until the first cache miss writes a file.
    }

    Bitmap cached(Item item) { return memory.get(item.key); }

    // Zoom is speculative. Don't prune the visible list's outstanding reads.
    void warmZoom(List<Row> lines, MediaStoreBridge grid) {
        if (closed) return;
        zoomGeneration++;
        for (Row line:lines) {
            for (Item item:line.items) {
                if (memory.get(item.key)!=null) continue;
                Job job = jobs.get(item.key);
                if (job==null) {
                    job = new Job(item);
                    job.zoomOnly = true;
                    jobs.put(item.key,job);
                    schedule(job,1);
                }
                job.zoomGrid = grid;
                job.zoomGeneration = zoomGeneration;
            }
        }
        // A pinch can cross several stops before a decoder finishes the first.
        // Preserve visible requests and any work shared with the new stop.
        Iterator<Job> pending = jobs.values().iterator();
        while (pending.hasNext()) {
            Job job = pending.next();
            if (job.zoomGeneration == zoomGeneration) continue;
            job.zoomGrid = null;
            if (!job.zoomOnly) continue;
            pending.remove();
            if (!pool.remove(job)) job.cancel.cancel();
        }
    }

    void bind(Tile tile, Item item) {
        Bitmap cached = memory.get(item.key);
        if (cached == null) tile.pending(); else tile.display(cached);
        if (cached == null && !closed) {
            Job job = jobs.computeIfAbsent(item.key,k -> new Job(item));
            job.zoomOnly = false;
            job.targets.add(tile);
            // Let the newest tile jump ahead of the previous viewport's backlog.
            int priority = item.index==0 && !item.cover ? -1 : 0;
            if (!job.scheduled || job.rank>priority && pool.remove(job)) schedule(job,priority);
        }
    }

    void detach(Tile tile) {
        if (tile.current == null) return;
        Job job = jobs.get(tile.current.key);
        if (job != null) job.targets.remove(tile);
    }

    private void schedule(Job job, int rank) {
        job.rank = rank;
        job.scheduled = true;
        pool.execute(job);
    }

    void fling(boolean active) {
        flinging=active;
    }

    void prefetch(List<Row> rows,int first,int count,boolean forward) {
        if (closed) return;
        // Reuse the largest visible window even as partial rows enter and leave.
        if (order.length < count + ahead) order = new int[count + ahead];
        int used = MediaPlan.previews(order, first, count, rows.size(), forward, ahead, flinging);
        viewport++;
        // Stamp outstanding reads in a single pass, without rebuilding a set of keys.
        for (int i=0;i<used;i++) {
            List<Item> items=rows.get(order[i]).items;
            for (int j=0;j<items.size();j++) {
                Item item=items.get(j);
                Job job=jobs.get(item.key);
                if (job==null) {
                    if (memory.get(item.key)!=null) continue;
                    job=new Job(item);
                    jobs.put(item.key,job);
                    schedule(job, i < count ? 0 : i-count+1);
                }
                job.viewport=viewport;
                job.zoomOnly=false;
            }
        }
        Iterator<Job> iterator = jobs.values().iterator();
        while (iterator.hasNext()) {
            Job job = iterator.next();
            if (job.viewport!=viewport) {
                iterator.remove();
                if (!pool.remove(job)) job.cancel.cancel();
            }
        }
    }

    void warmCovers(MediaIndex cards) {
        // Do not evict queued work for the visible Photos viewport.
        int left = Math.min(ahead,6);
        for (int row=cards.first; row<cards.size()-1 && left>0; row++) {
            for (Item item:cards.get(row).items) {
                if (memory.get(item.key)!=null || jobs.containsKey(item.key)) continue;
                Job job = new Job(item);
                jobs.put(item.key,job);
                schedule(job,ahead+1);
                if (--left==0) break;
            }
        }
    }

    private final class Job implements Runnable, Comparable<Job> {
        final CancellationSignal cancel = new CancellationSignal();
        final int version = epoch;
        int rank, viewport;
        public int compareTo(Job other) { return Integer.compare(rank,other.rank); }
        final Item item;
        final Set<Tile> targets = new HashSet<>();
        MediaStoreBridge zoomGrid;
        int zoomGeneration;
        boolean zoomOnly;
        boolean scheduled;
        int retries;
        Job(Item item) { this.item=item; }
        public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            Bitmap bitmap = read(this);
            if (cancel.isCanceled()) return;
            main.post(() -> {
                if (closed || jobs.get(item.key) != this) return;
                // A freshly published file can precede a usable thumbnail.
                // Retry only visible tiles without sleeping a decoder thread.
                if (bitmap == null && retries<2 && !targets.isEmpty()) {
                    int delay = retries++==0 ? 60 : 180;
                    main.postDelayed(() -> {
                        if (closed || jobs.get(item.key) != this) return;
                        if (targets.isEmpty()) jobs.remove(item.key);
                        else schedule(this, rank);
                    }, delay);
                    return;
                }
                jobs.remove(item.key);
                if (bitmap != null) memory.put(item.key,bitmap);
                if (zoomGrid!=null && bitmap!=null) zoomGrid.postInvalidateOnAnimation();
                for (Tile tile : targets) {
                    if (tile.current != null && tile.current.key.equals(item.key)) tile.display(bitmap);
                }
            });
        }
    }

    // Scratch objects belong to one decoder thread. Never reuse displayed pixels.
    static final class Decoder {
        final BitmapFactory.Options options = new BitmapFactory.Options();
        final Rect crop = new Rect(), bounds = new Rect();
        final Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);

        void quality(boolean detailed) {
            options.inPreferredConfig = detailed ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
        }

        Bitmap square(Bitmap source,int side) {
            int w=source.getWidth(), h=source.getHeight();
            if (w==side && h==side && source.getConfig()==options.inPreferredConfig) return source;
            try {
                int edge = Math.min(w,h);
                crop.set((w-edge)/2,(h-edge)/2,(w-edge)/2+edge,(h-edge)/2+edge);
                bounds.set(0,0,side,side);
                Bitmap target = Bitmap.createBitmap(side,side,options.inPreferredConfig);
                new Canvas(target).drawBitmap(source,crop,bounds,filter);
                return target;
            } finally {
                source.recycle();
            }
        }
    }

    private static final ThreadLocal<Decoder> decoders = ThreadLocal.withInitial(Decoder::new);

    // Decode the original at a bounded size for readable text. Videos and
    // grids with five or more columns use the cancellable provider path, as do unavailable originals.
    static Bitmap detail(ImageDecoder.Source input,int side,CancellationSignal cancel) throws IOException {
        return ImageDecoder.decodeBitmap(input,(decoder,info,source) -> {
            if (cancel.isCanceled()) throw new OperationCanceledException();
            int[] size={info.getSize().getWidth(),info.getSize().getHeight(),side};
            if (!MediaPlan.cropSize(size)) throw new IllegalArgumentException("Invalid preview dimensions");
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetSize(size[0],size[1]);
        });
    }

    private Bitmap load(Item item,int side,CancellationSignal cancel) throws IOException {
        if (!item.video && item.columns<MediaStoreBridge.COLUMNS) {
            try {
                return detail(ImageDecoder.createSource(resolver,item.uri),side,cancel);
            } catch (IOException | RuntimeException unavailable) {
                if (cancel.isCanceled()) throw unavailable;
            }
        }
        return resolver.loadThumbnail(item.uri,new Size(side,side),cancel);
    }

    private Bitmap read(Job job) {
        Item item=job.item;
        CancellationSignal cancel=job.cancel;
        if (cancel.isCanceled()) return null;
        int side = sides[item.columns];
        File file = new File(directory,item.key.replace('/','_').replace(':','_')+"_q80_"+side+".jpg");
        try {
            Decoder decoder = decoders.get();
            decoder.quality(item.columns<=MediaStoreBridge.COLUMNS);
            if (file.isFile()) {
                Bitmap cached = BitmapFactory.decodeFile(file.getPath(), decoder.options);
                if (cached != null) return cached;
            }
            if (cancel.isCanceled()) return null;
            Bitmap source = load(item,side,cancel);
            if (cancel.isCanceled()) {
                source.recycle();
                return null;
            }
            Bitmap square = decoder.square(source,side);
            // On slow devices keep speculative results in memory without JPEG writes.
            if (!closed && !flinging && !cancel.isCanceled() && (!constrained || job.rank<=0))
                writer.execute(new Save(file,square,job.version));
            return square;
        } catch (Exception unavailable) { return null; }
    }

    private final class Save implements Runnable {
        final File file;
        final Bitmap bitmap;
        final int version;
        Save(File file, Bitmap bitmap, int version) {
            this.file = file;
            this.bitmap = bitmap;
            this.version = version;
        }
        public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            if (version == epoch) save(file,bitmap);
        }
    }

    private void save(File file,Bitmap bitmap) {
        if (closed || (!directory.isDirectory() && !directory.mkdirs())) return;
        File temp = new File(directory,temporaryName);
        try (OutputStream stream = new BufferedOutputStream(new FileOutputStream(temp))) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG,JPEG_QUALITY,stream)) return;
        } catch (IOException ignored) { return; }
        long previous = file.length();
        if (!temp.renameTo(file)) return;
        if (diskBytes >= 0) diskBytes += file.length() - previous;
        if (diskBytes < 0 || diskBytes > diskLimit) trim();
    }

    private void trim() {
        File[] entries = directory.listFiles();
        if (entries == null) return;
        diskBytes = 0;
        long[] sizes = new long[entries.length];
        for (int i=0;i<entries.length;i++) {
            sizes[i] = entries[i].length();
            diskBytes += sizes[i];
        }
        if (diskBytes <= diskLimit) return;
        TreeMap<Long,List<Integer>> ages = new TreeMap<>();
        for (int i=0;i<entries.length;i++) {
            if (entries[i].getName().startsWith("pending-")) continue;
            ages.computeIfAbsent(entries[i].lastModified(), k -> new ArrayList<>(1)).add(i);
        }
        long target = diskLimit * MediaPlan.retention(-1) / 8;
        for (List<Integer> files:ages.values()) for (int i:files) {
            if (closed || diskBytes <= target) return;
            if (entries[i].delete()) diskBytes -= sizes[i];
        }
    }

    void trimMemory(int level) {
        memory.trimToSize(cacheBytes / 8 * MediaPlan.retention(level));
        writer.getQueue().removeIf(task -> task instanceof Save);
    }

    void resetWindow() {
        pool.getQueue().clear();
        for (Job job : jobs.values()) job.cancel.cancel();
        jobs.clear();
    }

    void clear() {
        epoch++;
        resetWindow();
        writer.getQueue().clear();
        memory.evictAll();
        writer.execute(() -> {
            diskBytes = -1;
            File[] files = directory.listFiles();
            if (files != null) for (File file:files) file.delete();
        });
    }

    void close() {
        closed=true;
        resetWindow();
        pool.shutdownNow();
        writer.shutdownNow();
        if (ownsMemory) memory.evictAll();
    }
}

// The live folder expands above a stationary overview. On return the old
// folder must be held independently while ListView restores the overview.
final class FolderTransition implements ViewTreeObserver.OnPreDrawListener {
    private final ViewGroup host;
    private final View screen;
    private final boolean opening;
    private final float[] frame = new float[34];
    private final Rect bounds = new Rect();
    private final ValueAnimator clock = ValueAnimator.ofFloat(0,1);
    private ImageView still;
    private View surface;
    private Supplier<View> destination;
    private BooleanSupplier loading;
    private long waitUntil;
    private ViewOutlineProvider originalOutline;
    private boolean originalClip;

    FolderTransition(ViewGroup host, View screen, boolean opening) {
        this.host = host;
        this.screen = screen;
        this.opening = opening;
    }

    void start(View cover, Supplier<View> destination, BooleanSupplier loading) {
        this.loading = loading;
        this.destination = destination;
        int w = screen.getWidth(), h = screen.getHeight();
        frame[0] = w;
        frame[1] = h;
        frame[2] = screen.getResources().getDisplayMetrics().density;
        if (opening) locate(cover);
        // Only the outgoing page is rasterized, once per navigation.
        float scale = Math.min(1f, 1600f / Math.max(w,h));
        Bitmap bitmap = Bitmap.createBitmap(Math.round(w*scale),Math.round(h*scale),Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale,scale);
        screen.draw(canvas);
        still = new ImageView(screen.getContext());
        still.setImageBitmap(bitmap);
        still.setScaleType(ImageView.ScaleType.FIT_XY);
        still.setClickable(true);
        surface = opening ? screen : still;
        originalOutline = surface.getOutlineProvider();
        originalClip = surface.getClipToOutline();
        host.addView(still,new ViewGroup.LayoutParams(-1,-1));
        waitUntil = android.os.SystemClock.uptimeMillis() + (opening ? 110 : 350);
        host.getViewTreeObserver().addOnPreDrawListener(this);
    }

    private void locate(View cover) {
        int[] xy = new int[2], origin = new int[2];
        screen.getLocationOnScreen(origin);
        cover.getLocationOnScreen(xy);
        frame[17] = xy[0]-origin[0]+cover.getWidth()/2f;
        frame[18] = xy[1]-origin[1]+cover.getHeight()/2f;
        frame[19] = cover.getWidth();
    }

    @Override public boolean onPreDraw() {
        // Keep the old page visible while the new adapter binds its first rows.
        if (loading.getAsBoolean() && android.os.SystemClock.uptimeMillis() < waitUntil) {
            host.postInvalidateOnAnimation();
            return true;
        }
        if (opening) screen.bringToFront();
        host.getViewTreeObserver().removeOnPreDrawListener(this);
        if (!opening) {
            View cover = destination.get();
            if (cover == null) { finish(); return true; }
            locate(cover);
        }
        destination = null;
        surface.setOutlineProvider(new ViewOutlineProvider() {
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(bounds,11*frame[2]*(1-frame[11])/frame[24]);
            }
        });
        surface.setClipToOutline(true);
        apply(0);
        clock.setDuration(Math.round(frame[33]));
        clock.setInterpolator(new PathInterpolator(0.32f,0.04f,0.25f,1f));
        clock.addUpdateListener(a -> apply((float)a.getAnimatedValue()));
        clock.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) { finish(); }
        });
        clock.start();
        return true;
    }

    private void apply(float t) {
        frame[11] = opening ? t : 1-t;
        MediaPlan.motion(frame,6);
        int x = Math.round(frame[28]), y = Math.round(frame[29]);
        bounds.set(x,y,(int)frame[0]-x,(int)frame[1]-y);
        surface.setScaleX(frame[24]);
        surface.setScaleY(frame[24]);
        surface.setTranslationX(frame[22]);
        surface.setTranslationY(frame[23]);
        surface.invalidateOutline();
    }

    void finish() {
        if (still == null) return;
        if (host.getViewTreeObserver().isAlive()) host.getViewTreeObserver().removeOnPreDrawListener(this);
        clock.removeAllListeners();
        clock.cancel();
        surface.setOutlineProvider(originalOutline);
        surface.setClipToOutline(originalClip);
        surface.setScaleX(1);
        surface.setScaleY(1);
        surface.setTranslationX(0);
        surface.setTranslationY(0);
        host.removeView(still);
        still.setImageDrawable(null);
        still = null;
        destination = null;
        loading = null;
    }
}
