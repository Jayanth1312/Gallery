package dev.bloodnative.tour;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.*;

public final class ViewerChecks {
    private static SharedPreferences memoryPrefs() {
        Map<String,Object> values=new HashMap<>();
        ClassLoader loader=ViewerChecks.class.getClassLoader();
        SharedPreferences.Editor editor=(SharedPreferences.Editor)Proxy.newProxyInstance(loader,
            new Class[]{SharedPreferences.Editor.class},(self,method,args) -> {
                switch(method.getName()) {
                    case "putBoolean": case "putLong":
                        values.put((String)args[0],args[1]);
                        return self;
                    case "apply": return null;
                    default: throw new AssertionError(method);
                }
            });
        return (SharedPreferences)Proxy.newProxyInstance(loader,new Class[]{SharedPreferences.class},
            (self,method,args) -> {
                switch(method.getName()) {
                    case "getLong": return values.getOrDefault(args[0],args[1]);
                    case "getAll": return new HashMap<>(values);
                    case "edit": return editor;
                    default: throw new AssertionError(method);
                }
            });
    }

    private static void verifyDates() {
        SharedPreferences prefs=memoryPrefs();
        android.content.Context context=new android.content.ContextWrapper(null) {
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                if (!"capture_dates".equals(name)) throw new AssertionError(name);
                return prefs;
            }
        };
        CaptureDates photos=new CaptureDates(), folder=new CaptureDates();
        Map<String,?> initial=photos.snapshot(context);
        folder.snapshot(context);
        if (initial!=photos.snapshot(context)) throw new AssertionError("snapshot copied");
        CaptureDates.apply(prefs.edit().putLong("42",123L));
        if (!initial.isEmpty() || !Long.valueOf(123).equals(folder.snapshot(context).get("42")))
            throw new AssertionError("single date invalidation");
        CaptureDates.apply(prefs.edit().putLong("42",456L).putLong("-1",789L));
        if (!Long.valueOf(456).equals(photos.snapshot(context).get("42")) ||
                !Long.valueOf(789).equals(folder.snapshot(context).get("-1")))
            throw new AssertionError("batch date invalidation");
    }

    static void verifyPaging() {
        if (!GalleryPager.horizontal(0,-90,15) || !GalleryPager.horizontal(1,90,15)
            || GalleryPager.horizontal(0,90,15) || GalleryPager.horizontal(1,-90,15)
            || GalleryPager.horizontal(0,-30,90) || GalleryPager.horizontal(1,40,40))
            throw new AssertionError("page axis lock");
        for (int from=0;from<=1;from++) {
            int direction=from==0 ? 1 : -1;
            float shortDrag=from+direction*0.05f;
            if (GalleryPager.destination(from,shortDrag,0,3)!=from
                || GalleryPager.destination(from,shortDrag,-direction*1800,3)==from
                || GalleryPager.destination(from,from+direction*0.3f,0,3)==from
                || GalleryPager.destination(from,from+direction*0.3f,direction*1800,3)!=from)
                throw new AssertionError("page threshold or reversal");
            for (float start:new float[]{0,0.02f,0.3f,0.85f,1}) {
                float[] frame=new float[34];
                frame[0]=1080;
                frame[1]=2400;
                frame[2]=3;
                frame[12]=start;
                frame[13]=from;
                frame[14]=-direction*3;
                float previous=start;
                for (int i=0;i<=60;i++) {
                    frame[11]=i/60f;
                    if (!MediaPlan.motion(frame,8) || frame[33]<=0 ||
                        Math.abs(frame[22]-from)>Math.abs(previous-from)+0.00001f)
                        throw new AssertionError("page settling");
                    previous=frame[22];
                }
                if (Math.abs(previous-from)>0.00001f) throw new AssertionError("page end");
            }
        }
    }

    public static void main(String[] args) {
        verifyPaging();
        verifyDates();
        SharedPreferences store=memoryPrefs();
        Favourites grid=new Favourites(store);
        Favourites viewer=new Favourites(store);
        if (!viewer.contains(2,true) || grid.contains(1,false)) throw new AssertionError("system favourite");
        viewer.set(1,true);
        viewer.set(2,false);
        if (!grid.reload() || grid.reload() || !grid.contains(1,false) || grid.contains(2,true)
                || grid.contains(-1,false)) throw new AssertionError("viewer to grid");
        Favourites fresh=new Favourites(store);
        if (!fresh.contains(1,false) || fresh.contains(2,true)) throw new AssertionError("reopen");
        fresh.set(1,false);
        if (!grid.reload() || grid.contains(1,false)) throw new AssertionError("unstar");
        fresh.set(-1,true);
        if (!grid.reload()) throw new AssertionError("video star revision");
        long[] records = {1,0,0,0,9,0, -1,0,0,0,18,0, 1,0,0,0,25,0, 3,0,0,0,9,0};
        grid.apply(records,1,4);
        if (records[4]!=9 || records[10]!=26 || records[16]!=17 || records[22]!=9)
            throw new AssertionError("partial scan, signed IDs or filter flags");
        MediaIndex.Scan scan = new MediaIndex.Scan(false,true);
        scan.add(1,100,0,0,9,0);
        scan.add(-1,200,0,0,2,0);
        MediaIndex original = new MediaIndex(scan,8,false,null,null);
        MediaIndex changed = new MediaIndex(scan.withStars(grid),8,false,null,null);
        if (original.count!=1 || original.id(0)!=1 || changed.count!=1 || changed.id(0)!=-1)
            throw new AssertionError("filtered grid refresh or viewer snapshot");
        fresh.set(-1,false);
        grid.reload();
        MediaIndex empty = new MediaIndex(changed.scan.withStars(grid),8,false,null,"Empty");
        if (empty.count!=0 || changed.count!=1 || empty.empty==null)
            throw new AssertionError("last favourite removal");
        fresh.set(-1,true);
        grid.reload();
        if (new MediaIndex(empty.scan.withStars(grid),8,false,null,null).count!=1)
            throw new AssertionError("undo removal");
        float[] frame = new float[34];
        frame[0]=600; frame[1]=1200; frame[2]=1; frame[3]=8; frame[5]=1; frame[6]=-180;
        if (!MediaPlan.motion(frame,0) || frame[10]!=1 || frame[22]!=-180 ||
            !MediaPlan.motion(frame,1) || frame[32]!=1 || frame[33]<=0)
            throw new AssertionError("swipe JNI");
        frame[11]=1;
        if (!MediaPlan.motion(frame,3) || frame[31]!=0)
            throw new AssertionError("swipe endpoint");
        if (!ViewerFiles.extension("my.photo.JPG").equals(".JPG")) throw new AssertionError("extension");
        if (!ViewerFiles.checkedName("  \u00e9.jpg  ").equals("\u00e9.jpg")) throw new AssertionError("trim");
        if (MediaPlan.validYear(1969) || !MediaPlan.validYear(1970) || !MediaPlan.validYear(2037) ||
            MediaPlan.validYear(2038)) throw new AssertionError("year");
        for (String bad:new String[]{"","a\0b",".","..","./x","a/b","a\\b","   "}) {
            try {
                ViewerFiles.checkedName(bad);
                throw new AssertionError("invalid name accepted");
            } catch (IllegalArgumentException expected) {}
        }
        System.out.println("Favourite refresh, empty state, undo, motion bridge and name checks passed");
    }
}
