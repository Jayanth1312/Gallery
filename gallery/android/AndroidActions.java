package dev.bloodnative.tour;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.provider.ContactsContract;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static dev.bloodnative.tour.ViewerFiles.*;
import android.database.Cursor;
import android.graphics.pdf.PdfDocument;
import android.media.ExifInterface;
import java.io.*;

// Overlay lives outside the photo's zoom transform. Empty areas pass touch
// events through to the stage, including while the photo is magnified.
final class AndroidActions extends FrameLayout {
    private final int ink, secondary, accent, panelColor, placeholder;
    private boolean hidden;
    private static final int TRASH=11, WRITE=12, PDF=13, RESTORE=14;
    private final VideoBridge activity;
    private final ContentResolver resolver;
    private final Favourites stars;
    private final boolean trash;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final Engine engine;
    private int bridge = -1, lastAction;
    private long timestamp;
    private int token;
    private Details metadata;
    private boolean closed;
    private Dialog sheet;
    private Uri uri;
    private boolean video, liked;
    private long id;
    private ContentValues pending;
    private Uri pendingUri;
    private boolean pendingDelete;

    AndroidActions(VideoBridge activity, boolean trash, Bundle saved) {
        super(activity);
        this.activity=activity;
        ink=activity.dark ? 0xfff3f6ff : 0xff202838;
        secondary=activity.dark ? 0xffbfc7d3 : 0xff626b7b;
        accent=activity.dark ? 0xff96c4ff : 0xff1561be;
        panelColor=activity.dark ? 0xff1e1e1e : Color.WHITE;
        placeholder=activity.dark ? 0xff39393d : 0xffe1e4e8;
        this.trash=trash;
        resolver=activity.getContentResolver();
        stars=new Favourites(activity);
        if (saved!=null) {
            pending=saved.getParcelable("change");
            pendingDelete=saved.getBoolean("deleteApproved");
            pendingUri=saved.getParcelable("target");
            hidden=saved.getBoolean("hidden");
            if (hidden) {
                setVisibility(INVISIBLE);
                setAlpha(0f);
            }
        }
        engine = new Engine(activity::finish,true);
        Renderer renderer = new Renderer(this,engine);
        engine.onChange = () -> {
            renderer.render();
            applyInfo();
        };
        addOnLayoutChangeListener((v,l,t,r,b,pl,pt,pr,pb) -> engine.update(v));
        setOnApplyWindowInsetsListener((v,insets) -> {
            post(() -> engine.update(this));
            return insets;
        });
    }

    // Blood owns the layout. Keep references to its layer markers so frames
    // only update Android transforms, without rebuilding the view tree.
    private final Map<String,View> markers = new HashMap<>();
    private android.animation.ValueAnimator reveal;
    private boolean showingInfo;
    private float progress;
    private boolean dragging, reading;
    private final float[] infoFrame = new float[34];
    private boolean forwarding;
    private MotionEvent panelDown;
    private ScrollView infoScroll;
    private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();

