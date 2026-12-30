package dev.bloodnative.tour;

import java.util.*;

// Run via app_process with the same native libraries as IndexBench.
public final class SelectionBench {
    static volatile int sink;

    static MediaIndex library(int n,boolean mixed) {
        MediaIndex.Scan scan=new MediaIndex.Scan(false,false);
        scan.reserve(n);
        for (int i=1;i<=n;i++) {
            boolean video=mixed && i%8==0;
            scan.add(video ? -i : i,1700000000000L-i,1,0,
                (video ? 2 : 1) | (!mixed || i%3==0 ? 8 : 0),0);
        }
        return new MediaIndex(scan,0,false,null,null);
    }

    static void verify() {
        for (int columns:new int[]{3,5,7,10,14,20,30}) {
            int stop = MediaStoreBridge.settledLevel(MediaStoreBridge.zoomPosition(columns));
            if (stop!=MediaStoreBridge.zoomPosition(columns) ||
                    MediaStoreBridge.selectableColumns(columns)!=(columns==3 || columns==5))
                throw new AssertionError("selection at "+columns+" columns");
        }
        if (MediaStoreBridge.settledLevel(0.9f)!=0 || MediaStoreBridge.settledLevel(1.1f)!=2)
            throw new AssertionError("close and default zoom stops");
        MediaIndex index=library(503,true);
        Random random=new Random(42);
        SelectionRange range=new SelectionRange();
        range.attach(index);
        BitSet expected=new BitSet();
        for (int round=0;round<100;round++) {
            int anchor=random.nextInt(index.count);
            boolean value=random.nextBoolean();
            range.set(anchor,anchor+1,value);
            expected.set(anchor,value);
            BitSet original=(BitSet)expected.clone();
            range.begin(anchor);
            for (int step=0;step<60;step++) {
                int at=step==0 ? anchor : random.nextInt(index.count);
                range.extend(at);
                expected.clear();
                expected.or(original);
                expected.set(Math.min(anchor,at),Math.max(anchor,at)+1,!value);
                int videos=0,unliked=0;
                for (int i=expected.nextSetBit(0);i>=0;i=expected.nextSetBit(i+1)) {
                    if (index.id(i)<0) videos++;
                    if ((index.scan.data[index.order[i]*6+4]&8)==0) unliked++;
                }
                if (!expected.equals(range.bits) || range.count!=expected.cardinality()
                    || range.videos!=videos || range.unliked!=unliked) throw new AssertionError(step);
            }
        }
        range.set(0,index.count,true);
        if (range.count!=503 || range.videos!=62 || range.unliked!=336 || range.bits.cardinality()!=503)
            throw new AssertionError("select all");
        range.set(0,index.count,false);
        if (!range.bits.isEmpty() || range.count+range.videos+range.unliked!=0) throw new AssertionError();
        range.begin(7);
        range.attach(null);
        if (!range.bits.isEmpty() || range.count+range.videos+range.unliked!=0) throw new AssertionError();
        System.out.println("6000 drag comparisons passed");
    }

    static void measure(int n,boolean mixed) {
        MediaIndex index=library(n,mixed);
        SelectionRange range=new SelectionRange();
        range.attach(index);
        range.begin(0);
        BitSet bits=new BitSet(), original=new BitSet();
        long[][] times=new long[2][31];
        for (int trial=-12;trial<31;trial++) for (int j=0;j<2;j++) {
            int mode=(trial+j)&1;
            long start=System.nanoTime();
            for (int at=n-32;at<n;at++) {
                if (mode==0) {
                    bits.clear();
                    bits.or(original);
                    bits.set(0,at+1,true);
                    boolean video=false,liked=true;
                    for (int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1))
                        if (index.id(i)<0) { video=true; break; }
                    for (int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1))
                        if ((index.scan.data[index.order[i]*6+4]&8)==0) { liked=false; break; }
                    sink=bits.cardinality()*4+(video?2:0)+(liked?1:0);
                } else {
                    range.extend(at);
                    sink=range.count*4+(range.videos>0?2:0)+(range.unliked==0?1:0);
                }
            }
            if (trial>=0) times[mode][trial]=(System.nanoTime()-start)/32;
        }
        for (long[] series:times) Arrays.sort(series);
        System.out.println("selected="+n+" mixed="+mixed+" ns/move median old="+times[0][15]+" new="+times[1][15]
            +" p95 old="+times[0][29]+" new="+times[1][29]);
    }

    public static void main(String[] args) {
        verify();
        measure(100,true);
        measure(20003,true);
        measure(20003,false);
        measure(100000,false);
    }
}
