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
        index = data;
        changed();
    }

    void toggleAll() {
        range.bits.set(0,index.count,range.bits.cardinality()!=index.count);
        changed();
    }

    void reset() {
        stop();
        if (active()) {
            index = null;
            range.bits.clear();
            changed();
        }
    }

    boolean liked(MediaIndex data,int i) {
        return (data.scan.data[data.order[i]*MediaIndex.STRIDE+4]&8)!=0;
    }

    boolean allLiked() {
        if (!active() || range.bits.isEmpty()) return false;
        for (int i=range.bits.nextSetBit(0); i>=0; i=range.bits.nextSetBit(i+1))
            if (!liked(index,i)) return false;
        return true;
    }

    private void changed() {
        boolean video=false;
        for (int i=range.bits.nextSetBit(0);i>=0;i=range.bits.nextSetBit(i+1)) {
            if (index.id(i)<0) { video=true; break; }
        }
        grid.selectionChanged(active() ? range.bits.cardinality() : -1,allLiked(),video);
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
        int col = Math.max(0,Math.min(4,(int)(px*5/grid.getWidth())));
        int end = data.start(slot+1);
        return first+col < end ? first+col : clamp ? end-1 : -1;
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
            anchor = position(data,x,y,false);
            preview = active() && px% (grid.getWidth()/5f) < 32*dp && anchor>=0
                && py-grid.getChildAt(grid.pointToPosition((int)x,(int)y)-grid.getFirstVisiblePosition()).getTop()<32*dp;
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
                    range.bits.set(from,to,range.bits.nextClearBit(from)<to);
                } else if (preview) grid.preview(index,anchor);
                else range.bits.flip(anchor);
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
                if (!data.scan.trash && liked(data,i)) {
                    c.save();
                    c.translate(r-14*dp,t+14*dp);
                    c.drawPath(star,white);
                    c.restore();
                }
                if (!active()) continue;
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
            }
        }
    }
}

final class SelectionRange {
    final BitSet bits = new BitSet();
    private BitSet original;
    private int anchor;
    void begin(int at) {
        original=(BitSet)bits.clone();
        anchor=at;
        extend(at);
    }
    void extend(int at) {
        bits.clear();
        bits.or(original);
        bits.set(Math.min(anchor,at),Math.max(anchor,at)+1,!original.get(anchor));
    }
}
