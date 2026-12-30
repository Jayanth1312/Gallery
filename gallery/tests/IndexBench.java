package dev.bloodnative.tour;

import android.content.ContentUris;
import android.provider.MediaStore;
import java.time.*;
import java.util.*;
import dev.bloodnative.tour.MediaStoreBridge.*;

// ADB app_process harness. No permissions, media queries, or device files required.
public final class IndexBench {
    static long time(int i) { return i%117==0 ? 0 : 1700000000000L - (i*7213L%20003)*600000L; }

    static int run(int n) {
        MediaIndex.Scan scan = new MediaIndex.Scan(false,false);
        scan.reserve(n);
        for (int i=1; i<=n; i++) {
            boolean video = i%8==0;
            scan.add(video ? -i : i,time(i),123,video ? 63000 : 0, video ? 2 : 1,0);
        }
        MediaIndex index = new MediaIndex(scan,0,false,null,null);
        if (index.count != n) throw new AssertionError("count");
        for (int i=1;i<Math.min(index.size()-1,21);i++) index.get(i);
        return index.size()-2;
    }

    static void verifyTimeline() {
        int timeline = MediaStoreBridge.PHOTOS_TIMELINE;
        String[] paths = {"DCIM/Camera/", "Pictures/Screenshots/", "Download/", "Movies/",
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/",
            "WhatsApp/Media/WhatsApp Video/", "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents/"};
        MediaIndex.Scan library = new MediaIndex.Scan(false,true);
        for (int i=0;i<paths.length;i++) {
            int flag = MediaStoreBridge.timelineFlag(paths[i]);
            if (flag!=(i<4 ? timeline : 0)) throw new AssertionError("timeline folder "+i);
            boolean video = i==3 || i==5;
            library.add(video ? -i-1 : i+1,time(i),1,0,flag | (video ? 2 : 1) | 8,0);
        }
        MediaIndex photos = new MediaIndex(library,timeline,false,null,null);
        if (photos.count!=4 || photos.videoCount!=1 ||
            new MediaIndex(library,timeline|1,false,null,null).count!=3 ||
            new MediaIndex(library,timeline|2,true,null,null).count!=1 ||
            new MediaIndex(library,8,false,null,null).count!=7 ||
            new MediaIndex(library,0,false,null,null).count!=7)
            throw new AssertionError("Photos scope leaked into other views");
    }

    static void verifyPeriods() {
        MediaIndex.Scan scan = new MediaIndex.Scan(false,false);
        ZoneId zone=ZoneId.systemDefault();
        LocalDate first=LocalDate.of(2023,12,1);
        for (int i=0;i<2200;i++) {
            long time=i<60 ? 0 : first.plusDays((i-60)/3).atStartOfDay(zone).toInstant().toEpochMilli();
            scan.add(i+1,time,0,0,1,0);
        }
        for (boolean oldest:new boolean[]{true,false}) {
            MediaIndex base=new MediaIndex(scan,0,oldest,null,null);
            for (int width:new int[]{7,10,14,20,30}) {
                MediaIndex data=base.withColumns(width);
                String previous=null;
                for (int r=data.first;r<data.size()-1;r++) {
                    Row row=data.get(r);
                    long time=scan.data[data.order[row.items.get(0).index]*MediaIndex.STRIDE+1];
                    LocalDate date=Instant.ofEpochMilli(time).atZone(zone).toLocalDate();
                    String label=time==0 ? "Unknown date" : width>=14 ? Integer.toString(date.getYear())
                        : date.format(java.time.format.DateTimeFormatter.ofPattern("MMM yyyy"));
                    if (!Objects.equals(row.period,label.equals(previous) ? null : label))
                        throw new AssertionError("period at row "+r+" width "+width);
                    previous=label;
                }
            }
        }
    }