    // A downward pull at the top belongs to the same gesture as a pull on
    // the media. Cancel the child first so release cannot click a row.
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        boolean end = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        if (action == MotionEvent.ACTION_DOWN) {
            forwarding = false;
            if (panelDown != null) { panelDown.recycle(); panelDown = null; }
            if (showingInfo && !modal && infoScroll != null && infoScroll.isShown()) {
                Rect bounds = new Rect();
                if (infoScroll.getGlobalVisibleRect(bounds) && bounds.contains((int)event.getRawX(),(int)event.getRawY()))
                    panelDown = MotionEvent.obtain(event);
            }
        }
        if (panelDown != null) {
            float dx = event.getX()-panelDown.getX(), dy = event.getY()-panelDown.getY();
            if (!end && event.getPointerCount() == 1 && action == MotionEvent.ACTION_MOVE
                    && dy > slop && dy > Math.abs(dx) && !infoScroll.canScrollVertically(-1)) {
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                activity.touch(panelDown);
                forwarding = true;
            }
            if (end || forwarding || event.getPointerCount() > 1 || Math.abs(dx) > slop) {
                panelDown.recycle();
                panelDown = null;
            } else if (dy < 0 || infoScroll.canScrollVertically(-1)) {
                panelDown.setLocation(event.getX(),event.getY());
            }
        }
        if (!forwarding) return super.dispatchTouchEvent(event);
        if (end) forwarding = false;
        return activity.touch(event);
    }

    float infoProgress() { return progress; }

    void beginInfoDrag() {
        if (reveal != null) reveal.cancel();
        if (hidden) toggle();
        dragging = true;
        readInfo();
    }

    void dragInfo(float from,float dy) {
        View details = group("details");
        if (details == null) return;
        progress = Math.max(0,Math.min(1,from-dy/Math.max(1,activity.infoTravel(details.getTop()))));
        applyInfo();
    }

    void reloadFavourite() {
        stars.reload();
        liked = stars.contains(id,liked);
        timestamp = dates().getLong(Long.toString(id),timestamp);
        publish();
    }

    View calendarPicker(boolean years, int selected, java.util.function.IntConsumer pick) {
        ListView list = new ListView(activity) {
            @Override public boolean dispatchTouchEvent(MotionEvent e) {
                if (e.getActionMasked()==MotionEvent.ACTION_DOWN)
                    getParent().requestDisallowInterceptTouchEvent(true);
                return super.dispatchTouchEvent(e);
            }
        };
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(panelColor);
        bg.setCornerRadius(dp(14));
        list.setBackground(bg);
        list.setClipToOutline(true);
        list.setElevation(dp(8));
        list.setDivider(null);
        list.setOverScrollMode(OVER_SCROLL_NEVER);
        String[] months = new java.text.DateFormatSymbols(Locale.ENGLISH).getMonths();
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return years ? 68 : 12; }
            public String getItem(int i) { return years ? Integer.toString(1970+i) : months[i]; }
            public long getItemId(int i) { return i; }
            public View getView(int i, View old, ViewGroup parent) {
                TextView text = old == null ? new TextView(activity) : (TextView)old;
                text.setHeight(dp(42));
                text.setGravity(Gravity.CENTER_VERTICAL);
                text.setPadding(dp(14),0,dp(10),0);
                text.setTextSize(15);
                text.setTextColor(i == selected ? accent : ink);
                text.setText(getItem(i)+(i == selected ? "  \u2713" : ""));
                return text;
            }
        });
        list.setOnItemClickListener((parent,view,i,id) -> pick.accept((i-selected)*(years ? 12 : 1)));
        list.setSelectionFromTop(selected,dp(71));
        return list;
    }

    View layer(String name) {
        View marker = new View(activity);
        markers.put(name,marker);
        marker.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> applyInfo());
        return marker;
    }

    private View group(String name) {
        View marker = markers.get(name);
        return marker == null ? null : (View)marker.getParent();
    }

    boolean infoVisible() { return showingInfo || progress > 0; }

    private void applyInfo() {
        View details = group("details");
        if (details == null) return;
        float travel = getHeight()-details.getTop();
        details.setTranslationY((1-progress)*travel);
        details.setVisibility(progress == 0 ? INVISIBLE : VISIBLE);
        if ((infoScroll == null || infoScroll.getParent() != details) && details instanceof ViewGroup) {
            ViewGroup panel = (ViewGroup)details;
            for (int i=0; i<panel.getChildCount(); i++) {
                View child = panel.getChildAt(i);
                if (child instanceof ScrollView) {
                    infoScroll = (ScrollView)child;
                    infoScroll.setOverScrollMode(OVER_SCROLL_NEVER);
                    infoScroll.setVerticalScrollBarEnabled(false);
                    infoScroll.setClipChildren(true);
                }
            }
        }
        if (progress == 0 && !dragging && !showingInfo && infoScroll != null) infoScroll.scrollTo(0,0);
        if (dragging || infoVisible() || reveal != null) activity.liftMedia(progress,details.getTop());
        float fill = Math.max(0,Math.min(1,(progress-.44f)*4));
        fadeLayer(group("selectedInfo"),fill);
        fadeLayer(group("outlineInfo"),1-fill);
        fadeLayer(group("header"),Math.max(0,1-progress*1.6f));
        fadeLayer(group("lens"),Math.max(0,1-progress*4));
    }

    private void fadeLayer(View view,float alpha) {
        if (view == null) return;
        view.setAlpha(alpha);
        view.setVisibility(alpha > 0 ? VISIBLE : INVISIBLE);
    }

    void toggleInfo() {
        if (!activity.canShowInfo()) return;
        settleInfo(!showingInfo);
    }

    void settleInfo(boolean open) { settleInfo(open,0); }

    void settleInfo(boolean open,float velocity) {
        if (reveal != null) reveal.cancel();
        dragging = false;
        showingInfo = open;
        float target = showingInfo ? 1 : 0;
        View panel = group("details");
        infoFrame[0] = getWidth();
        infoFrame[1] = getHeight();
        infoFrame[2] = getResources().getDisplayMetrics().density;
        infoFrame[11] = 0;
        infoFrame[12] = progress;
        infoFrame[13] = target;
        infoFrame[14] = -velocity/Math.max(1,activity.infoTravel(panel.getTop()));
        MediaPlan.motion(infoFrame,8);
        reveal = android.animation.ValueAnimator.ofFloat(0,1);
        reveal.setDuration(progress == target ? 0 : Math.round(infoFrame[33]));
        reveal.setInterpolator(new android.view.animation.LinearInterpolator());
        reveal.addUpdateListener(a -> {
            infoFrame[11] = (float)a.getAnimatedValue();
            progress = MediaPlan.motion(infoFrame,8) ? Math.max(0,Math.min(1,infoFrame[22])) : target;
            applyInfo();
        });
        reveal.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { reveal = null; }
        });
        reveal.start();
        if (open) {
            readInfo();
            if (!trash && metadata!=null) activity.prepareAlbum(metadata.volume+":"+metadata.path);
        }
    }

    private void readInfo() {
        if (metadata == null && !reading) {
            reading = true;
            Uri targetUri = uri;
            load(() -> {
                try { return details(resolver,targetUri,trash,true); }
                finally { post(() -> { if (targetUri.equals(uri)) reading = false; }); }
            }, d -> {
                metadata = d;
                publish();
                if (!trash) postDelayed(() -> {
                    if (!closed && metadata==d && showingInfo) activity.prepareAlbum(d.volume+":"+d.path);
                },220);
            });
        }
    }

    // Never re-enter the Blood renderer while it is applying a patch.
    private boolean modal;
    void connect(int node, int seq, String action, boolean blocked) {
        modal = blocked;
        if (bridge != node) {
            bridge = node;
            post(this::publish);
        }
        if (seq == lastAction) return;
        lastAction = seq;
        Uri target = uri;
        post(() -> {
            if (!closed && target != null && target.equals(uri)) perform(action);
        });
    }

    private void publish() {
        if (bridge < 0 || closed || uri == null) return;
        Map<String,Object> item = new HashMap<>();
        item.put("token",token);
        if (metadata != null) {
            Details d=metadata;
            item.put("filename",d.name);
            item.put("camera",d.camera==null ? (video ? "Video" : "No camera information") : d.camera);
            String format = d.mime == null ? "" : d.mime.substring(d.mime.lastIndexOf('/')+1).toUpperCase(Locale.ROOT);
            long pixels = (long)d.width*d.height;
            String mp = !video && pixels >= 1000000 ? pixels/1000000+"MP  |  " : "";
            item.put("dimensions",mp+d.width+" × "+d.height+"  |  "+Formatter.formatShortFileSize(activity,d.size)+"  |  "+format);
            item.put("location",d.location==null ? "No location information" : d.location);
            item.put("iso",d.iso);
            item.put("lens_mm",d.lens);
            item.put("exposure",d.exposure);
            item.put("aperture",d.aperture);
            item.put("bias",d.bias);
            item.put("flash",d.flash);
            item.put("folder_key",d.volume+":"+d.path);
            item.put("storage",("external_primary".equals(d.volume) ? "Phone" : d.volume)+"/"+d.path);
            item.put("album",MediaStoreBridge.folderName(d.volume+":"+d.path));
        }
        item.put("date",timestamp!=0 ? DateFormat.format("d MMMM yyyy",timestamp).toString() : "Unknown date");
        item.put("clock",timestamp!=0 ? DateFormat.getTimeFormat(activity).format(new Date(timestamp)) : "");
        Calendar local = Calendar.getInstance();
        item.put("today_month",local.get(Calendar.YEAR)*12+local.get(Calendar.MONTH));
        item.put("today_day",local.get(Calendar.DAY_OF_MONTH));
        if (timestamp != 0) local.setTimeInMillis(timestamp);
        item.put("month",local.get(Calendar.YEAR)*12+local.get(Calendar.MONTH));
        item.put("day",local.get(Calendar.DAY_OF_MONTH));
        item.put("minutes",local.get(Calendar.HOUR_OF_DAY)*60+local.get(Calendar.MINUTE));
        item.put("liked",liked);
        item.put("movie",video);
        item.put("trash",trash);
        item.put("system_prompt",MediaStoreBridge.needsSystemPrompt(activity));
        engine.step("topViewerItem",bridge,item);
    }

    boolean back() {
        if(editor!=null && editor.isAttachedToWindow()){
            editor.event.accept("cancel",0);
            return true;
        }
        if (engine.back()) return true;
        if (!infoVisible()) return false;
        if (showingInfo) toggleInfo();
        return true;
    }

    private SharedPreferences dates() {
        return activity.getSharedPreferences("capture_dates",0);
    }

    private void adjustDate(String action) {
        if (trash || !showingInfo) return;
        String[] parts = action.split("/",5);
        if (parts.length < 4) return;
        String name = null;
        if (parts.length == 5 && metadata != null) {
            try { name = checkedName(parts[4]); }
            catch (IllegalArgumentException invalid) { message(invalid.getMessage()); return; }
            String suffix = extension(metadata.name);
            if (!suffix.isEmpty() && !name.toLowerCase(Locale.ROOT).endsWith(suffix.toLowerCase(Locale.ROOT)))
                name += suffix;
        }
        try {
            int month = Integer.parseInt(parts[1]), day = Integer.parseInt(parts[2]);
            int minutes = Integer.parseInt(parts[3]);
            Calendar local = Calendar.getInstance();
            local.setLenient(false);
            if (timestamp != 0) local.setTimeInMillis(timestamp);
            local.set(month/12,month%12,day,minutes/60,minutes%60);
            long next = local.getTimeInMillis();
            if (name != null && !name.equals(metadata.name)) {
                ContentValues values = new ContentValues();
                values.put(MediaColumns.DISPLAY_NAME,name);
                change(values,false);
            }
            if (next == timestamp) return;
            timestamp = next;
            CaptureDates.apply(dates().edit().putLong(Long.toString(id),next));
            publish();
            activity.dateChanged();
        } catch (IllegalArgumentException invalid) {
            message("This time is unavailable in your time zone");
        }
    }

    void bind(Uri target, boolean movie, long time, boolean initial) {
        token++;
        metadata=null;
        reading=false;
        uri=target;
        video=movie;
        id=ContentUris.parseId(uri)*(movie ? -1 : 1);
        liked=stars.contains(id,initial);
        timestamp=dates().getLong(Long.toString(id),time);
        publish();
        if (timestamp==0) load(() -> details(resolver,target,trash,false),d -> {
            timestamp=dates().getLong(Long.toString(id),d.time);
            publish();
        });
    }

    boolean hidden() { return hidden; }

    void toggle() {
        hidden=!hidden;
        animate().cancel();
        if (!hidden) setVisibility(VISIBLE);
        activity.systemBars();
        animate().alpha(hidden ? 0f : 1f).setDuration(hidden ? 190 : 165)
            .withEndAction(() -> {
                if (hidden) setVisibility(INVISIBLE);
            }).start();
    }

    boolean stillFavourite(long mediaId) {
        return stars.contains(mediaId,true);
    }

    private void favourite() {
        liked=!liked;
        stars.set(id,liked);
        activity.onStarChanged();
        publish();
    }

    private int dp(int n) { return Math.round(n*getResources().getDisplayMetrics().density); }
    private GradientDrawable pill(int color,int radius) {
        GradientDrawable shape=new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }
    private LinearLayout row() {
        LinearLayout v=new LinearLayout(activity);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }
    private LinearLayout column() {
        LinearLayout v=new LinearLayout(activity);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }
    private TextView text(String label,int size,int color) {
        TextView v=new TextView(activity);
        v.setText(label);
        v.setTextSize(size);
        v.setTextColor(color);
        return v;
    }
    private TextView link(String title,int color,Runnable action) {
        TextView v=text(title,16,color);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(48));
        v.setOnClickListener(view -> action.run());
        return v;
    }
    private void message(String msg) { Toast.makeText(activity,msg,Toast.LENGTH_SHORT).show(); }

    private <T> void load(Callable<T> work, Consumer<T> success) {
        Uri target=uri;
        io.execute(() -> {
            try {
                T result=work.call();
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed() && target.equals(uri)) success.accept(result);
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed() && !activity.isFinishing()) message("Could not complete this action");
                });
            }
        });
    }

    private void dismiss() { if (sheet!=null) { sheet.dismiss(); sheet=null; } }

    private void present(View content, int gravity, int width) {
        dismiss();
        sheet=new Dialog(activity,activity.dark ? android.R.style.Theme_Material_Dialog_NoActionBar : android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        sheet.setCanceledOnTouchOutside(true);
        ScrollView scroll=new ScrollView(activity);
        scroll.addView(content);
        scroll.setBackground(pill(panelColor,gravity==Gravity.BOTTOM ? 24 : 14));
        scroll.setClipToOutline(true);
        sheet.setContentView(scroll);
        Window window=sheet.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(gravity);
        window.setDimAmount(gravity==Gravity.BOTTOM ? 0.45f : 0.16f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        sheet.show();
        int w=getWidth()>0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
        window.setLayout(Math.min(dp(width),w-dp(28)),-2);
        WindowManager.LayoutParams attr=window.getAttributes();
        attr.y=gravity==Gravity.BOTTOM ? dp(16) : dp(56);
        attr.x=gravity==Gravity.BOTTOM ? 0 : dp(12);
        window.setAttributes(attr);
    }

    private LinearLayout panel(String title) {
        LinearLayout box=column();
        box.setPadding(dp(22),dp(22),dp(22),dp(12));
        TextView heading=text(title,20,ink);
        heading.setGravity(Gravity.CENTER);
        heading.setPadding(0,0,0,dp(16));
        box.addView(heading);
        return box;
    }

    private void choices(LinearLayout panel,String positive,int color,Runnable confirm) {
        LinearLayout buttons=row();
        buttons.setPadding(0,dp(12),0,0);
        buttons.addView(link("Cancel",accent,this::dismiss),new LinearLayout.LayoutParams(0,-2,1));
        View line=new View(activity);
        line.setBackgroundColor(0x33ffffff);
        buttons.addView(line,dp(1),dp(24));
        buttons.addView(link(positive,color,confirm),new LinearLayout.LayoutParams(0,-2,1));
        panel.addView(buttons);
    }

    private void trashAction(boolean restore) {
        if (Build.VERSION.SDK_INT<30) { change(null,false); return; }
        try {
            PendingIntent request=binRequest(resolver,Collections.singletonList(uri),restore,trash && !restore);
            activity.startIntentSenderForResult(request.getIntentSender(),restore ? RESTORE : TRASH,null,0,0,0);
        } catch (Exception e) { message("Android could not change this item"); }
    }

    private void send(Intent intent) {
        try { activity.startActivity(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
        catch (ActivityNotFoundException | SecurityException e) { message("No compatible app is available"); }
    }

    private Intent shared() {
        return ViewerFiles.shareIntent(Collections.singletonList(uri),!video,video);
    }

    private void share(boolean googleLens) {
        if (googleLens) {
            for (String pkg:new String[]{"com.google.ar.lens","com.google.android.googlequicksearchbox"}) {
                try {
                    activity.startActivity(shared().setPackage(pkg));
                    return;
                } catch (ActivityNotFoundException | SecurityException ignored) {}
            }
            message("Choose Search image with Google Lens if available");
        }
        send(Intent.createChooser(shared(),googleLens ? "Google Lens" : "Share"));
    }

    private void openFiles(Details d) {
        String volume = "external_primary".equals(d.volume) ? "primary" : d.volume.toUpperCase(Locale.ROOT);
        String path = d.path.endsWith("/") ? d.path.substring(0,d.path.length()-1) : d.path;
        Uri directory = android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",volume+":"+path);
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW)
                .setDataAndType(directory,android.provider.DocumentsContract.Document.MIME_TYPE_DIR));
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            send(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,directory));
        }
    }

    private EditorStage editor;
    EditorStage editor(String looks,java.util.function.BiConsumer<String,Integer> event) {
        EditorStage stage=new EditorStage(activity,uri,video,looks,event);
        editor=stage;
        stage.onClose=()->{ if(editor==stage) editor=null; };
        return stage;
    }

    private void perform(String action) {
        if (action.startsWith("date/")) { adjustDate(action); return; }
        switch (action) {
            case "back": activity.onBackPressed(); break;
            case "save_copy": if(editor!=null && editor.isAttachedToWindow()) editor.save(); break;
            case "stop_save": if(editor!=null && editor.isAttachedToWindow()) editor.stopSave(); break;
            case "share": share(false); break;
            case "lens": share(true); break;
            case "star": favourite(); break;
            case "capture": activity.captureFrame(); break;
            case "restore": trashAction(true); break;
            case "delete":
            case "confirm_delete": trashAction(false); break;
            case "info": toggleInfo(); break;
            case "files":
                if (metadata != null && !trash) openFiles(metadata);
                break;
            case "move": albumsDialog(false); break;
            case "copy": albumsDialog(true); break;
            case "rename":
                Uri target=uri;
                load(() -> details(resolver,target,false,false),this::rename);
                break;
            case "pdf": createPdf(); break;
            case "wallpaper":
                try { send(WallpaperManager.getInstance(activity).getCropAndSetWallpaperIntent(uri)); }
                catch (RuntimeException e) { message("No compatible wallpaper app"); }
                break;
            case "contact": send(new Intent(ContactsContract.Intents.ATTACH_IMAGE)
                .setDataAndType(uri,"image/*").putExtra("mimeType","image/*")); break;
        }
    }

    private void askName(String title,String initial,Consumer<String> save) {
        LinearLayout box=panel(title);
        EditText field=new EditText(activity);
        field.setTextColor(ink);
        field.setSingleLine();
        field.setText(initial);
        field.selectAll();
        field.setHint("Name");
        field.setHintTextColor(secondary);
        box.addView(field);
        choices(box,"Save",accent,() -> {
            String value;
            try { value=checkedName(field.getText().toString()); }
            catch (IllegalArgumentException badName) { field.setError(badName.getMessage()); return; }
            dismiss();
            save.accept(value);
        });
        present(box,Gravity.BOTTOM,440);
        field.requestFocus();
        field.post(() -> activity.getSystemService(android.view.inputmethod.InputMethodManager.class)
            .showSoftInput(field,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT));
    }

    private void rename(Details d) {
        String suffix=extension(d.name);
        askName("Rename",d.name.substring(0,d.name.length()-suffix.length()),name -> {
            ContentValues values=new ContentValues();
            values.put(MediaColumns.DISPLAY_NAME,name.endsWith(suffix) ? name : name+suffix);
            change(values,false);
        });
    }

    private void albumsDialog(boolean copy) {
        Uri target=uri;
        load(() -> details(resolver,target,false,false),d ->
            load(() -> albums(resolver,d),albums -> albumPicker(d,albums,copy)));
    }

    private void albumPicker(Details source,List<Album> albums,boolean copy) {
        dismiss();
        Uri selected=uri;
        sheet=new FolderSheet(activity,copy,selected,1,albums,path -> {
            if (!selected.equals(uri)) return;
            if (path==null) askName("New folder","",name ->
                transfer(source,(video ? "Movies/" : "Pictures/")+name+"/",copy));
            else transfer(source,path,copy);
        });
        sheet.show();
    }

    private void transfer(Details d,String path,boolean duplicate) {
        if (path.equals(d.path)) { message("Already in this folder"); return; }
        if (duplicate) {
            Uri target=uri;
            boolean movie=video;
            load(() -> { ViewerFiles.copy(resolver,target,d,path,movie); return path; },
                name -> message("Copied to "+MediaStoreBridge.folderName(name)));
        } else {
            ContentValues values=new ContentValues();
            values.put(MediaColumns.RELATIVE_PATH,path);
            change(values,false);
        }
    }

    private void createPdf() {
        Uri target=uri;
        load(() -> details(resolver,target,false,false),d -> {
            pendingUri=target;
            String name=d.name.substring(0,d.name.length()-extension(d.name).length())+".pdf";
            try {
                activity.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE,name),PDF);
            } catch (ActivityNotFoundException e) { message("No document provider available"); }
        });
    }

    // Android 10 can return RecoverableSecurityException. Later versions
    // support explicit per-item permission prompts for non-owned files.
    private void change(ContentValues values,boolean approved) {
        Uri target=uri;
        io.execute(() -> {
            try {
                int changed=values==null ? resolver.delete(target,null,null) : resolver.update(target,values,null,null);
                if (changed!=1) throw new java.io.IOException();
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    if (values==null) activity.removeCurrent();
                    else if (values.containsKey(MediaColumns.RELATIVE_PATH)) activity.finish();
                    else {
                        if (target.equals(uri)) {
                            metadata = null;
                            if (infoVisible()) readInfo();
                        }
                        message("Renamed");
                    }
                });
            } catch (SecurityException denied) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || activity.isFinishing() || !target.equals(uri)) return;
                    if (approved) { message("Permission denied"); return; }
                    try {
                        PendingIntent request;
                        if (Build.VERSION.SDK_INT>=30) {
                            request=MediaStore.createWriteRequest(resolver,Collections.singletonList(target));
                        } else if (denied instanceof RecoverableSecurityException) {
                            request=((RecoverableSecurityException)denied).getUserAction().getActionIntent();
                        } else { message("Permission denied"); return; }
                        pending=values;
                        pendingDelete=values==null;
                        pendingUri=target;
                        activity.startIntentSenderForResult(request.getIntentSender(),WRITE,null,0,0,0);
                    } catch (Exception e) { message("Could not request permission"); }
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> message("Could not update this item"));
            }
        });
    }

    void result(int request,int result,Intent data) {
        if (result!=Activity.RESULT_OK) {
            pending=null;
            pendingUri=null;
            pendingDelete=false;
            return;
        }
        if (request==TRASH || request==RESTORE) { activity.removeCurrent(); return; }
        if (pendingUri==null || !pendingUri.equals(uri)) return;
        if (request==WRITE && (pending!=null || pendingDelete)) change(pending,true);
        if (request==PDF && data!=null && data.getData()!=null) {
            Uri input=pendingUri, dest=data.getData();
            load(() -> { pdf(resolver,input,dest); return true; }, done -> message("PDF saved"));
        }
        pending=null;
        pendingUri=null;
        pendingDelete=false;
    }

    void save(Bundle state) {
        state.putParcelable("change",pending);
        state.putBoolean("deleteApproved",pendingDelete);
        state.putParcelable("target",pendingUri);
        state.putBoolean("hidden",hidden);
    }

    void close() {
        closed=true;
        if (panelDown!=null) { panelDown.recycle(); panelDown=null; }
        animate().cancel();
        if (reveal != null) reveal.cancel();
        engine.close();
        dismiss();
        io.shutdown();
    }
}

