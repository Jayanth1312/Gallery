package dev.bloodnative.tour;

import android.graphics.*;
import android.view.*;
import android.widget.LinearLayout;

// Opaque surface with the launcher blue behind the active icon.
final class GalleryBar extends LinearLayout {
    static final String[] NAMES = {"Photos","Folders","Bin"};
    private final GalleryGrid grid;
    private static final int PILL = 0x4d438bfa; // 30% opacity
    private final Paint surface = new Paint();
    private final float density;
    private boolean dark;

    GalleryBar(GalleryGrid grid) {
        super(grid.getContext());
        this.grid = grid;
        density = getResources().getDisplayMetrics().density;

        for (int i=0;i<NAMES.length;i++) addView(new Tab(i),new LayoutParams(0,-1,1));
    }

    void update(int page,boolean night) {
        dark = night;
        for (int i=0;i<getChildCount();i++) {
            getChildAt(i).setVisibility(grid.inFolder() ? INVISIBLE : VISIBLE);
            getChildAt(i).setSelected(i==page);
            getChildAt(i).invalidate();
        }
        invalidate();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (grid.inFolder()) return;
        surface.setColor(dark ? 0xff121926 : 0xfff2f5fd);
        canvas.drawRect(0,0,getWidth(),getHeight(),surface);
        super.dispatchDraw(canvas);
    }

    private final class Tab extends View {
        final int index;
        final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        final android.graphics.drawable.Drawable outline, filled;
        Tab(int index) {
            super(grid.getContext());
            this.index = index;
            int[] ids={R.drawable.ic_photo,R.drawable.ic_folder,R.drawable.ic_bin};
            int[] active={R.drawable.ic_photo_filled,R.drawable.ic_folder_filled,R.drawable.ic_bin_filled};
            outline=getContext().getDrawable(ids[index]).mutate();
            filled=getContext().getDrawable(active[index]).mutate();

            setContentDescription(NAMES[index]);
            setOnClickListener(v -> grid.select(index,null));
            ink.setTextAlign(Paint.Align.CENTER);
        }

        @Override protected void onDraw(Canvas canvas) {
            android.graphics.drawable.Drawable icon=isSelected() ? filled : outline;
            canvas.save();
            canvas.translate(getWidth()/2f,0);
            canvas.scale(density,density);
            if (isSelected()) {
                ink.setColor(PILL);
                canvas.drawRoundRect(-29,5,29,37,16,16,ink);
            }
            int foreground = dark ? 0xfff3f6ff : 0xff202838;
            icon.setTint(isSelected() && !dark ? 0xff0a2956 : foreground);
            icon.setBounds(-13,8,13,34);
            icon.draw(canvas);
            ink.setColor(foreground);
            ink.setTextSize(12);
            ink.setTypeface(isSelected() ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            canvas.drawText(NAMES[index],0,54,ink);
            canvas.restore();
        }
    }
}

