param([ValidateSet('pulse','gallery')][string]$App='pulse', [switch]$Release)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-Location $PSScriptRoot
$root = $PSScriptRoot
$env:Path = "$root/.tools/bin;$env:JAVA_HOME/bin;$env:Path"
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME/ndk/27.0.12077973"
$bin = "$env:ANDROID_NDK_HOME/toolchains/llvm/prebuilt/windows-x86_64/bin"
$tools = "$env:ANDROID_HOME/build-tools/36.0.0"
$platform = "$env:ANDROID_HOME/platforms/android-36/android.jar"
$jar = "$root/.tools/zxing.jar"
if (!(Test-Path $jar)) { throw 'Missing .tools/zxing.jar. Run .\setup.ps1 first.' }
$label = if ($App -eq 'gallery') { 'Gallery' } else { 'Pulse' }
$out = if ($App -eq 'gallery') { "$root/build/gallery" } else { "$root/build" }
$lib = "$out/apk/lib/arm64-v8a"
$android = "$root/blood-native/standalone/android"
New-Item -ItemType Directory -Force $lib | Out-Null
Set-Location $out
New-Item -ItemType Directory -Force ./classes,./assets,./project/.blood-native,./layout | Out-Null
$bloodVersion = '0.0.28'
Copy-Item "$root/blood-native/standalone/layout/src" ./layout -Recurse -Force
'Workspace { members: ["src"], toolchain: "' + $bloodVersion + '" }' | Set-Content ./layout/workspace.blood
if ($App -eq 'gallery') {
    # UI files belong to app. Native exports compile in the host package.
    New-Item -ItemType Directory -Force ./project/src | Out-Null
    Copy-Item "$root/gallery/src/*.blood" ./project/src -Force
    Copy-Item "$root/gallery/src/ui" ./project/src -Recurse -Force
} else {
    Copy-Item "$root/$App/src" ./project -Recurse -Force
}
Copy-Item "$root/blood-native/blood/native","$root/blood-native/standalone/host" ./project/.blood-native -Recurse -Force
'Workspace { members: ["src", ".blood-native/native", ".blood-native/host"], toolchain: "' + $bloodVersion + '" }' | Set-Content ./project/workspace.blood
Set-Location ./project
$galleryBridge = @()
if ($App -eq 'gallery') {
    Copy-Item "$root/blood-loading/src/*.blood","$root/gallery/src/media/*.blood","$root/gallery/src/motion/*.blood" ./.blood-native/host -Force
    $hostFile = './.blood-native/host/host.blood'
    $hostSource = Get-Content $hostFile -Raw
    $start = $hostSource.IndexOf('@export("bn_open")')
    $end = $hostSource.IndexOf('@export("bn_step")')
    $viewerOpen = $hostSource.Substring($start,$end-$start).Replace('bn_open','gallery_viewer_open').Replace('pub fn open(', 'pub fn viewer_open(').Replace('app.State {}','app.State { viewer: true }')
    if (!$viewerOpen.Contains('viewer: true')) { throw 'Missing viewer entry hook' }
    Add-Content $hostFile $viewerOpen
    $package = './.blood-native/host/package.blood'
    $source = Get-Content $package -Raw
    if (!$source.Contains('"bn_wave"')) { throw 'Missing Blood host export hook' }
    $source.Replace('"bn_wave"', '"bn_wave", "gallery_looks", "gallery_horizontal", "gallery_destination", "gallery_membership", "gallery_index", "gallery_append", "gallery_offsets", "gallery_budget", "gallery_gesture", "gallery_page", "gallery_retention", "gallery_previews", "gallery_preview_side", "gallery_crop_size", "gallery_fit", "gallery_valid_name", "gallery_valid_year", "gallery_changes", "gallery_stars", "gallery_row", "gallery_evict", "gallery_folders", "gallery_patch", "gallery_star_set", "gallery_motion", "gallery_viewer_open"') | Set-Content $package
    $galleryBridge = @("$root/gallery/host/media.c", "$root/blood-loading/host/loading.c")
}
blood check app
blood build bn_host --release --emit cdylib --target android-arm64 -o "$lib/libbloodapp.so"
Set-Location ../layout
blood build layout --release --rt-prefix bnl --emit cdylib --target android-arm64 -o "$lib/liblayout.so"
Set-Location "$root/blood-native"
& "$bin/clang.exe" --target=aarch64-linux-android28 -Ipackages/blood-native/ios -Istandalone/layout -O2 -fPIC -shared '-Wl,-z,max-page-size=16384' standalone/android/bridge.c standalone/layout/adapter.c @galleryBridge '-Wl,--no-undefined' "-L$lib" -lbloodapp -llayout -lm -llog -o "$lib/libbloodnative.so"
Set-Location $out
Copy-Item "$android/ZXing-LICENSE.txt" ./assets
python "$root/blood-native/standalone/package.py" android "$root/$App" $out
$manifest = Get-Content ./AndroidManifest.xml -Raw
$mediaJars = @()
$resourceArgs = @()
if ($App -eq 'gallery') {
    & "$tools/aapt2.exe" compile --dir "$root/gallery/res" -o ./gallery-res.zip
    $resourceArgs = @('--java','./generated','--custom-package','dev.bloodnative.tour','./gallery-res.zip')
    . "$root/gallery/media3.ps1"
    . "$root/gallery/prepare.ps1"
}
$manifest.Replace('bloodtour',"plasma$App").Replace('Blood Tour',$label) | Set-Content ./AndroidManifest.xml
& "$tools/aapt2.exe" link -I $platform --manifest ./AndroidManifest.xml --rename-manifest-package "dev.bloodnative.plasma.$App" -A ./assets -o ./unsigned.apk @resourceArgs
$sourceDir = if ($App -eq 'gallery') { "$out/java" } else { "$android/src/dev/bloodnative/tour" }
$sources = (Get-ChildItem "$sourceDir/*.java").FullName
if ($App -eq 'gallery') { $sources += "$out/generated/dev/bloodnative/tour/R.java","$out/generated/androidx/media3/exoplayer/R.java","$out/generated/androidx/media3/effect/R.java" }
$javacArgs = @('--release','11','-encoding','UTF-8')
if ($Release) { $javacArgs += '-g:none' }
$classDir = if ($App -eq 'gallery') { './bridge-classes' } else { './classes' }
if ($Release -and $App -eq 'gallery') {
    $classDir = './release-classes'
    if (Test-Path $classDir) { Get-ChildItem $classDir -Recurse -File -Filter '*.class' | Remove-Item }
}
New-Item -ItemType Directory -Force $classDir | Out-Null
$compilePath=(@($platform,$jar)+$mediaJars) -join ';'
javac @javacArgs -classpath $compilePath -d $classDir $sources
jar cf ./host.jar -C $classDir .
# A previous debug build may have emitted more dex files than the release.
Get-ChildItem ./apk -File -Filter 'classes*.dex' | Remove-Item
if ($Release -and $App -eq 'gallery') {
    & java -Xmx3g -cp "$tools/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 29 --lib $platform --output ./apk --pg-conf "$root/gallery/r8.pro" --pg-map-output ./mapping.txt @consumerRules $jar ./host.jar @mediaJars
} else {
    $d8Args = @('--min-api','28','--lib',$platform,'--output','./apk')
    if ($Release) { $d8Args += '--release' }
    & "$tools/d8.bat" @d8Args $jar ./host.jar @mediaJars
}
$dexArgs=foreach($dex in Get-ChildItem ./apk/classes*.dex){'-C';'./apk';$dex.Name}
jar uf ./unsigned.apk @dexArgs -C ./apk lib
& "$tools/zipalign.exe" -f 4 ./unsigned.apk ./aligned.apk
if ($Release) {
    $ks = if ($env:GALLERY_KEYSTORE) { $env:GALLERY_KEYSTORE } else { "$out/release.keystore" }
    $alias = if ($env:GALLERY_KEY_ALIAS) { $env:GALLERY_KEY_ALIAS } else { $App }
    $pass = $env:GALLERY_KEYSTORE_PASS
    if (!$pass -and (Test-Path "$out/release.pass")) { $pass = (Get-Content "$out/release.pass" -Raw).Trim() }
    if (!$pass) { throw "Set GALLERY_KEYSTORE_PASS (or create $out/release.pass) for -Release signing." }
    if (!(Test-Path $ks)) {
        keytool -genkeypair -keystore $ks -alias $alias -storepass $pass -keypass $pass -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=$label Release"
    }
    $apkOut = "$out/$label-release.apk"
    & "$tools/apksigner.bat" sign --ks $ks --ks-key-alias $alias --ks-pass "pass:$pass" --key-pass "pass:$pass" --out $apkOut ./aligned.apk
    & "$tools/apksigner.bat" verify --print-certs $apkOut
} else {
    if (!(Test-Path ./debug.keystore)) {
        keytool -genkeypair -keystore ./debug.keystore -alias $App -storepass android -keypass android -keyalg RSA -validity 3650 -dname "CN=$label Debug"
    }
    $apkOut = "$out/$label.apk"
    & "$tools/apksigner.bat" sign --ks ./debug.keystore --ks-pass pass:android --out $apkOut ./aligned.apk
    & "$tools/apksigner.bat" verify $apkOut
}
