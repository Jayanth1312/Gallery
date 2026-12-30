package dev.bloodnative.tour;

import java.util.*;
import android.graphics.*;

public final class ResourceChecks {
    static void check(boolean ok,String label) {
        if (!ok) throw new AssertionError(label);
    }

    static void rows() {
        Random random=new Random(91);
        for (int trial=0;trial<500;trial++) {
            int n=1+random.nextInt(1000), groups=1, columns=1+trial%5;
            int[] days=new int[n];
            for (int i=1;i<n;i++) {
                if (random.nextInt(1+trial%100)==0) groups++;
                days[i]=groups-1;
            }
            int[] compact=new int[Math.min(2*n,(n+columns-1)/columns+2*groups)+1];
            int used=MediaPlan.offsets(days,compact,columns,true);
            int row=0, first=0;
            for (int i=0;i<n;i++) {
                if (i==0 || days[i]!=days[i-1]) {
                    check(compact[row++]==~i,"header");
                    first=i;
                }
                if ((i-first)%columns==0) check(compact[row++]==i,"tile");
            }
            check(used==row && compact[row]==n,"sentinel");
            check(MediaPlan.offsets(days,new int[row],columns,true)==0,"small buffer");
        }
        System.out.println("500 compact layouts and undersized buffers passed");
    }

    static void thumbnails() {
        BitmapBridge.Decoder decoder=new BitmapBridge.Decoder();
        decoder.quality(false);
        Bitmap ready=Bitmap.createBitmap(64,64,Bitmap.Config.RGB_565);
        check(decoder.square(ready,64)==ready && !ready.isRecycled(),"reuse square");
        ready.recycle();
        for (int[] size:new int[][]{{101,52},{43,102},{64,64},{127,127}}) {
            int w=size[0], h=size[1], edge=Math.min(w,h);
            Bitmap input=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
            for (int x=0;x<w;x++) for (int y=0;y<h;y++)
                input.setPixel(x,y,Color.rgb(x*2,y*2,x+y));
            Bitmap expected=Bitmap.createBitmap(64,64,Bitmap.Config.RGB_565);
            new Canvas(expected).drawBitmap(input,new Rect((w-edge)/2,(h-edge)/2,(w+edge)/2,(h+edge)/2),
                new Rect(0,0,64,64),new Paint(Paint.FILTER_BITMAP_FLAG));
            Bitmap actual=decoder.square(input,64);
            check(input.isRecycled() && actual.sameAs(expected),"crop changed");
            actual.recycle();
            expected.recycle();
        }
    }

