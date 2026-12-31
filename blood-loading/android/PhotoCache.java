package dev.bloodnative.tour;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.util.LruCache;
import java.util.function.BooleanSupplier;

final class PhotoCache extends LruCache<Uri, PhotoCache.FrameEntry> {
    static final class FrameEntry {
        final Bitmap bitmap;
        final boolean downsampled;
        final int viewW, viewH;
        FrameEntry(Bitmap bitmap, boolean downsampled, int viewW, int viewH) {
            this.bitmap = bitmap;
            this.downsampled = downsampled;
            this.viewW = viewW;
            this.viewH = viewH;
        }
    }
    static int photoBudget(long heapBytes,boolean constrained) {
        // Leave room for the visible photo, the next decode, the grid and video surfaces.
        return constrained ? (int)Math.max(1000000L,Math.min(3000000L,heapBytes/48)) : 8000000;
    }

    PhotoCache(long heapBytes, boolean constrained) {
        super(Math.max(1, sideBudget(heapBytes, constrained)));
    }

    private static int sideBudget(long heapBytes, boolean constrained) {
        return constrained
            ? (int)Math.min(12L*1024*1024, heapBytes/10)
            : (int)Math.min(36L*1024*1024, heapBytes/6);
    }

    @Override protected int sizeOf(Uri key, FrameEntry entry) {
        return entry.bitmap.getAllocationByteCount();
    }

    static boolean matchesViewport(FrameEntry entry, int w, int h) {
        return entry != null && Math.abs(entry.viewW - w) <= 8 && Math.abs(entry.viewH - h) <= 8;
    }

    static Bitmap decodeFitted(ContentResolver resolver, int pixelLimit, BooleanSupplier stale,
                               Uri target, int w, int h, float maxQuality,
                                android.os.CancellationSignal cancel, boolean[] downsampled) throws java.io.IOException {
        float quality = Math.min(maxQuality, (float)Math.sqrt(pixelLimit / ((double)w * h)));
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, target),
            (d, info, source) -> {
                if (stale.getAsBoolean() || (cancel != null && cancel.isCanceled()))
                    throw new java.util.concurrent.CancellationException();
                int[] size = {info.getSize().getWidth(), info.getSize().getHeight(),
                    Math.round(w * quality), Math.round(h * quality)};
                if (!MediaPlan.fit(size)) throw new IllegalArgumentException("Invalid image size");
                if (downsampled != null)
                    downsampled[0] = size[0] < info.getSize().getWidth() || size[1] < info.getSize().getHeight();
                d.setTargetSize(size[0], size[1]);
            });
    }

    void cacheFull(Uri key, Bitmap bitmap, boolean downsampled, int viewW, int viewH) {
        int bytes = bitmap.getAllocationByteCount();
        if (bytes > maxSize()) return;
        put(key, new FrameEntry(bitmap, downsampled, viewW, viewH));
    }

}
