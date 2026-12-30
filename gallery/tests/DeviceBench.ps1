param([string]$Gallery='build/gallery',[ValidatePattern('^[a-zA-Z0-9_-]+$')][string]$Name='current',[switch]$Run,
    [string[]]$Modes=@('render','thumb','platform','media3'),[int]$Repeat=3)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
Set-Location "$PSScriptRoot/../.."
$root=(Get-Location).Path
$g=(Resolve-Path $Gallery).Path
$tools="$env:ANDROID_HOME/build-tools/36.0.0"
$android="$env:ANDROID_HOME/platforms/android-36/android.jar"
$adb="$env:ANDROID_HOME/platform-tools/adb.exe"
$pkg='dev.bloodnative.gallerybench'
New-Item -Type Directory -Force build/perf | Out-Null
Set-Location build/perf
New-Item -Type Directory -Force deps,assets,benchclasses,dex,gen | Out-Null
if(!(Test-Path sample.mp4)) {
    $encoder=if(Test-Path ff/imageio_ffmpeg/binaries/ffmpeg*.exe){(Get-Item ff/imageio_ffmpeg/binaries/ffmpeg*.exe).FullName}else{"ffmpeg"}
    & $encoder -loglevel error -f lavfi -i testsrc2=size=1280x720:rate=30 -t 12 -c:v libx264 -preset veryfast -g 60 -an sample.mp4
}
Copy-Item sample.mp4 assets -Force
$libs=foreach($line in Get-Content "$root/blood-native/standalone/android/media3.sha256") {
    $sha,$url=$line -split '\s+'
    $file=Split-Path $url -Leaf
    if(!(Test-Path "deps/$file")){curl.exe -fsSL $url -o "deps/$file"}
    if((Get-FileHash "deps/$file").Hash -ne $sha){throw "Invalid digest $file"}
    if($file.EndsWith('.aar')){
        $jar="deps/$file.jar"
        $zip=[IO.Compression.ZipFile]::OpenRead("$root/build/perf/deps/$file")
        try {[IO.Compression.ZipFileExtensions]::ExtractToFile($zip.GetEntry('classes.jar'),"$root/build/perf/$jar",$true)}
        finally {$zip.Dispose()}
        if($file.StartsWith('media3-exoplayer-')){
            tar -xf "deps/$file" 'res/*'
            & "$tools/aapt2.exe" compile --dir res -o exo.zip
        }
        $jar
    } else {"deps/$file"}
}
@'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.bloodnative.gallerybench">
<uses-sdk android:minSdkVersion="29" android:targetSdkVersion="36"/>
<application android:label="Gallery benchmark" android:theme="@android:style/Theme.Material.NoActionBar">
<activity android:name="dev.bloodnative.tour.DeviceBench" android:exported="true" android:screenOrientation="portrait"/>
</application></manifest>
'@ | Set-Content AndroidManifest.xml
& "$tools/aapt2.exe" link -I $android --manifest AndroidManifest.xml -A assets --java gen --extra-packages androidx.media3.exoplayer exo.zip -o raw.apk
$extra=if(!(Test-Path "$g/generated/androidx/media3/effect/R.java")){'gen/androidx/media3/exoplayer/R.java'}
javac --release 11 -cp "$android;$g/host.jar;$($libs -join ';')" -d benchclasses "$PSScriptRoot/DeviceBench.java" @extra
jar cf bench.jar -C benchclasses dev
if($extra){jar uf bench.jar -C benchclasses androidx}
$runtime=if(Test-Path "$g/generated/androidx/media3/effect/R.java"){
    # Media3 is already included in the editor build.
    @()
} else {$libs | Where-Object {$_ -notmatch 'kotlin-stdlib'}}
& "$tools/d8.bat" --min-api 29 --lib $android --classpath "$g/host.jar" --output dex bench.jar @runtime
Copy-Item dex/classes.dex classes2.dex -Force
jar uf raw.apk classes2.dex -C "$g/apk" classes.dex -C "$g/apk" lib
& "$tools/zipalign.exe" -f 4 raw.apk aligned.apk
& "$tools/apksigner.bat" sign --ks "$root/build/gallery/debug.keystore" --ks-pass pass:android --out "$Name.apk" aligned.apk
if(!$Run){return}
& $adb install --no-incremental -r "$Name.apk"
for($i=0;$i -lt $Repeat;$i++){
    foreach($mode in $Modes){
        $id=[guid]::NewGuid().ToString('N')
        & $adb shell am start -S -n "$pkg/dev.bloodnative.tour.DeviceBench" --es mode $mode --es run $id | Out-Null
        for($j=0;$j -lt 30;$j++){
            Start-Sleep -Milliseconds 900
            $line=& $adb logcat -d -s GalleryPerf:I | Select-String $id
            if($line){break}
        }
        if(!$line -or $line -match 'TIMEOUT|trap|frames=0 '){Write-Warning "No valid result for $mode $id"; continue}
        "$Name $line" | Tee-Object -FilePath results.log -Append
    }
}
