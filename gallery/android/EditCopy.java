package dev.bloodnative.tour;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.widget.Toast;
import androidx.media3.common.MediaItem;
import androidx.media3.transformer.*;
import java.io.*;

// Only publish completed copies. The source URI is never opened for writing.
final class EditCopy {
    private final EditorStage stage;
    private final ProgressDialog dialog;
    private final Handler main=new Handler(Looper.getMainLooper());
    private Transformer transformer;
    private File clip;
    private volatile boolean cancelled;
    private final ProgressHolder progress=new ProgressHolder();

    EditCopy(EditorStage stage){
        this.stage=stage;
        dialog=new ProgressDialog(stage.host,android.R.style.Theme_Material_Dialog_Alert);
        dialog.setMessage(stage.movie?"Trimming video…":"Saving photo…");
        dialog.setCancelable(false);
        dialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        dialog.setIndeterminate(true);
        dialog.setProgressNumberFormat(null);
        dialog.setProgressPercentFormat(null);
        dialog.setButton(DialogInterface.BUTTON_NEGATIVE,"Stop",(d,which)->cancel());
    }

    void begin(){
        dialog.show();
        if(!stage.movie){
            stage.worker.execute(()->publish(null));
            return;
        }
        try{
            clip=File.createTempFile("trim-",".mp4",stage.host.getCacheDir());
            MediaItem input=new MediaItem.Builder().setUri(stage.uri)
                .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(stage.start).setEndPositionMs(stage.end).build()).build();
            transformer=new Transformer.Builder(stage.host).addListener(new Transformer.Listener(){
                @Override public void onCompleted(Composition c,ExportResult result){
                    transformer=null;
                    if(cancelled)return;
                    File ready=clip;
                    clip=null;
                    stage.worker.execute(()->publish(ready));
                }
                @Override public void onError(Composition c,ExportResult result,ExportException error){
                    transformer=null;
                    failure(error);
                }
            }).build();
            transformer.start(input,clip.getAbsolutePath());
            main.post(check);
        }catch(Exception | LinkageError error){failure(error);}
    }

    private final Runnable check=new Runnable(){
        public void run(){
            if(cancelled||transformer==null)return;
            if(transformer.getProgress(progress)==Transformer.PROGRESS_STATE_AVAILABLE){
                dialog.setIndeterminate(false);
                dialog.setProgress(progress.progress);
            }
            main.postDelayed(this,200);
        }
    };

    void cancel(){
        cancelled=true;
        main.removeCallbacks(check);
        if(transformer!=null){transformer.cancel();transformer=null;}
        if(clip!=null)clip.delete();
        dialog.dismiss();
        if(stage.copy==this)stage.copy=null;
    }
    private void failure(Throwable error){
        if(cancelled)return;
        android.util.Log.w("GalleryEdit","Could not save copy",error);
        cancel();
        Toast.makeText(stage.host,"Could not save copy",Toast.LENGTH_LONG).show();
    }

    private void photo(OutputStream stream) throws IOException {
        long heap=Runtime.getRuntime().maxMemory();
        int budget=(int)Math.min(16000000,heap/20);
        Bitmap source=stage.decode(8192,budget);
        Bitmap target=null;
        try{
            if(cancelled)return;
            int w=stage.turns%2==0?source.getWidth():source.getHeight();
            int h=stage.turns%2==0?source.getHeight():source.getWidth();
            RectF crop=stage.crop;
            target=Bitmap.createBitmap(Math.max(1,Math.round(w*crop.width())),
                Math.max(1,Math.round(h*crop.height())),Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(target);
            canvas.drawColor(Color.WHITE);
            Matrix matrix=new Matrix();
            EditorStage.mapPhoto(matrix,source,stage.turns,1,w*(.5f-crop.left),h*(.5f-crop.top));
            Paint p=new Paint(Paint.FILTER_BITMAP_FLAG);
            p.setColorFilter(stage.effect);
            canvas.drawBitmap(source,matrix,p);
            if(!target.compress(Bitmap.CompressFormat.JPEG,96,stream))throw new IOException();
        } finally {
            source.recycle();
            if(target!=null)target.recycle();
        }
    }

    private Uri insert(ContentResolver resolver,boolean movie,ContentValues values,ViewerFiles.Details source) {
        if(source.volume!=null && !source.volume.isEmpty() && source.path!=null && !source.path.isEmpty()){
            values.put(MediaColumns.RELATIVE_PATH,source.path);
            try {
                Uri folder=movie ? MediaStore.Video.Media.getContentUri(source.volume) :
                    MediaStore.Images.Media.getContentUri(source.volume);
                Uri pending=resolver.insert(folder,values);
                if(pending!=null)return pending;
            } catch(IllegalArgumentException | SecurityException unavailable) {
                // Some providers allow reading an album but not adding files to it.
            }
        }
        values.put(MediaColumns.RELATIVE_PATH,movie?"Movies/Gallery/":"Pictures/Gallery/");
        return resolver.insert(movie?MediaStore.Video.Media.EXTERNAL_CONTENT_URI:
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
    }

    private static void verifyVideo(Context context,Uri uri) throws IOException {
        android.media.MediaMetadataRetriever reader=new android.media.MediaMetadataRetriever();
        try{
            reader.setDataSource(context,uri);
            String duration=reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            if(duration==null || Long.parseLong(duration)<=0 ||
                !"yes".equals(reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)))
                throw new IOException("Trim has no playable video track");
        } finally {reader.release();}
    }

    private void publish(File file){
        boolean movie=file!=null;
        ContentResolver resolver=stage.host.getContentResolver();
        Uri pending=null;
        try{
            if(cancelled)return;
            ViewerFiles.Details original=ViewerFiles.details(resolver,stage.uri,false,false);
            long sourceId=ContentUris.parseId(stage.uri)*(movie?-1L:1L);
            long time=stage.host.getSharedPreferences("capture_dates",0)
                .getLong(Long.toString(sourceId),original.time);
            ContentValues v=new ContentValues();
            v.put(MediaColumns.DISPLAY_NAME,"Edit_"+System.currentTimeMillis()+(movie?".mp4":".jpg"));
            v.put(MediaColumns.MIME_TYPE,movie?"video/mp4":"image/jpeg");
            if(time>0)v.put(MediaColumns.DATE_TAKEN,time);
            v.put(MediaColumns.IS_PENDING,1);
            pending=insert(resolver,movie,v,original);
            if(pending==null)throw new IOException();
            try(OutputStream out=resolver.openOutputStream(pending)){
                if(out==null)throw new IOException();
                if(movie){
                    try(InputStream in=new FileInputStream(file)){
                        byte[] block=new byte[65536];
                        for(int n;!cancelled&&(n=in.read(block))>0;)out.write(block,0,n);
                    }
                }else photo(out);
            }
            if(cancelled)return;
            if(movie)verifyVideo(stage.host,pending);
            if(cancelled)return;
            v.clear();
            v.put(MediaColumns.IS_PENDING,0);
            if(resolver.update(pending,v,null,null)!=1)throw new IOException();
            long result=ContentUris.parseId(pending)*(movie?-1L:1L);
            pending=null;
            // Scanning a newly published MP4 can replace DATE_TAKEN with the
            // encoder time. Use the same overrides as manual date adjustments.
            CaptureDates.recordCopy(stage.host,sourceId,result,time);
            main.post(()->{
                if(cancelled||stage.closed)return;
                dialog.dismiss();
                stage.copy=null;
                stage.host.showCopy(result);
                Toast.makeText(stage.host,"Copy saved",Toast.LENGTH_SHORT).show();
            });
        }catch(Exception | OutOfMemoryError error){
            main.post(()->failure(error));
        } finally {
            if(file!=null)file.delete();
            if(pending!=null)try{resolver.delete(pending,null,null);}catch(RuntimeException ignored){}
        }
    }
}
