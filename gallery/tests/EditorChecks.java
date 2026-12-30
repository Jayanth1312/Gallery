package dev.bloodnative.tour;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.*;
import android.widget.TextView;
import java.io.*;
import java.util.*;

// Use only in the standalone test APK with synthetic fixtures and no library permissions.
public final class EditorChecks extends Instrumentation {
    volatile Activity current;
    final List<Uri> own=new java.util.concurrent.CopyOnWriteArrayList<>();
    @Override public void onCreate(Bundle args){start();}
    @Override public void callActivityOnCreate(Activity activity,Bundle b){
        super.callActivityOnCreate(activity,b);
        activity.setShowWhenLocked(true);
        activity.setTurnScreenOn(true);
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        current=activity;
        Uri uri=activity.getIntent().getData();
        if(uri!=null && !own.contains(uri))own.add(uri);
    }
    View find(View v,String name){
        if(name.equals(v.getContentDescription())||name.equals(v.getClass().getSimpleName()))return v;
        if(v instanceof ViewGroup){
            ViewGroup g=(ViewGroup)v;
            for(int i=0;i<g.getChildCount();i++){
                View hit=find(g.getChildAt(i),name);
                if(hit!=null)return hit;
            }
        }
        return null;
    }
    View await(String name){
        View[] hit={null};
        for(int i=0;i<45;i++){
            runOnMainSync(()->hit[0]=find(current.getWindow().getDecorView(),name));
            if(hit[0]!=null && hit[0].getWidth()>0)return hit[0];
            SystemClock.sleep(100);
        }
        throw new AssertionError("Missing "+name);
    }
    void tap(String name){
        View v=await(name);
        runOnMainSync(()->{
            View root=current.getWindow().getDecorView();
            int[] loc=new int[2];v.getLocationInWindow(loc);
            long now=SystemClock.uptimeMillis();
            for(int a=0;a<=1;a++){
                MotionEvent e=MotionEvent.obtain(now,now+a*40,a,loc[0]+v.getWidth()/2f,loc[1]+v.getHeight()/2f,0);
                root.dispatchTouchEvent(e);e.recycle();
            }
        });
        SystemClock.sleep(320);
    }
    void exercise(boolean video)throws Exception{
        Context c=getTargetContext();
        ContentValues v=new ContentValues();
        v.put("_display_name","GalleryFixture"+System.currentTimeMillis()+(video?".mp4":".jpg"));
        v.put("mime_type",video?"video/mp4":"image/jpeg");
        v.put("is_pending",1);
        Uri uri=c.getContentResolver().insert(video?MediaStore.Video.Media.EXTERNAL_CONTENT_URI:
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,v);
        own.add(uri);
        try(OutputStream out=c.getContentResolver().openOutputStream(uri)){
            if(video)try(InputStream in=c.getAssets().open("sample.mp4")){byte[] buf=new byte[65536];for(int n;(n=in.read(buf))>0;)out.write(buf,0,n);}
            else{
                Bitmap b=Bitmap.createBitmap(800,600,Bitmap.Config.ARGB_8888);
                b.eraseColor(Color.BLUE);
                b.compress(Bitmap.CompressFormat.JPEG,95,out);
                b.recycle();
            }
        }
        v.clear();
        v.put("is_pending",0);
        if(c.getContentResolver().update(uri,v,null,null)!=1)throw new AssertionError("fixture publish");
        long sourceId=ContentUris.parseId(uri)*(video?-1:1);
        long sourceTime=1700000000000L;
        CaptureDates.apply(c.getSharedPreferences("capture_dates",0).edit()
            .putLong(Long.toString(sourceId),sourceTime));
        MediaIndex.Scan library=new MediaIndex.Scan(false,false);
        if(video)library.add(ContentUris.parseId(own.get(0)),sourceTime+1000,0,0,1,0);
        library.add(sourceId,sourceTime,0,video?12000:0,video?2:1,0);
        MediaIndex album=new MediaIndex(library,0,false,null,null);
        java.lang.reflect.Field ref=VideoBridge.class.getDeclaredField("source");
        ref.setAccessible(true);
        ref.set(null,new java.lang.ref.WeakReference<>(album));
        Activity a=startActivitySync(new Intent(c,VideoBridge.class).setData(album.uri(album.count-1))
            .putExtra("index",album.count-1).putExtra("video",video).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        SystemClock.sleep(1000);
        tap("Edit");
        EditorStage stage=(EditorStage)await("EditorStage");
        if(!video){
            await("Vivid");
            tap("Auto");tap("Rotate");tap("Crop");tap("Vivid");
            if(!stage.auto||stage.turns!=1||!stage.cropping||stage.look!=1)throw new AssertionError("tools "+stage.auto+" "+stage.turns+" "+stage.cropping+" "+stage.look);
            runOnMainSync(()->{
                motion(stage,0,stage.box.left,stage.box.top);
                motion(stage,2,stage.box.left+stage.box.width()/4,stage.box.top);
                motion(stage,1,stage.box.left,stage.box.top);
            });
        } else{
            SystemClock.sleep(1000);
            if(stage.duration<10000)throw new AssertionError("duration "+stage.duration);
            runOnMainSync(()->{
                float y=stage.getHeight()-stage.dp(40);
                motion(stage,0,stage.handle(2500),y);motion(stage,1,stage.handle(2500),y);
                motion(stage,0,stage.handle(8200),y);motion(stage,1,stage.handle(8200),y);
            });
            SystemClock.sleep(300);
            runOnMainSync(()->{stage.save();stage.copy.cancel();});
            if(stage.copy!=null || current!=a)throw new AssertionError("stop");
            SystemClock.sleep(350);
        }
        tap("Save copy");
        for(int i=0;i<300 && !stage.closed;i++)SystemClock.sleep(100);
        if(current!=a || !stage.closed)throw new AssertionError("export must stay in the current viewer");
        Uri output=current.getIntent().getData();
        long copyId=ContentUris.parseId(output)*(video?-1:1);
        if(copyId==sourceId)throw new AssertionError("source changed");
        own.add(output);
        CaptureDates snapshot=new CaptureDates();
        String key=Long.toString(copyId);
        if(!Long.valueOf(sourceTime).equals(snapshot.snapshot(c).get(key)) ||
            snapshot.edits.get(key).root!=sourceId)throw new AssertionError("lost placement");
        verifyScan(a,uri,sourceId,copyId,video);
        SystemClock.sleep(700);
        if(video){
            swipe(a,true,own.get(0));
            swipe(a,false,output);
        }
        swipe(a,false,uri);
        swipe(a,true,output);
        runOnMainSync(a::onBackPressed);
        SystemClock.sleep(800);
        if(!a.isFinishing() && !a.isDestroyed())throw new AssertionError("Back returned to a second viewer");
        try(android.database.Cursor row=c.getContentResolver().query(output,
                new String[]{"is_pending","_size","relative_path"},null,null,null)){
            if(row==null||!row.moveToFirst()||row.getInt(0)!=0||row.getLong(1)<=0||
                !row.getString(2).equals(ViewerFiles.details(c.getContentResolver(),uri,false,false).path))
                throw new AssertionError("missing published copy after Back");
        }
        if(video){
            MediaMetadataRetriever r=new MediaMetadataRetriever();
            try{
                r.setDataSource(c,output);
                int ms=Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                if(Math.abs(ms-5700)>120)throw new AssertionError("trim "+ms);
                if(!"yes".equals(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)))
                    throw new AssertionError("missing audio track");
                android.util.Log.i("EditorChecks","video duration "+ms);
            }finally{r.release();}
        }else{
            Bitmap b=ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(),output));
            if(b.getWidth()!=450||b.getHeight()!=800)throw new AssertionError("crop "+b.getWidth()+"x"+b.getHeight());
            android.util.Log.i("EditorChecks","photo 450x800");
        }
    }
    void verifyScan(Activity activity,Uri source,long original,long copy,boolean video)throws Exception{
        ViewerFiles.Details details=ViewerFiles.details(activity.getContentResolver(),source,false,false);
        MediaStoreBridge[] bridge=new MediaStoreBridge[1];
        runOnMainSync(()->bridge[0]=new MediaStoreBridge(activity));
        try{
            java.lang.reflect.Method read=MediaStoreBridge.class.getDeclaredMethod("readCollections",
                int.class,MediaIndex.Scan.class,CancellationSignal.class,boolean.class,String.class,long[].class);
            read.setAccessible(true);
            long[] ids={original,copy};
            Arrays.sort(ids);
            for(String path:new String[]{details.volume+":"+details.path,":Recent",video?":Videos":null}){
                MediaIndex.Scan scan=new MediaIndex.Scan(false,true);
                read.invoke(bridge[0],3,scan,new CancellationSignal(),false,path,ids);
                for(boolean ascending:new boolean[]{false,true}){
                    MediaIndex sorted=new MediaIndex(scan,video?2:1,ascending,null,null);
                    if(sorted.count!=2 || sorted.id(0)!=copy || sorted.id(1)!=original)
                        throw new AssertionError("copy placement "+path+" count="+sorted.count);
                }
            }
        }finally{runOnMainSync(bridge[0]::close);}
    }
    void swipe(Activity activity,boolean right,Uri expected)throws Exception{
        runOnMainSync(()->{
            View decor=activity.getWindow().getDecorView();
            int w=decor.getWidth(),h=decor.getHeight();
            long now=SystemClock.uptimeMillis();
            for(int i=0;i<=6;i++){
                MotionEvent e=MotionEvent.obtain(now,now+20*i,i==0?0:i==6?1:2,
                    w*(right?.15f+.11f*i:.85f-.11f*i),h*.5f,0);
                activity.dispatchTouchEvent(e);
                e.recycle();
            }
        });
        SystemClock.sleep(800);
        java.lang.reflect.Field field=VideoBridge.class.getDeclaredField("uri");
        field.setAccessible(true);
        if(ContentUris.parseId((Uri)field.get(activity))!=ContentUris.parseId(expected))
            throw new AssertionError("swipe "+right+" expected "+expected+" got "+field.get(activity));
    }
    void motion(View view,int action,float x,float y){
        long now=SystemClock.uptimeMillis();
        MotionEvent e=MotionEvent.obtain(now,now,action,x,y,0);
        view.dispatchTouchEvent(e);e.recycle();
    }
    void folders(){
        MediaIndex.Scan scan=new MediaIndex.Scan(true,false);
        scan.directories.put("primary:DCIM/",0);
        scan.directories.put("sd:Download/",1);
        scan.add(5,300,3,0,0,60);
        scan.add(-8,200,2,1000,1,40);
        scan.add(-9,150,1,900,0,20);
        MediaIndex index=new MediaIndex(scan,0,false,null,null);
        for(int sort=100;sort<=104;sort++){
            MediaStoreBridge.Row row=index.sortedFolders(sort).get(0);
            if(row.folders.size()!=2 || row.folders.get(0).count!=3 || row.folders.get(1).count!=2 ||
                row.folders.get(1).bytes!=60 || !row.items.get(1).video ||
                ContentUris.parseId(row.items.get(0).uri)!=5 || ContentUris.parseId(row.items.get(1).uri)!=8)
                throw new AssertionError("Pinned folders "+sort);
        }
    }
    @Override public void onStart(){
        Bundle b=new Bundle();
        try{
            folders();exercise(false);exercise(true);
            b.putString("result","PASS");
        }catch(Throwable error){b.putString("result",android.util.Log.getStackTraceString(error));}
        finally{
            for(Uri u:own)try{getTargetContext().getContentResolver().delete(u,null,null);}catch(Exception ignored){}
            finish(Activity.RESULT_OK,b);
        }
    }
}
