package dev.bloodnative.tour;

import android.graphics.*;
import android.animation.*;
import android.view.*;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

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
    private float originalAlpha = 1f;

    static float corner(int width) { return width * 0.17f; }

    private final PathInterpolator ease = new PathInterpolator(0.18f,0.52f,0.24f,1f);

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
        originalAlpha = surface.getAlpha();
        // Start hidden on open so no sharp unclipped frame flashes before onPreDraw sets the rounded outline.
        if (opening) surface.setAlpha(0f);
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
        frame[20] = corner(cover.getWidth());
    }

    @Override public boolean onPreDraw() {
        // Keep the old page visible while the new adapter binds its first rows.
        if (loading.getAsBoolean() && android.os.SystemClock.uptimeMillis() < waitUntil) {
            host.postInvalidateOnAnimation();
            return true;
        }
        View cover = opening ? null : destination.get();
        // The saved folder row can be restored one layout after the adapter binds.
        if (!opening && cover == null && android.os.SystemClock.uptimeMillis() < waitUntil) {
            host.postInvalidateOnAnimation();
            return true;
        }
        if (opening) screen.bringToFront();
        host.getViewTreeObserver().removeOnPreDrawListener(this);
        if (!opening) {
            if (cover == null) { finish(); return true; }
            locate(cover);
        }
        destination = null;
        surface.setOutlineProvider(new ViewOutlineProvider() {
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(bounds,frame[30]);
            }
        });
        surface.setClipToOutline(true);
        apply(0);
        clock.setDuration(Math.round(frame[33]));
        clock.setInterpolator(new android.view.animation.LinearInterpolator());
        clock.addUpdateListener(a -> apply((float)a.getAnimatedValue()));
        clock.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator a) { finish(); }
        });
        clock.start();
        return true;
    }

    private void apply(float t) {
        float progress = ease.getInterpolation(t);
        frame[11] = opening ? progress : 1-progress;
        frame[12] = opening ? progress : 1-t;
        MediaPlan.motion(frame,6);
        int x = Math.round(frame[28]), y = Math.round(frame[29]);
        bounds.set(x,y,(int)frame[0]-x,(int)frame[1]-y);
        surface.setScaleX(frame[24]);
        surface.setScaleY(frame[24]);
        surface.setTranslationX(frame[22]);
        surface.setTranslationY(frame[23]);
        surface.setAlpha(frame[27]);
        surface.invalidateOutline();
    }

    void finish() {
        if (still == null) return;
        if (host.getViewTreeObserver().isAlive()) host.getViewTreeObserver().removeOnPreDrawListener(this);
        clock.removeAllListeners();
        clock.cancel();
        surface.setOutlineProvider(originalOutline);
        surface.setClipToOutline(originalClip);
        surface.setAlpha(originalAlpha);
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
