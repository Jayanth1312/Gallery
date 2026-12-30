package dev.bloodnative.tour;

import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

// Native surfaces handle bitmap lifetimes, crop gestures and the VideoView clock.
// Blood owns the tools, selected look, edit state and command delivery.
final class EditorStage extends FrameLayout {
    final VideoBridge host;
    final Uri uri;
    final boolean movie;
    BiConsumer<String,Integer> event;
    final ExecutorService worker=Executors.newSingleThreadExecutor();
    final RectF crop=new RectF(0,0,1,1);
    final RectF image=new RectF(), box=new RectF();
    final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    final Matrix transform=new Matrix();
    final ColorMatrix[] looks=new ColorMatrix[21];
    final String[] names;
    final Bitmap[] frames=new Bitmap[10];
    final TextView[] labels=new TextView[20];
    final Path triangle=new Path();
    Bitmap photo;
    ColorMatrixColorFilter effect;
    VideoView player;
    int turns, look, edge, duration, start, end;
    float lastX,lastY;
    boolean auto,cropping,playing;
    volatile boolean closed;
    Runnable onClose;
    EditCopy copy;

    EditorStage(VideoBridge host,Uri uri,boolean movie,String names,BiConsumer<String,Integer> event) {
        super(host);
        this.host=host;
        this.uri=uri;
        this.movie=movie;
        this.event=event;
        this.names=names.split("[|]");
        setWillNotDraw(false);
        setClickable(true);
        setContentDescription(movie ? "Trim video" : "Photo preview");
    }
    int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}

    @Override protected void onAttachedToWindow(){
        super.onAttachedToWindow();
        player=host.editorPlayer(true);
        worker.execute(()->{
            try {
                if(movie) loadFrames();
                else {
                    Bitmap preview=decode(1600,2500000);
                    Bitmap thumb=Bitmap.createScaledBitmap(preview,Math.max(1,Math.round(128f*preview.getWidth()/Math.max(preview.getWidth(),preview.getHeight()))),
                        Math.max(1,Math.round(128f*preview.getHeight()/Math.max(preview.getWidth(),preview.getHeight()))),true);
                    long sum=0;
                    for(int y=0;y<thumb.getHeight();y++) for(int x=0;x<thumb.getWidth();x++){
                        int pixel=thumb.getPixel(x,y);
                        sum+=54*Color.red(pixel)+183*Color.green(pixel)+19*Color.blue(pixel);
                    }
                    float[] values=new float[420];
                    if(!MediaPlan.looks(values,sum/(256f*thumb.getWidth()*thumb.getHeight()))) throw new IOException();
                    post(()->{
                        if(closed)return;
                        photo=preview;
                        for(int i=0;i<looks.length;i++){
                            float[] row=new float[20];
                            System.arraycopy(values,i*20,row,0,20);
                            looks[i]=new ColorMatrix(row);
                        }
                        strip(thumb);
                        updateEffect();
                        event.accept("ready",1);
                    });
                }
            } catch(Exception | OutOfMemoryError error) {
                post(()->{
                    if(closed)return;
                    Toast.makeText(host,"Could not open media for editing",Toast.LENGTH_SHORT).show();
                    event.accept("failed",0);
                });
            }
        });
    }

    Bitmap decode(int edge,int pixels) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(host.getContentResolver(),uri),(decoder,info,source)->{
            int w=info.getSize().getWidth(),h=info.getSize().getHeight();
            double scale=Math.min(1,Math.min((double)edge/Math.max(w,h),Math.sqrt(pixels/((double)w*h))));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
            decoder.setTargetSize(Math.max(1,(int)(w*scale)),Math.max(1,(int)(h*scale)));
        });
    }
    void strip(Bitmap thumb){
        HorizontalScrollView scroll=new HorizontalScrollView(host);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout list=new LinearLayout(host);
        list.setPadding(dp(10),dp(6),dp(10),0);
        scroll.addView(list);
        for(int i=0;i<names.length;i++){
            int index=i;
            LinearLayout button=new LinearLayout(host);
            button.setOrientation(LinearLayout.VERTICAL);
            button.setGravity(Gravity.CENTER_HORIZONTAL);
            button.setOnClickListener(v->event.accept("look",index));
            button.setContentDescription(names[i]);
            ImageView tile=new ImageView(host);
            tile.setScaleType(ImageView.ScaleType.CENTER_CROP);
            tile.setImageBitmap(thumb);
            tile.setColorFilter(new ColorMatrixColorFilter(looks[i]));
            GradientDrawable shape=new GradientDrawable();
            shape.setColor(Color.DKGRAY);
            shape.setCornerRadius(dp(8));
            tile.setBackground(shape);
            tile.setClipToOutline(true);
            button.addView(tile,dp(58),dp(58));
            TextView label=labels[i]=new TextView(host);
            label.setTextSize(12);
            label.setText(names[i]);
            button.addView(label);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(dp(66),-2);
            if(i==2||i==11||i==16)lp.leftMargin=dp(20);
            list.addView(button,lp);
        }
        addView(scroll,new LayoutParams(-1,dp(88),Gravity.BOTTOM));
    }

    void sync(int rotation,int filter,boolean enhance,boolean cropMode){
        if(movie)return;
        while(turns!=rotation){
            crop.set(1-crop.bottom,crop.left,1-crop.top,crop.right);
            turns=(turns+1)%4;
        }
        cropping=cropMode;
        if(look!=filter || auto!=enhance){
            look=filter;
            auto=enhance;
            updateEffect();
        }
        invalidate();
    }
    void updateEffect(){
        if(photo==null)return;
        ColorMatrix matrix=new ColorMatrix(looks[look]);
        if(auto)matrix.postConcat(looks[20]);
        effect=new ColorMatrixColorFilter(matrix);
        for(int i=0;i<labels.length;i++) labels[i].setTextColor(i==look ? Color.WHITE : 0xff999999);
        invalidate();
    }
    static void mapPhoto(Matrix matrix,Bitmap b,int turns,float scale,float x,float y){
        matrix.setTranslate(-b.getWidth()/2f,-b.getHeight()/2f);
        matrix.postRotate(90*turns);
        matrix.postScale(scale,scale);
        matrix.postTranslate(x,y);
    }
    @Override protected void onDraw(Canvas c){
        if(movie){ drawTrim(c);return; }
        if(photo==null)return;
        int w=getWidth(),h=Math.max(1,getHeight()-dp(146));
        float iw=turns%2==0 ? photo.getWidth() : photo.getHeight();
        float ih=turns%2==0 ? photo.getHeight() : photo.getWidth();
        float scale=Math.min((w-dp(12))/iw,(h-dp(12))/ih);
        if(scale<=0)return;
        image.set((w-iw*scale)/2,(h-ih*scale)/2,(w+iw*scale)/2,(h+ih*scale)/2);
        mapPhoto(transform,photo,turns,scale,w/2f,h/2f);
        box.set(image.left+crop.left*image.width(),image.top+crop.top*image.height(),
            image.left+crop.right*image.width(),image.top+crop.bottom*image.height());
        pen.setColor(Color.WHITE);
        pen.setColorFilter(effect);
        c.drawBitmap(photo,transform,pen);
        pen.setColorFilter(null);
        c.save();
        c.clipOutRect(box);
        c.drawColor(cropping ? 0x88000000 : Color.BLACK);
        c.restore();
        if(!cropping)return;
        pen.setColor(0x99ffffff);
        pen.setStrokeWidth(1);
        for(int i=1;i<=2;i++){
            float x=box.left+box.width()*i/3,y=box.top+box.height()*i/3;
            c.drawLine(x,box.top,x,box.bottom,pen);
            c.drawLine(box.left,y,box.right,y,pen);
        }
        pen.setColor(Color.WHITE);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(dp(1));
        c.drawRect(box,pen);
        pen.setStyle(Paint.Style.FILL);
        for(int i=0;i<4;i++)c.drawCircle((i&1)==0?box.left:box.right,i<2?box.top:box.bottom,dp(4),pen);
    }
    static float bound(float x,float lo,float hi){return Math.max(lo,Math.min(hi,x));}
    @Override public boolean onTouchEvent(MotionEvent e){
        if(movie)return trimTouch(e);
        if(!cropping||image.isEmpty())return true;
        float x=e.getX(),y=e.getY();
        if(e.getActionMasked()==MotionEvent.ACTION_DOWN){
            float hit=dp(24);
            edge=0;
            if(x>=box.left-hit&&x<=box.right+hit&&y>=box.top-hit&&y<=box.bottom+hit){
                if(Math.abs(x-box.left)<hit)edge|=1;
                else if(Math.abs(x-box.right)<hit)edge|=2;
                if(Math.abs(y-box.top)<hit)edge|=4;
                else if(Math.abs(y-box.bottom)<hit)edge|=8;
                if(edge==0)edge=16;
            }
        } else if(e.getActionMasked()==MotionEvent.ACTION_MOVE && edge!=0){
            float dx=(x-lastX)/image.width(),dy=(y-lastY)/image.height();
            float mw=Math.min(1,dp(50)/image.width()),mh=Math.min(1,dp(50)/image.height());
            if(edge==16)crop.offset(bound(dx,-crop.left,1-crop.right),bound(dy,-crop.top,1-crop.bottom));
            if((edge&1)!=0)crop.left=bound(crop.left+dx,0,crop.right-mw);
            if((edge&2)!=0)crop.right=bound(crop.right+dx,crop.left+mw,1);
            if((edge&4)!=0)crop.top=bound(crop.top+dy,0,crop.bottom-mh);
            if((edge&8)!=0)crop.bottom=bound(crop.bottom+dy,crop.top+mh,1);
            invalidate();
        } else if(e.getActionMasked()==MotionEvent.ACTION_UP||e.getActionMasked()==MotionEvent.ACTION_CANCEL){
            event.accept("range",crop.width()<0.99999f||crop.height()<0.99999f?1:0);
        }
        lastX=x;lastY=y;
        return true;
    }

    void loadFrames() throws IOException {
        MediaMetadataRetriever reader=new MediaMetadataRetriever();
        try{
            reader.setDataSource(host,uri);
            int ms=Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if(ms<=0)throw new IOException();
            post(()->{
                if(closed)return;
                duration=end=ms;
                player.pause();
                player.seekTo(1);
                invalidate();
                event.accept("ready",1);
            });
            for(int i=0;i<frames.length&&!closed;i++){
                int slot=i;
                Bitmap frame=reader.getScaledFrameAtTime(ms*1000L*i/frames.length,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,192,192);
                post(()->{if(!closed){frames[slot]=frame;invalidate();}});
            }
        } finally {reader.release();}
    }
    float handle(int ms){
        return dp(34)+(getWidth()-dp(68))*(ms/(float)Math.max(1,duration));
    }
    void drawTrim(Canvas c){
        float y=getHeight()-dp(40),half=dp(23),a=handle(start),b=handle(end);
        pen.setColor(Color.BLACK);
        c.drawRect(0,y-dp(40),getWidth(),getHeight(),pen);
        float left=dp(34),step=(getWidth()-2*left)/frames.length;
        for(int i=0;i<frames.length;i++){
            box.set(left+i*step,y-half,left+(i+1)*step,y+half);
            pen.setColor(0xff343434);
            if(frames[i]==null)c.drawRect(box,pen);
            else c.drawBitmap(frames[i],null,box,pen);
        }
        pen.setColor(0xb5000000);
        c.drawRect(left,y-half,a,y+half,pen);
        c.drawRect(b,y-half,getWidth()-left,y+half,pen);
        pen.setColor(Color.WHITE);
        for(int i=0;i<2;i++){
            float x=i==0?a:b;
            pen.setColor(Color.WHITE);
            c.drawRoundRect(x-dp(5),y-half-dp(3),x+dp(5),y+half+dp(3),dp(5),dp(5),pen);
            pen.setColor(Color.GRAY);
            for(int j=-1;j<=1;j++)c.drawCircle(x,y+j*dp(5),dp(1),pen);
        }
        float cx=getWidth()/2f,cy=(y-dp(40))/2;
        pen.setColor(0x88000000);
        c.drawCircle(cx,cy,dp(24),pen);
        pen.setColor(Color.WHITE);
        if(playing){
            c.drawRect(cx-dp(8),cy-dp(10),cx-dp(3),cy+dp(10),pen);
            c.drawRect(cx+dp(3),cy-dp(10),cx+dp(8),cy+dp(10),pen);
            float x=handle(player.getCurrentPosition());
            c.drawRect(x-dp(1),y-half,x+dp(1),y+half,pen);
        }else{
            triangle.rewind();
            triangle.moveTo(cx-dp(7),cy-dp(11));
            triangle.lineTo(cx+dp(11),cy);
            triangle.lineTo(cx-dp(7),cy+dp(11));
            triangle.close();
            c.drawPath(triangle,pen);
        }
    }
    final Runnable tick=new Runnable(){
        public void run(){
            if(!playing||closed)return;
            if(player.getCurrentPosition()>=end-30 || !player.isPlaying()){
                pause();
                player.seekTo(start);
            }else{
                invalidate();
                postDelayed(this,32);
            }
        }
    };
    void pause(){
        if(player!=null)player.pause();
        playing=false;
        removeCallbacks(tick);
        invalidate();
    }
    boolean trimTouch(MotionEvent e){
        if(duration<=0)return true;
        int action=e.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            if(e.getY()<getHeight()-dp(80)){
                if(playing)pause();
                else{
                    if(player.getCurrentPosition()<start||player.getCurrentPosition()>=end-50)player.seekTo(start);
                    player.start();
                    playing=true;
                    postDelayed(tick,60);
                    invalidate();
                }
                edge=0;
                return true;
            }
            pause();
            edge=e.getX()<(handle(start)+handle(end))/2?1:2;
        }
        if(edge!=0 && (action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_MOVE||action==MotionEvent.ACTION_UP)){
            int time=Math.round(duration*bound((e.getX()-dp(34))/(getWidth()-dp(68)),0,1));
            int gap=Math.min(duration,200);
            if(edge==1)start=Math.min(time,end-gap);
            else end=Math.max(time,start+gap);
            host.seekTrim(edge==1?start:Math.max(start,end-40));
            invalidate();
            if(action==MotionEvent.ACTION_UP)event.accept("range",start>0||end<duration?1:0);
        }
        return true;
    }
    void save(){
        if(copy!=null||closed)return;
        if(movie)pause();
        copy=new EditCopy(this);
        copy.begin();
    }
    void stopSave(){
        if(copy!=null)copy.cancel();
    }
    @Override protected void onDetachedFromWindow(){
        closed=true;
        removeCallbacks(tick);
        if(copy!=null)copy.cancel();
        worker.shutdownNow();
        host.editorPlayer(false);
        onClose.run();
        super.onDetachedFromWindow();
    }
}
