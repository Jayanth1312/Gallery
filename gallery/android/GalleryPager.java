package dev.bloodnative.tour;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;

// Retain each root ListView and its bound tiles. Blood still owns navigation,
// tab highlights, headers and filters. Only the two content surfaces slide.
final class GalleryPager extends FrameLayout {
    private final MediaStoreBridge photos, folders;
    private final float[] frame = new float[34];
    private final int slop;
    private final float density;
    private final ValueAnimator animator = ValueAnimator.ofFloat(0f,1f);
    private VelocityTracker velocity;
    private float downX, downY, origin, position, requested, releaseSpeed;
    private boolean blocked, tracking, dragging, waiting, nested, interrupted, cold;
    private int selected;
    private long deadline;
    MediaStoreBridge.StateListener listener;

    GalleryPager(Activity host) {
        super(host);
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(host).getScaledTouchSlop();
        photos = new MediaStoreBridge(host);
        folders = new MediaStoreBridge(host,photos);
        photos.folderPage = folders;
        photos.listener = (kind,page,path,count,loading) -> {
            if (listener!=null && (selected==0 || "photo_selection".equals(kind)))
                listener.onState(kind,page,path,count,loading);
        };
        folders.listener = (kind,page,path,count,loading) -> {
            if (listener!=null && selected==1) listener.onState(kind,page,path,count,loading);
        };
        addView(photos,-1,-1);
        addView(folders,-1,-1);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            frame[11] = a.getAnimatedFraction();
            MediaPlan.motion(frame,8);
            place(frame[11]>=1 ? frame[13] : frame[22]);
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { setLayers(false); }
            @Override public void onAnimationCancel(android.animation.Animator a) { if (!dragging) setLayers(false); }
        });
        place(0);
    }

    private void setLayers(boolean sliding) {
        int type = sliding ? LAYER_TYPE_HARDWARE : LAYER_TYPE_NONE;
        if (photos.getLayerType()!=type) photos.setLayerType(type,null);
        if (folders.getLayerType()!=type) folders.setLayerType(type,null);
    }

    MediaStoreBridge current() { return selected==0 ? photos : folders; }

    MediaStoreBridge select(int page,String path,boolean locked,int reset,int top,int command) {
        boolean inside = page>1 || (path!=null && !path.isEmpty());
        boolean slide = !nested && !inside;
        nested = inside;
        blocked = locked || nested;
        int next = page==0 ? 0 : 1;
        if (next!=selected) {
            current().savePosition();
            selected = next;
            current().activate(reset,top,command);
            if (slide) settle(next,releaseSpeed);
            else snap();
            releaseSpeed=0;
        } else if (inside && (waiting || animator.isStarted() || dragging)) snap();
        return current();
    }

    // A single normalized offset keeps the two edges together even on resize.
    private void place(float offset) {
        position=Math.max(0,Math.min(1,offset));
        float x=position*getWidth();
        photos.setTranslationX(-x);
        folders.setTranslationX(getWidth()-x);
        photos.setVisibility(position==1 ? INVISIBLE : VISIBLE);
        folders.setVisibility(position==0 ? INVISIBLE : VISIBLE);
    }

    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) {
        super.onSizeChanged(w,h,oldW,oldH);
        place(position);
    }

    private final Runnable awaitLayout = new Runnable() {
        public void run() {
            if (!waiting) return;
            if (!current().readyForSlide() && android.os.SystemClock.uptimeMillis()<deadline) {
                postOnAnimation(this);
                return;
            }
            waiting=false;
            animateTo(selected,0);
        }
    };

    private void settle(int target,float speed) {
        animator.cancel();
        removeCallbacks(awaitLayout);
        waiting=false;
        if (getWidth()==0 || !ValueAnimator.areAnimatorsEnabled() || position==target) {
            setLayers(false);
            place(target);
        } else if (target==selected && !current().readyForSlide() && (position==0 || position==1)) {
            // Only wait briefly for initial list layout, never for cover bitmaps.
            deadline=android.os.SystemClock.uptimeMillis()+120;
            waiting=true;
            postOnAnimation(awaitLayout);
        } else animateTo(target,speed);
    }

    private void animateTo(int target,float speed) {
        setLayers(true);
        frame[0]=getWidth();
        frame[1]=getHeight();
        frame[2]=density;
        frame[11]=0;
        frame[12]=position;
        frame[13]=target;
        frame[14]=speed;
        MediaPlan.motion(frame,8);
        animator.setDuration(Math.round(frame[33]));
        animator.start();
    }

    static boolean horizontal(int from,float dx,float dy) {
        return MediaPlan.horizontal(from,dx,dy);
    }

    static int destination(int from,float offset,float speed,float density) {
        return MediaPlan.destination(from,offset,speed,density,false);
    }

    private void beginDrag(MotionEvent e) {
        dragging=true;
        setLayers(true);
        requested=origin;
        velocity=VelocityTracker.obtain();
        velocity.addMovement(e);
        requestDisallowInterceptTouchEvent(true);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        int action=e.getActionMasked();
        if (action==MotionEvent.ACTION_DOWN) {
            clearTouch();
            if (waiting) return true;
            if (blocked || !current().canPage()) return false;
            downX=e.getX();
            downY=e.getY();
            origin=position;
            if (animator.isStarted()) {
                animator.cancel();
                interrupted=true;
                beginDrag(e);
                return true;
            }
            tracking=true;
            return false;
        }
        if (!tracking) return false;
        if (action!=MotionEvent.ACTION_MOVE || e.getPointerCount()!=1 || blocked || !current().canPage()) {
            tracking=false;
            return false;
        }
        float dx=e.getX()-downX, dy=e.getY()-downY;
        if (Math.abs(dx)<=slop && Math.abs(dy)<=slop) return false;
        tracking=false;
        if (!horizontal(selected,dx,dy)) return false;
        if (selected==0) photos.prepareFolderPage();
        cold=!(selected==0 ? folders : photos).readyForSlide();
        beginDrag(e);
        drag(e.getX());
        return true;
    }

    private void drag(float x) {
        requested=Math.max(0,Math.min(1,origin-(x-downX)/Math.max(1,getWidth())));
        if (cold) cold=!(selected==0 ? folders : photos).readyForSlide();
        if (!cold) place(requested);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!dragging) return true;
        velocity.addMovement(e);
        int action=e.getActionMasked();
        if (action==MotionEvent.ACTION_MOVE) drag(e.getX());
        if (action==MotionEvent.ACTION_CANCEL || action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_POINTER_DOWN) {
            velocity.computeCurrentVelocity(1000);
            float vx=velocity.getXVelocity();
            int next=selected;
            if (action==MotionEvent.ACTION_UP) {
                drag(e.getX());
                if (!interrupted) next=destination(selected,requested,vx,density);
                else if (Math.abs(e.getX()-downX)>slop)
                    next=MediaPlan.destination(selected,requested,vx,density,true);
            }
            clearTouch();
            releaseSpeed=-vx/Math.max(1,getWidth());
            if (next!=selected && listener!=null) {
                listener.onState("switch_tab",next,"",0,false);
                // If a simultaneous navigation won the event, restore its page.
                if (selected!=next && !animator.isStarted() && !waiting) {
                    releaseSpeed=0;
                    settle(selected,0);
                }
            } else {
                settle(selected,releaseSpeed);
                releaseSpeed=0;
            }
        }
        return true;
    }

    private void clearTouch() {
        if (velocity!=null) velocity.recycle();
        velocity=null;
        if (dragging) requestDisallowInterceptTouchEvent(false);
        tracking=dragging=interrupted=cold=false;
    }

    private void snap() {
        clearTouch();
        animator.cancel();
        removeCallbacks(awaitLayout);
        waiting=false;
        setLayers(false);
        place(selected);
    }

    void applyTheme() { photos.applyTheme(); folders.applyTheme(); }
    void savePosition() { current().savePosition(); }
    void refresh() { photos.refresh(); folders.refresh(); }
    void resumeScreen() { photos.resumeScreen(); folders.resumeScreen(); }
    void stopWatchingScreen() { snap(); photos.stopWatchingScreen(); folders.stopWatchingScreen(); }
    void trimMemory(int level) { photos.trimMemory(level); folders.trimMemory(level); }
    void close() { snap(); folders.close(); photos.close(); }
    void viewerResult(Intent data) { current().viewerResult(data); }
    boolean selectionResult(int request,int result,Intent data) {
        return current().selectionResult(request,result,data);
    }
}
