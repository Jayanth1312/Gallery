package dev.bloodnative.tour;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.CancellationSignal;
import android.util.LruCache;
import java.util.HashMap;
import android.text.TextUtils;
import android.util.Size;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import dev.bloodnative.tour.ViewerFiles.Album;

// One destination picker for the viewer and a selection. Only the rows below
// the title and selection summary scroll.
final class FolderSheet extends Dialog {
    private final Activity host;
    private final LinearLayout sheet;
    private final ListView list;
    private final Consumer<String> pick;
    private final ExecutorService images=Executors.newFixedThreadPool(2);
    private final List<List<Album>> rows=new ArrayList<>();
    private final HashMap<ImageView,CancellationSignal> pending = new HashMap<>();
    private final LruCache<Uri,Bitmap> covers = new LruCache<Uri,Bitmap>(4*1024*1024) {
        @Override protected int sizeOf(Uri key,Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final int ink,muted,placeholder,accent;
    private final float density;
    private boolean dragging,closing,canDrag;
    private float down;
    private final int slop, coverSide;

    FolderSheet(Activity host,boolean copy,Uri first,int count,List<Album> entries,Consumer<String> pick) {
        super(host,android.R.style.Theme_Material_NoActionBar);
        this.host=host;
        this.pick=pick;
        coverSide=MediaPlan.previewSide(host.getResources().getDisplayMetrics().widthPixels,3);
        density=host.getResources().getDisplayMetrics().density;
        slop=ViewConfiguration.get(host).getScaledTouchSlop();
        boolean dark=(host.getResources().getConfiguration().uiMode & 48)==32;
        ink=dark ? Color.WHITE : 0xff181b20;
        muted=dark ? 0xffb3b7bd : 0xff646970;
        accent=dark ? 0xff92beff : 0xff1263cf;
        placeholder=dark ? 0xff31343a : 0xffe1e5ea;
        Window window=getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(.19f);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setWindowAnimations(0);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(dark ? 0xff18191b : 0xffedf0f3);
        if (!dark) window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        FrameLayout root=new FrameLayout(host);
        root.setOnClickListener(v -> cancel());
        sheet=new LinearLayout(host);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        sheet.setPadding(dp(16),0,dp(16),0);
        GradientDrawable surface=round(dark ? 0xff18191b : 0xffedf0f3,0);
        float r=dp(24);
        surface.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        sheet.setBackground(surface);
        root.addView(sheet,-1,-1);
        root.setOnApplyWindowInsetsListener((v,insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(),Math.max(dp(12),insets.getSystemWindowInsetTop()),
                insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        FrameLayout bar=new FrameLayout(host);
        bar.addView(label(copy ? "Copy to folder" : "Move to folder",19,ink),-1,-1);
        TextView cancel=label("Cancel",16,accent);
        cancel.setOnClickListener(v -> cancel());
        bar.addView(cancel,new FrameLayout.LayoutParams(dp(68),-1,Gravity.START));
        sheet.addView(bar,-1,dp(60));
        LinearLayout summary=new LinearLayout(host);
        summary.setGravity(Gravity.CENTER_VERTICAL);
        summary.setPadding(dp(8),0,0,0);
        ImageView preview=cover();
        summary.addView(preview,dp(40),dp(40));
        thumbnail(preview,first);
        TextView total=label(count+(count==1 ? " item" : " items"),16,ink);
        total.setPadding(dp(16),0,0,0);
        summary.addView(total);
        sheet.addView(summary,-1,dp(76));

        List<Album> pinned=new ArrayList<>(),other=new ArrayList<>();
        other.add(null);
        for (Album entry:entries) {
            String name=MediaStoreBridge.folderName(entry.path);
            boolean common=name.equalsIgnoreCase("Camera") || name.equalsIgnoreCase("Screenshots")
                || name.equalsIgnoreCase("DCIM") || name.equalsIgnoreCase("WhatsApp Images");
            (common ? pinned : other).add(entry);
        }
        append(pinned);
        if (!pinned.isEmpty()) rows.add(null);
        append(other);
        list=new ListView(host);
        list.setDivider(null);
        list.setVerticalScrollBarEnabled(false);
        list.setSelector(android.R.color.transparent);
        list.setRecyclerListener(row -> {
            if (!(row instanceof LinearLayout)) return;
            LinearLayout strip=(LinearLayout)row;
            for (int i=0;i<strip.getChildCount();i++)
                cancelCover((ImageView)((LinearLayout)strip.getChildAt(i)).getChildAt(0));
        });
        list.setAdapter(new Folders());
        sheet.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);
        window.setLayout(-1,-1);
        sheet.setTranslationY(host.getResources().getDisplayMetrics().heightPixels);
        sheet.post(() -> sheet.animate().translationY(0).setDuration(530)
            .setInterpolator(new DecelerateInterpolator(2.2f)).start());
        setOnDismissListener(d -> {
            for (CancellationSignal signal:pending.values()) signal.cancel();
            pending.clear();
            images.shutdownNow();
            covers.evictAll();
        });
    }

    private int dp(int value) { return Math.round(value*density); }
    private GradientDrawable round(int color,int radius) {
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        return bg;
    }
    private TextView label(String text,int size,int color) {
        TextView v=new TextView(host);
        v.setText(text);
        v.setTextColor(color);
        v.setTextSize(size);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }
    private ImageView cover() {
        ImageView image=new ImageView(host);
        image.setBackground(round(placeholder,12));
        image.setClipToOutline(true);
        return image;
    }
    private void cancelCover(ImageView image) {
        CancellationSignal old = pending.remove(image);
        if (old!=null) old.cancel();
    }

    private void thumbnail(ImageView image,Uri uri) {
        cancelCover(image);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        Bitmap cached = covers.get(uri);
        image.setImageBitmap(cached);
        if (cached!=null || images.isShutdown()) return;
        CancellationSignal signal = new CancellationSignal();
        pending.put(image,signal);
        images.execute(() -> {
            if (signal.isCanceled()) return;
            try {
                Bitmap bitmap=host.getContentResolver().loadThumbnail(uri,new Size(coverSide,coverSide),signal);
                host.runOnUiThread(() -> {
                    if (!pending.remove(image,signal)) return;
                    covers.put(uri,bitmap);
                    image.setImageBitmap(bitmap);
                });
            } catch (Exception unavailable) {
                host.runOnUiThread(() -> pending.remove(image,signal));
            }
        });
    }
    private void append(List<Album> entries) {
        for (int i=0;i<entries.size();i+=3) rows.add(entries.subList(i,Math.min(entries.size(),i+3)));
    }

    private final class Folders extends BaseAdapter {
        public int getCount() { return rows.size(); }
        public List<Album> getItem(int i) { return rows.get(i); }
        public long getItemId(int i) { return i; }
        public int getViewTypeCount() { return 2; }
        public int getItemViewType(int i) { return rows.get(i)==null ? 1 : 0; }
        public View getView(int i,View old,ViewGroup parent) {
            List<Album> group=getItem(i);
            if (group==null) {
                TextView title=label("More folders",19,ink);
                title.setGravity(Gravity.CENTER_VERTICAL);
                title.setHeight(dp(58));
                return title;
            }
            LinearLayout row=(LinearLayout)old;
            if (row==null) {
                row=new LinearLayout(host);
                for (int j=0;j<3;j++) {
                    LinearLayout cell=new LinearLayout(host);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setPadding(dp(4),0,dp(4),dp(14));
                    cell.addView(cover(),-1,Math.max(dp(60),parent.getWidth()/3-dp(8)));
                    cell.addView(label("",13,ink),-1,dp(23));
                    cell.addView(label("",11,muted),-1,dp(15));
                    row.addView(cell,new LinearLayout.LayoutParams(0,-2,1));
                }
            }
            for (int j=0;j<3;j++) {
                LinearLayout cell=(LinearLayout)row.getChildAt(j);
                cell.setVisibility(j<group.size() ? View.VISIBLE : View.INVISIBLE);
                ImageView image=(ImageView)cell.getChildAt(0);
                if (j>=group.size()) {
                    cancelCover(image);
                    continue;
                }
                Album entry=group.get(j);
                ((TextView)cell.getChildAt(1)).setText(entry==null ? "New folder" : MediaStoreBridge.folderName(entry.path));
                ((TextView)cell.getChildAt(2)).setText(entry==null ? "" : Integer.toString(entry.count));
                if (entry==null) {
                    cancelCover(image);
                    image.setScaleType(ImageView.ScaleType.CENTER);
                    image.setImageResource(android.R.drawable.ic_input_add);
                } else thumbnail(image,entry.cover);
                cell.setOnClickListener(v -> close(() -> pick.accept(entry==null ? null : entry.path)));
            }
            return row;
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (closing) return true;
        float y=event.getY(),delta=y-down;
        switch(event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down=y;
                canDrag=!list.canScrollVertically(-1) || y<sheet.getTop()+list.getTop();
                break;
            case MotionEvent.ACTION_MOVE:
                if (!dragging && delta < -slop) canDrag=false;
                if (!dragging && canDrag && delta>slop) {
                    dragging=true;
                    sheet.animate().cancel();
                    MotionEvent cancel=MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }
                if (dragging) { sheet.setTranslationY(Math.max(0,delta)); return true; }
                break;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    dragging=false;
                    if (delta>dp(90) && event.getActionMasked()==MotionEvent.ACTION_UP) cancel();
                    else sheet.animate().translationY(0).setDuration(220).start();
                    return true;
                }
        }
        return super.dispatchTouchEvent(event);
    }

    @Override public void cancel() { close(null); }
    private void close(Runnable after) {
        if (closing) return;
        closing=true;
        sheet.animate().translationY(sheet.getHeight()).setDuration(245)
            .setInterpolator(new android.view.animation.AccelerateInterpolator())
            .withEndAction(() -> {
                dismiss();
                if (after!=null && !host.isFinishing() && !host.isDestroyed()) after.run();
            }).start();
    }
}