    static void detailPreview() throws java.io.IOException {
        int side=MediaPlan.previewSide(1080,3);
        check(side==360 && MediaPlan.previewSide(1080,5)==216 && MediaPlan.previewSide(1080,30)==36,"zoom sizing");
        Bitmap screen=Bitmap.createBitmap(1080,2400,Bitmap.Config.ARGB_8888);
        screen.eraseColor(Color.WHITE);
        Canvas canvas=new Canvas(screen);
        Paint ink=new Paint();
        ink.setColor(Color.BLACK);
        // Four-pixel strokes in a portrait screenshot, centred in the square crop.
        for (int x=0;x<1080;x+=8) canvas.drawRect(x,1100,x+4,1300,ink);
        java.io.ByteArrayOutputStream png=new java.io.ByteArrayOutputStream();
        check(screen.compress(Bitmap.CompressFormat.PNG,100,png),"encode");
        screen.recycle();
        Bitmap source=BitmapBridge.detail(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(png.toByteArray())),
            side,new android.os.CancellationSignal());
        check(source.getWidth()==side && source.getHeight()==800,"portrait decode");
        BitmapBridge.Decoder decoder=new BitmapBridge.Decoder();
        decoder.quality(true);
        Bitmap tile=decoder.square(source,side);
        check(tile.getConfig()==Bitmap.Config.ARGB_8888 && tile.getHeight()==side,"detail format");
        java.io.ByteArrayOutputStream jpeg=new java.io.ByteArrayOutputStream();
        check(tile.compress(Bitmap.CompressFormat.JPEG,100,jpeg),"cache encode");
        byte[] bytes=jpeg.toByteArray();
        Bitmap cached=BitmapFactory.decodeByteArray(bytes,0,bytes.length,decoder.options);
        check(cached.getWidth()==side && cached.getHeight()==side,"cache dimensions");
        int changes=0, cachedChanges=0;
        for (int x=1;x<side;x++)
            if ((Color.red(tile.getPixel(x,side/2))<128)!=(Color.red(tile.getPixel(x-1,side/2))<128)) changes++;
        for (int x=1;x<side;x++)
            if ((Color.red(cached.getPixel(x,side/2))<128)!=(Color.red(cached.getPixel(x-1,side/2))<128)) cachedChanges++;
        check(changes>=250 && cachedChanges>=250,"fine strokes lost: "+changes+"/"+cachedChanges);
        cached.recycle();
        tile.recycle();
        System.out.println("360px thumbnail, preserved "+changes+" of 269 stroke transitions, cached "+cachedChanges);
    }

    public static void main(String[] args) throws java.io.IOException {
        detailPreview();
        rows();
        thumbnails();
        java.util.List<android.net.Uri> targets=Arrays.asList(
            android.net.Uri.parse("content://media/external/images/media/1"),
            android.net.Uri.parse("content://media/external/video/media/2"));
        android.content.Intent intent=ViewerFiles.shareIntent(targets,true,true);
        check(android.content.Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())
            && "*/*".equals(intent.getType()) && intent.getClipData().getItemCount()==2
            && targets.get(1).equals(intent.getClipData().getItemAt(1).getUri())
            && targets.equals(intent.getParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM))
            && (intent.getFlags() & android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)!=0,
            "mixed share contents");
        int[] low={96,2,1,720,0,0,0,4096}, high={512,8,0,1440,0,0,0,8192};
        check(MediaPlan.budget(low) && MediaPlan.budget(high),"profile");
        check(low[7]==80 && high[7]==100,"disk quality");
        check(low[0]==14 && low[1]==1 && low[4]==4 && high[0]==102 && high[1]==3 && high[4]==12,"workers");
        check(MediaPlan.previews(new int[20],50,8,500,true,12,true)==8,"fling");
        check(VideoBridge.photoBudget(96L<<20,true)==2097152,"low photo");
        check(VideoBridge.photoBudget(512L<<20,false)==8000000,"high photo");
        int n=20003;
        MediaIndex.Scan scan=new MediaIndex.Scan(false,false);
        scan.reserve(n);
        for (int i=1;i<=n;i++) scan.add(i%8==0 ? -i : i,1700000000000L-i,0,0,i%8==0 ? 2 : 1,0);
        MediaIndex data=new MediaIndex(scan,0,false,null,null);
        BitSet bits=new BitSet();
        bits.set(0,n);
        long[] clone=new long[15], prepare=new long[15];
        for (int i=-4;i<15;i++) {
            long start=System.nanoTime();
            BitSet snapshot=(BitSet)bits.clone();
            long mid=System.nanoTime();
            BatchActions.Selection batch=new BatchActions.Selection(data,snapshot,false);
            long end=System.nanoTime();
            check(batch.ids.length==n && batch.uris.size()==n && batch.photos && batch.movies,"mixed");
            check(batch.ids[7]==-8 && batch.uris.get(7).equals(data.uri(7)),"video");
            if (i>=0) { clone[i]=mid-start; prepare[i]=end-mid; }
        }
        Arrays.sort(clone);
        Arrays.sort(prepare);
        BatchActions.Selection ids=new BatchActions.Selection(data,bits,true);
        check(ids.uris.isEmpty() && ids.ids[7]==-8,"ids only");
        System.out.println("20003 batch median clone ns="+clone[7]+" worker preparation ns="+prepare[7]);
        System.out.println("low and high profiles, fling, batch and photo limits passed");
    }
}
