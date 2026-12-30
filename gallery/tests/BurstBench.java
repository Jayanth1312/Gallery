package dev.bloodnative.tour;

import java.util.Arrays;
import java.util.Random;
import dev.bloodnative.tour.MediaIndex.Scan;

// Synthetic observer timings and real Blood/JNI index updates. No MediaStore I/O.
public final class BurstBench {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void batches() {
        MediaChanges queue = new MediaChanges();
        queue.add(10,0);
        check(queue.delay(0)==0,"idle capture delayed");
        queue.add(10,14);
        queue.add(-9,23);
        check(queue.delay(23)==0,"a new notification moved the deadline");
        check(Arrays.equals(queue.take(24),new long[]{-9,10}),"IDs not deduplicated");
        queue.add(11,25);
        check(queue.delay(25)==47,"burst pacing");
        for (int i=26;i<120;i++) queue.add(12,i);
        check(queue.delay(120)==0,"continuous writes starved the reader");
        check(queue.take(120).length==2,"events during scan lost");
        for (int i=1;i<=MediaChanges.LIMIT+1;i++) queue.add(i,122);
        check(queue.take(216).length==0,"bulk changes need a full refresh");
        queue.add(10,217);
        queue.add(0,220);
        check(queue.take(312).length==0 && !queue.pending(),"unknown URI must supersede item updates");
    }

    private static void changes() {
        check(MediaStoreBridge.changedId(android.net.Uri.parse("content://media/external_primary/images/media/17"))==17,"primary screenshot");
        check(MediaStoreBridge.changedId(android.net.Uri.parse("content://media/external_primary/video/media/18"))==-18,"primary video");
        check(MediaStoreBridge.changedId(android.net.Uri.parse("content://media/external/images/media"))==0,"collection");
        int timeline = MediaStoreBridge.PHOTOS_TIMELINE;
        Scan library = new Scan(false,true);
        library.add(10,100,1,0,1|timeline,0);
        MediaIndex before = new MediaIndex(library,timeline,false,null,null);
        long[] captures = {-12,11};
        Scan published = new Scan(false,true);
        published.add(11,200,2,0,1|4|timeline,0);
        check(Arrays.equals(library.unpublished(captures,published),new long[]{-12}),"video pending");
        Scan partial = library.patch(captures,published);
        MediaIndex photo = new MediaIndex(partial,timeline,false,null,null,before);
        check(photo.count==2 && photo.id(0)==11,"new screenshot");
        Scan video = new Scan(false,true);
        video.add(-12,300,3,5000,2|timeline,0);
        Scan complete = partial.patch(new long[]{-12},video);
        MediaIndex both = new MediaIndex(complete,timeline,false,null,null,photo);
        check(both.count==3 && both.id(0)==-12 && both.videoCount==1,"published video");
        Scan prior = new Scan(false,true);
        prior.add(1,100,10,0,5,0);
        prior.add(-2,200,20,5000,2,0);
        prior.add(3,300,30,0,1,0);
        Scan delta = new Scan(false,true);
        check(Arrays.equals(prior.unpublished(new long[]{-8,-2,1,4},delta),new long[]{-8,4}),"retry only pending inserts");
        check(prior.unpublished(new long[]{-2,1},delta)==null,"no polling deletions");
        check(prior.patch(new long[]{4},delta)==prior,"pending file triggered a rebuild");
        delta.add(1,100,10,0,5,0);
        check(prior.patch(new long[]{1},delta)==prior,"duplicate triggered a rebuild");
        delta.add(4,400,40,0,5,0);
        delta.add(-2,500,50,7000,2,0);
        check(Arrays.equals(delta.absent(new long[]{-2,1,3,4}),new long[]{3}),"pending recheck IDs");
        Scan updated = prior.patch(new long[]{-2,1,3,4},delta);
        MediaIndex result = new MediaIndex(updated,0,false,null,null);
        check(result.count==3 && result.id(0)==-2 && result.id(1)==4 && result.id(2)==1,"mixed change");
        check(prior.size==3 && prior.data[7]==200 && prior.data[12]==3,"viewer snapshot mutated");
        check(new MediaIndex(updated,4,false,null,null).count==2,"capture filter");
        try {
            prior.patch(new long[]{1},delta);
            throw new AssertionError("unbounded provider result accepted");
        } catch (IllegalArgumentException expected) {}
    }

    private static void compare() {
        Random random = new Random(427);
        for (int trial=0; trial<120; trial++) {
            Scan prior = new Scan(false,true);
            Scan delta = new Scan(false,true);
            int length = random.nextInt(100);
            int added = 1+random.nextInt(64);
            long[] ids = new long[added];
            for (int i=0;i<length+added;i++) {
                long id = (i%4==0 ? -1L : 1L)*(i+1);
                (i<length ? prior : delta).add(id,random.nextInt(8)*1000L,i,0,id<0 ? 2 : 1,0);
                if (i>=length) ids[i-length] = id;
            }
            Arrays.sort(ids);
            int mask = trial%3;
            boolean oldest = trial%2==0;
            MediaIndex before = new MediaIndex(prior,mask,oldest,null,null);
            Scan next = prior.patch(ids,delta);
            MediaIndex merged = new MediaIndex(next,mask,oldest,null,null,before);
            check(merged.same(new MediaIndex(next,mask,oldest,null,null)),"merge mismatch "+trial);
        }
    }

    public static void main(String[] args) {
        batches();
        changes();
        compare();
        Scan prior = new Scan(false,false);
        for (int i=1;i<=20003;i++) prior.add(i,IndexBench.time(i),i,0,1,0);
        MediaIndex before = new MediaIndex(prior,0,false,null,null);
        Scan delta = new Scan(false,false);
        long[] ids = new long[8];
        for (int i=0;i<ids.length;i++) {
            ids[i]=20004+i;
            delta.add(ids[i],1710000000000L,i,0,1,0);
        }
        long[][] times = new long[2][41];
        for (int i=-15;i<41;i++) for (int j=0;j<2;j++) {
            int mode=(i+j)&1;
            long start = System.nanoTime();
            Scan next = prior.patch(ids,delta);
            MediaIndex after = new MediaIndex(next,0,false,null,null,mode==1 ? before : null);
            long elapsed = System.nanoTime()-start;
            check(after.count==20011 && after.id(0)==20011,"newest equal-time shot missing");
            if (i>=0) times[mode][i]=elapsed/1000;
        }
        for (int i=0;i<2;i++) {
            Arrays.sort(times[i]);
            System.out.println((i==0?"full sort":"burst merge")+" microseconds p50="+times[i][20]+" p95="+times[i][38]);
        }
        System.out.println("Burst scheduling, patching and 120 merge comparisons passed");
    }
}
