package dev.bloodnative.tour;

import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.util.TypedValue;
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
    private PopupWindow speedMenu;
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
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setPadding(dp(4),dp(12),dp(4),dp(2));
        bar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x00000000,0x76000000}));

        clock=label(12);
        clock.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        clock.setPadding(dp(54),0,0,0);
        bar.addView(clock,-1,dp(18));

        LinearLayout controlsRow=new LinearLayout(host);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);

        play=button();
        controlsRow.addView(play,new LinearLayout.LayoutParams(dp(44),dp(44)));
        play.setOnClickListener(v -> {
            playing=!playing;
            if (playing) resume(); else { surface.pause(); suspend(); }
            icons();
        });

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
        controlsRow.addView(seek,new LinearLayout.LayoutParams(0,dp(36),1f));

        speed=label(14);
        controlsRow.addView(speed,new LinearLayout.LayoutParams(dp(58),dp(44)));
        speed.setOnClickListener(v -> rates());

        sound=button();
        sound.setOnClickListener(v -> { muted=!muted; volume(); icons(); });
        controlsRow.addView(sound,new LinearLayout.LayoutParams(dp(44),dp(44)));

        bar.addView(controlsRow,new LinearLayout.LayoutParams(-1,dp(44)));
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
        GradientDrawable mask=new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),null,mask));
        v.setScaleType(ImageView.ScaleType.CENTER);
        return v;
    }
    private static String rateLabel(float value) {
        if (value==1f) return "1.0×";
        if (value==2f) return "2.0×";
        return value+"×";
    }
    private void icons() {
        play.setImageResource(playing ? R.drawable.player_pause : R.drawable.player_play);
        play.setContentDescription(playing ? "Pause" : "Play");
        sound.setImageResource(muted ? R.drawable.player_muted : R.drawable.player_sound);
        sound.setContentDescription(muted ? "Unmute" : "Mute");
        speed.setText(rate==1 ? "Speed" : rateLabel(rate));
    }
    private void volume() {
        float level=muted ? 0 : 1;
        if (player!=null) player.setVolume(level,level);
    }
    private void dismissRates() {
        if (speedMenu!=null) {
            speedMenu.dismiss();
            speedMenu=null;
        }
    }
    private void rates() {
        dismissRates();
        int panelColor=0xff1e1e1e;
        int ink=0xfff3f6ff;
        int accent=0xff96c4ff;
        LinearLayout panel=new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(0,dp(4),0,dp(4));
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(panelColor);
        bg.setCornerRadius(dp(16));
        panel.setBackground(bg);
        panel.setElevation(dp(8));
        panel.setClipToOutline(true);
        for (float value:RATES) {
            boolean selected=rate==value;
            LinearLayout row=new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16),0,dp(14),0);
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x24ffffff),null,new ColorDrawable(Color.WHITE)));
            TextView text=new TextView(host);
            text.setText(rateLabel(value));
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP,15);
            text.setTextColor(selected ? accent : ink);
            if (selected) text.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            row.addView(text,new LinearLayout.LayoutParams(0,-2,1f));
            if (selected) {
                ImageView check=new ImageView(host);
                check.setImageResource(R.drawable.player_check);
                row.addView(check,new LinearLayout.LayoutParams(dp(18),dp(18)));
            } else {
                row.addView(new View(host),new LinearLayout.LayoutParams(dp(18),dp(18)));
            }
            row.setOnClickListener(v -> {
                dismissRates();
                setRate(value);
            });
            panel.addView(row,new LinearLayout.LayoutParams(-1,dp(46)));
        }
        int width=dp(148);
        int height=dp(8+RATES.length*46);
        PopupWindow popup=speedMenu=new PopupWindow(panel,width,ViewGroup.LayoutParams.WRAP_CONTENT,true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(8));
        popup.setOnDismissListener(() -> { if (speedMenu==popup) speedMenu=null; });
        int[] loc=new int[2];
        speed.getLocationOnScreen(loc);
        int x=Math.max(dp(10),loc[0]+speed.getWidth()-width);
        int y=Math.max(dp(10),loc[1]-height-dp(6));
        popup.showAtLocation(overlay,Gravity.NO_GRAVITY,x,y);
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
        if (!show) { preview.setVisibility(View.GONE); dismissRates(); }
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
        dismissRates();
        main.removeCallbacks(tick);
        main.removeCallbacks(dismissPreview);
        writer.shutdown();
        overlay.removeView(bar);
        overlay.removeView(preview);
    }
}
