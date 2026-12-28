package dev.bloodnative.tour;

import android.app.Activity;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.util.concurrent.*;

public final class ViewerActivity extends Activity {
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private VideoView video;
    private int position;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.BLACK));
        Uri uri = getIntent().getData();
        if (uri == null) { finish(); return; }
        if (getIntent().getBooleanExtra("video",false)) {
            position = state == null ? 0 : state.getInt("position");
            FrameLayout stage = new FrameLayout(this);
            video = new VideoView(this);
            stage.addView(video, new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            setContentView(stage);
            video.setOnErrorListener((player,what,extra) -> { failed(); return true; });
            video.setOnPreparedListener(player -> {
                player.setLooping(true);
                if (position > 0) video.seekTo(position);
            });
            video.setVideoURI(uri);
        } else {
            ImageView image = new ImageView(this);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            setContentView(image);
            image.post(() -> {
                if (isDestroyed() || isFinishing()) return;
                int w = Math.max(1,image.getWidth()), h = Math.max(1,image.getHeight());
                decoder.execute(() -> {
                    try {
                        Bitmap photo = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(),uri),
                            (d,info,source) -> {
                                int iw = info.getSize().getWidth(), ih = info.getSize().getHeight();
                                double scale = Math.min(1, Math.min((double)w/iw,(double)h/ih));
                                d.setTargetSize(Math.max(1,(int)(iw*scale)), Math.max(1,(int)(ih*scale)));
                            });
                        runOnUiThread(() -> { if (!isDestroyed()) image.setImageBitmap(photo); });
                    } catch (Exception e) { runOnUiThread(this::failed); }
                });
            });
        }
    }

    private void failed() {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(this,"Could not open this file",Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override protected void onResume() {
        super.onResume();
        if (video != null) video.start();
    }

    @Override protected void onPause() {
        if (video != null) {
            position = video.getCurrentPosition();
            video.pause();
        }
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("position",position);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        if (video != null) video.stopPlayback();
        decoder.shutdownNow();
        super.onDestroy();
    }
}
