# Extend only the generated host. Keep the upstream checkout independent.
Remove-Item ./java -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force ./java | Out-Null
Copy-Item "$android/src/dev/bloodnative/tour/*.java","$root/gallery/android/*.java" ./java -Force
function Update-GalleryHost($file, $anchor, $replacement) {
    $source = Get-Content $file -Raw
    if (!$source.Contains($anchor)) { throw "Missing Plasma hook $anchor" }
    $source.Replace($anchor,$replacement) | Set-Content $file
}
Update-GalleryHost ./java/Renderer.java 'case "ExpoVideo": return new Film(n);' 'case "GalleryGrid":
                GalleryGrid grid = ((MainActivity)context).gallery;
                grid.listener = (kind, page, folder, count, loading) ->
                    send(n, "topGalleryState", "kind", kind, "page", page, "folder", folder, "count", count, "loading", loading);
                grid.notifyInitialState();
                return grid;
            case "ExpoVideo": return new Film(n);'
Update-GalleryHost ./java/Renderer.java '((Film)v).load(str(n,"player"));' '((Film)v).load(str(n,"player"));
        } else if (v instanceof GalleryGrid) {
            ((GalleryGrid)v).sync(
                num(n,"page",0),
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
            );'
Update-GalleryHost ./java/Renderer.java '                paint.setStyle(Paint.Style.FILL);' '                if (child.props.containsKey("fillRule") && num(child,"fillRule",1) == 0) path.setFillType(Path.FillType.EVEN_ODD);
                paint.setStyle(Paint.Style.FILL);'
Update-GalleryHost ./java/Renderer.java 'float x=0,y=0,cx=0,cy=0;' 'float x=0,y=0,cx=0,cy=0,sx=0,sy=0;'
Update-GalleryHost ./java/Renderer.java "if (op=='Z' || op=='z') { out.close(); continue; }" "if (op=='Z' || op=='z') { out.close(); x=sx; y=sy; cx=sx; cy=sy; continue; }"
Update-GalleryHost ./java/Renderer.java "if(upper=='M') { out.moveTo(endX,endY); op=relative?'l':'L'; }" "if(upper=='M') { out.moveTo(endX,endY); sx=endX; sy=endY; op=relative?'l':'L'; }"
Update-GalleryHost ./java/MainActivity.java 'private Engine engine;' 'private Engine engine;
    GalleryGrid gallery;'
Update-GalleryHost ./java/MainActivity.java 'renderer = new Renderer(root,engine);' 'gallery = new GalleryGrid(this);
        renderer = new Renderer(root,engine);'
Update-GalleryHost ./java/MainActivity.java 'devices.onRequestPermissionsResult(request,names,results);' 'if (request == GalleryGrid.ACCESS) { gallery.refresh(); return; }
        devices.onRequestPermissionsResult(request,names,results);'
Update-GalleryHost ./java/MainActivity.java 'super.onStart();' 'super.onStart();
        gallery.refresh();'
Update-GalleryHost ./java/MainActivity.java 'protected void onDestroy() {' 'protected void onDestroy() {
        if (gallery == null) { super.onDestroy(); return; }
        gallery.close();'
Update-GalleryHost ./java/MainActivity.java 'super.onStop();' 'gallery.savePosition();
        super.onStop();'
Update-GalleryHost ./java/MainActivity.java 'protected void onStop() {' 'protected void onPause() {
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
$manifest = $manifest.Replace('<application ', '<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32"/>
  <uses-permission android:name="android.permission.READ_MEDIA_IMAGES"/>
  <uses-permission android:name="android.permission.READ_MEDIA_VIDEO"/>
  <uses-permission android:name="android.permission.READ_MEDIA_VISUAL_USER_SELECTED"/>
  <application android:icon="@mipmap/gallery" android:roundIcon="@mipmap/gallery" ').Replace('<activity android:name=".MainActivity"', '<activity android:name="dev.bloodnative.tour.ViewerActivity" android:exported="false" android:theme="@android:style/Theme.Material.NoActionBar.Fullscreen"/>
    <activity android:name=".MainActivity" android:launchMode="singleTop"')
