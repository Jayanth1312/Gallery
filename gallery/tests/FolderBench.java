package dev.bloodnative.tour;

import java.util.Arrays;
import dev.bloodnative.tour.MediaStoreBridge.FolderLookup;

// Local index costs only. No device I/O, Android layout or decoding.
public final class FolderBench {
    private static volatile int sink;
    // Keep the candidate out of the live cache until device measurements justify it.
    private static int[] plan(MediaIndex.Scan photos, MediaIndex.Scan cards) {
        if (photos.size!=cards.size) return null;
        int[] flat=new int[photos.size+cards.directories.size()+1];
        return MediaPlan.membership(photos.data,cards.data,photos.size,flat) ? flat : null;
    }

    private static void compare(MediaIndex.Scan photos, MediaIndex.Scan cards) {
        int base=cards.directories.size()+1;
        FolderLookup reference=FolderLookup.build(photos,cards,3);
        int[] flat=plan(photos,cards);
        if (flat==null || flat[0]!=0 || flat[base-1]!=photos.size) throw new AssertionError("offsets");
        cards.directories.forEach((name,id) -> {
            int[] group=reference.members.get(name);
            if (flat[id+1]-flat[id]!=group.length) throw new AssertionError(name);
            for (int i=0;i<group.length;i++)
                if (flat[base+flat[id]+i]!=group[i]) throw new AssertionError("order "+name);
        });
        long[] grouped=new long[41], bulk=new long[41];
        for (int i=-15;i<41;i++) for (int j=0;j<2;j++) {
            boolean javaPath=((i+j)&1)==0;
            long start=System.nanoTime();
            sink=javaPath ? FolderLookup.build(photos,cards,3).members.size() : plan(photos,cards)[base-1];
            if (i>=0) (javaPath ? grouped : bulk)[i]=System.nanoTime()-start;
        }
        Arrays.sort(grouped);
        Arrays.sort(bulk);
        System.out.println(photos.size+" records, median ns grouped="+grouped[20]+" Blood/JNI="+bulk[20]);
    }

    public static void main(String[] args) {
        MediaIndex.Scan photos = new MediaIndex.Scan(false,false);
        MediaIndex.Scan cards = new MediaIndex.Scan(true,false);
        for (int i=0;i<20;i++) cards.directories.put("primary:Folder"+i+"/",i);
        for (int i=1;i<=20003;i++) {
            long id = i%8==0 ? -i : i;
            long time = IndexBench.time(i);
            int folder = i%3==0 ? 0 : 1+i%19;
            photos.add(id,time,123,id<0 ? 63000 : 0,id<0 ? 2 : 1,0);
            cards.add(id,time,123,0,folder,450);
            if (i==200) compare(photos,cards);
        }
        compare(photos,cards);
        FolderLookup cache = FolderLookup.build(photos,cards,3);
        String path="primary:Folder0/";
        if (cache==null || cache.select(path,false,1)!=null || cache.select(path,true,3)!=null ||
            cache.select("missing",false,3)!=null) throw new AssertionError("unsafe reuse");
        cards.data[0]=-photos.data[0];
        if (plan(photos,cards)!=null) throw new AssertionError("signed ID");
        if (FolderLookup.build(photos,cards,3)!=null) throw new AssertionError("provider order");
        MediaIndex.Scan slice = cache.select(path,false,3);
        if (slice.size!=6667) throw new AssertionError("membership count");
        for (int i=0;i<slice.size;i++) for (int j=0;j<6;j++)
            if (slice.data[i*6+j]!=photos.data[(i*3+2)*6+j]) throw new AssertionError("record mismatch");
        MediaIndex ready=new MediaIndex(slice,0,false,null,null);
        MediaIndex.Tabs tabs=new MediaIndex.Tabs();
        tabs.putFolder(path,ready);
        long[] build=new long[41], hit=new long[41];
        for (int i=-15;i<41;i++) {
            long start=System.nanoTime();
            MediaIndex fresh=new MediaIndex(cache.select(path,false,3),0,false,null,null);
            sink=fresh.count;
            long elapsed=System.nanoTime()-start;
            if (!fresh.same(ready)) throw new AssertionError("snapshot");
            start=System.nanoTime();
            for (int j=0;j<1000;j++) sink=tabs.folder(path).count;
            if (i>=0) {
                hit[i]=(System.nanoTime()-start)/1000;
                build[i]=elapsed;
            }
        }
        tabs.clear();
        if (tabs.folder(path)!=null) throw new AssertionError("invalidation");
        Arrays.sort(build);
        Arrays.sort(hit);
        System.out.println("6667 items: build median ns="+build[20]+" cached lookup median ns="+hit[20]);
    }
}
