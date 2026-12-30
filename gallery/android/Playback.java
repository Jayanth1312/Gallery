package dev.bloodnative.tour;

import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.*;

// Keep playback ticks local. The viewer tree only changes for media and menu events.
final class Playback {
    private static final float[] RATES={2f,1.5f,1f,.5f,.25f};
    private final VideoBridge host;
    private final VideoView surface;
    private final FrameLayout overlay;
    private final LinearLayout bar;
    private final TextView clock, speed;
    private final SeekBar seek;
    private final ImageButton play,sound;
    private final ImageView preview;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService writer=Executors.newSingleThreadExecutor();
    private MediaPlayer player;
    private boolean closed,muted=true,playing,tracking,saving;
    private float rate=1;
    private int duration,second=-1;
    private String durationLabel="";
    private long lastSeek;

    Playback(VideoBridge host,VideoView surface,FrameLayout overlay,Bundle state) {
        this.host=host;
        this.surface=surface;
        this.overlay=overlay;
        if (state!=null) {
            playing=state.getBoolean("playing");
            muted=state.getBoolean("muted",true);
            rate=state.getFloat("rate",1);
        }
        bar=new LinearLayout(host);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4),dp(14),dp(4),0);
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x00000000,0x76000000}));
        play=button();
        bar.addView(play,dp(44),dp(48));
        play.setOnClickListener(v -> {
            playing=!playing;
            if (playing) resume(); else { surface.pause(); suspend(); }
            icons();
        });

        LinearLayout timeline=new LinearLayout(host);
        timeline.setOrientation(LinearLayout.VERTICAL);
        clock=label(12);
        clock.setGravity(Gravity.CENTER_VERTICAL);
        clock.setPadding(dp(10),0,0,0);
        timeline.addView(clock,-1,dp(20));
        seek=new SeekBar(host);
        seek.setContentDescription("Seek video");
        seek.setPadding(dp(10),0,dp(10),0);
        seek.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x76ffffff));
        GradientDrawable thumb=new GradientDrawable();
        thumb.setColor(Color.WHITE);
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(dp(10),dp(10));
        seek.setThumb(thumb);
        seek.setThumbOffset(dp(5));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar v) { tracking=true; }
            public void onProgressChanged(SeekBar v,int value,boolean user) {
                if (!user || player==null) return;
                display(value);
                long now=SystemClock.uptimeMillis();
                if (!tracking || now-lastSeek>=65) {
                    lastSeek=now;
                    player.seekTo(value,MediaPlayer.SEEK_CLOSEST);
                }
            }
            public void onStopTrackingTouch(SeekBar v) {
                tracking=false;
                if (player!=null) player.seekTo(v.getProgress(),MediaPlayer.SEEK_CLOSEST);
            }
        });
        timeline.addView(seek,-1,dp(30));
        bar.addView(timeline,new LinearLayout.LayoutParams(0,-2,1));
        speed=label(14);
        speed.setOnClickListener(v -> rates());
        bar.addView(speed,dp(58),dp(48));
        sound=button();
        sound.setOnClickListener(v -> { muted=!muted; volume(); icons(); });
        bar.addView(sound,dp(44),dp(48));
        icons();
        FrameLayout.LayoutParams bottom=new FrameLayout.LayoutParams(-1,dp(76),Gravity.BOTTOM);
        bottom.bottomMargin=dp(64);
        overlay.addView(bar,0,bottom);
        preview=new ImageView(host);
        preview.setContentDescription("Open captured frame");
        preview.setVisibility(View.GONE);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(0xff151515);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(2),0xafffffff);
        preview.setBackground(bg);
        preview.setPadding(dp(3),dp(3),dp(3),dp(3));
        preview.setClipToOutline(true);
        preview.setElevation(dp(5));
        FrameLayout.LayoutParams top=new FrameLayout.LayoutParams(dp(98),dp(150),Gravity.TOP|Gravity.END);
        top.topMargin=dp(94);
        top.rightMargin=dp(16);
        overlay.addView(preview,1,top);
        overlay.post(() -> {
            WindowInsets insets=overlay.getRootWindowInsets();
            if (closed || insets==null) return;
            top.topMargin=dp(64)+insets.getStableInsetTop();
            bottom.bottomMargin=dp(64)+insets.getStableInsetBottom();
            bar.requestLayout();
            preview.requestLayout();
        });
    }

    private int dp(int units) { return Math.round(units*host.getResources().getDisplayMetrics().density); }
    private TextView label(int size) {
        TextView v=new TextView(host);
        v.setTextSize(size);
        v.setTextColor(Color.WHITE);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine();
        return v;
    }
    private ImageButton button() {
        ImageButton v=new ImageButton(host);
        v.setBackgroundColor(Color.TRANSPARENT);
        v.setColorFilter(Color.WHITE);
        return v;
    }
    private void icons() {
        play.setImageResource(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        play.setContentDescription(playing ? "Pause" : "Play");
        sound.setImageResource(muted ? R.drawable.player_muted : R.drawable.player_sound);
        sound.setContentDescription(muted ? "Unmute" : "Mute");
        speed.setText(rate==1 ? "Speed" : rate+"×");
    }
    private void volume() {
        float level=muted ? 0 : 1;
        if (player!=null) player.setVolume(level,level);
    }
    private void rates() {
        PopupMenu menu=new PopupMenu(host,speed,Gravity.END);
        for (int i=0;i<RATES.length;i++) menu.getMenu().add(1,i,i,RATES[i]+"×");
        menu.getMenu().setGroupCheckable(1,true,true);
        for (int i=0;i<RATES.length;i++) if (rate==RATES[i]) menu.getMenu().getItem(i).setChecked(true);
        menu.setOnMenuItemClickListener(item -> {
            setRate(RATES[item.getItemId()]);
            return true;
        });
        menu.show();
    }
    private void setRate(float value) {
        if (player==null) return;
        try {
            player.setPlaybackParams(player.getPlaybackParams().setSpeed(value));
            if (!playing) player.pause();
            rate=value;
            icons();
        } catch (RuntimeException unsupported) {
            Toast.makeText(host,"Speed unavailable for this video",Toast.LENGTH_SHORT).show();
        }
    }
    private void display(int position) {
        if (position/1000==second) return;
        second=position/1000;
        clock.setText(MediaStoreBridge.formatDuration(position)+" / "+durationLabel);
    }

    private final Runnable tick=new Runnable() {
        public void run() {
            if (closed || bar.getVisibility()!=View.VISIBLE || player==null) return;
            if (!tracking) {
                int time=surface.getCurrentPosition();
                seek.setProgress(time);
                display(time);
            }
            if (playing) main.postDelayed(this,80);
        }
    };
    void visible(boolean show) {
        if (show==(bar.getVisibility()==View.VISIBLE)) return;
        bar.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
        if (!show) preview.setVisibility(View.GONE);
        main.removeCallbacks(tick);
        if (show) main.post(tick);
    }
    void prepared(MediaPlayer p) {
        player=p;
        volume();
        duration=p.getDuration();
        durationLabel=MediaStoreBridge.formatDuration(duration);
        seek.setMax(Math.max(1,duration));
        second=-1;
        if (rate!=1) setRate(rate);
        main.removeCallbacks(tick);
        main.post(tick);
    }
    void seekComplete() {
        if (!playing && !tracking && !closed && player!=null) {
            int time=surface.getCurrentPosition();
            seek.setProgress(time);
            display(time);
        }
    }
    void trimMode(boolean active) {
        if(player!=null)player.setLooping(!active);
    }
    void seekTrim(int millis) {
        if(player!=null)player.seekTo(millis,MediaPlayer.SEEK_CLOSEST);
        else surface.seekTo(millis);
    }
    void suspend() { main.removeCallbacks(tick); }
    void resume() {
        if (playing) surface.start();
        main.removeCallbacks(tick);
        main.post(tick);
    }
    void save(Bundle state) {
        state.putBoolean("playing",playing);
        state.putBoolean("muted",muted);
        state.putFloat("rate",rate);
    }
    private final Runnable dismissPreview=() -> hidePreview();
    private void hidePreview() {
        preview.setVisibility(View.GONE);
        preview.setImageDrawable(null);
    }
    private void failed() {
        saving=false;
        if (!closed) Toast.makeText(host,"Could not save this frame",Toast.LENGTH_SHORT).show();
    }
    void capture() {
        if (closed || saving || player==null) return;
        int w=player.getVideoWidth(),h=player.getVideoHeight();
        if (w<1 || h<1 || !surface.getHolder().getSurface().isValid()) { failed(); return; }
        saving=true;
        float scale=Math.min(1f,(float)Math.sqrt(8500000d/((double)w*h)));
        Bitmap frame=Bitmap.createBitmap(Math.max(1,Math.round(w*scale)),Math.max(1,Math.round(h*scale)),Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(surface,frame,status -> {
                if (status!=PixelCopy.SUCCESS || closed) { frame.recycle(); failed(); return; }
                int maxWidth=dp(136), maxHeight=dp(150);
                writer.execute(() -> {
                    try {
                        Uri image=saveFrame(host.getContentResolver(),frame);
                        int width=frame.getWidth(),height=frame.getHeight();
                        float fit=Math.min(1f,Math.min((float)maxWidth/width,(float)maxHeight/height));
                        Bitmap small=Bitmap.createScaledBitmap(frame,Math.max(1,Math.round(width*fit)),
                            Math.max(1,Math.round(height*fit)),true);
                        if (small!=frame) frame.recycle();
                        main.post(() -> {
                            saving=false;
                            if (closed) { small.recycle(); return; }
                            ViewGroup.LayoutParams bounds=preview.getLayoutParams();
                            bounds.width=small.getWidth()+dp(6);
                            bounds.height=small.getHeight()+dp(6);
                            preview.setLayoutParams(bounds);
                            preview.setImageBitmap(small);
                            preview.setVisibility(View.VISIBLE);
                            preview.setAlpha(0f);
                            preview.animate().alpha(1).setDuration(150).start();
                            preview.setOnClickListener(v -> {
                                hidePreview();
                                host.startActivity(new Intent(host,VideoBridge.class).setData(image));
                            });
                            main.removeCallbacks(dismissPreview);
                            main.postDelayed(dismissPreview,5000);
                        });
                    } catch (Exception error) { frame.recycle(); main.post(this::failed); }
                });
            },main);
        } catch (IllegalArgumentException error) { frame.recycle(); failed(); }
    }
    private static Uri saveFrame(ContentResolver resolver,Bitmap frame) throws IOException {
        ContentValues fields=new ContentValues();
        fields.put(MediaStore.MediaColumns.DISPLAY_NAME,"Frame_"+System.currentTimeMillis()+".jpg");
        fields.put(MediaStore.MediaColumns.MIME_TYPE,"image/jpeg");
        fields.put(MediaStore.MediaColumns.RELATIVE_PATH,"Pictures/Gallery/");
        return ViewerFiles.publishFile(resolver,MediaStore.Images.Media.EXTERNAL_CONTENT_URI,fields,out -> {
            if (!frame.compress(Bitmap.CompressFormat.JPEG,96,out)) throw new IOException();
        });
    }
    void close() {
        closed=true;
        main.removeCallbacks(tick);
        main.removeCallbacks(dismissPreview);
        writer.shutdown();
        overlay.removeView(bar);
        overlay.removeView(preview);
    }
}
