package dev.bloodnative.tour;

import android.graphics.*;
import android.view.*;
import java.util.BitSet;

// Positions refer to one immutable index. Never apply them to a replacement scan.
final class GridSelection {
    private final MediaStoreBridge grid;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tick = new Path();
    private final Path star = new Path();
    private final Paint white = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private final int slop;
    private int anchor = -1, day = -1, last, speed;
    private float x,y;
    private boolean dragging, preview;
    private MediaIndex index;
    final SelectionRange range = new SelectionRange();

    GridSelection(MediaStoreBridge grid) {
        this.grid = grid;
        dp = grid.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(grid.getContext()).getScaledTouchSlop();
        white.setColor(Color.WHITE);
        white.setShadowLayer(1.6f*dp,0,0.6f*dp,0x66000000);
        for (int i=0;i<10;i++) {
            double angle=i*Math.PI/5-Math.PI/2;
            float radius=(i%2==0 ? 8 : 4.2f)*dp;
            float sx=(float)Math.cos(angle)*radius, sy=(float)Math.sin(angle)*radius;
            if (i==0) star.moveTo(sx,sy); else star.lineTo(sx,sy);
        }
        star.close();
        tick.moveTo(-5*dp,0);
        tick.lineTo(-dp,4*dp);
        tick.lineTo(6*dp,-4*dp);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    boolean active() { return index != null; }

    void begin(MediaIndex data) {
        grid.cancelGesture(0,0);
        grid.systemPrompt=MediaStoreBridge.needsSystemPrompt((android.app.Activity)grid.getContext());
        range.attach(data);
        index = data;
        changed();
    }

    void toggleAll() {
        range.set(0,index.count,range.count!=index.count);
        changed();
    }

    void reset() {
        stop();
        if (active()) {
            index = null;
            range.attach(null);
            changed();
        }
    }

    boolean liked(MediaIndex data,int i) {
        return (data.scan.data[data.order[i]*MediaIndex.STRIDE+4]&8)!=0;
    }

    boolean allLiked() {
        return range.count>0 && range.unliked==0;
    }

    private void changed() {
        grid.selectionChanged(active() ? range.count : -1,allLiked(),range.videos>0);
        grid.invalidate();
    }

    void stop() {
        grid.removeCallbacks(hold);
        grid.removeCallbacks(auto);
        if (dragging) grid.requestDisallowInterceptTouchEvent(false);
        dragging = false;
        speed = 0;
        anchor = day = -1;
    }

    private final Runnable hold = () -> startDrag(true);

    private void startDrag(boolean held) {
        if (anchor < 0) return;
        grid.removeCallbacks(hold);
        grid.cancelGesture(x,y);
        grid.requestDisallowInterceptTouchEvent(true);
        dragging = true;
        if (held) grid.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (!active()) grid.systemPrompt=MediaStoreBridge.needsSystemPrompt((android.app.Activity)grid.getContext());
        index = grid.media();
        range.attach(index);
        range.begin(anchor);
        last = anchor;
        changed();
    }

    private final Runnable auto = new Runnable() {
        public void run() {
            if (!dragging || speed == 0 || !grid.canScrollVertically(speed)) return;
            grid.scrollListBy(speed);
            extend();
            grid.postOnAnimation(this);
        }
    };

    private void extend() {
        int at = position(index,x,Math.max(grid.header(), Math.min(y,grid.getHeight()-70*dp)),true);
        if (at >= 0 && at != last) {
            last = at;
            range.extend(at);
            changed();
        }
    }

    private int position(MediaIndex data,float px,float py,boolean clamp) {
        int row = grid.pointToPosition(Math.max(0,Math.min(grid.getWidth()-1,(int)px)),(int)py);
        int slot = row-data.first;
        if (slot < 0 || slot >= data.offsets.length-1)
            return clamp ? (py < grid.getHeight()/2f ? 0 : data.count-1) : -1;
        int first = data.start(slot);
        if (data.offsets[slot]<0) {
            if (!clamp) day = slot;
            return clamp ? first : -1;
        }
        View strip = grid.getChildAt(row-grid.getFirstVisiblePosition());
        if (!(strip instanceof ViewGroup)) return -1;
        ViewGroup group = (ViewGroup)strip;
        float localX = px-strip.getLeft();
        if (clamp) localX = Math.max(0,Math.min(strip.getWidth()-1,localX));
        int end = data.start(slot+1);
        for (int col=0;col<group.getChildCount();col++) {
            View tile = group.getChildAt(col);
            if (localX<tile.getLeft() || localX>=tile.getRight()) continue;
            if (first+col>=end) return clamp ? end-1 : -1;
            if (!clamp) preview = active() && localX-tile.getLeft()<32*dp
                && py-strip.getTop()-tile.getTop()<32*dp;
            return first+col;
        }
        return -1;
    }

    private int dayEnd(int slot) {
        int i=slot+1;
        while (i<index.offsets.length-1 && index.offsets[i]>=0) i++;
        return index.start(i);
    }

    boolean touch(MotionEvent e, MediaIndex data) {
        int action = e.getActionMasked();
        float px = e.getX(), py = e.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            stop();
            x=px; y=py;
            preview = false;
            anchor = position(data,x,y,false);
            if (anchor>=0) grid.postDelayed(hold,ViewConfiguration.getLongPressTimeout());
            return false;
        }
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            boolean owned = dragging;
            stop();
            return owned;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (!dragging && (Math.abs(px-x)>slop || Math.abs(py-y)>slop)) {
                if (active() && anchor>=0 && Math.abs(px-x)>Math.abs(py-y)) startDrag(false);
                else stop();
            }
            if (dragging) {
                x=px; y=py;
                extend();
                float edge = y < grid.header()+36*dp ? y-grid.header()-36*dp :
                    Math.max(0,y-grid.getHeight()+108*dp);
                speed = Math.round(Math.max(-16*dp,Math.min(16*dp,edge*.28f)));
                grid.removeCallbacks(auto);
                if (speed!=0) grid.postOnAnimation(auto);
                return true;
            }
        }
        if (action == MotionEvent.ACTION_UP) {
            boolean consume = dragging || active() && (anchor>=0 || day>=0);
            if (!dragging && consume) {
                grid.cancelListTouch(e);
                if (day>=0) {
                    int from=index.start(day), to=dayEnd(day);
                    range.set(from,to,range.bits.nextClearBit(from)<to);
                } else if (preview) grid.preview(index,anchor);
                else range.set(anchor,anchor+1,!range.bits.get(anchor));
                changed();
            }
            stop();
            return consume;
        }
        return dragging;
    }

    private void check(Canvas c,float x,float y,boolean selected) {
        float r=10*dp;
        paint.setStyle(selected ? Paint.Style.FILL : Paint.Style.STROKE);
        paint.setStrokeWidth(1.4f*dp);
        paint.setColor(selected ? 0xff0869ed : 0x85797979);
        c.drawRoundRect(x-r,y-r,x+r,y+r,4*dp,4*dp,paint);
        if (selected) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(2*dp);
            c.save();
            c.translate(x,y);
            c.drawPath(tick,paint);
            c.restore();
        }
        paint.setStyle(Paint.Style.FILL);
    }

    void draw(Canvas c,MediaIndex data) {
        for (int row=0; row<grid.getChildCount(); row++) {
            int slot = grid.getFirstVisiblePosition()+row-data.first;
            if (slot<0 || slot>=data.offsets.length-1) continue;
            View strip=grid.getChildAt(row);
            int first=data.start(slot);
            if (data.offsets[slot]<0) {
                if (active()) check(c,grid.getWidth()-36*dp,strip.getTop()+strip.getHeight()/2f,
                    range.bits.nextClearBit(first)>=dayEnd(slot));
                continue;
            }
            if (!(strip instanceof ViewGroup)) continue;
            ViewGroup group=(ViewGroup)strip;
            for (int i=first; i<data.start(slot+1); i++) {
                View tile=group.getChildAt(i-first);
                if (tile==null) continue;
                float l=tile.getLeft(),t=strip.getTop(),r=tile.getRight(),b=strip.getBottom();
                c.save();
                float scale=Math.min(1,(r-l)/(40*dp));
                c.scale(scale,scale,l,t);
                r=l+(r-l)/scale;
                b=t+(b-t)/scale;
                if (!data.scan.trash && liked(data,i)) {
                    c.save();
                    c.translate(r-14*dp,t+14*dp);
                    c.drawPath(star,white);
                    c.restore();
                }
                if (!active()) {
                    c.restore();
                    continue;
                }
                boolean selected=range.bits.get(i);
                if (selected) {
                    paint.setColor(data.scan.trash ? 0x55000000 : 0x66ffffff);
                    c.drawRect(l,t,r-1,b-1,paint);
                }
                paint.setColor(0x56000000);
                c.drawRoundRect(l+5*dp,t+5*dp,l+31*dp,t+31*dp,5*dp,5*dp,paint);
                paint.setStrokeWidth(1.6f*dp);
                paint.setColor(Color.WHITE);
                c.save();
                c.translate(l+18*dp,t+18*dp);
                for (int k=0;k<2;k++) {
                    c.drawLine(2*dp,-2*dp,7*dp,-7*dp,paint);
                    c.drawLine(2*dp,-7*dp,7*dp,-7*dp,paint);
                    c.drawLine(7*dp,-2*dp,7*dp,-7*dp,paint);
                    c.rotate(180);
                }
                c.restore();
                check(c,r-17*dp,b-17*dp,selected);
                c.restore();
            }
        }
    }
}