    static void verify() {
        verifyPeriods();
        verifyTimeline();
        int[] stops = {3,4,5,7,10,14,20,30};
        for (int i=0;i<stops.length;i++)
            if (MediaStoreBridge.zoomPosition(stops[i])!=i) throw new AssertionError("zoom stop");
        float last = 0;
        int turn = (stops[stops.length-1]+2)*100;
        for (int frame=0;frame<=2*turn;frame++) {
            float columns = (turn-Math.abs(turn-frame))/100f;
            float value = MediaStoreBridge.zoomPosition(columns);
            if (value<0 || value>stops.length-1 || Math.abs(value-last)>0.011f ||
                (frame<=turn ? value<last : value>last)) throw new AssertionError("zoom reversal");
            last = value;
        }
        if (MediaStoreBridge.zoomEdgeShift(300,2000,true,100,900)!=-200 ||
            MediaStoreBridge.zoomEdgeShift(-800,750,false,100,900)!=150 ||
            MediaStoreBridge.zoomEdgeShift(300,600,true,100,900)!=-200 ||
            MediaStoreBridge.zoomEdgeShift(-1000,1200,false,100,900)!=0)
            throw new AssertionError("zoom boundaries");
        MediaIndex.Scan photos = new MediaIndex.Scan(false,false);
        for (int i=1;i<=213;i++) photos.add(i,1700000000000L-i/37*86400000L,1,0,1,0);
        MediaIndex base = new MediaIndex(photos,0,false,"Limited",null);
        MediaIndex grid = base;
        for (int width : new int[]{3,4,7,10,14,20,30,20,3,5}) {
            grid = grid.withColumns(width);
            if (width==30 && (grid.get(grid.first).items.size()!=30 ||
                grid.get(grid.size()-2).items.size()!=3)) throw new AssertionError("30-column rows");
            int item = 0;
            for (int r=grid.first;r<grid.size()-1;r++) {
                Row row = grid.get(r);
                if (row.items.size()>width || (width>5 && row.items.isEmpty())) throw new AssertionError("density");
                for (Item tile:row.items) {
                    if (tile.index!=item || grid.rowFor(item)!=r || grid.id(item)!=base.id(item))
                        throw new AssertionError("zoom anchor");
                    item++;
                }
            }
            if (item!=base.count) throw new AssertionError("lost photos");
        }
        if (grid!=base) throw new AssertionError("default layout");
        MediaIndex.Scan discarded=new MediaIndex.Scan(false,false);
        discarded.trash=true;
        for (int i=1;i<=17;i++) discarded.add(i,time(i),100,0,1,1800000000L);
        MediaIndex trashIndex=new MediaIndex(discarded,0,false,null,null);
        if (trashIndex.offsets.length!=5 || trashIndex.get(1).items.size()!=5 ||
            trashIndex.get(4).items.size()!=2 || trashIndex.rowFor(16)!=4)
            throw new AssertionError("Bin must have compact five-column rows");
        float[] pinch={1,0,0,2,-190,-390,30,60,400,800,400,800,1};
        if (!MediaPlan.gesture(pinch) || pinch[0]!=2 || pinch[1]!=220 || pinch[2]!=450)
            throw new AssertionError("pinch anchor and moving midpoint");
        pinch[3]=1;
        pinch[6]=pinch[7]=pinch[12]=0;
        if (!MediaPlan.gesture(pinch) || pinch[1]!=200 || pinch[2]!=400)
            throw new AssertionError("settle to edges");
        pinch[3]=0;
        if (!MediaPlan.gesture(pinch) || pinch[0]!=1 || pinch[1]!=0 || pinch[2]!=0)
            throw new AssertionError("zoom out");
        SelectionRange drag=new SelectionRange();
        drag.bits.set(1);
        drag.bits.set(9);
        drag.begin(3);
        drag.extend(15);
        if (drag.bits.cardinality()!=14) throw new AssertionError("swipe across groups");
        drag.extend(5);
        if (drag.bits.cardinality()!=5 || !drag.bits.get(9)) throw new AssertionError("reverse swipe");
        drag.extend(0);
        if (drag.bits.cardinality()!=5 || drag.bits.get(4)) throw new AssertionError("cross anchor");
        drag.begin(1);
        drag.extend(9);
        if (drag.bits.cardinality()!=1 || !drag.bits.get(0)) throw new AssertionError("deselect");
        drag.extend(2);
        if (!drag.bits.get(9) || drag.bits.get(1) || !drag.bits.get(3))
            throw new AssertionError("reverse deselection");
        MediaIndex.Scan scan = new MediaIndex.Scan(false,false);
        for (int i=1;i<=20003;i++) scan.add(i%8==0 ? -i : i,time(i),123,63000,i%8==0 ? 2 : 1,0);
        MediaIndex index = new MediaIndex(scan,0,false,null,null);
        int count=0;
        long previous=Long.MAX_VALUE;
        for (int row=1;row<index.size()-1;row++) {
            Row value = index.get(row);
            if (value.items.size()>5) throw new AssertionError("columns");
            for (Item item:value.items) {
                if (item.index != count++) throw new AssertionError("index");
                long time = time((int)ContentUris.parseId(item.uri));
                if (time>previous) throw new AssertionError("date order");
                previous=time;
                if (count%1000==0 && index.locate(item.uri.toString(),false,0)!=row)
                    throw new AssertionError("anchor");
            }
        }
        if (count!=20003) throw new AssertionError("coverage");
        MediaIndex videos = new MediaIndex(scan,2,true,null,null);
        if (!index.summary.equals("17503 photos, 2500 videos") ||
                !videos.summary.equals("0 photos, 2500 videos")) throw new AssertionError("filtered totals");
        MediaIndex.Scan pair = new MediaIndex.Scan(false,false);
        pair.add(1,time(1),123,0,1,0);
        pair.add(-2,0,123,63000,2,0);
        MediaIndex sample = new MediaIndex(pair,0,false,"Limited",null);
        String date = Instant.ofEpochMilli(time(1)).atZone(ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy"));
        if (!sample.summary.equals("1 photo, 1 video") || !sample.scrollDate(0).equals(date)
                || !sample.scrollDate(sample.first+1).equals(date)
                || !sample.scrollDate(sample.size()-1).equals("Unknown date"))
            throw new AssertionError("pull summary or scrub date");
        MediaIndex.Scan folders = new MediaIndex.Scan(true,false);
        folders.directories.put("primary:DCIM/",0);
        folders.add(1,100,1,0,0,45);
        folders.add(-2,200,1,0,0,20);
        MediaIndex albums = new MediaIndex(folders,0,false,null,null);
        Row card = albums.get(1);
        if (albums.scan.size != 1) throw new AssertionError("folder cache retained non-covers");
        folders.directories.put("primary:Downloads/",1);
        folders.add(3,300,1,0,1,100);
        MediaIndex sorted = new MediaIndex(folders,0,false,null,null);
        Row covers = sorted.get(1);
        if (sorted.scan.size != 2 || sorted.id(0) != 3 || sorted.id(1) != -2 ||
            covers.folders.get(0).bytes != 100 || covers.folders.get(1).count != 2)
            throw new AssertionError("cached folder order or totals");
        folders.add(4,50,1,0,1,1);
        if (sorted.same(new MediaIndex(folders,0,false,null,null)))
            throw new AssertionError("changed folder with same cover");
        folders.add(5,40,500,0,0,1000);
        MediaIndex recent = new MediaIndex(folders,0,false,null,null);
        if (recent.id(0)!=3 || recent.sortedFolders(101).id(0)!=-2 ||
                recent.sortedFolders(102).id(0)!=3 || recent.sortedFolders(103).id(0)!=-2 ||
                recent.sortedFolders(104).id(0)!=-2 || recent.sortedFolders(104).sortedFolders(100).id(0)!=3)
            throw new AssertionError("folder sort modes");
        MediaIndex.Tabs tabs = new MediaIndex.Tabs();
        tabs.checkAccess(3,false);
        tabs.put(0,index);
        tabs.put(1,albums);
        tabs.putFolder("primary:Camera/",index);
        index.savedRow=24;
        index.savedTop=-15;
        if (tabs.folder("primary:Camera/")!=index || tabs.folder("primary:Camera/").savedRow!=24 ||
            tabs.folder("primary:Camera/").savedTop!=-15 || tabs.folder("sd:Camera/")!=null)
            throw new AssertionError("folder reopen");
        for (int i=0;i<3;i++) tabs.putFolder("album"+i,albums);
        tabs.folder("primary:Camera/");
        tabs.putFolder("album3",albums);
        if (tabs.folder("album0")!=null || tabs.folder("primary:Camera/")!=index)
            throw new AssertionError("folder LRU");
        if (tabs.library()!=index.scan) throw new AssertionError("favourites scan reuse");
        MediaIndex.Scan starred=new MediaIndex.Scan(false,false);
        starred.add(1,100,0,0,1,0);
        starred.add(2,200,0,0,9,0);
        starred.add(-3,300,0,0,10,0);
        MediaIndex liked=new MediaIndex(starred,8,false,null,null);
        tabs.put(3,liked);
        if (tabs.get(3,8,false).count!=2 || liked.id(0)!=-3 ||
                new MediaIndex(starred,8,true,null,null).id(0)!=2)
            throw new AssertionError("favourites projection");
        MediaIndex bin = new MediaIndex(new MediaIndex.Scan(false,false),0,false,null,"Empty");
        tabs.put(2,bin);
        for (int i=0; i<10; i++) {
            if (tabs.get(0,0,false)!=index || tabs.get(1,0,false)!=albums || tabs.get(2,0,false)!=bin)
                throw new AssertionError("tab cache miss");
        }
        if (tabs.get(0,1,false)!=null || tabs.get(0,0,true)!=null) throw new AssertionError("filter mismatch");
        tabs.checkAccess(4,false);
        if (tabs.get(0,0,false)!=null || tabs.get(1,0,false)!=null || tabs.folder("primary:Camera/")!=null || tabs.get(3,8,false)!=null) throw new AssertionError("changed access");
        tabs.put(0,index);
        tabs.checkAccess(4,true);
        if (tabs.get(0,0,false)!=null) throw new AssertionError("changed selection");
        if (card.folders.get(0).bytes!=65 || !card.items.get(0).video) throw new AssertionError("folders");
        int[] budget = {96,2,1,720,0,0,0};
        int[] order = new int[10];
        int[] size = {4000,3000,1080,1920};
        float[] v = {1,0,0,2,0,0,8,4,400,800,400,200};
        if (!MediaPlan.budget(budget) || MediaPlan.retention(15)!=0 || budget[0]!=12 || budget[1]!=1 ||
            MediaPlan.previews(order,5,6,100,true,4,false)!=10 || order[9]!=4 ||
            !MediaPlan.fit(size) || size[1]!=810 || !MediaPlan.gesture(v) ||
            v[0]!=2 || v[1]!=8 || v[2]!=0 || MediaPlan.page(0,2,-200,100)!=1)
            throw new AssertionError("native bridge");
        System.out.println("Index, anchor, folder, tab cache and JNI checks passed");
    }

    public static void main(String[] args) {
        int n = 20003;
        long[] times = new long[11];
        int rows=0;
        for (int i=-15; i<times.length; i++) {
            long start = System.nanoTime();
            rows = run(n);
            if (i>=0) times[i] = (System.nanoTime()-start)/1000;
        }
        Arrays.sort(times);
        System.out.println("items="+n+" rows="+rows+" microseconds="+Arrays.toString(times));
        verify();
    }
}
