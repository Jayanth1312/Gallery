package dev.bloodnative.tour;

import android.app.Activity;
import android.graphics.Canvas;
import android.view.View;

// Opaque surface behind the status bar and the compact toolbar.
final class GalleryShade extends View {
    private final GalleryGrid grid;
    private final android.graphics.Paint surface=new android.graphics.Paint();
    GalleryShade(Activity activity,GalleryGrid grid) {
        super(activity);
        this.grid=grid;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    void theme(boolean dark) {
        surface.setColor(dark ? 0xff121926 : 0xfff2f5fd);
        View decor=((Activity)getContext()).getWindow().getDecorView();
        int flags=SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        int current=decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(dark ? current & ~flags : current | flags);
        invalidate();
    }
    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) {
        if (h>0) grid.headerSize(h);
    }
    @Override protected void onDraw(Canvas canvas) {
        canvas.drawRect(0,0,getWidth(),getHeight(),surface);
    }
}
