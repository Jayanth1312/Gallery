package dev.bloodnative.tour;

import android.app.Activity;
import android.graphics.*;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.FrameLayout;
import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.ExoPlayer;
import java.io.*;
import java.util.*;
import dev.bloodnative.tour.MediaStoreBridge.*;

// Separate APK. No permissions, no Gallery data. Start a fresh process per sample.
public final class DeviceBench extends Activity implements TextureView.SurfaceTextureListener {
    final Handler main = new Handler(Looper.getMainLooper());
    final long[] frames = new long[240], render = new long[180];
    int frameCount, dropped, index = -30;
    boolean measuring, done;
    long allocated, start;
    String mode;
    FrameLayout root;
    Renderer renderer;
    Engine engine;
    Engine.Node tree;
    BitmapBridge previews;
    MediaPlayer platform;
    ExoPlayer exo;
    Surface surface;
    int seeks = -1;
    final long[] seekTimes = new long[5];
    long startup;

    long bytes() { return Long.parseLong(Debug.getRuntimeStat("art.gc.bytes-allocated")); }
    long micros() { return System.nanoTime()/1000; }
    static long percentile(long[] data,int n,double fraction) {
        long[] sorted = Arrays.copyOf(data,n);
        Arrays.sort(sorted);
        return n==0 ? -1 : sorted[(int)Math.ceil(fraction*n)-1];
    }
    void report(String result) {
        if (done) return;
        done=true;
        long delta=bytes()-allocated;
        String peak="unknown";
        try (BufferedReader reader=new BufferedReader(new FileReader("/proc/self/status"))) {
            for (String line;(line=reader.readLine())!=null;)
                if (line.startsWith("VmHWM:")) peak=line.split("\\s+")[1];
        } catch(IOException ignored) {}
        android.util.Log.i("GalleryPerf",getIntent().getStringExtra("run")+" "+mode+" "+result+
            " allocatedBytes="+delta+" peakRssKiB="+peak+" endPssKiB="+Debug.getPss());
        finish();
    }
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mode=getIntent().getStringExtra("mode");
        root=new FrameLayout(this);
        setContentView(root);
        main.postDelayed(()->report("TIMEOUT"),25000);
        if ("render".equals(mode)) {
            engine=new Engine(()->report("trap"));
            renderer=new Renderer(root,engine);
            tree=new Engine.Node(1,"View",false);
            tree.props.put("width",320f);
            tree.props.put("height",600f);
            for(int i=0;i<100;i++) {
                Engine.Node tile=new Engine.Node(i+2,"View",false);
                tile.props.put("position","absolute");
                tile.props.put("left",(i%10)*30f);
                tile.props.put("top",(i/10)*30f);
                tile.props.put("width",28f);
                tile.props.put("height",28f);
                tile.props.put("backgroundColor",0xff4878aa);
                tree.children.add(tile);
            }
            engine.roots=Collections.singletonList(tree);
            getWindow().addOnFrameMetricsAvailableListener((w,m,lost)->{
                if(measuring && frameCount<frames.length) {
                    frames[frameCount++]=m.getMetric(FrameMetrics.TOTAL_DURATION)/1000;
                    dropped+=lost;
                }
            },main);
            root.postOnAnimation(this::frame);
        } else if ("thumb".equals(mode)) {
            root.post(this::thumb);
        } else if ("videoThumb".equals(mode)) {
            new Thread(this::videoThumb).start();
        } else {
            TextureView texture=new TextureView(this);
            texture.setSurfaceTextureListener(this);
            root.addView(texture,960,540);
        }
    }
    void frame() {
        if(done) return;
        if(index==0) { allocated=bytes(); measuring=true; }
        tree.props.put("width",320f+(index&1));
        long t=micros();
        renderer.render();
        if(index>=0) render[index]=micros()-t;
        root.invalidate();
        if(++index<render.length) root.postOnAnimation(this::frame);
        else main.postDelayed(()->{
            measuring=false;
            report("frames="+frameCount+" lost="+dropped+" frameUs50="+percentile(frames,frameCount,.5)
                +" frameUs95="+percentile(frames,frameCount,.95)+" renderUs50="+percentile(render,index,.5)
                +" renderUs95="+percentile(render,index,.95));
        },80);
    }

    List<Row> rows(int columns,int offset,int count,Uri uri) {
        List<Row> rows=new ArrayList<>();
        for(int i=0;i<count;i++) {
            Row row=new Row(columns,false);
            for(int j=0;j<columns;j++) row.items.add(new Item(uri,false,offset+i*columns+j,0,false,j,columns));
            rows.add(row);
        }
        return rows;
    }
    // Compare cold and repeated provider reads with the former per-tile
    // frame extractor. Only the benchmark's own pending clip is accessible.
    void videoThumb() {
        android.content.ContentResolver resolver=getContentResolver();
        android.content.ContentValues values=new android.content.ContentValues();
        values.put("_display_name","GalleryBench-"+System.nanoTime()+".mp4");
        values.put("mime_type","video/mp4");
        values.put("is_pending",1);
        Uri uri=null;
        String result;
        try {
            uri=resolver.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,values);
            try(InputStream in=getAssets().open("sample.mp4"); OutputStream out=resolver.openOutputStream(uri)) {
                byte[] data=new byte[32768];
                for(int n;(n=in.read(data))>0;) out.write(data,0,n);
            }
            allocated=bytes();
            long[] provider=new long[9],extract=new long[9];
            android.util.Size size=new android.util.Size(216,216);
            String dimensions="";
            for(int i=0;i<9;i++) {
                long start=micros();
                Bitmap thumb=resolver.loadThumbnail(uri,size,null);
                provider[i]=micros()-start;
                dimensions=thumb.getWidth()+"x"+thumb.getHeight();
                thumb.recycle();
                start=micros();
                android.media.MediaMetadataRetriever reader=new android.media.MediaMetadataRetriever();
                try(ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,"r")) {
                    reader.setDataSource(fd.getFileDescriptor());
                    reader.getScaledFrameAtTime(0,android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,432,432).recycle();
                } finally { reader.release(); }
                extract[i]=micros()-start;
            }
            result="dimensions="+dimensions+" coldProviderUs="+provider[0]+" providerMedianUs="+percentile(provider,9,.5)
                +" extractMedianUs="+percentile(extract,9,.5);
        } catch(Exception failed) { result="error="+failed; }
        finally { if(uri!=null) resolver.delete(uri,null,null); }
        String summary=result;
        main.post(()->report(summary));
    }

    void thumb() {
        File file=new File(getCacheDir(),"fixture.jpg");
        Bitmap b=Bitmap.createBitmap(2048,1536,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(b);
        Paint paint=new Paint();
        Random random=new Random(42);
        for(int i=0;i<4000;i++) {
            paint.setColor(random.nextInt()|0xff000000);
            c.drawCircle(random.nextInt(2048),random.nextInt(1536),20,paint);
        }
        try(FileOutputStream out=new FileOutputStream(file)){ b.compress(Bitmap.CompressFormat.JPEG,90,out); }
        catch(IOException e){ throw new RuntimeException(e); }
        b.recycle();
        previews=new BitmapBridge(this,null);
        previews.fling(true);
        List<Row> scroll=rows(4,0,90,Uri.fromFile(file));
        List<Row> target=rows(3,10000,6,Uri.fromFile(file));
        allocated=bytes();
        new Runnable(){
            int step;
            public void run(){
                if(done) return;
                if(step<16) {
                    previews.prefetch(scroll,step++*5,8,true);
                    root.postOnAnimation(this);
                } else {
                    previews.warmZoom(rows(4,20000,12,Uri.fromFile(file)),null);
                    start=micros();
                    previews.warmZoom(target,null);
                    waitFor(target);
                }
            }
        }.run();
    }
    void waitFor(List<Row> target) {
        if(done) return;
        for(Row r:target) for(Item item:r.items) if(previews.cached(item)==null) {
            main.postDelayed(()->waitFor(target),5);
            return;
        }
        report("zoomReadyUs="+(micros()-start));
    }

    public void onSurfaceTextureAvailable(SurfaceTexture st,int width,int height) {
        File file=new File(getFilesDir(),"fixture.mp4");
        try(InputStream in=getAssets().open("sample.mp4"); OutputStream out=new FileOutputStream(file)) {
            byte[] buf=new byte[65536];
            for(int n;(n=in.read(buf))>0;) out.write(buf,0,n);
        } catch(IOException e){throw new RuntimeException(e);}
        surface=new Surface(st);
        allocated=bytes();
        start=micros();
        if("media3".equals(mode)) {
            exo=new ExoPlayer.Builder(this).build();
            exo.setVideoSurface(surface);
            exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)));
            exo.prepare();
            exo.play();
        } else {
            platform=new MediaPlayer();
            platform.setSurface(surface);
            try {platform.setDataSource(file.getPath());} catch(IOException e){throw new RuntimeException(e);}
            platform.setOnPreparedListener(MediaPlayer::start);
            platform.prepareAsync();
        }
    }
    boolean awaiting=true;
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
        if(!awaiting || done) return;
        long elapsed=micros()-start;
        awaiting=false;
        if(seeks<0) {
            startup=elapsed;
            if(exo!=null) exo.pause(); else platform.pause();
        } else seekTimes[seeks]=elapsed;
        if(++seeks==seekTimes.length) {
            report("startupUs="+startup+" seekUs="+Arrays.toString(seekTimes));
            return;
        }
        main.postDelayed(()->{
            int target=new int[]{7500,1500,9500,3500,5500}[seeks];
            awaiting=true;
            start=micros();
            if(exo!=null) exo.seekTo(target);
            else platform.seekTo(target,MediaPlayer.SEEK_CLOSEST);
        },300);
    }
    public void onSurfaceTextureSizeChanged(SurfaceTexture s,int w,int h){}
    public boolean onSurfaceTextureDestroyed(SurfaceTexture s){return true;}
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        done=true;
        if(engine!=null) engine.close();
        if(previews!=null) previews.close();
        if(platform!=null) platform.release();
        if(exo!=null) exo.release();
        if(surface!=null) surface.release();
        super.onDestroy();
    }
}
