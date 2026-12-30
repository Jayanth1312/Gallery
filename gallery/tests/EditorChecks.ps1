param([switch]$Run)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
Set-Location "$PSScriptRoot/../.."
$g=(Resolve-Path build/gallery).Path
$tools="$env:ANDROID_HOME/build-tools/36.0.0"
$android="$env:ANDROID_HOME/platforms/android-36/android.jar"
$adb="$env:ANDROID_HOME/platform-tools/adb.exe"
New-Item -Type Directory -Force build/editcheck | Out-Null
Set-Location build/editcheck
New-Item -Type Directory -Force classes,dex,assets | Out-Null
$encoder=if(Test-Path ../perf/ff/imageio_ffmpeg/binaries/ffmpeg*.exe){(Get-Item ../perf/ff/imageio_ffmpeg/binaries/ffmpeg*.exe).FullName}else{"ffmpeg"}
if(!(Test-Path sample-aac.mp4)){
    & $encoder -loglevel error -f lavfi -i testsrc2=size=1280x720:rate=30 -f lavfi -i anullsrc=r=48000:cl=stereo -t 12 -c:v libx264 -preset veryfast -g 60 -c:a aac sample-aac.mp4
}
Copy-Item sample-aac.mp4 assets/sample.mp4 -Force
@'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.bloodnative.editcheck">
<uses-sdk android:minSdkVersion="29" android:targetSdkVersion="36"/>
<instrumentation android:name="dev.bloodnative.tour.EditorChecks" android:targetPackage="dev.bloodnative.editcheck"/>
<application android:theme="@android:style/Theme.Material.NoActionBar">
<activity android:name="dev.bloodnative.tour.VideoBridge" android:exported="false" android:theme="@style/GalleryViewer"/>
</application></manifest>
'@ | Set-Content AndroidManifest.xml
& "$tools/aapt2.exe" link -I $android --manifest AndroidManifest.xml -A assets "$g/gallery-res.zip" "$g/media3/exo.zip" -o raw.apk
javac --release 11 -cp "$android;$g/host.jar" -d classes "$PSScriptRoot/EditorChecks.java"
jar cf test.jar -C classes .
& "$tools/d8.bat" --min-api 29 --lib $android --classpath "$g/host.jar" --output dex test.jar
Copy-Item dex/classes.dex classes2.dex -Force
jar uf raw.apk classes2.dex -C "$g/apk" classes.dex -C "$g/apk" lib
& "$tools/zipalign.exe" -f 4 raw.apk aligned.apk
& "$tools/apksigner.bat" sign --ks "$g/debug.keystore" --ks-pass pass:android --out checks.apk aligned.apk
if($Run){
    & $adb install --no-incremental -r checks.apk
    $result=& $adb shell am instrument -w dev.bloodnative.editcheck/dev.bloodnative.tour.EditorChecks
    $result
    if(!($result -match 'result=PASS')){throw 'Editor instrumentation failed'}
}
