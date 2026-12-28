package dev.bloodnative.tour;

import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import static dev.bloodnative.tour.MediaFilter.*;

final class FolderHeader extends LinearLayout {
    private final GalleryGrid grid;
    private final ImageButton back,sort,more;
    private final TextView title,subtitle;
    private PopupWindow popup;
    private boolean dark;
    private int ink,accent;
    private static final int[] OPTIONS={0,PHOTO,VIDEO,CAPTURES,FAVOURITES,STANDARD,-1,-2};
    private static final String[] LABELS={"All","Photo","Videos","Screenshots & screen recordings",
        "Favourites","Hide customised albums","Newest first","Oldest first"};
    private static final int[] ICONS={R.drawable.ic_all,R.drawable.ic_photo,R.drawable.ic_video,
        R.drawable.ic_captures,R.drawable.ic_heart,R.drawable.ic_hide,R.drawable.ic_newest,R.drawable.ic_oldest};

    FolderHeader(GalleryGrid grid) {
        super(grid.getContext());
        this.grid=grid;
        setGravity(Gravity.CENTER_VERTICAL);
        setClickable(true);
        back=button("Back to folders",R.drawable.ic_back);
        back.setOnClickListener(v -> grid.back());
        LinearLayout labels=new LinearLayout(getContext());
        labels.setOrientation(VERTICAL);
        addView(labels,new LayoutParams(0,-2,1));
        title=new TextView(getContext());
        title.setTextSize(19);
        title.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setIncludeFontPadding(false);
        labels.addView(title,new LayoutParams(-1,-2));
        subtitle=new TextView(getContext());
        subtitle.setTextSize(13);
        subtitle.setSingleLine();
        subtitle.setIncludeFontPadding(false);
        labels.addView(subtitle,new LayoutParams(-1,-2));
        sort=button("Sort and filter",R.drawable.ic_sort);
        more=button("More options",R.drawable.ic_more);
        sort.setOnClickListener(v->open(true));
        more.setOnClickListener(v->open(false));
    }

    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }

    private ImageButton button(String description,int icon) {
        ImageButton b=new ImageButton(getContext());
        b.setContentDescription(description);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setPadding(dp(10),dp(10),dp(10),dp(10));
        android.util.TypedValue ripple=new android.util.TypedValue();
        if (getContext().getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,ripple,true))
            b.setBackgroundResource(ripple.resourceId);
        addView(b,new LayoutParams(dp(48),dp(48)));
        return b;
    }

    void theme(boolean night) {
        dismiss();
        dark=night;
        ink=dark ? 0xfff3f6ff : 0xff202838;
        accent=dark ? 0xff96c4ff : 0xff1561be;
        title.setTextColor(ink);
        subtitle.setTextColor(dark ? 0xffbfc7d3 : 0xff626b7b);
        back.setColorFilter(ink);
        more.setColorFilter(ink);
        updateActions();
    }

    void updateTitle() {
        dismiss();
        setPaddingRelative(dp(grid.inFolder() ? 6 : 16),0,dp(6),0);
        back.setVisibility(grid.inFolder() ? VISIBLE : GONE);
        title.setText(grid.heading());
        int visibility=grid.hasActions() ? VISIBLE : GONE;
        subtitle.setVisibility(visibility);
        sort.setVisibility(visibility);
        more.setVisibility(visibility);
        updateActions();
    }

    void count(int count,boolean loading) {
        subtitle.setText(loading ? "" : count+(count==1 ? " item" : " items"));
    }

    void updateActions() {
        int mask=grid.filters();
        int icon=R.drawable.ic_sort;
        for (int i=1;i<=5;i++) if (OPTIONS[i]==mask) icon=ICONS[i];
        sort.setImageResource(icon);
        boolean active=mask!=0 || grid.oldest();
        sort.setColorFilter(active ? Color.WHITE : ink);
        sort.setSelected(active);
        GradientDrawable circle=new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(active ? 0xff216adb : Color.TRANSPARENT);
        sort.setBackground(new android.graphics.drawable.InsetDrawable(circle,dp(6)));
        sort.setPadding(dp(12),dp(12),dp(12),dp(12));
    }

    void dismiss() {
        if (popup!=null) popup.dismiss();
        popup=null;
    }

    private void open(boolean filters) {
        dismiss();
        LinearLayout list=new LinearLayout(getContext());
        list.setOrientation(VERTICAL);
        list.setPadding(0,dp(4),0,dp(4));
        ScrollView scroll=new ScrollView(getContext());
        scroll.addView(list);
        int width=Math.min(dp(filters ? 248 : 164),getWidth()-dp(20));
        if (filters) {
            for (int i=0;i<OPTIONS.length;i++) {
                if (i==1 || i==6) {
                    View rule=new View(getContext());
                    rule.setBackgroundColor(dark ? 0x30ffffff : 0x18000000);
                    list.addView(rule,new LayoutParams(-1,1));
                }
                int option=OPTIONS[i];
                LinearLayout row=new LinearLayout(getContext());
                row.setTag(i);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(dp(48));
                row.setPadding(dp(14),dp(7),dp(12),dp(7));
                ImageView symbol=new ImageView(getContext());
                symbol.setImageResource(ICONS[i]);
                row.addView(symbol,new LayoutParams(dp(21),dp(21)));
                TextView text=new TextView(getContext());
                text.setTextSize(15);
                text.setText(LABELS[i]);
                text.setPadding(dp(12),0,dp(6),0);
                row.addView(text,new LayoutParams(0,-2,1));
                ImageView tick=new ImageView(getContext());
                tick.setImageResource(R.drawable.ic_tick);
                tick.setColorFilter(accent);
                row.addView(tick,new LayoutParams(dp(19),dp(19)));
                boolean enabled=option!=FAVOURITES || Build.VERSION.SDK_INT>=30;
                row.setEnabled(enabled);
                if (enabled) row.setOnClickListener(v -> {
                    if (option<0) grid.applyOptions(grid.filters(),option==-2);
                    else grid.applyOptions(toggle(grid.filters(),option),grid.oldest());
                    mark(list);
                    if (option<=0) dismiss();
                });
                else row.setAlpha(.45f);
                list.addView(row,new LayoutParams(-1,-2));
            }
            mark(list);
        } else {
            TextView select=new TextView(getContext());
            select.setText("Select");
            select.setTextSize(16);
            select.setTextColor(ink);
            select.setPadding(dp(16),0,0,0);
            select.setGravity(Gravity.CENTER_VERTICAL);
            select.setEnabled(false);
            select.setAlpha(.55f);
            list.addView(select,new LayoutParams(-1,dp(48)));
        }
        GradientDrawable panel=new GradientDrawable();
        panel.setColor(dark ? 0xff222c3b : 0xfffcfcff);
        panel.setCornerRadius(dp(16));
        Rect visible=new Rect();
        getWindowVisibleDisplayFrame(visible);
        int[] at=new int[2];
        getLocationOnScreen(at);
        int available=Math.max(dp(48),visible.bottom-at[1]-getHeight()-dp(12));
        scroll.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(available,MeasureSpec.AT_MOST));
        popup=new PopupWindow(scroll,width,scroll.getMeasuredHeight(),true);
        popup.setBackgroundDrawable(panel);
        popup.setElevation(dp(10));
        popup.setOutsideTouchable(true);
        popup.showAsDropDown(this,-dp(10),0,Gravity.END);
    }

    private void mark(LinearLayout list) {
        for (int i=0;i<list.getChildCount();i++) {
            if (!(list.getChildAt(i) instanceof LinearLayout)) continue;
            LinearLayout row=(LinearLayout)list.getChildAt(i);
            int option=OPTIONS[(int)row.getTag()];
            boolean selected=option<0 ? (option==-2)==grid.oldest() :
                option==0 ? grid.filters()==0 : (grid.filters() & option)!=0;
            row.setSelected(selected);
            ((ImageView)row.getChildAt(0)).setColorFilter(selected ? accent : ink);
            ((TextView)row.getChildAt(1)).setTextColor(selected ? accent : ink);
            row.getChildAt(2).setVisibility(selected ? VISIBLE : INVISIBLE);
        }
    }
}
