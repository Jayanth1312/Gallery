package dev.bloodnative.tour;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

// Draw inside the ListView so moving the thumb never rebuilds the Blood screen.
final class TimelineScroll {
    private final MediaStoreBridge list;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrows = new Path();
    private final float dp;
    private final int slop;
    private boolean scrolling, dragging, pulling, tracking, photos, enabled;
    private float lastY, downX, grab, center, start, travel, releasePull;
    private long hideAt, releasedAt;
    float pull;

    TimelineScroll(MediaStoreBridge list) {
        this.list = list;
        dp = list.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(list.getContext()).getScaledTouchSlop();
        paint.setTextAlign(Paint.Align.CENTER);
        for (int side : new int[]{-1, 1}) {
            arrows.moveTo(-5*dp, side*3*dp);
            arrows.lineTo(5*dp, side*3*dp);
            arrows.lineTo(0, side*8*dp);
            arrows.close();
        }
    }

    void reset() {
        if (dragging || pulling) list.requestDisallowInterceptTouchEvent(false);
        dragging = pulling = tracking = scrolling = enabled = photos = false;
        pull = releasePull = hideAt = 0;
        list.invalidate();
    }

    void scrolling(boolean active) {
        scrolling = active;
        reveal();
    }

    private void reveal() {
        hideAt = SystemClock.uptimeMillis() + 850;
        list.invalidate();
        list.postInvalidateDelayed(850);
    }

    private static float unit(float value) {
        return Math.max(0, Math.min(1, value));
    }

    boolean touch(MotionEvent event) {
        int action = event.getActionMasked();
        float x = event.getX(), y = event.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            lastY = y;
            downX = x;
            tracking = photos;
            if (enabled && (scrolling || SystemClock.uptimeMillis() < hideAt + 180)
                    && x >= list.getWidth()-52*dp && Math.abs(y-center) <= 30*dp) {
                list.smoothScrollBy(0, 0);
                list.cancelListTouch(event);
                dragging = true;
                grab = y-center;
                list.requestDisallowInterceptTouchEvent(true);
                list.invalidate();
                return true;
            }
            if (pull > 0) {
                releasePull = pull = 0;
                list.invalidate();
            }
            return false;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) tracking = false;
        if (action == MotionEvent.ACTION_MOVE) {
            if (dragging) {
                float fraction = unit((y-grab-start)/travel);
                center = start + travel*fraction;
                // Anchor the target at the same fraction of the viewport. This
                // reaches both ends even with a mix of date labels and tiles.
                float position = fraction * list.getCount();
                int row = Math.min(list.getCount()-1, (int)position);
                if (row >= 0) {
                    View visible = list.getChildAt(row-list.getFirstVisiblePosition());
                    MediaIndex data = list.media();
                    int height = visible == null ? Math.max(1, list.getWidth()/(data==null ? MediaStoreBridge.COLUMNS : data.columns))
                        : visible.getHeight();
                    int top = Math.round(fraction*list.getHeight() - (position-row)*height);
                    list.setSelectionFromTop(row, fraction == 1 ? 0 : top);
                }
                list.invalidate();
                return true;
            }
            if (tracking && !pulling) {
                if (list.canScrollVertically(-1) || y < lastY) lastY = y;
                else if (y-lastY > slop && y-lastY > Math.abs(x-downX)) {
                    list.cancelListTouch(event);
                    list.requestDisallowInterceptTouchEvent(true);
                    pulling = true;
                    lastY += slop;
                    reveal();
                }
            }
            if (pulling) {
                float distance = Math.max(0, y-lastY);
                pull = 128*dp * distance/(distance+220*dp);
                list.invalidate();
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            tracking = false;
            if (!dragging && !pulling) return false;
            if (dragging) list.post(list::savePosition);
            dragging = pulling = false;
            list.requestDisallowInterceptTouchEvent(false);
            releasePull = pull;
            releasedAt = SystemClock.uptimeMillis();
            reveal();
            return true;
        }
        return dragging || pulling;
    }

    void draw(Canvas canvas, MediaIndex index, boolean main, boolean dark, int header, int footer) {
        long now = SystemClock.uptimeMillis();
        photos = main && index.count > 0;
        float width = list.getWidth(), height = list.getHeight();
        if (photos && pull > 0) {
            paint.setTextSize(15*dp);
            paint.setColor(dark ? 0xffbfc7d3 : 0xff62666c);
            paint.setAlpha(Math.round(255*unit((pull-10*dp)/(22*dp))));
            canvas.drawText(index.summary, width/2, header + Math.min(14*dp, pull*.35f), paint);
        }
        if (releasePull > 0) {
            float remaining = 1-unit((now-releasedAt)/300f);
            pull = releasePull*remaining*remaining*remaining;
            if (remaining == 0) releasePull = 0;
            list.postInvalidateOnAnimation();
        }
        start = Math.max(header+26*dp, main ? height*.212f : height*.17f);
        travel = height-footer-28*dp-start;
        enabled = travel > 0 && index.count > 0 && list.getChildCount() > 0
            && (list.canScrollVertically(-1) || list.canScrollVertically(1));
        float alpha = dragging || pulling || scrolling ? 1 : unit((hideAt+180-now)/180f);
        if (!enabled || alpha <= 0) return;
        if (alpha < 1) list.postInvalidateOnAnimation();
        if (!dragging) {
            View first = list.getChildAt(0);
            View last = list.getChildAt(list.getChildCount()-1);
            float before = list.getFirstVisiblePosition() + unit(-first.getTop()/(float)Math.max(1,first.getHeight()));
            float after = index.size()-1-list.getLastVisiblePosition()
                + unit((last.getBottom()-height)/Math.max(1,last.getHeight()));
            center = start + travel*unit(before/Math.max(.001f,before+after));
        }
        float cx = width-(dragging ? 31 : 28)*dp;
        float rx = (dragging ? 19 : 14)*dp, ry = (dragging ? 28 : 22)*dp;
        paint.setColor(0xff646464);
        paint.setAlpha(Math.round(194*alpha));
        canvas.drawRoundRect(cx-rx,center-ry,cx+rx,center+ry,rx,rx,paint);
        if (dragging) {
            int child = 0;
            while (child+1 < list.getChildCount() && list.getChildAt(child).getBottom() < center) child++;
            String date = index.scrollDate(list.getFirstVisiblePosition()+child);
            paint.setTextSize(18*dp);
            float right = cx-rx-22*dp, left = right-paint.measureText(date)-30*dp;
            canvas.drawRoundRect(left,center-21*dp,right,center+21*dp,21*dp,21*dp,paint);
            paint.setColor(0xffffffff);
            canvas.drawText(date,(left+right)/2,center-(paint.ascent()+paint.descent())/2,paint);
        }
        paint.setColor(0xffffffff);
        paint.setAlpha(Math.round(255*alpha));
        canvas.save();
        canvas.translate(cx,center);
        canvas.drawPath(arrows,paint);
        canvas.restore();
    }
}

