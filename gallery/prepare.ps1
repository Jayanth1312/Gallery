# Extend only the generated host. Keep the upstream checkout independent.
Remove-Item ./java -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force ./java | Out-Null
Copy-Item "$android/src/dev/bloodnative/tour/*.java","$root/gallery/android/*.java","$root/blood-loading/android/*.java" ./java -Force
function Update-GalleryHost($file, $anchor, $replacement) {
    $source = Get-Content $file -Raw
    if (!$source.Contains($anchor)) { throw "Missing Plasma hook $anchor" }
    $source.Replace($anchor,$replacement) | Set-Content $file
}
# Keep both the viewer controls and the underlying timeline anchored during bar animations.
Update-GalleryHost ./java/Engine.java 'Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());' 'Insets safe = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());'
Update-GalleryHost ./java/Engine.java 'top = insets.getSystemWindowInsetTop();' 'top = insets.getStableInsetTop();'
Update-GalleryHost ./java/Engine.java 'private native long open(ByteBuffer out);' 'private native long open(ByteBuffer out);
    private native long openViewer(ByteBuffer out);'
Update-GalleryHost ./java/Engine.java 'Engine(Runnable onTrap) {' 'Engine(Runnable onTrap) { this(onTrap,false); }
    Engine(Runnable onTrap, boolean viewer) {'
Update-GalleryHost ./java/Engine.java 'if (open(output) == 0)' 'if ((viewer ? openViewer(output) : open(output)) == 0)'
Update-GalleryHost ./java/Renderer.java 'view.setOnTouchListener((v,e) -> touch(n,e));' 'view.setOnTouchListener((v,e) -> {
            if (root instanceof AndroidActions && v.getContentDescription() == null) return false;
            return touch(n,e);
        });'
Update-GalleryHost ./java/Renderer.java 'case "ExpoVideo": return new Film(n);' 'case "CalendarPicker": return ((AndroidActions)root).calendarPicker(
                Boolean.TRUE.equals(n.props.get("years")),num(n,"positionIndex",0),
                step -> send(n,"topCalendarPick","count",step));
            case "ViewerLayer": return ((AndroidActions)root).layer(str(n,"name"));
            case "EditorStage": return ((AndroidActions)root).editor(str(n,"looks"),
                (kind,value) -> send(n,"topEditor","kind",kind,"count",value));
            case "ViewerBridge": return new View(context);
            case "ExpoVideo": return new Film(n);'
Update-GalleryHost ./java/Renderer.java 'appearance(n,v);' 'appearance(n,v);
        if (root instanceof AndroidActions && v instanceof ScrollView && n.props.containsKey("backgroundColor") && dp(n,"borderRadius",0)>0) {
            v.setElevation(px(5));
            v.setClipToOutline(true);
        }
        if (v instanceof ProgressBar && props.containsKey("color"))
            ((ProgressBar)v).setIndeterminateTintList(android.content.res.ColorStateList.valueOf(num(n,"color",Color.WHITE)));
        if (v instanceof EditorStage) ((EditorStage)v).event=(kind,value)->send(n,"topEditor","kind",kind,"count",value);
        if (v instanceof EditorStage) ((EditorStage)v).sync(num(n,"turns",0),num(n,"look",0),
            Boolean.TRUE.equals(n.props.get("auto")),Boolean.TRUE.equals(n.props.get("crop")));
        if ("ViewerBridge".equals(n.kind)) ((AndroidActions)root).connect(n.id,num(n,"seq",0),str(n,"action"),Boolean.TRUE.equals(n.props.get("blocked")));'
Update-GalleryHost ./java/Renderer.java 'case "ExpoVideo": return new Film(n);' 'case "MediaStoreBridge":
                if (context instanceof MainActivity) {
                    GalleryPager pager = ((MainActivity)context).gallery;
                    pager.listener = (kind, page, folder, count, loading) ->
                        send(n, "topGalleryState", "kind", kind, "page", page, "folder", folder, "count", count, "loading", loading, "system_prompt", pager.current().systemPrompt);
                    return pager;
                }
                MediaStoreBridge grid = ((VideoBridge)context).openAlbum();
                grid.listener = (kind, page, folder, count, loading) ->
                    send(n, "topGalleryState", "kind", kind, "page", page, "folder", folder, "count", count, "loading", loading, "system_prompt", grid.systemPrompt);
                grid.announceAlbum();
                return grid;
            case "ExpoVideo": return new Film(n);'
