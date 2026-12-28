# Extend only the generated host. Keep the upstream checkout and Pulse independent.
New-Item -ItemType Directory -Force ./java | Out-Null
Copy-Item "$android/src/dev/bloodnative/tour/*.java","$root/gallery/android/*.java" ./java -Force
function Update-GalleryHost($file, $anchor, $replacement) {
    $source = Get-Content $file -Raw
    if (!$source.Contains($anchor)) { throw "Missing Plasma hook $anchor" }
    $source.Replace($anchor,$replacement) | Set-Content $file
}
Update-GalleryHost ./java/Renderer.java 'case "ExpoVideo": return new Film(n);' 'case "GalleryGrid": return ((MainActivity)context).gallery;
            case "ExpoVideo": return new Film(n);'
Update-GalleryHost ./java/MainActivity.java 'private Engine engine;' 'private Engine engine;
    GalleryGrid gallery;'
Update-GalleryHost ./java/MainActivity.java 'renderer = new Renderer(root,engine);' 'gallery = new GalleryGrid(this);
        renderer = new Renderer(root,engine);'
Update-GalleryHost ./java/MainActivity.java 'devices.onRequestPermissionsResult(request,names,results);' 'if (request == GalleryGrid.ACCESS) { gallery.refresh(); return; }
        devices.onRequestPermissionsResult(request,names,results);'
Update-GalleryHost ./java/MainActivity.java 'super.onStart();' 'super.onStart();
        gallery.refresh();'
Update-GalleryHost ./java/MainActivity.java 'protected void onDestroy() {' 'protected void onDestroy() {
        gallery.close();'
$manifest = $manifest -replace '<uses-permission[^>]+/>','' -replace 'android:minSdkVersion="28"','android:minSdkVersion="29"'
$manifest = $manifest.Replace('<application ', '<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32"/>
  <uses-permission android:name="android.permission.READ_MEDIA_IMAGES"/>
  <uses-permission android:name="android.permission.READ_MEDIA_VIDEO"/>
  <uses-permission android:name="android.permission.READ_MEDIA_VISUAL_USER_SELECTED"/>
  <application ').Replace('<activity android:name=".MainActivity"', '<activity android:name="dev.bloodnative.tour.ViewerActivity" android:exported="false" android:theme="@android:style/Theme.Material.NoActionBar.Fullscreen"/>
    <activity android:name=".MainActivity"')
# Keep launcher taps in the existing task, including when ViewerActivity is on top.
$manifest = $manifest.Replace('<activity android:name=".MainActivity"', '<activity android:name=".MainActivity" android:launchMode="singleTop"')
Update-GalleryHost ./java/MainActivity.java 'super.onCreate(saved);' 'super.onCreate(saved);
        Intent launch = getIntent();
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(launch.getAction()) && launch.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }'
Update-GalleryHost ./java/MainActivity.java 'gallery.close();' 'if (gallery == null) { super.onDestroy(); return; }
        gallery.close();'
Update-GalleryHost ./java/MainActivity.java 'super.onStop();' 'gallery.savePosition();
        super.onStop();'
Update-GalleryHost ./java/MainActivity.java 'super.onConfigurationChanged(configuration);' 'super.onConfigurationChanged(configuration);
        if (gallery == null) return;
        gallery.applyTheme();'
Update-GalleryHost ./java/Renderer.java 'case "GalleryGrid":' 'case "GalleryShade": return ((MainActivity)context).gallery.shade;
            case "GalleryGrid":'
Update-GalleryHost ./java/MainActivity.java 'protected void onStop() {' 'protected void onPause() {
        if (gallery != null) gallery.savePosition();
        super.onPause();
    }

    protected void onStop() {'
Update-GalleryHost ./java/Renderer.java 'case "GalleryGrid":' 'case "FolderHeader": return ((MainActivity)context).gallery.folderHeader;
            case "GalleryBar": return ((MainActivity)context).gallery.bar;
            case "GalleryGrid":'
Update-GalleryHost ./java/MainActivity.java 'if (!engine.back()) super.onBackPressed();' 'if (!gallery.back() && !engine.back()) super.onBackPressed();'
$manifest = $manifest.Replace('<application ', '<application android:icon="@mipmap/gallery" android:roundIcon="@mipmap/gallery" ')