final class SelectionRange {
    final BitSet bits = new BitSet();
    private BitSet original;
    private MediaIndex index;
    private int anchor, low, high;
    int count, videos, unliked;

    void attach(MediaIndex data) {
        if (index==data) return;
        index=data;
        original=null;
        bits.clear();
        count=videos=unliked=0;
    }

    private void update(int i,boolean value) {
        if (bits.get(i)==value) return;
        bits.set(i,value);
        int delta=value ? 1 : -1;
        count+=delta;
        if (index!=null) {
            int p=index.order[i]*MediaIndex.STRIDE;
            if (index.scan.data[p]<0) videos+=delta;
            if ((index.scan.data[p+4]&8)==0) unliked+=delta;
        }
    }

    void set(int from,int to,boolean value) {
        // Select All can reuse totals collected during background indexing.
        if (index!=null && from==0 && to==index.count) {
            bits.set(from,to,value);
            count=value ? to : 0;
            videos=value ? index.videoCount : 0;
            unliked=value ? index.unlikedCount : 0;
            return;
        }
        for (int i=from;i<to;i++) update(i,value);
    }

    void begin(int at) {
        original=(BitSet)bits.clone();
        anchor=low=high=at;
        extend(at);
    }

    // Restore only the portion left behind, including when crossing the anchor.
    void extend(int at) {
        int left=Math.min(anchor,at), right=Math.max(anchor,at)+1;
        boolean select=!original.get(anchor);
        for (int i=low;i<left;i++) update(i,original.get(i));
        for (int i=right;i<high;i++) update(i,original.get(i));
        set(left,low,select);
        set(high,right,select);
        low=left;
        high=right;
    }
}