Update-GalleryHost ./java/Renderer.java '((Film)v).load(str(n,"player"));' '((Film)v).load(str(n,"player"));
        } else if (v instanceof MediaStoreBridge || v instanceof GalleryPager) {
            MediaStoreBridge grid = v instanceof GalleryPager ? ((GalleryPager)v).select(
                num(n,"page",0),str(n,"folder"),Boolean.TRUE.equals(props.get("blockPaging")),
                num(n,"resetSeq",0),num(n,"topSeq",0),num(n,"commandSeq",0)) : (MediaStoreBridge)v;
            grid.sync(
                num(n,"page",0),
                num(n,"folderSort",100),
                str(n,"folder"),
                Boolean.TRUE.equals(props.get("oldest")),
                !Boolean.FALSE.equals(props.get("includePhotos")),
                !Boolean.FALSE.equals(props.get("includeVideos")),
                Boolean.TRUE.equals(props.get("onlyFavourites")),
                Boolean.TRUE.equals(props.get("onlyCaptures")),
                Boolean.TRUE.equals(props.get("hideCustomised")),
                px(dp(n,"headerHeight",80)),
                px(dp(n,"footerHeight",64)),
                Boolean.TRUE.equals(props.get("dark")),
                num(n,"resetSeq",0),
                num(n,"topSeq",0)
            );
            grid.command(num(n,"commandSeq",0),str(n,"command"),Boolean.TRUE.equals(props.get("idsOnly")));'
Update-GalleryHost ./java/Renderer.java '                paint.setStyle(Paint.Style.FILL);' '                if (child.props.containsKey("fillRule") && num(child,"fillRule",1) == 0) path.setFillType(Path.FillType.EVEN_ODD);
                paint.setStyle(Paint.Style.FILL);'
Update-GalleryHost ./java/Renderer.java 'float x=0,y=0,cx=0,cy=0;' 'float x=0,y=0,cx=0,cy=0,sx=0,sy=0;'
Update-GalleryHost ./java/Renderer.java "if (op=='Z' || op=='z') { out.close(); continue; }" "if (op=='Z' || op=='z') { out.close(); x=sx; y=sy; cx=sx; cy=sy; continue; }"
Update-GalleryHost ./java/Renderer.java "if(upper=='M') { out.moveTo(endX,endY); op=relative?'l':'L'; }" "if(upper=='M') { out.moveTo(endX,endY); sx=endX; sy=endY; op=relative?'l':'L'; }"
Update-GalleryHost ./java/MainActivity.java 'private Engine engine;' 'private Engine engine;
    GalleryPager gallery;'
Update-GalleryHost ./java/MainActivity.java 'renderer = new Renderer(root,engine);' 'gallery = new GalleryPager(this);
        renderer = new Renderer(root,engine);'
Update-GalleryHost ./java/MainActivity.java 'devices.onRequestPermissionsResult(request,names,results);' 'if (request == MediaStoreBridge.ACCESS) { gallery.refresh(); return; }
        devices.onRequestPermissionsResult(request,names,results);'
Update-GalleryHost ./java/MainActivity.java 'pickers.onActivityResult(request,result,data);' 'if (gallery != null && gallery.selectionResult(request,result,data)) return;
        if (request == MediaStoreBridge.VIEWER) {
            if (result == RESULT_OK && gallery != null) gallery.viewerResult(data);
            return;
        }
        pickers.onActivityResult(request,result,data);'
Update-GalleryHost ./java/MainActivity.java 'super.onStart();' 'super.onStart();
        if (gallery != null) gallery.resumeScreen();'
Update-GalleryHost ./java/MainActivity.java 'protected void onDestroy() {' 'protected void onDestroy() {
        if (gallery == null) { super.onDestroy(); return; }
        gallery.close();'
Update-GalleryHost ./java/MainActivity.java 'super.onStop();' 'if (gallery != null) {
            gallery.savePosition();
            gallery.stopWatchingScreen();
        }
        super.onStop();'
Update-GalleryHost ./java/MainActivity.java 'protected void onStop() {' 'public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (gallery != null) gallery.trimMemory(level);
    }

    protected void onPause() {
        if (gallery != null) gallery.savePosition();
        super.onPause();
    }

    protected void onStop() {'
Update-GalleryHost ./java/MainActivity.java 'super.onConfigurationChanged(configuration);' 'super.onConfigurationChanged(configuration);
        if (gallery == null) return;
        gallery.applyTheme();'
Update-GalleryHost ./java/MainActivity.java 'super.onCreate(saved);' 'super.onCreate(saved);
        Intent launch = getIntent();
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(launch.getAction()) && launch.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }'
$manifest = $manifest -replace '<uses-permission[^>]+/>','' -replace 'android:minSdkVersion="28"','android:minSdkVersion="29"'
$manifest = $manifest.Replace('<application ', '<uses-permission android:name="android.permission.MANAGE_MEDIA"/>
  <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32"/>
  <uses-permission android:name="android.permission.READ_MEDIA_IMAGES"/>
  <uses-permission android:name="android.permission.READ_MEDIA_VIDEO"/>
  <uses-permission android:name="android.permission.READ_MEDIA_VISUAL_USER_SELECTED"/>
  <application android:icon="@mipmap/gallery" android:roundIcon="@mipmap/gallery" ').Replace('<activity android:name=".MainActivity"', '<activity android:name="dev.bloodnative.tour.VideoBridge" android:exported="false" android:theme="@style/GalleryViewer"/>
    <activity android:name=".MainActivity"')

Update-GalleryHost ./java/Renderer.java 'View view = views.remove(id);' 'View view = views.remove(id);
        if (view instanceof MediaStoreBridge && root instanceof AndroidActions)
            ((VideoBridge)root.getContext()).closeAlbum((MediaStoreBridge)view);'

Update-GalleryHost ./java/Renderer.java ': field.plainInput;' ': "number-pad".equals(str(n,"keyboardType")) ? InputType.TYPE_CLASS_NUMBER : field.plainInput;'

Update-GalleryHost ./java/Renderer.java 'field.setHint(str(n,"placeholder"));' 'field.setHint(str(n,"placeholder"));
                if (root instanceof AndroidActions) field.setSelectAllOnFocus(true);'

# Let the dropdown take its own vertical drags before the calendar body intercepts.
Update-GalleryHost ./java/Renderer.java 'boolean handled = super.onInterceptTouchEvent(e);' 'if (e.getActionMasked()==MotionEvent.ACTION_DOWN && Boolean.TRUE.equals(getTag()))
                    getParent().requestDisallowInterceptTouchEvent(true);
                boolean handled = super.onInterceptTouchEvent(e);'
