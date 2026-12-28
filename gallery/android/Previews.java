package dev.bloodnative.tour;

import android.content.*;
import android.graphics.*;
import android.os.*;
import android.util.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import dev.bloodnative.tour.GalleryGrid.*;

final class Previews {
    private static final int SIDE = 192;
    private final ContentResolver resolver;
    private final File directory;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor pool = (ThreadPoolExecutor)Executors.newFixedThreadPool(4);
    private final ExecutorService writer = new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(48),new ThreadPoolExecutor.DiscardPolicy());
    private final Map<String,Job> jobs = new HashMap<>();
    private final Set<String> near = new HashSet<>();
    private int writes;
    private volatile boolean closed;
    private final LruCache<String,Bitmap> memory = new LruCache<String,Bitmap>(
        (int)Math.min(80L<<20,Runtime.getRuntime().maxMemory()/4)) {
        protected int sizeOf(String key,Bitmap b) { return b.getAllocationByteCount(); }
    };

    Previews(Context context) {
        resolver = context.getContentResolver();
        directory = new File(context.getCacheDir(),"previews");
        writer.execute(this::trim);
    }

    void bind(Tile tile, Item item) {
        Bitmap cached = memory.get(item.key);
        if (cached == null) tile.pending(); else tile.display(cached);
        if (cached == null && !closed) {
            Job job = jobs.computeIfAbsent(item.key,k -> new Job(item));
            job.targets.add(tile);
            if (!job.scheduled) schedule(job);
        }
    }

    void detach(Tile tile) {
        if (tile.current == null) return;
        Job job = jobs.get(tile.current.key);
        if (job != null) job.targets.remove(tile);
    }

    private void schedule(Job job) {
        job.scheduled = true;
        pool.execute(job);
    }

    void prefetch(List<Row> rows,int first,int count,boolean forward) {
        if (closed) return;
        near.clear();
        int start = Math.max(0,first-(forward ? 3 : 9));
        int end = Math.min(rows.size(),first+count+(forward ? 9 : 3));
        for (int i=start;i<end;i++) for (Item item : rows.get(i).items) near.add(item.key);
        // Drop stale queued reads before scheduling the new viewport.
        Iterator<Job> iterator = jobs.values().iterator();
        while (iterator.hasNext()) {
            Job job = iterator.next();
            if (!near.contains(job.item.key) && pool.remove(job)) iterator.remove();
        }
        for (int i=start;i<end;i++) for (Item item : rows.get(i).items) {
            if (memory.get(item.key)==null && !jobs.containsKey(item.key)) {
                Job job = new Job(item);
                jobs.put(item.key,job);
                schedule(job);
            }
        }
    }

    private final class Job implements Runnable {
        final Item item;
        final Set<Tile> targets = new HashSet<>();
        boolean scheduled;
        Job(Item item) { this.item=item; }
        public void run() {
            Bitmap bitmap = read(item);
            main.post(() -> {
                if (closed || !jobs.remove(item.key,this)) return;
                if (bitmap != null) memory.put(item.key,bitmap);
                for (Tile tile : targets) {
                    if (tile.current != null && tile.current.key.equals(item.key)) tile.display(bitmap);
                }
            });
        }
    }

    private Bitmap read(Item item) {
        File file = new File(directory,item.key.replace('/','_').replace(':','_')+".jpg");
        try {
            if (file.isFile()) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap cached = BitmapFactory.decodeFile(file.getPath(), options);
                if (cached != null) return cached;
            }
            int side = item.cover ? 448 : SIDE;
            Bitmap source = resolver.loadThumbnail(item.uri,new Size(side,side),null);
            int w = source.getWidth(), h = source.getHeight();
            int edge = Math.min(w,h);
            Bitmap square = Bitmap.createBitmap(side,side,Bitmap.Config.RGB_565);
            new Canvas(square).drawBitmap(source,new Rect((w-edge)/2,(h-edge)/2,(w-edge)/2+edge,(h-edge)/2+edge),
                new Rect(0,0,side,side),new Paint(Paint.FILTER_BITMAP_FLAG));
            if (!closed) writer.execute(() -> save(file,square));
            return square;
        } catch (Exception unavailable) { return null; }
    }

    private void save(File file,Bitmap bitmap) {
        if (closed || (!directory.isDirectory() && !directory.mkdirs())) return;
        File temp = new File(directory,"pending");
        try (OutputStream stream = new BufferedOutputStream(new FileOutputStream(temp))) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG,85,stream)) return;
        } catch (IOException ignored) { return; }
        temp.renameTo(file);
        if (++writes % 128 == 0) trim();
    }

    private void trim() {
        File[] entries = directory.listFiles();
        if (entries == null) return;
        long bytes = 0;
        for (File f:entries) bytes+=f.length();
        if (bytes <= (128L<<20)) return;
        Arrays.sort(entries,Comparator.comparingLong(File::lastModified));
        for (File f:entries) {
            long size = f.length();
            if (f.delete()) bytes -= size;
            if (bytes <= (110L<<20)) break;
        }
    }

    void clear() {
        jobs.clear();
        pool.getQueue().clear();
        memory.evictAll();
        writer.execute(() -> {
            File[] files = directory.listFiles();
            if (files != null) for (File file:files) file.delete();
        });
    }

    void close() {
        closed=true;
        jobs.clear();
        pool.shutdownNow();
        writer.shutdownNow();
        memory.evictAll();
    }
}

