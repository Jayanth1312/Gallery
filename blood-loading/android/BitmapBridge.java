package dev.bloodnative.tour;

import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.util.*;
import java.io.*;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.*;
import dev.bloodnative.tour.MediaStoreBridge.*;

final class BitmapBridge {
    private final int jpegQuality;
    private final int ahead;
    private final int[] sides = new int[MediaStoreBridge.LEVELS[MediaStoreBridge.LEVELS.length-1]+1];
    private final long diskLimit;
    private final int cacheBytes;
    private volatile int epoch;
    private final ContentResolver resolver;
    private final File directory;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor pool;
    private final ThreadPoolExecutor diskPool;
    private final ThreadPoolExecutor writer;
    private final Map<String,Job> jobs = new HashMap<>();
    private final Map<String,WeakReference<Bitmap>> weak = new HashMap<>();
    private int weakAdds;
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
        android.app.ActivityManager.MemoryInfo memoryInfo = new android.app.ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memoryInfo);
        int[] p = {(int)(runtime.maxMemory() >> 20), runtime.availableProcessors(),
            manager.isLowRamDevice() ? 1 : 0, context.getResources().getDisplayMetrics().widthPixels, 0, 0, 0, (int)(memoryInfo.totalMem >> 20)};
        if (!MediaPlan.budget(p)) throw new IllegalStateException("Invalid cache profile");
        jpegQuality = p[7];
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
        // Separate fast disk-cache reads from heavy original decodes (Coil-style pipeline split)
        // so cached folder thumbnails never stall behind cold 12-50 MP ImageDecoder jobs.
        int diskWorkers = constrained ? 1 : 2;
        diskPool = new ThreadPoolExecutor(diskWorkers,diskWorkers,10,TimeUnit.SECONDS,new PriorityBlockingQueue<>());
        diskPool.allowCoreThreadTimeOut(true);
        writer = new ThreadPoolExecutor(1,1,10,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(p[6]),new ThreadPoolExecutor.DiscardPolicy());
        writer.allowCoreThreadTimeOut(true);
        memory = ownsMemory ? new LruCache<String,Bitmap>(cacheBytes) {
            protected int sizeOf(String key,Bitmap b) { return b.getAllocationByteCount(); }
            protected void entryRemoved(boolean evicted,String key,Bitmap oldValue,Bitmap newValue) {
                if (!evicted || oldValue==null || oldValue.isRecycled()) return;
                synchronized (weak) {
                    weak.put(key,new WeakReference<>(oldValue));
                    if (++weakAdds>=64) {
                        weakAdds=0;
                        weak.values().removeIf(ref -> ref.get()==null);
                    }
                }
            }
        } : parent.memory;
        resolver = context.getContentResolver();
        directory = new File(context.getCacheDir(),"previews");
        // Defer the directory scan until the first cache miss writes a file.
    }

    private Bitmap getMemory(String key) {
        Bitmap strong = memory.get(key);
        if (strong != null) return strong;
        if (!ownsMemory) return null;
        synchronized (weak) {
            WeakReference<Bitmap> ref = weak.get(key);
            if (ref == null) return null;
            Bitmap soft = ref.get();
            if (soft == null || soft.isRecycled()) {
                weak.remove(key);
                return null;
            }
            weak.remove(key);
            memory.put(key,soft);
            return soft;
        }
    }

    Bitmap cached(Item item) { return getMemory(item.key); }

    private void cancelJob(Job job) {
        if (job.onDisk ? !diskPool.remove(job) : !pool.remove(job)) job.cancel.cancel();
    }

    // Zoom is speculative. Don't prune the visible list's outstanding reads.
    void warmZoom(List<Row> lines, MediaStoreBridge grid) {
        if (closed) return;
        zoomGeneration++;
        for (Row line:lines) {
            for (Item item:line.items) {
                if (getMemory(item.key)!=null) continue;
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
            cancelJob(job);
        }
    }

    void bind(Tile tile, Item item) {
        Bitmap cached = getMemory(item.key);
        if (cached == null) tile.pending(); else tile.display(cached);
        if (cached == null && !closed) {
            Job job = jobs.computeIfAbsent(item.key,k -> new Job(item));
            job.zoomOnly = false;
            job.targets.add(tile);
            // Let the newest tile jump ahead of the previous viewport's backlog.
            int priority = item.index==0 && !item.cover ? -1 : 0;
            if (!job.scheduled || job.rank>priority && (job.onDisk ? diskPool.remove(job) : pool.remove(job))) schedule(job,priority);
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
        if (!job.diskDone) {
            job.onDisk = true;
            diskPool.execute(job);
        } else {
            job.onDisk = false;
            pool.execute(job);
        }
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
                    if (getMemory(item.key)!=null) continue;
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
                cancelJob(job);
            }
        }
    }

    void warmCovers(MediaIndex cards) {
        // Do not evict queued work for the visible Photos viewport.
        int left = Math.min(ahead,6);
        for (int row=cards.first; row<cards.size()-1 && left>0; row++) {
            for (Item item:cards.get(row).items) {
                if (getMemory(item.key)!=null || jobs.containsKey(item.key)) continue;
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
        volatile boolean diskDone;
        volatile boolean onDisk;
        int retries;
        Job(Item item) { this.item=item; }
        public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            if (cancel.isCanceled() || closed) return;
            if (!diskDone) {
                Bitmap hit = readDisk(this);
                if (cancel.isCanceled() || closed) return;
                if (hit != null) {
                    deliver(hit);
                    return;
                }
                diskDone = true;
                onDisk = false;
                try {
                    pool.execute(this);
                } catch (RejectedExecutionException ignored) {}
                return;
            }
            Bitmap bitmap = readOriginal(this);
            if (cancel.isCanceled()) return;
            deliver(bitmap);
        }

        private void deliver(Bitmap bitmap) {
            main.post(() -> {
                if (closed || jobs.get(item.key) != this) return;
                // A freshly published file can precede a usable thumbnail.
                // Retry only visible tiles without sleeping a decoder thread.
                if (bitmap == null && retries<2 && !targets.isEmpty()) {
                    int delay = retries++==0 ? 60 : 180;
                    main.postDelayed(() -> {
                        if (closed || jobs.get(item.key) != this) return;
                        if (targets.isEmpty()) jobs.remove(item.key);
                        else {
                            diskDone = false;
                            schedule(this, rank);
                        }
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
    // grids with more than five columns use the cancellable provider path, as do unavailable originals.
    static Bitmap detail(ImageDecoder.Source input,int side,CancellationSignal cancel) throws IOException {
        return ImageDecoder.decodeBitmap(input,(decoder,info,source) -> {
            if (cancel.isCanceled()) throw new OperationCanceledException();
            int[] size={info.getSize().getWidth(),info.getSize().getHeight(),side};
            if (!MediaPlan.cropSize(size)) throw new IllegalArgumentException("Invalid preview dimensions");
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetSize(size[0],size[1]);
        });
    }

    // Decode and center-crop in a single native pass when downsampling to a square tile.
    // Keeps detail() uncropped for ResourceChecks and callers that need full aspect ratio.
    static Bitmap detailSquare(ImageDecoder.Source input,int side,CancellationSignal cancel) throws IOException {
        return ImageDecoder.decodeBitmap(input,(decoder,info,source) -> {
            if (cancel.isCanceled()) throw new OperationCanceledException();
            int[] size={info.getSize().getWidth(),info.getSize().getHeight(),side};
            if (!MediaPlan.cropSize(size)) throw new IllegalArgumentException("Invalid preview dimensions");
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetSize(size[0],size[1]);
            int edge=Math.min(size[0],size[1]);
            if (size[0]!=size[1] && edge>=side) {
                int x=(size[0]-edge)/2, y=(size[1]-edge)/2;
                decoder.setCrop(new Rect(x,y,x+edge,y+edge));
            }
        });
    }

    // Let MediaStore reuse its video thumbnails. Opening a codec per visible
    // tile blocks the same small worker pool used for photo and folder loads.
    private Bitmap load(Item item,int side,CancellationSignal cancel) throws IOException {
        if (!item.video && item.columns<=MediaStoreBridge.COLUMNS) {
            try {
                return detailSquare(ImageDecoder.createSource(resolver,item.uri),side,cancel);
            } catch (IOException | RuntimeException unavailable) {
                if (cancel.isCanceled()) throw unavailable;
            }
        }
        return resolver.loadThumbnail(item.uri,new Size(side,side),cancel);
    }

    private File cacheFile(Item item,int side,boolean detailed) {
        // Existing uncropped posters remain valid. Never reuse the older square video keys.
        String suffix = (item.video ? "_vfull" : detailed ? "_d" : "_q") + jpegQuality + "_";
        return new File(directory,item.key.replace('/','_').replace(':','_')+suffix+side+".jpg");
    }

    private Bitmap readDisk(Job job) {
        Item item=job.item;
        if (job.cancel.isCanceled()) return null;
        int side = sides[item.columns];
        boolean detailed = item.columns<=MediaStoreBridge.COLUMNS;
        File file = cacheFile(item,side,detailed);
        if (!file.isFile()) return null;
        try {
            Decoder decoder = decoders.get();
            decoder.quality(detailed);
            return BitmapFactory.decodeFile(file.getPath(), decoder.options);
        } catch (Exception unavailable) { return null; }
    }

    private Bitmap readOriginal(Job job) {
        Item item=job.item;
        CancellationSignal cancel=job.cancel;
        if (cancel.isCanceled()) return null;
        int side = sides[item.columns];
        boolean detailed = item.columns<=MediaStoreBridge.COLUMNS;
        File file = cacheFile(item,side,detailed);
        try {
            Decoder decoder = decoders.get();
            decoder.quality(detailed);
            Bitmap source = load(item,side,cancel);
            if (cancel.isCanceled()) {
                source.recycle();
                return null;
            }
            // Keep the entire bounded video frame for FIT_CENTER in the viewer.
            // Grid and zoom apply the same centre crop at draw time.
            Bitmap preview = item.video ? source : decoder.square(source,side);
            // On slow devices keep speculative results in memory without JPEG writes.
            if (!closed && !flinging && !cancel.isCanceled() && (!constrained || job.rank<=0))
                writer.execute(new Save(file,preview,job.version));
            return preview;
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
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG,jpegQuality,stream)) return;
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
        diskPool.getQueue().clear();
        pool.getQueue().clear();
        for (Job job : jobs.values()) job.cancel.cancel();
        jobs.clear();
    }

    void clear() {
        epoch++;
        resetWindow();
        writer.getQueue().clear();
        memory.evictAll();
        synchronized (weak) { weak.clear(); }
        writer.execute(() -> {
            diskBytes = -1;
            File[] files = directory.listFiles();
            if (files != null) for (File file:files) file.delete();
        });
    }

    void close() {
        closed=true;
        resetWindow();
        diskPool.shutdownNow();
        pool.shutdownNow();
        writer.shutdownNow();
        if (ownsMemory) {
            memory.evictAll();
            synchronized (weak) { weak.clear(); }
        }
    }
}
