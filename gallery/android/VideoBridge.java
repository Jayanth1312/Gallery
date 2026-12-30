package dev.bloodnative.tour;

import android.app.Activity;
import android.animation.ValueAnimator;
import android.view.animation.PathInterpolator;
import android.content.Intent;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.lang.ref.WeakReference;
import java.util.concurrent.*;

// Android owns surfaces, touch recognition, codec and lifecycle. Blood decides
// paging, zoom, translation bounds and decode dimensions.
public final class VideoBridge extends Activity {
    private static WeakReference<MediaIndex> source = new WeakReference<>(null);
    private final ThreadPoolExecutor decoder = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
        new LinkedBlockingQueue<>());
    private final float[] transform = new float[13];
    private Playback playback;
    private ValueAnimator zoomMotion;
    private float focusX,focusY;
    private boolean pinching;
    private static WeakReference<MediaStoreBridge> origin = new WeakReference<>(null);
    private FrameLayout stage, overlay;
    boolean dark;
    private boolean opening;
    private WeakReference<MediaStoreBridge> parentGrid;
    MediaStoreBridge grid() { return parentGrid == null ? null : parentGrid.get(); }
    private View shade;
    private final int[] adjacent = {-1,-1};
    private final ImageView[] sides = new ImageView[2];
    private final android.util.LruCache<Uri,Bitmap> previews = new android.util.LruCache<>(3);
    private final ThreadPoolExecutor loader = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
        new LinkedBlockingQueue<>());
    private android.os.CancellationSignal sideReads;
    private boolean constrained;
    private int previewSide;
    private int pixelLimit;

    static int photoBudget(long heapBytes,boolean constrained) {
        // Leave room for the visible photo, the next decode, the grid and video surfaces.
        return constrained ? (int)Math.max(1000000L,Math.min(3000000L,heapBytes/48)) : 8000000;
    }

    private void cancelSides() {
        loader.getQueue().clear();
        if (sideReads!=null) sideReads.cancel();
        sideReads=null;
    }
    private VelocityTracker velocity;
    private ValueAnimator motion;
    private boolean closing;
    private static final int DRAG=0, RELEASE=1, CANCEL=2, SETTLE=3, DISMISS=4, RESET=5, INFO_RELEASE=7;
    // Shared layout documented in src/motion/transitions.blood. No per-frame array allocations.
    private final float[] frame = new float[34];
    private int slop;
    private float density;
    private final Rect clip = new Rect();
    private AndroidActions controls;
    private ImageView photo;
    private VideoView video;
    private ScaleGestureDetector pinch;
    private GestureDetector taps;
    private MediaIndex album;
    // Keep the immutable scan shared with the grid. Only copies made in this
    // viewer need additional entries while the grid refreshes asynchronously.
    private final android.util.SparseLongArray copies=new android.util.SparseLongArray();
    private long singleId;

    private int originalIndex(int logical) {
        int offset=0;
        while(offset<copies.size() && copies.keyAt(offset)<logical) offset++;
        return logical-offset;
    }
    private long idAt(int logical) {
        long copy=copies.get(logical);
        return copy!=0 ? copy : album==null ? singleId : album.id(originalIndex(logical));
    }
    private Uri uriAt(int logical) {
        long id=idAt(logical);
        return android.content.ContentUris.withAppendedId(id<0 ?
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI :
            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,Math.abs(id));
    }

    void showCopy(long id) {
        for(int i=copies.size()-1;i>=0 && copies.keyAt(i)>=index;i--){
            int key=copies.keyAt(i);
            long value=copies.valueAt(i);
            copies.removeAt(i);
            copies.put(key+1,value);
        }
        copies.put(index,id);
        uri=uriAt(index);
        movie=id<0;
        position=0;
        getIntent().setData(uri).putExtra("video",movie);
        // bind() publishes a new token, dismissing the editor in this window.
        show(null);
        dateChanged();
    }

    private Uri uri;
    private int index, position;
    private volatile int generation;
    private boolean movie, resumed, multi;
    private float startX, startY, lastX, lastY;

    static void open(Activity activity, MediaStoreBridge grid, MediaIndex media, int index, boolean trash) {
        if (index < 0 || index >= media.count) return;
        origin = new WeakReference<>(grid);
        source = new WeakReference<>(media);
        activity.startActivityForResult(new Intent(activity, VideoBridge.class).setData(media.uri(index))
            .putExtra("trash",trash).putExtra("index",index).putExtra("video",media.id(index)<0),MediaStoreBridge.VIEWER);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Runtime runtime=Runtime.getRuntime();
        constrained=getSystemService(android.app.ActivityManager.class).isLowRamDevice()
            || runtime.maxMemory()<=192L*1024*1024 || runtime.availableProcessors()<=4;
        previewSide=constrained ? 512 : 960;
        pixelLimit=photoBudget(runtime.maxMemory(),constrained);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        dark = (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            getWindow().setAttributes(attrs);
        }
        uri = state == null ? getIntent().getData() : Uri.parse(state.getString("uri",""));
        if (uri == null || uri.equals(Uri.EMPTY)) { finish(); return; }
        index = state == null ? getIntent().getIntExtra("index",-1) : state.getInt("index");
        movie = state == null ? getIntent().getBooleanExtra("video",false) : state.getBoolean("video");
        position = state == null ? 0 : state.getInt("position");
        parentGrid = index<0 ? null : origin;
        album = index<0 ? null : source.get();
        if(state!=null){
            long[] changes=state.getLongArray("viewerCopies");
            if(changes!=null)for(int i=0;i<changes.length;i+=2)copies.append((int)changes[i],changes[i+1]);
            singleId=state.getLong("singleId");
            if(singleId!=0)album=null;
        }
        long current=android.content.ContentUris.parseId(uri)*(movie?-1L:1L);
        int base=originalIndex(index);
        if(index<0 || (album==null && singleId==0) || base<0 ||
                base>=(album==null?1:album.count) || idAt(index)!=current){
            album=null;
            index=0;
            singleId=current;
            copies.clear();
        }
        FrameLayout root = new FrameLayout(this);
        stage = new FrameLayout(this);
        controls = new AndroidActions(this,getIntent().getBooleanExtra("trash",false),state);
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(this).getScaledTouchSlop();
        shade = new View(this);
        shade.setBackgroundColor(dark ? Color.BLACK : 0xfff5f6f8);
        root.addView(shade);
        for (int i=0; i<2; i++) {
            sides[i] = new ImageView(this);
            sides[i].setScaleType(ImageView.ScaleType.FIT_CENTER);
            sides[i].setVisibility(View.INVISIBLE);
            root.addView(sides[i]);
        }
        root.addView(stage);
        // Full-window siblings. Drag opacity belongs to the wrapper, tap
        // visibility to the controls. Neither operation changes stage bounds.
        overlay = new FrameLayout(this);
        overlay.addView(controls);
        root.addView(overlay);
        opening = state == null && !movie && grid() != null && grid().thumbnail(uri) != null
            && ValueAnimator.areAnimatorsEnabled();
        if (opening) {
            shade.setAlpha(0f);
            stage.setAlpha(0f);
            overlay.setAlpha(0f);
            // A slow provider must not leave an unresponsive transparent window.
            stage.postDelayed(this::finishOpeningIfWaiting, 300);
        }
        setContentView(root);
        systemBars();
        pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                focusX=d.getFocusX();
                focusY=d.getFocusY();
                pinching=true;
                hideForZoom();
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                float x=d.getFocusX(), y=d.getFocusY();
                zoom(d.getScaleFactor(),focusX,focusY,x-focusX,y-focusY,true,false);
                focusX=x;
                focusY=y;
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        taps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (!controls.infoVisible() && !multi && !closing && motion == null && frame[10] == 0) controls.toggle();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (controls.infoVisible()) return true;
                if (transform[0]<=1) hideForZoom();
                zoom(transform[0]>1 ? 0 : 2.5f,e.getX(),e.getY(),0,0,false,true);
                return true;
            }
        });
        root.setOnTouchListener((v,e) -> touch(e));
        show(state);
    }

    private boolean draggingInfo, beganWithInfo;
    private float infoStart;

    boolean touch(MotionEvent e) {
        if (closing || editing || inAlbum()) return true;
        if (opening) {
            if (motion != null) motion.end();
            else finishOpeningIfWaiting();
        }
        int action = e.getActionMasked();
        boolean resumeDrag = motion != null && action == MotionEvent.ACTION_DOWN;
        if (resumeDrag) {
            motion.removeAllListeners();
            motion.cancel();
            motion = null;
        } else if (motion != null) return true;
        float x = e.getX(), y = e.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            if (zoomMotion!=null) zoomMotion.cancel();
            pinching=false;
            startX = lastX = x;
            startY = lastY = y;
            multi = false;
            beganWithInfo = controls.infoVisible();
            draggingInfo = false;
            if (resumeDrag) {
                startX -= stage.getTranslationX();
                startY -= stage.getTranslationY();
            } else frame[10] = 0;
            if (velocity != null) velocity.recycle();
            velocity = VelocityTracker.obtain();
        }
        if (velocity == null) return true;
        velocity.addMovement(e);
        if (e.getPointerCount() > 1) {
            multi = true;
            if (!draggingInfo && !beganWithInfo && frame[10] != 0) resetDrag();
        }
        if (!beganWithInfo) {
            pinch.onTouchEvent(e);
            taps.onTouchEvent(e);
        }
        frame[6] = x-startX;
        frame[7] = y-startY;
        if (multi && action==MotionEvent.ACTION_POINTER_UP && e.getPointerCount()==2) {
            int remaining=1-e.getActionIndex();
            x=e.getX(remaining);
            y=e.getY(remaining);
        }
        if (action==MotionEvent.ACTION_MOVE && e.getPointerCount()==1 && (!multi || pinching)) {
            if (!beganWithInfo && (transform[0]>1 || pinching)) {
                if (zoomMotion!=null && zoomMotion.isRunning()) zoomMotion.cancel();
                zoom(1,x,y,x-lastX,y-lastY,true,false);
            }
            else if (plan(DRAG,0)) {
                if (frame[10] == 2 && (beganWithInfo || frame[7] < -slop) && !draggingInfo) {
                    resetDrag();
                    frame[10] = 2;
                    draggingInfo = true;
                    infoStart = controls.infoProgress();
                    controls.beginInfoDrag();
                }
                if (draggingInfo) controls.dragInfo(infoStart,frame[7]);
                else if (!beganWithInfo) renderFrame();
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (!beganWithInfo && (pinching || transform[0]!=1) && (zoomMotion==null || !zoomMotion.isRunning()))
                zoom(1,stage.getWidth()/2f,stage.getHeight()/2f,0,0,false,true);
            velocity.computeCurrentVelocity(1000);
            frame[8] = velocity.getXVelocity();
            frame[9] = velocity.getYVelocity();
            if (draggingInfo || beganWithInfo) {
                boolean cancel = multi || action == MotionEvent.ACTION_CANCEL;
                if (draggingInfo) {
                    plan(INFO_RELEASE,controls.infoProgress());
                    controls.settleInfo(cancel ? beganWithInfo : frame[32] == 1,cancel ? 0 : frame[9]);
                } else if (!cancel && frame[10] == 0) controls.settleInfo(false);
                frame[10] = 0;
            } else if (frame[10] != 0 && plan(action == MotionEvent.ACTION_UP && !multi ? RELEASE : CANCEL,0)) {
                int direction = (int)frame[32];
                if (direction == 2) onBackPressed();
                else settlePage(direction);
            }
            velocity.recycle();
            velocity = null;
        }
        lastX = x;
        lastY = y;
        return true;
    }

    private boolean plan(int op, float progress) {
        frame[0] = stage.getWidth();
        frame[1] = stage.getHeight();
        frame[2] = density;
        frame[3] = slop;
        frame[4] = adjacent[0] >= 0 ? 1 : 0;
        frame[5] = adjacent[1] >= 0 ? 1 : 0;
        frame[11] = progress;
        return MediaPlan.motion(frame,op);
    }

    private void renderFrame() {
        stage.setTranslationX(frame[22]);
        stage.setTranslationY(frame[23]);
        stage.setScaleX(frame[24]);
        stage.setScaleY(frame[24]);
        shade.setAlpha(frame[25]);
        overlay.setAlpha(frame[26]);
        stage.setAlpha(frame[27]);
        if (closing || opening) {
            int x = Math.round(frame[28]), y = Math.round(frame[29]);
            clip.set(x,y,stage.getWidth()-x,stage.getHeight()-y);
            stage.setClipBounds(clip);
        }
        for (int i=0; i<2; i++) {
            sides[i].setTranslationX(frame[30+i]);
            boolean visible = !closing && this.frame[10] == 1 && (i == 0 ? frame[22] > 0 : frame[22] < 0);
            sides[i].setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private interface FrameUpdate { void accept(float progress); }

    private void animate(long duration, FrameUpdate frame, Runnable end) {
        motion = ValueAnimator.ofFloat(0,1);
        motion.setDuration(duration);
        // Horizontal interpolation already includes release velocity in Blood.
        motion.setInterpolator(!closing && this.frame[10] == 1
            ? new android.view.animation.LinearInterpolator() : new PathInterpolator(0.25f,0.5f,0.45f,1f));
        motion.addUpdateListener(a -> frame.accept(a.getAnimatedFraction()));
        motion.addListener(new android.animation.AnimatorListenerAdapter() {
            public void onAnimationEnd(android.animation.Animator a) {
                motion = null;
                end.run();
            }
        });
        motion.start();
    }

    private void settlePage(int direction) {
        animate(Math.round(frame[33]), t -> {
            if (plan(SETTLE,t)) renderFrame();
        }, () -> {
            resetDrag();
            if (direction == 0) return;
            index = adjacent[direction < 0 ? 0 : 1];
            uri = uriAt(index);
            movie = idAt(index)<0;
            position = 0;
            show(null);
            MediaStoreBridge grid = grid();
            if (grid != null) grid.reveal(uri,album,copies.get(index)==0 ? originalIndex(index) : -1);
        });
    }

    boolean canShowInfo() { return !opening && !closing && motion == null && velocity == null; }

    float infoTravel(float panelTop) {
        float height = stage.getHeight();
        float fitted = video != null ? video.getHeight() : transform[11];
        if (fitted <= 0 || transform[0] > 1) fitted = height;
        // Align the fitted image bottom to Info, centring very short media.
        return (height-panelTop+Math.max(0,fitted-panelTop))/2;
    }

    void liftMedia(float progress, float panelTop) {
        syncPlayback();
        stage.setTranslationY(-progress*infoTravel(panelTop));
    }

    void dateChanged() {
        if (grid()!=null) grid().dateChanged();
        if (folderGrid!=null) folderGrid.dateChanged();
    }

    private void resetDrag() {
        if (plan(RESET,0)) renderFrame();
    }

    private void setTileTarget(Rect target) {
        int[] xy = new int[2];
        shade.getLocationOnScreen(xy);
        frame[12] = stage.getTranslationX();
        frame[13] = stage.getTranslationY();
        frame[14] = stage.getScaleX();
        frame[15] = shade.getAlpha();
        frame[16] = overlay.getAlpha();
        frame[17] = target == null ? 0 : target.exactCenterX()-xy[0];
        frame[18] = target == null ? 0 : target.exactCenterY()-xy[1];
        frame[19] = target == null ? 0 : target.width();
        frame[20] = transform[10];
        frame[21] = transform[11];
        if (video != null) {
            frame[20] = video.getWidth();
            frame[21] = video.getHeight();
        }
    }

    private void finishOpeningIfWaiting() {
        if (!opening || motion != null || isFinishing() || isDestroyed()) return;
        opening = false;
        if (grid() != null) grid().reserveTile(uri);
        stage.setAlpha(1f);
        shade.setAlpha(1f);
        overlay.setAlpha(1f);
    }

    private void expandFromTile() {
        Rect tile = grid() == null ? null : grid().thumbnail(uri);
        if (tile == null) { finishOpeningIfWaiting(); return; }
        grid().reserveTile(uri);
        setTileTarget(tile);
        frame[15] = frame[16] = 1f;
        if (!plan(DISMISS,1)) { finishOpeningIfWaiting(); return; }
        renderFrame();
        animate(220, t -> {
            if (plan(DISMISS,1-t)) renderFrame();
        }, () -> {
            opening = false;
            stage.setClipBounds(null);
            resetDrag();
        });
    }

    @Override public void onBackPressed() {
        if (opening && motion != null) motion.end();
        if (opening) { finish(); return; }
        if (closing || motion != null || controls.back()) return;
        if (transform[0]>1) {
            zoom(0,0,0,0,0,false,true);
            return;
        }
        closing = true;
        setTileTarget(grid() == null ? null : grid().thumbnail(uri));
        if (!plan(DISMISS,0)) { finish(); return; }
        if (photo != null) photo.animate().scaleX(1).scaleY(1).translationX(0).translationY(0).setDuration(180).start();
        animate(Math.round(frame[33]), t -> {
            if (plan(DISMISS,t)) renderFrame();
        }, () -> { finish(); overridePendingTransition(0,0); });
    }

    private Bitmap preview(Uri key) {
        Bitmap image = previews.get(key);
        MediaStoreBridge grid = grid();
        return image != null || grid == null ? image : grid.visiblePreview(key);
    }

    void onStarChanged() {
        MediaStoreBridge grid = grid();
        if (grid != null) grid.onStarChanged();
        if (folderGrid!=null) folderGrid.onStarChanged();
    }

    private void prepareSides(int run) {
        cancelSides();
        android.os.CancellationSignal signal=sideReads=new android.os.CancellationSignal();
        for (int i=0; i<2; i++) {
            int step = i == 0 ? -1 : 1;
            int next = index + step;
            int count=(album==null?1:album.count)+copies.size();
            // Keep the open item available for undo, but skip removed items on later swipes.
            if (album != null && (album.mask & 8) != 0) {
                while (next >= 0 && next < count && copies.get(next)==0 && !controls.stillFavourite(idAt(next)))
                    next += step;
            }
            adjacent[i] = next >= 0 && next < count ? next : -1;
            ImageView side = sides[i];
            side.setImageDrawable(null);
            if (next < 0 || next >= count) continue;
            Uri key = uriAt(next);
            Bitmap cached = previews.get(key);
            if (cached != null) { side.setImageBitmap(cached); continue; }
            side.setImageBitmap(preview(key));
            Runnable load=() -> {
                if (run!=generation || signal.isCanceled() || closing) return;
                loader.execute(() -> {
                    if (run!=generation || signal.isCanceled()) return;
                    try {
                        Bitmap bitmap = getContentResolver().loadThumbnail(key,new android.util.Size(previewSide,previewSide),signal);
                        runOnUiThread(() -> {
                            if (run!=generation || signal.isCanceled()) return;
                            previews.put(key,bitmap);
                            side.setImageBitmap(bitmap);
                        });
                    } catch (Exception ignored) { /* Full decode still runs on selection. */ }
                });
            };
            // Let the selected item start reading before speculative neighbours.
            stage.postDelayed(load,constrained ? 120 : 32);
        }
    }

    private void hideForZoom() {
        if (!controls.hidden()) controls.toggle();
    }

    private void applyZoom(View media,float scale,float tx,float ty) {
        transform[0]=scale;
        transform[1]=tx;
        transform[2]=ty;
        media.setScaleX(scale);
        media.setScaleY(scale);
        media.setTranslationX(tx);
        media.setTranslationY(ty);
    }

    private void zoom(float factor,float x,float y,float dx,float dy,boolean touching,boolean animate) {
        View media=movie ? video : photo;
        if (media==null || closing) return;
        if (movie) {
            transform[10]=media.getWidth();
            transform[11]=media.getHeight();
        }
        float w=stage.getWidth(), h=stage.getHeight();
        if (transform[10]<=0 || w<=0) return;
        float old=transform[0], left=transform[1], top=transform[2];
        transform[3]=factor;
        transform[4]=x-w/2;
        transform[5]=y-h/2;
        transform[6]=dx;
        transform[7]=dy;
        transform[8]=w;
        transform[9]=h;
        transform[12]=touching ? 1 : 0;
        if (!MediaPlan.gesture(transform)) return;
        float scale=transform[0], tx=transform[1], ty=transform[2];
        if (!animate || (scale==old && tx==left && ty==top)) {
            applyZoom(media,scale,tx,ty);
            return;
        }
        if (zoomMotion!=null) zoomMotion.cancel();
        zoomMotion=ValueAnimator.ofFloat(0,1);
        zoomMotion.setDuration(230);
        zoomMotion.setInterpolator(new android.view.animation.DecelerateInterpolator());
        zoomMotion.addUpdateListener(a -> {
            float t=(float)a.getAnimatedValue();
            applyZoom(media,old+(scale-old)*t,left+(tx-left)*t,top+(ty-top)*t);
        });
        zoomMotion.start();
    }

    void captureFrame() {
        if (playback!=null) playback.capture();
    }

    private boolean editing;
    void seekTrim(int millis) {
        if(playback!=null)playback.seekTrim(millis);
    }
    VideoView editorPlayer(boolean open) {
        editing=open;
        if (playback!=null) {
            playback.trimMode(open);
            if (open) {
                position=video.getCurrentPosition();
                video.pause();
                playback.suspend();
            } else if (!isFinishing() && !isDestroyed()) {
                video.seekTo(position);
                if (resumed) playback.resume();
            }
            syncPlayback();
        }
        return video;
    }

    private void syncPlayback() {
        if (playback!=null) playback.visible(!editing && !controls.hidden() && !controls.infoVisible() && !inAlbum());
    }

    private void show(Bundle state) {
        if (zoomMotion!=null) zoomMotion.cancel();
        if (playback!=null) { playback.close(); playback=null; }
        int run = ++generation;
        long time = 0;
        boolean favourite = false;
        if (album != null && copies.get(index)==0) {
            int offset = album.order[originalIndex(index)]*MediaIndex.STRIDE;
            time = album.scan.data[offset+1];
            favourite = (album.scan.data[offset+4] & 8) != 0;
        }
        if (!opening && grid() != null) grid().reserveTile(uri);
        controls.bind(uri,movie,time,favourite);
        prepareSides(run);
        decoder.getQueue().clear();
        if (video != null) { video.stopPlayback(); video = null; }
        if (movie || photo == null) {
            stage.removeAllViews();
            photo = null;
        }
        transform[0] = 1;
        transform[1] = transform[2] = 0;
        transform[10] = transform[11] = 0;
        Bitmap initial = preview(uri);
        if (movie) {
            VideoView player = video = new VideoView(this);
            playback=new Playback(this,player,overlay,state);
            syncPlayback();
            stage.addView(player, new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            if (initial != null) {
                ImageView poster = new ImageView(this);
                poster.setImageBitmap(initial);
                stage.addView(poster, new FrameLayout.LayoutParams(-1,-1));
                player.setOnInfoListener((p,what,extra) -> {
                    if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
                        stage.removeView(poster);
                    return false;
                });
            }
            player.setOnErrorListener((p,what,extra) -> { failed(run); return true; });
            player.setOnPreparedListener(p -> {
                if (run != generation) return;
                p.setLooping(!editing);
                // A paused first frame can arrive without a rendering-start event.
                p.setOnSeekCompleteListener(done -> {
                    if (run!=generation) return;
                    if (stage.getChildCount()>1) stage.removeViewAt(1);
                    playback.seekComplete();
                });
                playback.prepared(p);
                player.seekTo(Math.max(1,position));
            });
            player.setVideoURI(uri);
            if (resumed && !inAlbum()) playback.resume();
        } else {
            if (photo == null) {
                photo = new ImageView(this);
                photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
                stage.addView(photo, new FrameLayout.LayoutParams(-1,-1));
            }
            ImageView image = photo;
            image.setImageBitmap(initial);
            Uri target = uri;
            image.post(() -> {
                if (run != generation || closing || isFinishing()) return;
                int w = Math.max(1,image.getWidth()), h = Math.max(1,image.getHeight());
                decoder.execute(() -> decode(run,target,w,h));
            });
        }
    }

    private void decode(int run, Uri target, int w, int h) {
        if (run!=generation) return;
        try {
            Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(),target),
                (d,info,source) -> {
                    if (run!=generation) throw new java.util.concurrent.CancellationException();
                    // Retain more detail for zoom without decoding unbounded originals.
                    float quality=Math.min(2f,(float)Math.sqrt(pixelLimit/((double)w*h)));
                    int[] size = {info.getSize().getWidth(), info.getSize().getHeight(), Math.round(w*quality), Math.round(h*quality)};
                    if (!MediaPlan.fit(size)) throw new IllegalArgumentException("Invalid image size");
                    d.setTargetSize(size[0],size[1]);
                });
            runOnUiThread(() -> {
                if (run != generation || closing || isFinishing()) return;
                float fit = Math.min((float)w/bitmap.getWidth(),(float)h/bitmap.getHeight());
                transform[10] = bitmap.getWidth()*fit;
                transform[11] = bitmap.getHeight()*fit;
                photo.setImageBitmap(bitmap);
                if (opening) expandFromTile();
            });
        } catch (Exception e) { if (run==generation) runOnUiThread(() -> failed(run)); }
    }

    private void failed(int run) {
        if (run != generation || isFinishing() || isDestroyed()) return;
        Toast.makeText(this,"Could not open this file",Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && controls != null) systemBars();
    }

    void systemBars() {
        syncPlayback();
        boolean hidden = controls.hidden();
        shade.setBackgroundColor(hidden || dark ? Color.BLACK : 0xfff5f6f8);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController bars = getWindow().getInsetsController();
            if (bars == null) return;
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            bars.setSystemBarsAppearance(dark ? 0 : light,light);
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.navigationBars());
            if (hidden) bars.hide(WindowInsets.Type.statusBars());
            else bars.show(WindowInsets.Type.statusBars());
            return;
        }
        int light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        getWindow().getDecorView().setSystemUiVisibility((dark ? 0 : light) |
            (hidden ? View.SYSTEM_UI_FLAG_FULLSCREEN : 0) | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void finish() {
        // The last frame still fills the slot. Restore its cached contents
        // before Android removes the translucent window, including error exits.
        if (controls != null && grid() != null) grid().reserveTile(null);
        super.finish();
    }

    private MediaStoreBridge folderGrid;
    private boolean albumVisible;
    boolean inAlbum() { return albumVisible; }

    MediaStoreBridge.FolderLookup folders() {
        MediaStoreBridge parent=grid();
        return parent==null ? null : parent.folders();
    }

    void prepareAlbum(String path) {
        if (isFinishing() || isDestroyed() || albumVisible) return;
        if (folderGrid==null) folderGrid=new MediaStoreBridge(this);
        folderGrid.prepareAlbum(path,dark);
    }

    MediaStoreBridge openAlbum() {
        if (folderGrid==null) folderGrid=new MediaStoreBridge(this);
        albumVisible=true;
        syncPlayback();
        if (playback!=null) playback.suspend();
        if (video!=null) video.pause();
        return folderGrid;
    }

    void closeAlbum(MediaStoreBridge removed) {
        if (removed!=folderGrid) return;
        folderGrid.listener=null;
        albumVisible=false;
        syncPlayback();
        if (resumed && playback!=null && !isFinishing() && !isDestroyed()) playback.resume();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level>=10) {
            cancelSides();
            previews.evictAll();
        }
        if (folderGrid==null) return;
        if (!albumVisible && (level==15 || level>=40)) {
            folderGrid.close();
            folderGrid=null;
        } else folderGrid.trimMemory(level);
    }

    @Override public void onRequestPermissionsResult(int request,String[] names,int[] results) {
        super.onRequestPermissionsResult(request,names,results);
        if (request == MediaStoreBridge.ACCESS && inAlbum()) folderGrid.refresh();
    }

    @Override protected void onStop() {
        if (folderGrid!=null) folderGrid.stopWatchingScreen();
        super.onStop();
    }

    @Override protected void onStart() {
        super.onStart();
        if (folderGrid!=null) folderGrid.resumeScreen();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (playback!=null && !editing && !inAlbum()) playback.resume();
    }

    @Override protected void onPause() {
        resumed = false;
        if (video != null) {
            if (playback!=null) playback.suspend();
            if (!editing) position = video.getCurrentPosition();
            video.pause();
        }
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (uri != null) state.putString("uri",uri.toString());
        state.putBoolean("video",movie);
        state.putInt("index",index);
        state.putLong("singleId",singleId);
        long[] changes=new long[copies.size()*2];
        for(int i=0;i<copies.size();i++){
            changes[i*2]=copies.keyAt(i);
            changes[i*2+1]=copies.valueAt(i);
        }
        state.putLongArray("viewerCopies",changes);
        state.putInt("position",position);
        if (playback!=null) playback.save(state);
        if (controls != null) controls.save(state);
        super.onSaveInstanceState(state);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request,result,data);
        if (folderGrid!=null && folderGrid.selectionResult(request,result,data)) return;
        if (request == MediaStoreBridge.VIEWER) {
            if (inAlbum()) folderGrid.refresh();
            if (grid() != null) grid().refresh();
            controls.reloadFavourite();
        } else if (controls != null) controls.result(request,result,data);
    }

    @Override protected void onDestroy() {
        generation++;
        resumed = false;
        if (zoomMotion!=null) zoomMotion.cancel();
        if (playback!=null) playback.close();
        if (video != null) video.stopPlayback();
        if (folderGrid!=null) folderGrid.close();
        if (controls != null) controls.close();
        if (motion != null) {
            motion.removeAllListeners();
            motion.cancel();
        }
        if (velocity != null) velocity.recycle();
        cancelSides();
        loader.shutdownNow();
        decoder.shutdownNow();
        super.onDestroy();
    }
}