// All methods that touch the provider or codecs run on a worker.
final class ViewerFiles {
    static Intent shareIntent(List<Uri> targets,boolean photos,boolean movies) {
        boolean single=targets.size()==1;
        Intent out=new Intent(single ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE);
        out.setType(photos && movies ? "*/*" : movies ? "video/*" : "image/*");
        if (single) out.putExtra(Intent.EXTRA_STREAM,targets.get(0));
        else out.putParcelableArrayListExtra(Intent.EXTRA_STREAM,new ArrayList<>(targets));
        ClipData clip=ClipData.newRawUri("Gallery",targets.get(0));
        for (int i=1;i<targets.size();i++) clip.addItem(new ClipData.Item(targets.get(i)));
        out.setClipData(clip);
        return out.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    static PendingIntent binRequest(ContentResolver resolver,List<Uri> targets,boolean restore,boolean permanent) {
        return permanent ? MediaStore.createDeleteRequest(resolver,targets)
            : MediaStore.createTrashRequest(resolver,targets,!restore);
    }

    static final class Details {
        String name, path, volume, mime, camera, location;
        String iso="", lens="", exposure="", aperture="", bias="";
        int flash=-1;
        int width, height;
        long time, size;
    }

    static final class Album {
        final String path;
        Uri cover;
        long newest;
        int count;
        Album(String path) { this.path=path; }
    }

    private static String decimal(double value) {
        return java.math.BigDecimal.valueOf(value).setScale(2,java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString();
    }

    static Details details(ContentResolver resolver, Uri uri, boolean trash, boolean exif) throws IOException {
        String[] fields = {MediaColumns.DISPLAY_NAME,MediaColumns.RELATIVE_PATH,MediaColumns.VOLUME_NAME,
            MediaColumns.MIME_TYPE,MediaColumns.WIDTH,MediaColumns.HEIGHT,MediaColumns.DATE_TAKEN,
            MediaColumns.DATE_MODIFIED,MediaColumns.SIZE};
        Bundle query = new Bundle();
        if (trash && Build.VERSION.SDK_INT>=30)
            query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,MediaStore.MATCH_INCLUDE);
        Details d = new Details();
        try (Cursor c = resolver.query(uri,fields,query,null)) {
            if (c==null || !c.moveToFirst()) throw new FileNotFoundException();
            d.name = c.getString(0);
            d.path = c.isNull(1) ? "" : c.getString(1);
            d.volume = c.getString(2);
            d.mime = c.getString(3);
            d.width = c.getInt(4);
            d.height = c.getInt(5);
            d.time = c.getLong(6);
            if (d.time<=0) d.time=c.getLong(7)*1000;
            d.size = c.getLong(8);
        }
        if (exif && d.mime!=null && d.mime.startsWith("image/")) {
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in!=null) {
                    ExifInterface tags = new ExifInterface(in);
                    d.camera = tags.getAttribute(ExifInterface.TAG_MODEL);
                    int iso = tags.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS,0);
                    if (iso>0) d.iso=Integer.toString(iso);
                    int flash = tags.getAttributeInt(ExifInterface.TAG_FLASH,-1);
                    if (flash>=0) d.flash=flash&1;
                    double mm = tags.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH,0);
                    double sec = tags.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME,0);
                    double f = tags.getAttributeDouble(ExifInterface.TAG_F_NUMBER,0);
                    double bias = tags.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE,Double.NaN);
                    if (mm>0) d.lens=decimal(mm)+" mm";
                    if (sec>0) d.exposure=sec<=0.5 ? "1/"+Math.round(1/sec) : decimal(sec);
                    if (f>0) d.aperture=decimal(f);
                    if (Double.isFinite(bias)) d.bias=decimal(bias)+" EV";
                    float[] location = new float[2];
                    if (tags.getLatLong(location))
                        d.location=String.format(Locale.ROOT,"%.5f, %.5f",location[0],location[1]);
                }
            } catch (IOException | RuntimeException ignored) { /* Optional EXIF, often redacted. */ }
        }
        return d;
    }

    static List<Album> albums(ContentResolver resolver, Details source) {
        Map<String,Album> result = new HashMap<>();
        for (Uri collection:new Uri[]{MediaStore.Images.Media.EXTERNAL_CONTENT_URI,MediaStore.Video.Media.EXTERNAL_CONTENT_URI})
            collectFolders(resolver,source,result,collection);
        List<Album> ordered = new ArrayList<>(result.values());
        ordered.sort(Comparator.comparingLong((Album a) -> a.newest).reversed());
        return ordered;
    }

    private static void collectFolders(ContentResolver resolver, Details source,Map<String,Album> result,Uri collection) {
        String[] columns = {MediaColumns.RELATIVE_PATH,MediaColumns._ID,MediaColumns.DATE_MODIFIED};
        try (Cursor cursor = resolver.query(collection,columns,
                MediaColumns.VOLUME_NAME+"=? AND "+MediaColumns.IS_PENDING+"=0",new String[]{source.volume},null)) {
            while (cursor!=null && cursor.moveToNext()) {
                String path=cursor.getString(0);
                if (path==null || path.isEmpty() || path.equals(source.path)) continue;
                Album album = result.computeIfAbsent(path,Album::new);
                album.count++;
                long time=cursor.getLong(2);
                if (album.cover==null || time>album.newest) {
                    album.newest=time;
                    album.cover=ContentUris.withAppendedId(collection,cursor.getLong(1));
                }
            }
        } catch (SecurityException ignored) { /* Only one media type may be readable. */ }
    }

    static String checkedName(String value) {
        String clean = value.trim();
        if (!MediaPlan.validName(clean)) throw new IllegalArgumentException("Choose a valid name");
        return clean;
    }

    static String extension(String name) {
        int i = name.lastIndexOf('.');
        return i>0 ? name.substring(i) : "";
    }

    static void copy(ContentResolver resolver, Uri source, Details d, String path, boolean video) throws IOException {
        Uri collection = video ? MediaStore.Video.Media.getContentUri(d.volume) :
            MediaStore.Images.Media.getContentUri(d.volume);
        ContentValues values = new ContentValues();
        values.put(MediaColumns.DISPLAY_NAME,d.name);
        values.put(MediaColumns.MIME_TYPE,d.mime);
        values.put(MediaColumns.RELATIVE_PATH,path);
        publishFile(resolver,collection,values,out -> {
            try (InputStream in=resolver.openInputStream(source)) {
                if (in==null) throw new IOException();
                byte[] buffer = new byte[65536];
                long bytes=0;
                for (int n;(n=in.read(buffer))!=-1;) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    out.write(buffer,0,n);
                    bytes+=n;
                }
                if (bytes==0 || (d.size>0 && bytes!=d.size)) throw new IOException();
            }
        });
    }

    interface FileWriter { void write(OutputStream out) throws IOException; }

    static Uri publishFile(ContentResolver resolver,Uri collection,ContentValues values,FileWriter writer) throws IOException {
        values.put(MediaColumns.IS_PENDING,1);
        Uri dest=resolver.insert(collection,values);
        if (dest==null) throw new IOException();
        boolean done=false;
        try {
            try (OutputStream out=resolver.openOutputStream(dest)) {
                if (out==null) throw new IOException();
                writer.write(out);
            }
            values.clear();
            values.put(MediaColumns.IS_PENDING,0);
            if (resolver.update(dest,values,null,null)!=1) throw new IOException();
            done=true;
            return dest;
        } finally {
            if (!done) resolver.delete(dest,null,null);
        }
    }

    static void pdf(ContentResolver resolver, Uri source, Uri output) throws IOException {
        pdf(resolver,Collections.singletonList(source),output);
    }

    static void pdf(ContentResolver resolver,List<Uri> sources,Uri output) throws IOException {
        PdfDocument doc=new PdfDocument();
        try (OutputStream out=resolver.openOutputStream(output,"wt")) {
            if (out==null) throw new IOException();
            int number=0;
            for (Uri source:sources) {
                Bitmap image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver,source),(decoder,info,input) -> {
                    int[] size={info.getSize().getWidth(),info.getSize().getHeight(),2048,2048};
                    if (MediaPlan.fit(size)) decoder.setTargetSize(size[0],size[1]);
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
                try {
                    PdfDocument.Page page=doc.startPage(new PdfDocument.PageInfo.Builder(image.getWidth(),image.getHeight(),++number).create());
                    page.getCanvas().drawColor(Color.WHITE);
                    page.getCanvas().drawBitmap(image,null,new Rect(0,0,image.getWidth(),image.getHeight()),null);
                    doc.finishPage(page);
                } finally { image.recycle(); }
            }
            doc.writeTo(out);
        } finally { doc.close(); }
    }
}
